package app.panda.tv.tvbox

import android.content.Context
import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The same CatVod execution and approval protocol is used by TV and the phone shell. */
internal class TvBoxNativeHost(
    private val context: Context,
    private val proxyPort: () -> Int,
    private val mediaPath: String = "/__panda/spider/media/",
    private val onCloudLogin: ((String, CloudDriveProvider, List<SpiderJarSpec>) -> Unit)? = null,
) {
    private val plugins = TvBoxPluginProcess(context, "gateway", proxyPort)
    private val runtime = TvBoxSpiderRuntime(context, File(context.filesDir, "tvbox-jars"),
        CloudDriveStore(File(context.filesDir, "cloud-drives.json")), proxyPort, plugins = plugins)
    private val configs = LinkedHashMap<String, TvBoxConfig>()
    private val lock = Any()
    private val media = LinkedHashMap<String, MediaTarget>()
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
    private data class MediaTarget(val url: String, val headers: Map<String, String>, var usedAt: Long)
    internal data class MediaReply(val status: Int, val mime: String, val headers: Map<String, String>, val body: InputStream,
        val finalUrl: String = "", val upstreamHeaders: Map<String, String> = emptyMap())

    fun request(operation: String, payload: Map<String, Any?>): Map<String, Any?> {
        if (operation == "cloud-state") {
            val scopes = Json.list(payload["scopes"]).map { Json.text(it).orEmpty() }.distinct()
            require(scopes.size <= 32) { "网盘仓库过多" }
            return mapOf("states" to scopes.associateWith { raw ->
                val accounts = CloudDriveScopes.store(context.filesDir, scope(raw)).all()
                val supported = runCatching { runtime.cloudProviders(scope(raw)) }.getOrDefault(emptySet())
                CloudDriveProvider.values().map { provider ->
                    val account = accounts[provider]
                    mapOf("provider" to provider.id, "name" to provider.displayName,
                        "supported" to (provider in supported),
                        "loggedIn" to (account != null && CloudDriveScopes.validCredential(provider, account.credential)),
                        "userName" to account?.userName.orEmpty(), "browserLogin" to CloudDriveScopes.browserLogin(provider),
                        "credentialKind" to provider.credentialKind)
                }
            })
        }
        if (operation in setOf("cloud-login", "cloud-save", "cloud-logout")) {
            val rawScope = Json.text(payload["scope"]).orEmpty()
            val scope = scope(rawScope)
            val provider = checkNotNull(CloudDriveProvider.fromId(Json.text(payload["provider"]))) { "网盘无效" }
            val store = CloudDriveScopes.store(context.filesDir, scope)
            if (operation == "cloud-logout") {
                store.remove(provider)
                runtime.syncActiveSpiderCloudCredentials()
                return emptyMap()
            }
            val specs = Json.list(payload["specs"]).map { spec(Json.row(it)) }.distinct()
            require(specs.size in 1..32) { "网盘插件数量无效" }
            val shared = specs.filter { runtime.jarApproval(scope, it) == true }
            require(shared.isNotEmpty()) { "请先允许插件访问网盘" }
            require(provider in runtime.cloudProviders(scope)) { "当前仓库的插件不支持此网盘登录" }
            if (operation == "cloud-login") {
                require(CloudDriveScopes.browserLogin(provider)) { "此网盘请使用凭证登录" }
                checkNotNull(onCloudLogin) { "当前设备不支持网页登录" }(rawScope, provider, shared)
                return emptyMap()
            }
            val credential = Json.text(payload["credential"]).orEmpty().trim()
            require(CloudDriveScopes.validCredential(provider, credential)) { "网盘登录凭证无效，请重新登录" }
            val userName = if (provider in setOf(CloudDriveProvider.QUARK, CloudDriveProvider.UC)) {
                CloudDriveAuth().verifyCredential(provider, credential).also { require(it.isNotEmpty()) { "未能验证网盘登录，请重新登录后重试" } }
            } else ""
            require(shared.any { runtime.jarApproval(scope, it) == true }) { "网盘授权已取消" }
            store.save(provider, credential, userName)
            runtime.syncActiveSpiderCloudCredentials()
            return emptyMap()
        }
        if (operation == "sniff") {
            val url = Json.text(payload["url"]).orEmpty()
            val result = checkNotNull(TvBoxSniffer(context).sniff(url, headers(payload["headers"]))) { "TVBox 网页没有返回可播放的媒体" }
            return mapOf("text" to Json.stringify(mapOf("url" to result.url, "type" to result.format, "header" to result.headers, "parse" to 0)))
        }
        if (operation == "review" || operation == "approve") {
            val scope = scope(payload["scope"])
            val spec = spec(Json.row(payload["spec"]))
            if (operation == "review") {
                val review = runtime.reviewJar(scope, spec)
                val approval = runtime.jarApproval(review)
                return mapOf("scope" to payload["scope"], "spec" to mapOf("url" to spec.url, "md5" to spec.md5),
                    "sha256" to review.sha256, "approved" to (approval != null), "shareCloud" to (approval == true))
            }
            val sha256 = Json.text(payload["sha256"]).orEmpty()
            require(sha256.matches(Regex("[a-f0-9]{64}"))) { "插件指纹无效" }
            val review = SpiderJarReview(scope, spec, sha256)
            val shareCloud = payload["shareCloud"] == true
            require(!shareCloud || runtime.jarApproval(review) != null) { "请先确认当前插件" }
            runtime.approveJar(review, shareCloud)
            return emptyMap()
        }
        if (operation == "configure") {
            val sources = Json.list(payload["sources"])
            require(sources.size <= 4096) { "TVBox 爬虫过多" }
            val grouped = sources.map { sourceConfig(Json.row(it)) }.groupBy { it.pluginScope }
            require(grouped.size <= 32) { "TVBox 仓库过多" }
            val next = grouped.mapValues { (_, values) ->
                val sites = values.flatMap { it.sites }.distinctBy { it.key }
                require(sites.size <= 256) { "TVBox 爬虫过多" }
                values.first().copy(sites = sites)
            }
            synchronized(lock) { configs.clear(); configs.putAll(next); runtime.activateConfigs(configs.values.toList()) }
            return emptyMap()
        }
        require(operation == "run" || operation == "parse") { "未知 TVBox 操作" }
        val source = Json.row(payload["source"])
        val incoming = sourceConfig(source)
        val scope = incoming.pluginScope
        val site = incoming.sites.single()
        synchronized(lock) {
            val previous = configs[scope]
            val sites = previous?.sites.orEmpty().toMutableList()
            val index = sites.indexOfFirst { it.key == site.key }
            if (index < 0) sites.add(site) else sites[index] = site
            require(configs.size < 32 || scope in configs) { "TVBox 仓库过多" }
            require(sites.size <= 256) { "TVBox 爬虫过多" }
            val next = incoming.copy(sites = sites)
            if (previous != next) {
                configs[scope] = next
                runtime.activateConfigs(configs.values.toList())
            }
        }
        if (operation == "parse") {
            val id = Json.text(payload["id"]).orEmpty()
            val flag = Json.text(payload["flag"]).orEmpty()
            val index = (payload["parserIndex"] as? Number)?.toInt() ?: -1
            require(index in incoming.parses.indices && incoming.parses[index].type in setOf(2, 3)) { "TVBox 解析器无效" }
            PublicNetwork.validatePublicUrl(id)
            val play = checkNotNull(runtime.parse(site, id, flag, index)) { "TVBox 解析器没有返回可播放的媒体" }
            val local = isLocal(play.url)
            return mapOf("text" to Json.stringify(mapOf("url" to if (local) publish(play.url, play.headers) else play.url,
                "header" to play.headers, "type" to play.format, "parse" to if (play.parse) 1 else 0, "jx" to if (play.jx) 1 else 0)),
                "nativeMedia" to local)
        }
        val call = Json.row(payload["call"])
        val action = Json.text(call["action"])
        val id = Json.text(call["id"]).orEmpty()
        val result: Any? = when (action) {
            "home" -> runtime.home(site).let { home -> mapOf("class" to home.categories.map { mapOf("type_id" to it.id, "type_name" to it.name) }, "list" to home.items.map(::vod)) }
            "category" -> mapOf("list" to runtime.category(site, id, call["page"]?.toString()?.toIntOrNull() ?: 1).map(::vod))
            "search" -> mapOf("list" to runtime.search(site, Json.text(call["keyword"]).orEmpty(), call["quick"] == true).map(::vod))
            "detail" -> mapOf("list" to listOfNotNull(runtime.detail(site, id)?.let { vod(it.copy(id = it.id.ifBlank { id })) }))
            "player" -> runtime.play(site, Json.text(call["flag"]).orEmpty(), id).let { play ->
                val local = isLocal(play.url)
                mapOf("url" to if (local) publish(play.url, play.headers) else play.url,
                    "header" to play.headers, "parse" to if (play.parse) 1 else 0, "jx" to if (play.jx) 1 else 0,
                    "type" to play.format.ifBlank { if (local || play.url.contains(".m3u8", true)) "hls" else "" }, "danmaku" to play.danmaku)
            }
            else -> throw IllegalArgumentException("未知 TVBox 爬虫方法")
        }
        return mapOf("text" to Json.stringify(result), "nativeMedia" to (action == "player" && Json.row(result)["url"]?.toString()?.startsWith(mediaPath) == true))
    }

    private fun sourceConfig(source: Map<String, Any?>): TvBoxConfig {
        val custom = Json.row(source["custom"])
        val plugin = Json.row(custom["plugin"])
        val parserJar = Json.row(custom["parserJar"])
        val jar = plugin["kind"] == "jar"
        require(jar || parserJar.isNotEmpty()) { "该线路没有 Android JAR" }
        val scope = scope(if (jar) plugin["scope"] else parserJar["scope"])
        val siteSpec = if (jar) spec(Json.row(plugin["spec"])) else null
        val parserSpec = if (parserJar.isNotEmpty()) spec(Json.row(parserJar["spec"])) else siteSpec
        if (parserJar.isNotEmpty()) require(scope(parserJar["scope"]) == scope) { "TVBox 解析器仓库无效" }
        val key = Json.text(source["key"]).orEmpty()
        val api = Json.text(source["api"]).orEmpty()
        require(key.length in 1..256) { "TVBox 爬虫入口无效" }
        if (jar) require(api.matches(Regex("(?:csp_)?[\\w.$]+"))) { "TVBox 爬虫入口无效" }
        else PublicNetwork.validatePublicUrl(api)
        val ext = Json.text(plugin["ext"]).orEmpty()
        require(ext.length <= 128 * 1024) { "TVBox 扩展参数过大" }
        val type = (custom["type"] as? Number)?.toInt() ?: 3
        require(type in setOf(0, 1, 3, 4)) { "TVBox 站点类型无效" }
        val site = TvBoxSite(key, Json.text(source["name"]).orEmpty(), type, api, ext = ext,
            jar = siteSpec?.let { it.url + if (it.md5.isEmpty()) "" else ";md5;${it.md5}" }.orEmpty(), headers = headers(custom["headers"]),
            crawlerKey = Json.text(plugin["siteKey"]).orEmpty().ifBlank { key })
        val parses = Json.list(custom["parses"]).map { value ->
            val row = Json.row(value)
            TvBoxParse(Json.text(row["name"]).orEmpty(), row["type"]?.toString()?.toIntOrNull() ?: 0,
                Json.text(row["url"]).orEmpty(), headers(row["headers"]), Json.row(row["ext"]))
        }
        require(parses.size <= 32) { "TVBox 解析器过多" }
        return TvBoxConfig(sourceUrl = scope, pluginScope = scope, spider = parserSpec?.url.orEmpty(), spiderMd5 = parserSpec?.md5.orEmpty(), sites = listOf(site), parses = parses,
            flags = Json.list(custom["flags"]).mapNotNull { Json.text(it) })
    }

    fun openMedia(id: String, range: String? = null): MediaReply {
        val target = synchronized(lock) {
            val value = media[id] ?: throw IllegalArgumentException("TVBox 播放地址已过期")
            require(System.currentTimeMillis() - value.usedAt < TimeUnit.HOURS.toMillis(1)) { "TVBox 播放地址已过期" }
            value.usedAt = System.currentTimeMillis()
            value
        }
        val uri = URI(target.url)
        val reply = if (isLocal(target.url) && uri.path == "/proxy") {
            val params = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { item ->
                URLDecoder.decode(item.substringBefore('='), "UTF-8") to URLDecoder.decode(item.substringAfter('=', ""), "UTF-8")
            }.toMutableMap()
            if (range != null) { params["Range"] = range; params["range"] = range }
            val result = runtime.handleProxy(params) ?: throw IllegalArgumentException("TVBox 插件代理未响应")
            val body = when (val raw = result.getOrNull(2)) {
                is InputStream -> raw
                is ByteArray -> ByteArrayInputStream(raw)
                else -> ByteArrayInputStream(raw?.toString().orEmpty().toByteArray(Charsets.UTF_8))
            }
            MediaReply((result.getOrNull(0) as? Number)?.toInt() ?: 200, result.getOrNull(1)?.toString() ?: "application/octet-stream",
                headers(result.getOrNull(3)), body, target.url, target.headers)
        } else {
            fetchMedia(target.url, target.headers, range)
        }
        val base = URI(reply.finalUrl)
        if (!reply.mime.contains("mpegurl", true) && !base.path.orEmpty().endsWith(".m3u8", true)) return reply
        val bytes = reply.body.use { PublicNetwork.readLimited(it, -1, 2 * 1024 * 1024) }
        val text = bytes.toString(Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U")) return reply.copy(body = ByteArrayInputStream(bytes))
        fun child(raw: String): String {
            val url = base.resolve(raw).toString()
            return publish(url, PublicNetwork.headersForRedirect(base.toString(), url, reply.upstreamHeaders))
        }
        val rewritten = text.lineSequence().map { line ->
            when {
                line.isBlank() -> line
                !line.startsWith('#') -> child(line.trim())
                else -> line.replace(Regex("URI=\"([^\"]+)\"")) { match -> "URI=\"${child(match.groupValues[1])}\"" }
            }
        }.joinToString("\n")
        return MediaReply(reply.status, "application/vnd.apple.mpegurl", emptyMap(), ByteArrayInputStream(rewritten.toByteArray(Charsets.UTF_8)))
    }

    private fun fetchMedia(initial: String, initialHeaders: Map<String, String>, range: String?): MediaReply {
        var url = initial
        var forwarded = initialHeaders
        repeat(6) {
            if (!isLocal(url)) {
                val response = PublicNetwork.openPublic(url, headers = forwarded + listOfNotNull(range?.let { "Range" to it }).toMap(),
                    connectTimeoutMs = 12000, readTimeoutMs = 25000)
                val body = object : FilterInputStream(response.stream) { override fun close() = response.close() }
                val responseHeaders = listOfNotNull(response.contentRange?.let { "Content-Range" to it },
                    response.acceptRanges?.let { "Accept-Ranges" to it },
                    response.contentLength.takeIf { it >= 0 }?.let { "Content-Length" to it.toString() }).toMap()
                return MediaReply(response.statusCode, response.contentType, responseHeaders, body, response.finalUrl,
                    PublicNetwork.headersForRedirect(url, response.finalUrl, forwarded))
            }
            val request = Request.Builder().url(url).apply {
                forwarded.forEach { (key, value) -> header(key, value) }
                if (range != null) header("Range", range)
            }.build()
            val response = client.newCall(request).execute()
            val location = response.header("Location")
            if (response.code in listOf(301, 302, 303, 307, 308) && !location.isNullOrBlank()) {
                response.close()
                val next = PublicNetwork.resolveUrl(url, location)
                forwarded = PublicNetwork.headersForRedirect(url, next, forwarded)
                url = next
            } else {
                val responseBody = response.body ?: run { response.close(); throw IllegalArgumentException("TVBox 媒体为空") }
                val body = object : FilterInputStream(responseBody.byteStream()) { override fun close() = response.close() }
                return MediaReply(response.code, response.header("Content-Type") ?: "application/octet-stream",
                    response.headers.toMap(), body, url, forwarded)
            }
        }
        throw IllegalArgumentException("TVBox 媒体重定向次数过多")
    }

    private fun publish(url: String, headers: Map<String, String>): String = synchronized(lock) {
        media.entries.firstOrNull { it.value.url == url && it.value.headers == headers }?.let { return@synchronized mediaPath + it.key }
        while (media.size >= 8192) media.remove(media.keys.first())
        val id = UUID.randomUUID().toString()
        media[id] = MediaTarget(url, headers, System.currentTimeMillis())
        mediaPath + id
    }

    private fun scope(value: Any?): String {
        val scope = Json.text(value).orEmpty()
        require(scope.length in 1..4096) { "TVBox 仓库标识无效" }
        return "gateway:$scope"
    }

    private fun spec(row: Map<String, Any?>): SpiderJarSpec {
        val url = Json.text(row["url"]).orEmpty()
        PublicNetwork.validatePublicUrl(url)
        return SpiderJarSpec(url, Json.text(row["md5"]).orEmpty())
    }

    private fun headers(raw: Any?): Map<String, String> = Json.row(raw).mapNotNull { (key, value) ->
        val text = value?.toString().orEmpty()
        if (key.isEmpty() || key.length > 128 || text.length > 16384 || (key + text).any { it == '\r' || it == '\n' }) null else key to text
    }.toMap()

    private fun isLocal(url: String): Boolean = runCatching { URI(url).host in setOf("127.0.0.1", "localhost", "::1") }.getOrDefault(false)

    private fun vod(value: TvBoxVod): Map<String, Any?> = mapOf("vod_id" to value.id, "vod_name" to value.name,
        "vod_pic" to value.pic, "vod_year" to value.year, "vod_area" to value.area, "type_name" to value.typeName,
        "vod_douban_id" to value.doubanId.ifBlank { null }, "vod_class" to value.vodClass.ifBlank { null },
        "vod_tag" to value.tag.ifBlank { null },
        "vod_remarks" to value.remarks, "vod_play_from" to value.playFrom, "vod_play_url" to value.playUrl)

    fun proxy(params: Map<String, String>): Array<Any>? = runtime.handleProxy(params)

    fun close() { runtime.destroyAll(); plugins.unbind(); synchronized(lock) { configs.clear(); media.clear() } }
}
