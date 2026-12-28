package app.panda.tv.tvbox

import app.panda.tv.model.Base64Codec
import app.panda.tv.model.Json
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID

/**
 * Parses the live playlist formats found in the wild:
 * - M3U / M3U8: `#EXTINF` attributes, `#EXTVLCOPT` user-agent/referrer, `#KODIPROP` headers
 * - TXT: `分组,#genre#` followed by `频道名,URL1#URL2$线路名`
 * - Kodi pipe headers appended to any URL: `http://host/a.m3u8|User-Agent=...&Referer=...`
 *
 * Consecutive channels with the same name inside one group are merged into a single channel
 * with multiple failover lines, which is how several IPTV lists publish backup addresses.
 */
object LivePlaylistParser {

    fun looksLikeM3u(text: String): Boolean {
        val head = text.trimStart('\uFEFF').trimStart()
        return head.startsWith("#EXTM3U", ignoreCase = true) || head.contains("#EXTINF", ignoreCase = true)
    }

    fun looksLikeTxt(text: String): Boolean = text.contains("#genre#")

    fun parse(text: String, baseUrl: String = ""): ParsedLivePlaylist {
        val clean = text.trimStart('\uFEFF')
        return when {
            looksLikeM3u(clean) -> parseM3u(clean, baseUrl)
            looksLikeTxt(clean) -> parseTxt(clean, baseUrl)
            clean.contains(',') -> parseTxt(clean, baseUrl)
            else -> parseM3u(clean, baseUrl)
        }
    }

    fun parseM3u(text: String, baseUrl: String = ""): ParsedLivePlaylist {
        val output = ArrayList<LiveChannel>(256)
        var name = ""
        var group = ""
        var logo = ""
        var tvgId = ""
        var defaults = emptyMap<String, String>()
        var attributes = defaults
        var headerLines = LinkedHashMap<String, String>()

        fun commit(urlLine: String) {
            val (rawUrl, pipeHeaders) = splitPipeHeaders(urlLine)
            val resolved = resolveUrl(baseUrl, rawUrl)
            if (!isUsableLiveUrl(resolved)) { headerLines = LinkedHashMap(); return }
            val headers = LinkedHashMap<String, String>()
            headers.putAll(headerLines)
            headers.putAll(pipeHeaders)
            val channelName = name.ifBlank { tvgId.ifBlank { "频道" } }
            val template = attributes["catchup-source"].orEmpty()
            val catchup = when {
                template.isBlank() -> ""
                attributes["catchup"] == "append" -> resolved + template
                else -> resolveUrl(baseUrl, template)
            }
            val lines = listOf(
                LiveStreamLine(
                    url = resolved,
                    label = "",
                    userAgent = headerValue(headers, "user-agent"),
                    referer = headerValue(headers, "referer") + headerValue(headers, "referrer"),
                    headers = headersWithoutIdentity(headers),
                    catchupSource = catchup,
                    catchupDays = attributes["catchup-days"]?.toIntOrNull()?.coerceIn(0, 7) ?: 7,
                )
            )
            mergeInto(
                output,
                LiveChannel(
                    id = "",
                    name = channelName,
                    group = group.ifBlank { "未分组" },
                    logo = logo,
                    tvgId = tvgId,
                    epg = resolveUrl(baseUrl, attributes["x-tvg-url"] ?: attributes["url-tvg"] ?: attributes["tvg-url"].orEmpty()),
                    lines = lines,
                ),
            )
            // Some generated M3U files print several failover URLs under one #EXTINF. Keep the
            // pending name so those consecutive URLs join the same channel; the next #EXTINF
            // overwrites it for the following channel.
            headerLines = LinkedHashMap()
        }

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> {
                    defaults = parseExtInf(line.drop(7)).attributes
                    attributes = defaults
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val info = parseExtInf(line.substringAfter(':'))
                    attributes = defaults + info.attributes
                    name = info.name
                    group = info.attributes["group-title"] ?: info.attributes["group"] ?: ""
                    logo = info.attributes["tvg-logo"] ?: info.attributes["logo"] ?: ""
                    tvgId = info.attributes["tvg-id"] ?: ""
                    if (name.isBlank()) name = info.attributes["tvg-name"] ?: ""
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> applyVlcOption(line.substringAfter(':'), headerLines)
                line.startsWith("#KODIPROP:", ignoreCase = true) -> applyKodiProperty(line.substringAfter(':'), headerLines)
                line.startsWith("#") -> Unit
                else -> commit(line)
            }
        }
        return finalize(output, "m3u")
    }

    fun parseTxt(text: String, baseUrl: String = ""): ParsedLivePlaylist {
        val output = ArrayList<LiveChannel>(256)
        var group = "未分组"
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().trimStart('\uFEFF')
            if (line.isEmpty()) continue
            if (line.endsWith("#genre#")) {
                group = line.removeSuffix("#genre#").trim().trimEnd(',').ifBlank { "未分组" }
                continue
            }
            if (line.startsWith("#")) continue
            val comma = line.indexOf(',')
            if (comma <= 0) continue
            val channelName = line.substring(0, comma).trim()
            val rest = line.substring(comma + 1).trim()
            if (channelName.isEmpty() || rest.isEmpty()) continue
            val lines = ArrayList<LiveStreamLine>()
            for (part in rest.split('#')) {
                val trimmed = part.trim()
                if (trimmed.isEmpty()) continue
                var urlPart = trimmed
                var label = ""
                val dollar = trimmed.lastIndexOf('$')
                if (dollar in 1 until trimmed.length - 1) {
                    label = trimmed.substring(dollar + 1).trim()
                    urlPart = trimmed.substring(0, dollar).trim()
                }
                val (rawUrl, pipeHeaders) = splitPipeHeaders(urlPart)
                val resolved = resolveUrl(baseUrl, rawUrl)
                if (!isUsableLiveUrl(resolved)) continue
                lines.add(
                    LiveStreamLine(
                        url = resolved,
                        label = label,
                        userAgent = headerValue(pipeHeaders, "user-agent"),
                        referer = headerValue(pipeHeaders, "referer") + headerValue(pipeHeaders, "referrer"),
                        headers = headersWithoutIdentity(pipeHeaders),
                    )
                )
            }
            if (lines.isEmpty()) continue
            mergeInto(
                output,
                LiveChannel(
                    id = "",
                    name = channelName,
                    group = group.ifBlank { "未分组" },
                    lines = lines,
                ),
            )
        }
        return finalize(output, "txt")
    }

    /** Converts a `proxy://do=live&type=txt&ext=<base64-url>` TVBox live entry into its real URL. */
    fun expandProxyLiveUrl(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("proxy://", ignoreCase = true)) return trimmed
        // TVBox writes `proxy://do=live&...` with the parameters directly after the scheme,
        // without a leading '?'. Accept both spellings.
        val query = trimmed.substring(8).trimStart('?')
        val ext = queryParams(query)["ext"].orEmpty()
        if (ext.isBlank()) return ""
        val decodedParam = urlDecode(ext)
        val candidates = listOf(
            decodedParam,
            decodeBase64(decodedParam),
            decodeBase64(ext),
            urlDecode(decodedParam),
        )
        for (candidate in candidates) {
            val value = candidate?.trim().orEmpty()
            if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
            if (value.startsWith("{")) {
                val nested = runCatching { Json.text(Json.parseObject(value)["url"]) }.getOrNull()
                if (nested != null && (nested.startsWith("http://", true) || nested.startsWith("https://", true))) return nested
            }
        }
        return ""
    }

    fun toCacheJson(playlist: ParsedLivePlaylist): String {
        val payload = linkedMapOf<String, Any?>(
            "version" to 1,
            "format" to playlist.format,
            "channels" to playlist.channels.map { ch ->
                linkedMapOf<String, Any?>(
                    "id" to ch.id,
                    "name" to ch.name,
                    "group" to ch.group,
                    "logo" to ch.logo,
                    "number" to ch.number,
                    "tvgId" to ch.tvgId,
                    "epg" to ch.epg,
                    "lines" to ch.lines.map { line ->
                        linkedMapOf<String, Any?>(
                            "url" to line.url,
                            "label" to line.label,
                            "userAgent" to line.userAgent,
                            "referer" to line.referer,
                            "headers" to line.headers,
                            "catchupSource" to line.catchupSource,
                            "catchupDays" to line.catchupDays,
                            "forceHls" to line.forceHls,
                        )
                    },
                )
            },
        )
        return Json.stringify(payload)
    }

    fun fromCacheJson(text: String): ParsedLivePlaylist? {
        return try {
            val root = Json.parseObject(text)
            val channels = Json.list(root["channels"]).mapNotNull { raw ->
                val row = Json.row(raw)
                val url = Json.text(row["name"]) ?: return@mapNotNull null
                val lines = Json.list(row["lines"]).mapNotNull { rawLine ->
                    val line = Json.row(rawLine)
                    val lineUrl = Json.text(line["url"]) ?: return@mapNotNull null
                    val headers = LinkedHashMap<String, String>()
                    for ((k, v) in Json.row(line["headers"])) {
                        if (v != null) headers[k] = v.toString()
                    }
                    LiveStreamLine(
                        url = lineUrl,
                        label = Json.text(line["label"]).orEmpty(),
                        userAgent = Json.text(line["userAgent"]).orEmpty(),
                        referer = Json.text(line["referer"]).orEmpty(),
                        headers = headers,
                        catchupSource = Json.text(line["catchupSource"]).orEmpty(),
                        catchupDays = (line["catchupDays"] as? Number)?.toInt()?.coerceIn(0, 7) ?: 7,
                        forceHls = line["forceHls"] == true,
                    )
                }
                if (lines.isEmpty()) return@mapNotNull null
                LiveChannel(
                    id = Json.text(row["id"]).orEmpty(),
                    name = url,
                    group = Json.text(row["group"]).orEmpty().ifBlank { "未分组" },
                    logo = Json.text(row["logo"]).orEmpty(),
                    number = (row["number"] as? Number)?.toInt() ?: 0,
                    tvgId = Json.text(row["tvgId"]).orEmpty(),
                    epg = Json.text(row["epg"]).orEmpty(),
                    lines = lines,
                )
            }
            if (channels.isEmpty()) null else finalize(ArrayList(channels), Json.text(root["format"]).orEmpty().ifBlank { "cache" })
        } catch (_: Exception) {
            null
        }
    }

    private data class ExtInf(val attributes: Map<String, String>, val name: String)

    private fun parseExtInf(raw: String): ExtInf {
        var inQuotes = false
        var comma = -1
        for (index in raw.indices) {
            val ch = raw[index]
            if (ch == '"') inQuotes = !inQuotes
            else if (ch == ',' && !inQuotes) { comma = index; break }
        }
        val attrText = if (comma >= 0) raw.substring(0, comma) else raw
        val name = if (comma >= 0) raw.substring(comma + 1).trim() else ""
        val attributes = LinkedHashMap<String, String>()
        var i = 0
        while (i < attrText.length) {
            while (i < attrText.length && attrText[i].isWhitespace()) i++
            val keyStart = i
            while (i < attrText.length && attrText[i] != '=' && !attrText[i].isWhitespace()) i++
            if (i >= attrText.length || attrText[i] != '=') {
                while (i < attrText.length && !attrText[i].isWhitespace()) i++
                continue
            }
            val key = attrText.substring(keyStart, i).trim().lowercase(Locale.US)
            i++
            val value: String
            if (i < attrText.length && attrText[i] == '"') {
                i++
                val valueStart = i
                while (i < attrText.length && attrText[i] != '"') i++
                value = attrText.substring(valueStart, i)
                if (i < attrText.length) i++
            } else {
                val valueStart = i
                while (i < attrText.length && !attrText[i].isWhitespace()) i++
                value = attrText.substring(valueStart, i)
            }
            if (key.isNotEmpty()) attributes[key] = value
        }
        return ExtInf(attributes, name)
    }

    private fun applyVlcOption(option: String, headers: MutableMap<String, String>) {
        val eq = option.indexOf('=')
        if (eq <= 0) return
        val key = option.substring(0, eq).trim().lowercase(Locale.US)
        val value = option.substring(eq + 1).trim()
        when {
            key.contains("user-agent") -> headers["User-Agent"] = value
            key.contains("referrer") || key.contains("referer") -> headers["Referer"] = value
            key.contains("origin") -> headers["Origin"] = value
            key.startsWith("http-") -> headers[key.removePrefix("http-")] = value
        }
    }

    private fun applyKodiProperty(property: String, headers: MutableMap<String, String>) {
        val eq = property.indexOf('=')
        if (eq <= 0) return
        val key = property.substring(0, eq).trim().lowercase(Locale.US)
        val value = property.substring(eq + 1).trim()
        if (key.contains("stream_headers") || key.contains("manifest_headers") || key.contains("license_key")) {
            for (pair in value.split('&')) {
                val pairEq = pair.indexOf('=')
                if (pairEq > 0) {
                    val headerKey = pair.substring(0, pairEq).trim()
                    val headerValue = pair.substring(pairEq + 1).trim()
                    if (headerKey.isNotEmpty() && headerValue.isNotEmpty()) headers[headerKey] = headerValue
                }
            }
        }
    }

    fun splitPipeHeaders(raw: String): Pair<String, Map<String, String>> {
        val pipe = raw.lastIndexOf('|')
        if (pipe < 0 || pipe == raw.lastIndex) return raw to emptyMap()
        val query = raw.substring(pipe + 1)
        if (!query.contains('=')) return raw to emptyMap()
        val headers = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = urlDecode(pair.substring(0, eq)).trim()
            val value = urlDecode(pair.substring(eq + 1)).trim()
            if (key.isNotEmpty()) headers[key] = value
        }
        if (headers.isEmpty()) return raw to emptyMap()
        return raw.substring(0, pipe) to headers
    }

    private fun mergeInto(output: MutableList<LiveChannel>, incoming: LiveChannel) {
        val existingIndex = output.indexOfFirst {
            it.name.equals(incoming.name, ignoreCase = true) && it.group.equals(incoming.group, ignoreCase = true)
        }
        if (existingIndex < 0) {
            output.add(incoming)
            return
        }
        val existing = output[existingIndex]
        val known = existing.lines.map { it.url }.toHashSet()
        val extra = incoming.lines.filter { it.url !in known }
        output[existingIndex] = existing.copy(
            logo = existing.logo.ifBlank { incoming.logo },
            tvgId = existing.tvgId.ifBlank { incoming.tvgId },
            epg = existing.epg.ifBlank { incoming.epg },
            lines = existing.lines + extra,
        )
    }

    private fun finalize(channels: List<LiveChannel>, format: String): ParsedLivePlaylist {
        var number = 0
        val numbered = channels.map { channel ->
            number += 1
            val id = channel.id.ifBlank {
                UUID.nameUUIDFromBytes("${channel.group}|${channel.name}".toByteArray(Charsets.UTF_8)).toString()
            }
            channel.copy(id = id, number = if (channel.number > 0) channel.number else number)
        }
        val grouped = LinkedHashMap<String, MutableList<LiveChannel>>()
        for (channel in numbered) {
            grouped.getOrPut(channel.group.ifBlank { "未分组" }) { ArrayList() }.add(channel)
        }
        val groups = grouped.map { (name, list) -> LiveChannelGroup(name, list) }
        return ParsedLivePlaylist(numbered, groups, format)
    }

    fun mergePlaylists(playlists: List<ParsedLivePlaylist>): ParsedLivePlaylist {
        val all = ArrayList<LiveChannel>()
        for (playlist in playlists) {
            for (channel in playlist.channels) mergeInto(all, channel)
        }
        return finalize(all, playlists.firstOrNull()?.format ?: "playlist")
    }

    fun fromChannels(channels: List<LiveChannel>, format: String = "tvbox"): ParsedLivePlaylist =
        finalize(channels, format)

    fun applyDefaults(playlist: ParsedLivePlaylist, spec: TvBoxLiveSpec): ParsedLivePlaylist {
        val hasOnlyUngrouped = playlist.groups.all { it.name == "未分组" }
        val targetGroup = spec.name.trim()
        val channels = playlist.channels.map { channel ->
            val lines = channel.lines.map { line ->
                val headers = LinkedHashMap<String, String>()
                headers.putAll(spec.headers)
                headers.putAll(line.headers)
                val ua = line.userAgent.ifBlank { headerValue(line.headers, "user-agent") }
                    .ifBlank { spec.userAgent }
                    .ifBlank { headerValue(spec.headers, "user-agent") }
                val referer = line.referer.ifBlank { headerValue(headers, "referer") + headerValue(headers, "referrer") }
                line.copy(
                    userAgent = ua,
                    referer = referer,
                    headers = headersWithoutIdentity(headers),
                )
            }
            channel.copy(
                group = if (hasOnlyUngrouped && targetGroup.isNotEmpty()) targetGroup else channel.group,
                logo = channel.logo.ifBlank { spec.logo },
                epg = channel.epg.ifBlank { spec.epg },
                lines = lines,
            )
        }
        return finalize(channels, playlist.format)
    }

    private fun resolveUrl(baseUrl: String, target: String) = TvBoxConfigParser.resolveUrl(baseUrl, target)

    private fun isUsableLiveUrl(url: String): Boolean =
        url.startsWith("http://", true) || url.startsWith("https://", true) ||
            url.startsWith("rtmp://", true) || url.startsWith("rtsp://", true)

    private fun headerValue(headers: Map<String, String>, key: String): String =
        headers.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value.orEmpty()

    private fun headersWithoutIdentity(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys {
            !it.equals("user-agent", ignoreCase = true) &&
                !it.equals("referer", ignoreCase = true) &&
                !it.equals("referrer", ignoreCase = true)
        }

    private fun queryParams(query: String): Map<String, String> {
        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) params[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
        }
        return params
    }

    private fun urlDecode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }

    private fun decodeBase64(value: String): String? {
        val clean = value.trim()
        if (clean.isEmpty()) return null
        return runCatching { String(Base64Codec.decode(clean), Charsets.UTF_8).trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }
}
