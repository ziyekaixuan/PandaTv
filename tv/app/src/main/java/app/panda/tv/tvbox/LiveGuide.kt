package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import javax.xml.parsers.SAXParserFactory
import kotlin.math.abs
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/** Guide and catch-up times are Unix seconds. Station schedules use Beijing time on every device. */
data class LiveProgramme(val title: String, val start: Long, val end: Long, val column: String? = null) {
    fun playing(now: Long) = now in start until end
    val offAir get() = title == "暂停播出"
    fun timeRange() = "${LiveGuide.time(start)} – ${LiveGuide.time(end)}"
}

internal object LiveGuide {
    const val DAY = 86_400L
    private val zone = TimeZone.getTimeZone("Asia/Shanghai")
    private val cctvIds = CctvChannels.guideIds
    private val stationPattern = Regex("^CCTV[- ]?(1[0-7]|[1-9])(?![0-9]|\\s*(?:[+＋]|plus|K))", RegexOption.IGNORE_CASE)
    private val columnPattern = Regex("https?://tv\\.cctv\\.com/lm/[\\w-]+/(?:index\\.shtml)?")
    private val topicPattern = Regex("""(?:topicID|columnID|column_id)\s*=\s*['"](TOPC\d+)['"]""", RegexOption.IGNORE_CASE)
    private val programmes = LinkedHashMap<String, Pair<Long, Map<String, List<LiveProgramme>>>>()
    private val topics = mutableMapOf<String, String>()
    private val recordings = LinkedHashMap<String, Pair<Long, List<Recording>>>()

    fun now() = System.currentTimeMillis() / 1000
    fun midnight(time: Long) = (time + 8 * 3600) / DAY * DAY - 8 * 3600
    private fun format(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = zone
        isLenient = false
    }
    fun time(value: Long, pattern: String = "HH:mm"): String = format(pattern).format(Date(value * 1000))
    private fun parse(text: String, pattern: String) = runCatching { format(pattern).parse(text)?.time?.div(1000) }.getOrNull()

    fun station(channel: LiveChannel): String? {
        if (channel.epg.isNotBlank()) return null
        if (channel.tvgId in cctvIds) return channel.tvgId
        val number = stationPattern.find(channel.name)?.groupValues?.get(1)?.toInt() ?: return null
        return cctvIds[number - 1]
    }

    fun available(channel: LiveChannel) = channel.epg.isNotBlank() || station(channel) != null

    fun currentSchedule(channel: LiveChannel, now: Long): List<LiveProgramme> {
        if (station(channel) == null && "{date}" !in channel.epg) return load(channel, now)
        return dailySchedule(now) { load(channel, it) }
    }

    internal fun dailySchedule(now: Long, read: (Long) -> List<LiveProgramme>): List<LiveProgramme> {
        val day = midnight(now)
        val today = read(day)
        if (today.isEmpty() || today.first().start > now) {
            val previous = runCatching { read(day - DAY) }.getOrDefault(emptyList())
            return previous.filter { it.playing(now) } + today
        }
        if (today.last().start <= now) {
            val tomorrow = runCatching { read(day + DAY) }.getOrDefault(emptyList())
            return today + tomorrow.filter { it.start > now }
        }
        return today
    }

    /** All CCTV stations share one request per date. Do not retain failed requests. */
    fun load(channel: LiveChannel, date: Long): List<LiveProgramme> {
        val day = midnight(date)
        val id = station(channel)
        val url = if (id != null) {
            "https://api.cntv.cn/epg/getEpgInfoByChannelNew?c=${cctvIds.joinToString(",")}&serviceId=tvcctv&d=${time(day, "yyyyMMdd")}"
        } else {
            if (channel.epg.isBlank()) return emptyList()
            channel.epg.substringBefore(',').replace("{name}", URLEncoder.encode(channel.name, "UTF-8"))
                .replace("{date}", time(day, "yyyy-MM-dd"))
        }
        val cached = synchronized(programmes) { programmes[url] }
        val data = if (cached != null && cached.first > now()) cached.second else {
            val result = if (id != null) parseCctv(PublicNetwork.getText(url).first) else readImported(url, day)
            synchronized(programmes) {
                programmes[url] = now() + 900 to result
                while (programmes.size > 12) programmes.remove(programmes.keys.first())
            }
            result
        }
        val entries = data[id ?: channel.tvgId.ifBlank { channel.name }] ?: data[channel.name] ?: data[""]
        return entries.orEmpty().filter { it.start < day + DAY && it.end > day }
    }

    fun parseCctv(text: String): Map<String, List<LiveProgramme>> {
        val data = Json.row(Json.parseObject(text)["data"])
        require(data.isNotEmpty())
        return data.mapValues { (_, value) ->
            Json.list(Json.row(value)["list"]).mapNotNull { raw ->
                val row = Json.row(raw)
                val title = Json.text(row["title"]) ?: return@mapNotNull null
                val start = Json.positive(row["startTime"])?.toLong() ?: return@mapNotNull null
                val end = Json.positive(row["endTime"])?.toLong() ?: return@mapNotNull null
                if (end <= start) return@mapNotNull null
                val column = Json.text(row["column_url"])?.takeIf { columnPattern.matches(it) }
                val displayTitle = when {
                    title == "再见" && end - start > 1800 -> "暂停播出"
                    title.startsWith("实况录像（奥林匹克）-") -> title.substringAfter('-') + "（录像）"
                    else -> title
                }
                LiveProgramme(displayTitle, start, end, column)
            }.distinctBy { it.start }.sortedBy { it.start }
        }
    }

    private fun readImported(url: String, day: Long): Map<String, List<LiveProgramme>> {
        val response = PublicNetwork.openPublic(url)
        val bytes = try {
            require(response.statusCode in 200..299)
            val input = response.stream.buffered()
            input.mark(2)
            val compressed = input.read() == 0x1f && input.read() == 0x8b
            input.reset()
            val stream = if (compressed) GZIPInputStream(input) else input
            stream.use { PublicNetwork.readLimited(it, -1, 12 * 1024 * 1024) }
        } finally {
            response.close()
        }
        if (bytes.firstOrNull { it > 32 }?.toInt() == '{'.code) {
            val root = Json.parseObject(bytes.toString(Charsets.UTF_8))
            val date = Json.text(root["date"]) ?: time(day, "yyyy-MM-dd")
            val shows = Json.list(root["epg_data"]).mapNotNull { entry ->
                val row = Json.row(entry)
                val title = Json.text(row["title"]) ?: return@mapNotNull null
                val start = parse("$date ${row["start"]}", "yyyy-MM-dd HH:mm") ?: return@mapNotNull null
                val end = if (row["end"] == "24:00") midnight(start) + DAY
                    else parse("$date ${row["end"]}", "yyyy-MM-dd HH:mm") ?: return@mapNotNull null
                LiveProgramme(title, start, if (end < start) end + DAY else end)
            }
            return mapOf("" to shows.filter { it.end > it.start }.sortedBy { it.start })
        }
        return parseXml(bytes)
    }

    fun parseXml(bytes: ByteArray): Map<String, List<LiveProgramme>> {
        val byStation = mutableMapOf<String, MutableList<LiveProgramme>>()
        val timestamp = format("yyyyMMddHHmmss Z")
        val handler = object : DefaultHandler() {
            var station = ""
            var start: Long? = null
            var end: Long? = null
            var inTitle = false
            val title = StringBuilder()
            var count = 0

            override fun resolveEntity(publicId: String?, systemId: String?) = InputSource("".reader())

            private fun seconds(value: String?): Long? {
                val text = value?.trim() ?: return null
                return runCatching { timestamp.parse(if (' ' in text) text else "$text +0800")?.time?.div(1000) }.getOrNull()
            }

            override fun startElement(uri: String, local: String, name: String, attrs: Attributes) {
                when (name.ifEmpty { local }) {
                    "programme" -> {
                        station = attrs.getValue("channel").orEmpty()
                        start = seconds(attrs.getValue("start"))
                        end = seconds(attrs.getValue("stop"))
                        title.clear()
                    }
                    "title" -> inTitle = title.isEmpty()
                }
            }

            override fun characters(ch: CharArray, offset: Int, length: Int) {
                if (inTitle && title.length < 256) title.append(ch, offset, length.coerceAtMost(256 - title.length))
            }

            override fun endElement(uri: String, local: String, name: String) {
                val tag = name.ifEmpty { local }
                if (tag == "title") inTitle = false
                if (tag != "programme") return
                val from = start ?: return
                val to = end ?: return
                if (station.isBlank() || title.isBlank() || to <= from) return
                require(++count <= 60_000)
                byStation.getOrPut(station) { mutableListOf() }.add(LiveProgramme(title.toString().trim(), from, to))
            }
        }
        SAXParserFactory.newInstance().newSAXParser().parse(ByteArrayInputStream(bytes), handler)
        byStation.values.forEach { it.sortBy(LiveProgramme::start) }
        return byStation
    }

    fun catchup(channel: LiveChannel, programme: LiveProgramme, now: Long): List<LiveStreamLine> {
        if (programme.end > now) return emptyList()
        return channel.lines.mapNotNull { line ->
            if (line.catchupSource.isBlank() || now - programme.start > line.catchupDays * DAY) return@mapNotNull null
            val start = programme.start
            val end = programme.end
            val url = line.catchupSource.replace("\u0024{", "{")
                .replace("{utc}", "$start").replace("{start}", "$start")
                .replace("{utcend}", "$end").replace("{end}", "$end")
                .replace("{duration}", "${end - start}").replace("{lutc}", "$now")
                .replace("{(b)yyyyMMddHHmmss}", time(start, "yyyyMMddHHmmss"))
                .replace("{(e)yyyyMMddHHmmss}", time(end, "yyyyMMddHHmmss"))
            if (url == line.url || runCatching { PublicNetwork.validatePublicUrl(url) }.isFailure) return@mapNotNull null
            line.copy(url = url, headers = PublicNetwork.headersForRedirect(line.url, url, line.headers))
        }
    }

    data class Recording(val start: Long, val duration: Int, val guid: String)

    fun match(programme: LiveProgramme, items: List<Recording>): Recording? {
        val duration = programme.end - programme.start
        return items.filter {
            val overlap = minOf(programme.end, it.start + it.duration) - maxOf(programme.start, it.start)
            overlap * 2 >= duration && abs(it.start - programme.start) <= 20 * 60 &&
                it.duration in (duration / 2)..(duration + 15 * 60)
        }.minByOrNull { abs(it.start - programme.start) }
    }

    /** The column's mode=0 feed lists full programmes. Never play a similarly titled news clip. */
    fun recording(programme: LiveProgramme): Recording? {
        val column = programme.column ?: return null
        val topic = synchronized(topics) { topics[column] } ?: run {
            val page = PublicNetwork.getText(column, connectTimeoutMs = 4000, readTimeoutMs = 6000).first
            val id = topicPattern.find(page)?.groupValues?.get(1) ?: return null
            synchronized(topics) { topics[column] = id }
            id
        }
        val day = time(programme.start, "yyyyMMdd")
        val key = "$topic:$day"
        val cached = synchronized(recordings) { recordings[key] }
        if (cached != null && cached.first > now()) return match(programme, cached.second)
        val url = "https://api.cntv.cn/NewVideo/getVideoListByColumn?id=$topic&n=100&sort=desc&p=1&bd=$day&ed=$day&mode=0&serviceId=tvcctv"
        val data = Json.row(Json.parseObject(PublicNetwork.getText(url).first)["data"])
        val items = Json.list(data["list"]).mapNotNull { raw ->
            val row = Json.row(raw)
            val guid = Json.text(row["guid"])?.takeIf { it.matches(Regex("[a-fA-F0-9]{32}")) } ?: return@mapNotNull null
            val start = parse(Json.text(row["time"]) ?: return@mapNotNull null, "yyyy-MM-dd HH:mm:ss") ?: return@mapNotNull null
            val parts = Json.text(row["length"])?.split(':')?.mapNotNull { it.toIntOrNull() } ?: return@mapNotNull null
            if (parts.size != 3) return@mapNotNull null
            Recording(start, parts[0] * 3600 + parts[1] * 60 + parts[2], guid)
        }
        synchronized(recordings) {
            recordings[key] = now() + 600 to items
            while (recordings.size > 128) recordings.remove(recordings.keys.first())
        }
        return match(programme, items)
    }

    fun replay(channel: LiveChannel, programme: LiveProgramme): List<LiveStreamLine> {
        val now = now()
        if (programme.end > now || programme.start < midnight(now) - 6 * DAY) return emptyList()
        val lines = catchup(channel, programme, now)
        if (lines.isNotEmpty() || station(channel) == null) return lines
        val match = recording(programme) ?: return emptyList()
        val url = "https://vdn.apps.cntv.cn/api/getHttpVideoInfo.do?pid=${match.guid}"
        val row = Json.parseObject(PublicNetwork.getText(url).first)
        if (row["ack"] != "yes" || row["is_preview"]?.toString() == "1") return emptyList()
        val stream = Json.text(row["hls_url"]) ?: return emptyList()
        PublicNetwork.validatePublicUrl(stream)
        return listOf(LiveStreamLine(stream, referer = "https://tv.cctv.com/"))
    }
}
