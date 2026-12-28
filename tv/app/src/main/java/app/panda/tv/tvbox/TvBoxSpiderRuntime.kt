package app.panda.tv.tvbox

import android.content.Context
import android.util.Log
import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import com.github.catvod.crawler.Spider
import dalvik.system.DexClassLoader
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Executes TVBox routes across all major TVBox site types:
 * - Type 3: Dynamic Android DEX Spider JARs (`csp_*`, e.g., wex.json / facat.json)
 * - Type 0/1: MacCMS XML / JSON VOD APIs
 * - Type 4: Remote HTTP Spider JSON APIs
 *
 * Also handles CatVod `/proxy` calls (`com.github.catvod.spider.Proxy.proxy(Map)`).
 */
internal class TvBoxSpiderRuntime(
    private val appContext: Context,
    private val jarCacheDir: File,
    private val cloudStore: CloudDriveStore,
    private val lanPortProvider: () -> Int = { 9978 },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dns(PublicNetwork.safeDns())
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build(),
    private val plugins: TvBoxPluginProcess? = null,
    private val allowPluginExecution: Boolean = false,
) {
    private val lock = Any()
    private val contextLocks = ConcurrentHashMap<String, Any>()
    private val jarLocks = ConcurrentHashMap<PluginKey, Any>()
    private val spiderLocks = ConcurrentHashMap<String, Any>()
    private data class PluginKey(val scope: String, val spec: SpiderJarSpec)
    private val loaders = LinkedHashMap<PluginKey, LoadedJar>()
    private val spiders = ConcurrentHashMap<String, Spider>()
    private val trust = SpiderJarTrust(File(jarCacheDir.parentFile, "tvbox-spider-trust.json"), jarCacheDir, ::downloadJar)
    private val searchClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private val jarClient = jarHttpClient(client)
    @Volatile
    private var activeConfig: TvBoxConfig? = null
    private var activeConfigs: Map<String, TvBoxConfig> = emptyMap()
    @Volatile
    private var siteConfigs: Map<String, TvBoxConfig> = emptyMap()
    private var primaryJar: LoadedJar? = null
    private var jsRuntime: TvBoxJsRuntime? = null

    private class LoadedJar(
        val loader: DexClassLoader,
        val context: SpiderContext,
        val contextId: String,
        val cloudLock: Any,
        val shareCloud: Boolean,
        val sha256: String,
    ) {
        val proxyId = java.util.UUID.randomUUID().toString()
        var initialized = false
        var cloudProviders: Set<CloudDriveProvider>? = null
    }

    init {
        // A force stop can leave mirrors behind. Repopulate them only when a shared JAR loads.
        if (allowPluginExecution) for (id in trust.sharedContextIds()) clearCloud(SpiderContext(appContext, id))
    }

    fun currentConfig(): TvBoxConfig? = activeConfig

    fun fetchRawRouteBytes(url: String): ByteArray = httpGetBytes(url)

    fun fetchText(url: String, headers: Map<String, String> = emptyMap()): String = httpGetText(url, headers)

    fun fetchAndParseRoute(url: String, rawJson: String? = null): ParsedTvBoxPayload {
        if (!rawJson.isNullOrBlank()) {
            return TvBoxConfigParser.parseJsonText(rawJson, url)
        }
        val bytes = httpGetBytes(url)
        return TvBoxConfigParser.parse(bytes, url)
    }

    fun activateConfig(config: TvBoxConfig) = activateConfigs(listOf(config))

    fun activateConfigs(requested: List<TvBoxConfig>) {
        val retired = synchronized(lock) {
            val sanitized = requested.map { config ->
                if (config.sites.any { it.isUnsupportedScriptSite() }) {
                    config.copy(sites = config.sites.filterNot { it.isUnsupportedScriptSite() })
                } else config
            }
            val configs = if (plugins != null) uniqueTvBoxSites(sanitized, trust::current) else sanitized
            if (activeConfigs.values.toList() == configs) return
            plugins?.setConfigs(configs)
            activeConfigs = configs.associateBy { it.pluginScope }
            siteConfigs = configs.flatMap { config -> config.sites.map { it.key to config } }.toMap()
            val sites = (0 until (configs.maxOfOrNull { it.sites.size } ?: 0)).flatMap { index ->
                configs.mapNotNull { it.sites.getOrNull(index) }
            }
            activeConfig = configs.firstOrNull()?.copy(sites = sites)
            detachPlugins()
        }
        destroySpiders(retired)
    }

    private fun configFor(site: TvBoxSite): TvBoxConfig =
        siteConfigs[site.key]?.takeIf { site in it.sites } ?: throw IllegalStateException("线路已更新，请重试")

    fun activeSite(key: String): TvBoxSite? = siteConfigs[key]?.sites?.firstOrNull { it.key == key }

    fun refreshPluginState() {
        trust.reload()
        cloudStore.reload()
    }

    private fun approvedPlugin(site: TvBoxSite): String {
        if (site.isUnsupportedScriptSite()) throw IOException("不支持的 TVBox 脚本地址")
        val config = configFor(site)
        val jar = config.jarFor(site) ?: throw IOException("该线路未配置可用的 Spider JAR")
        return trust.current(config.pluginScope, jar)?.sha256 ?: throw IOException("请在线路页确认 TVBox 插件")
    }

    fun pluginSpecs(config: TvBoxConfig): List<SpiderJarSpec> = (config.sites.filterNot { it.isUnsupportedScriptSite() }.mapNotNull { config.jarFor(it) } +
        listOfNotNull(config.parserJar().takeIf { config.parses.any { parse -> parse.type in setOf(2, 3) } })).distinct()

    fun reviewJar(route: String, spec: SpiderJarSpec): SpiderJarReview = trust.review(route, spec)

    fun approveJar(review: SpiderJarReview, shareCloud: Boolean) {
        val retired = synchronized(lock) {
            val previous = trust.current(review.route, review.spec)
            trust.approve(review, shareCloud)
            plugins?.clearFailure(review.sha256)
            plugins?.setConfigs(activeConfigs.values.toList())
            detachPlugins().also { clearPreviousSharing(review.route, review.spec, previous) }
        }
        destroySpiders(retired)
    }

    fun revokeJar(route: String, spec: SpiderJarSpec) {
        val retired = synchronized(lock) {
            val previous = trust.current(route, spec)
            trust.revoke(route, spec)
            plugins?.setConfigs(activeConfigs.values.toList())
            detachPlugins().also { clearPreviousSharing(route, spec, previous) }
        }
        destroySpiders(retired)
    }

    fun jarApproval(route: String, spec: SpiderJarSpec): Boolean? = trust.current(route, spec)?.shareCloud

    fun jarApproval(review: SpiderJarReview): Boolean? = trust.current(review.route, review.spec)
        ?.takeIf { it.sha256 == review.sha256 }?.shareCloud

    private fun clearPreviousSharing(route: String, spec: SpiderJarSpec, approval: SpiderJarTrust.Approval?) {
        if (approval?.shareCloud == true) {
            clearCloud(SpiderContext(appContext, SpiderJarTrust.contextId(route, spec, approval.sha256)))
        }
    }

    private fun clearCloud(context: SpiderContext) {
        runCatching { context.clearCloud() }.onFailure { Log.w(TAG, "Unable to clear plugin cloud mirrors") }
    }

    private fun cloudAccounts(scope: String): Map<CloudDriveProvider, CloudDriveAccount> =
        if (scope.startsWith("gateway:")) CloudDriveScopes.store(appContext.filesDir, scope).all() else cloudStore.all()

    private fun loadJar(config: TvBoxConfig, spec: SpiderJarSpec): LoadedJar {
        check(allowPluginExecution) { "TVBox JAR must run in the plugin process" }
        val existing = synchronized(lock) {
            check(activeConfigs[config.pluginScope] === config) { "TVBox 线路已切换" }
            loaders[PluginKey(config.pluginScope, spec)]
        }
        val loaded = existing ?: registerJar(config, spec)
        synchronized(loaded.cloudLock) {
            if (!loaded.initialized) {
                synchronized(lock) {
                    check(loaders[PluginKey(config.pluginScope, spec)] === loaded) { "TVBox 插件授权已切换" }
                    com.github.catvod.Proxy.setPort(lanPortProvider())
                    if (loaded.shareCloud) loaded.context.syncCloud(cloudAccounts(config.pluginScope))
                }
                try {
                    initSpiderJar(loaded)
                    if (loaded.shareCloud) syncJarCloud(config, spec, loaded)
                    loaded.initialized = true
                    synchronized(lock) { if (primaryJar == null) primaryJar = loaded }
                } finally {
                    clearDetachedCloud(loaded)
                }
            }
        }
        synchronized(lock) {
            check(loaders[PluginKey(config.pluginScope, spec)] === loaded) { "TVBox 插件授权已切换" }
        }
        return loaded
    }

    private fun registerJar(config: TvBoxConfig, spec: SpiderJarSpec): LoadedJar {
        val pluginKey = PluginKey(config.pluginScope, spec)
        val jarLock = jarLocks.getOrPut(pluginKey) { Any() }
        return synchronized(jarLock) {
            synchronized(lock) {
                check(activeConfigs[config.pluginScope] === config) { "TVBox 线路已切换" }
                loaders[pluginKey]?.let { return@synchronized it }
            }
            val jar = trust.authorizedJar(config.pluginScope, spec)
            synchronized(lock) {
                check(activeConfigs[config.pluginScope] === config && trust.current(config.pluginScope, spec) == jar.approval) { "TVBox 插件授权已切换" }
                loaders[pluginKey]?.let { return@synchronized it }
                val contextId = SpiderJarTrust.contextId(config.pluginScope, spec, jar.approval.sha256)
                val context = SpiderContext(appContext, contextId)
                val optDir = File(context.cacheDir, "dex").apply { mkdirs() }
                val loaded = LoadedJar(
                    DexClassLoader(jar.file.absolutePath, optDir.absolutePath, appContext.applicationInfo.nativeLibraryDir, appContext.classLoader),
                    context,
                    contextId,
                    contextLocks.getOrPut(contextId) { Any() },
                    jar.approval.shareCloud,
                    jar.approval.sha256,
                )
                loaders[pluginKey] = loaded
                loaded
            }
        }
    }

    fun syncActiveSpiderCloudCredentials() {
        if (plugins != null) {
            plugins.syncCloud()
            return
        }
        cloudStore.reload()
        val sharedJars = synchronized(lock) {
            loaders.filterValues { it.shareCloud }.mapNotNull { (key, loaded) ->
                activeConfigs[key.scope]?.let { Triple(it, key.spec, loaded) }
            }
        }
        for ((config, spec, loaded) in sharedJars) {
            synchronized(loaded.cloudLock) {
                if (loaded.initialized) syncJarCloud(config, spec, loaded)
            }
        }
    }

    fun cloudProviders(scope: String): Set<CloudDriveProvider> {
        if (plugins != null) return plugins.call("cloud-providers", listOf(scope), Array<String>::class.java, null)
            .orEmpty().mapNotNull(CloudDriveProvider::fromId).toSet()
        val config = synchronized(lock) { activeConfigs[scope] } ?: return emptySet()
        val gateway = scope.startsWith("gateway:")
        if (gateway && pluginSpecs(config).none { jarApproval(scope, it) == true }) return emptySet()
        val centers = config.sites.filter { it.api.contains("PanConfig", ignoreCase = true) }
        // Older spiders consume the app-private credential mirrors directly.
        if (centers.isEmpty()) return CloudDriveProvider.values().toSet()
        return centers.flatMap { site ->
            val spec = config.jarFor(site) ?: return@flatMap emptyList()
            val approval = trust.current(scope, spec) ?: return@flatMap emptyList()
            if (gateway && !approval.shareCloud) return@flatMap emptyList()
            runCatching { panProviders(site, loadJar(config, spec)) }.getOrDefault(emptySet())
        }.toSet()
    }

    private fun panProviders(site: TvBoxSite, loaded: LoadedJar): Set<CloudDriveProvider> = synchronized(loaded.cloudLock) {
        loaded.cloudProviders?.let { return@synchronized it }
        val simpleName = site.api.removePrefix("csp_").trim()
        val clazz = loaded.loader.loadClass(if (simpleName.contains('.')) simpleName else "com.github.catvod.spider.$simpleName")
        val instance = clazz.getDeclaredConstructor().newInstance() as Spider
        instance.init(loaded.context, site.ext)
        val reply = invokeProxy(loaded.loader, mapOf("do" to "pan", "action" to "credentials"))
            ?: return@synchronized emptySet()
        if ((reply.getOrNull(0) as? Number)?.toInt() != 200) return@synchronized emptySet()
        val text = when (val body = reply.getOrNull(2)) {
            is java.io.InputStream -> body.use { PublicNetwork.readLimited(it, -1, 256 * 1024).toString(Charsets.UTF_8) }
            is ByteArray -> body.toString(Charsets.UTF_8)
            else -> body?.toString().orEmpty()
        }
        // Only field names survive this call; credential values stay in the plugin process.
        PanConfigCloud.providers(Json.parseObject(text).keys).also { loaded.cloudProviders = it }
    }

    private fun syncJarCloud(config: TvBoxConfig, spec: SpiderJarSpec, loaded: LoadedJar) {
        val accounts = synchronized(lock) {
            if (loaders[PluginKey(config.pluginScope, spec)] !== loaded) return
            cloudAccounts(config.pluginScope).also { loaded.context.syncCloud(it) }
        }
        try { syncPanConfig(config, spec, loaded, accounts) }
        finally { clearDetachedCloud(loaded) }
    }

    private fun clearDetachedCloud(loaded: LoadedJar) {
        if (!loaded.shareCloud) return
        synchronized(lock) {
            if (loaders.values.none { it.contextId == loaded.contextId && it.shareCloud }) clearCloud(loaded.context)
        }
    }

    private fun syncPanConfig(
        config: TvBoxConfig,
        spec: SpiderJarSpec,
        loaded: LoadedJar,
        accounts: Map<CloudDriveProvider, CloudDriveAccount>,
    ) {
        val cfgSite = config.sites.firstOrNull { config.jarFor(it) == spec && it.api.contains("PanConfig", ignoreCase = true) } ?: return
        runCatching {
            for (provider in panProviders(cfgSite, loaded)) {
                val params = PanConfigCloud.parameters(provider, accounts[provider]?.credential) ?: continue
                val reply = invokeProxy(loaded.loader, params)
                (reply?.getOrNull(2) as? java.io.InputStream)?.close()
            }
        }.onFailure {
            Log.w(TAG, "Plugin cloud synchronization failed")
        }
    }

    private fun initSpiderJar(loaded: LoadedJar) {
        Spider.setSafeDns(jarClient.dns)
        val initClass = try { loaded.loader.loadClass("com.github.catvod.spider.Init") }
        catch (_: ClassNotFoundException) { return }
        initClass.getMethod("init", Context::class.java).invoke(null, loaded.context)
        val nativeLoader = runCatching { initClass.getMethod("loader") }.getOrNull()
        if (nativeLoader != null && ClassLoader::class.java.isAssignableFrom(nativeLoader.returnType)) {
            check(nativeLoader.invoke(null) != null) { "TVBox 插件初始化没有返回类加载器" }
        }
    }

    private fun resolveSpider(site: TvBoxSite): Spider {
        if (site.isUnsupportedScriptSite() || site.isJavaScript()) throw IOException("不支持的 TVBox 脚本地址")
        val config = configFor(site)
        require(site in config.sites) { "TVBox 线路已切换" }
        val spec = config.jarFor(site) ?: throw IllegalStateException("该线路未配置可用的 Spider JAR")
        val loaded = loadJar(config, spec)
        val cacheKey = "${loaded.context}|${site.key}|${site.api}"
        spiders[cacheKey]?.let { return it }

        val spiderLock = spiderLocks.getOrPut(cacheKey) { Any() }
        synchronized(spiderLock) {
            spiders[cacheKey]?.let { return it }

            val simpleName = site.api.removePrefix("csp_").trim()
            val className = if (simpleName.contains('.')) simpleName else "com.github.catvod.spider.$simpleName"
            val clazz = loaded.loader.loadClass(className)
            val instance = clazz.getDeclaredConstructor().newInstance() as Spider
            instance.siteKey = site.crawlerKey.ifBlank { site.key }
            // Guarded CatVod jars override only the two-arg init and delegate to the wrapped spider.
            instance.init(loaded.context, site.ext)
            val active = synchronized(lock) {
                (loaders[PluginKey(config.pluginScope, spec)] === loaded).also { if (it) spiders[cacheKey] = instance }
            }
            if (!active) {
                runCatching { instance.destroy() }
                clearDetachedCloud(loaded)
                throw IllegalStateException("TVBox 插件已切换")
            }
            return instance
        }
    }

    private fun js(site: TvBoxSite, call: Map<String, Any?>): String {
        require(site.isJavaScript()) { "不支持的 TVBox 脚本地址" }
        val config = configFor(site)
        val runtime = synchronized(lock) { jsRuntime ?: TvBoxJsRuntime(appContext).also { jsRuntime = it } }
        val source = mapOf("key" to site.key, "api" to site.api, "name" to site.name, "enabled" to true,
            "priority" to 0, "adPaths" to emptyList<String>(), "fingerprints" to emptyList<String>(),
            "custom" to mapOf("type" to 3, "headers" to site.headers, "flags" to config.flags,
                "plugin" to mapOf("kind" to "js", "scope" to config.pluginScope, "siteKey" to site.crawlerKey, "ext" to site.ext)))
        return runtime.run(source, call)
    }

    fun home(site: TvBoxSite): TvBoxHomeResult {
        if (site.isUnsupportedScriptSite()) throw IOException("不支持的 TVBox 脚本地址")
        if (site.isJavaScript()) return parseHomePayload(js(site, mapOf("action" to "home", "filter" to site.filterable)), site.key)
        if (site.type == 3 && plugins != null) {
            return checkNotNull(plugins.call("home", listOf(site.key), TvBoxHomeResult::class.java, approvedPlugin(site)))
        }
        return when (site.type) {
            3 -> {
                val spider = resolveSpider(site)
                val homeJson = spider.homeContent(site.filterable).orEmpty()
                val parsed = parseHomePayload(homeJson, site.key)
                if (parsed.items.isNotEmpty()) parsed
                else {
                    val videoJson = runCatching { spider.homeVideoContent().orEmpty() }.getOrDefault("")
                    val extra = parseVodListPayload(videoJson, site.key)
                    parsed.copy(items = extra)
                }
            }
            0, 1 -> {
                val text = httpGetText(site.api, site.headers)
                if (site.type == 0 || text.trimStart().startsWith("<")) parseXmlVodPayload(text, site.key)
                else parseHomePayload(text, site.key)
            }
            4 -> {
                val text = httpGetText(site.api, site.headers)
                parseHomePayload(text, site.key)
            }
            else -> TvBoxHomeResult(emptyList(), emptyList())
        }
    }

    fun category(site: TvBoxSite, tid: String, page: Int = 1): List<TvBoxVod> {
        if (site.isUnsupportedScriptSite()) throw IOException("不支持的 TVBox 脚本地址")
        if (site.isJavaScript()) return parseVodListPayload(js(site, mapOf("action" to "category", "id" to tid,
            "page" to page.toString(), "filter" to false, "extend" to emptyMap<String, String>())), site.key)
        if (site.type == 3 && plugins != null) {
            return plugins.call("category", listOf(site.key, tid, page.toString()), Array<TvBoxVod>::class.java, approvedPlugin(site))
                ?.toList().orEmpty()
        }
        return when (site.type) {
            3 -> {
                val spider = resolveSpider(site)
                val json = spider.categoryContent(tid, page.toString(), false, HashMap()).orEmpty()
                parseVodListPayload(json, site.key)
            }
            0, 1 -> {
                val url = appendQuery(TvBoxVodImport.endpoint(site.api), mapOf("ac" to (if (site.type == 0) "videolist" else "detail"), "t" to tid, "pg" to page.toString()))
                val text = httpGetText(url, site.headers)
                if (site.type == 0 || text.trimStart().startsWith("<")) parseXmlVodPayload(text, site.key).items
                else parseVodListPayload(text, site.key)
            }
            4 -> {
                val url = appendQuery(site.api, mapOf("t" to tid, "pg" to page.toString()))
                parseVodListPayload(httpGetText(url, site.headers), site.key)
            }
            else -> emptyList()
        }
    }

    fun search(site: TvBoxSite, keyword: String, quick: Boolean = true): List<TvBoxVod> {
        if (site.isUnsupportedScriptSite()) throw IOException("不支持的 TVBox 脚本地址")
        if (!site.searchable) return emptyList()
        if (site.isJavaScript()) return parseVodListPayload(js(site, mapOf("action" to "search", "keyword" to keyword, "quick" to quick, "page" to "1")), site.key)
        if (site.type == 3 && plugins != null) {
            return plugins.call("search", listOf(site.key, keyword, quick.toString()), Array<TvBoxVod>::class.java, approvedPlugin(site), SEARCH_PLUGIN_TIMEOUT_MS)
                ?.toList().orEmpty()
        }
        return when (site.type) {
            3 -> {
                val spider = resolveSpider(site)
                val json = spider.searchContent(keyword, quick).orEmpty()
                parseVodListPayload(json, site.key)
            }
            0, 1 -> {
                val url = appendQuery(TvBoxVodImport.endpoint(site.api), mapOf("ac" to (if (site.type == 0) "videolist" else "detail"), "wd" to keyword))
                val text = httpGetText(url, site.headers, quick = true)
                if (site.type == 0 || text.trimStart().startsWith("<")) parseXmlVodPayload(text, site.key).items
                else parseVodListPayload(text, site.key)
            }
            4 -> {
                val url = appendQuery(site.api, mapOf("wd" to keyword))
                parseVodListPayload(httpGetText(url, site.headers, quick = true), site.key)
            }
            else -> emptyList()
        }
    }

    fun detail(site: TvBoxSite, vodId: String): TvBoxVod? {
        if (site.isUnsupportedScriptSite()) throw IOException("不支持的 TVBox 脚本地址")
        if (site.isJavaScript()) return parseVodListPayload(js(site, mapOf("action" to "detail", "id" to vodId)), site.key).firstOrNull()
        if (site.type == 3 && plugins != null) {
            return plugins.call("detail", listOf(site.key, vodId), TvBoxVod::class.java, approvedPlugin(site), SEARCH_PLUGIN_TIMEOUT_MS)
        }
        val parsed = when (site.type) {
            3 -> {
                val spider = resolveSpider(site)
                val json = spider.detailContent(listOf(vodId)).orEmpty()
                parseVodListPayload(json, site.key).firstOrNull()
            }
            0, 1 -> {
                val url = appendQuery(TvBoxVodImport.endpoint(site.api), mapOf("ac" to (if (site.type == 0) "videolist" else "detail"), "ids" to vodId))
                val text = httpGetText(url, site.headers, quick = true)
                if (site.type == 0 || text.trimStart().startsWith("<")) parseXmlVodPayload(text, site.key).items.firstOrNull()
                else parseVodListPayload(text, site.key).firstOrNull()
            }
            4 -> {
                val url = appendQuery(site.api, mapOf("ac" to "detail", "ids" to vodId))
                parseVodListPayload(httpGetText(url, site.headers, quick = true), site.key).firstOrNull()
            }
            else -> null
        }
        if (parsed != null) {
            Log.i(TAG, "detail(${site.key}, id=$vodId) -> name=${parsed.name} playFrom=${parsed.playFrom.take(160)}")
        }
        return parsed
    }

    fun play(site: TvBoxSite, flag: String, id: String): TvBoxPlayResult {
        if (site.isUnsupportedScriptSite()) throw IOException("不支持的 TVBox 脚本地址")
        if (site.isJavaScript()) {
            val config = configFor(site)
            val raw = js(site, mapOf("action" to "player", "flag" to flag, "id" to id, "flags" to config.flags))
            val play = parsePlayPayload(raw, id, site.headers, config, null, site.api)
            if ((play.parse || play.jx) && !looksDirectStream(play.url)) parse(site, play.url, flag)?.let { return completePlay(it, config) }
            return completePlay(play, config)
        }
        if (site.type == 3 && plugins != null) {
            val plugin = approvedPlugin(site)
            val result = checkNotNull(plugins.call("play", listOf(site.key, flag, id), TvBoxPlayResult::class.java, plugin, PLAY_PLUGIN_TIMEOUT_MS))
            plugins.rememberProxy(result.url, plugin)
            return completePlay(result, configFor(site))
        }
        val config = configFor(site)
        val fallback = if (id.startsWith("http://", true) || id.startsWith("https://", true)) id else ""
        var proxyId: String? = null
        val raw = when (site.type) {
            3 -> {
                val spider = resolveSpider(site)
                val spec = checkNotNull(config.jarFor(site))
                synchronized(lock) {
                    check(spiders.values.any { it === spider }) { "TVBox 插件已切换" }
                    val loaded = checkNotNull(loaders[PluginKey(config.pluginScope, spec)]) { "TVBox 插件已切换" }
                    primaryJar = loaded
                    proxyId = loaded.proxyId
                }
                spider.playerContent(flag, id, config.flags).orEmpty()
            }
            4 -> {
                val url = appendQuery(site.api, mapOf("flag" to flag, "play" to id))
                httpGetText(url, site.headers)
            }
            else -> {
                val url = normalizePlayUrl(id, config)
                val play = TvBoxPlayResult(url = url, headers = mergeHostHeaders(url, PublicNetwork.headersForRedirect(site.api, url, site.headers), config))
                if (!looksDirectStream(play.url)) parse(site, play.url, flag)?.let { return completePlay(it, config) }
                return completePlay(play, config)
            }
        }
        if (raw.isBlank()) {
            Log.w(TAG, "play(${site.key}, flag=$flag) returned blank")
            val url = normalizePlayUrl(fallback, config, proxyId)
            return TvBoxPlayResult(url = url, headers = mergeHostHeaders(url, PublicNetwork.headersForRedirect(site.api, url, site.headers), config))
        }
        val parsed = parsePlayPayload(raw, fallback, site.headers, config, proxyId, site.api)
        val safeUrl = parsed.url.substringBefore('?').take(120)
        Log.i(TAG, "play(${site.key}, flag=$flag) -> url=$safeUrl parse=${parsed.parse} jx=${parsed.jx} headers=${parsed.headers.keys}")
        if ((parsed.parse || parsed.jx) && parsed.url.isNotBlank() && !looksDirectStream(parsed.url)) {
            resolveViaJsonParses(parsed.url, flag, config, proxyId, site)?.let { return it }
        }
        return if (allowPluginExecution) parsed else completePlay(parsed, config)
    }

    private fun completePlay(input: TvBoxPlayResult, config: TvBoxConfig): TvBoxPlayResult {
        val play = input.copy(url = TvBoxSniffer.normalize(input.url))
        TvBoxSniffer.mediaFormat(play.url)?.let { return play.copy(format = it, parse = false, jx = false) }
        if (play.format in setOf("hls", "mp4") || (!play.parse && !play.jx)) return play
        val uri = runCatching { java.net.URI(play.url) }.getOrNull() ?: return play
        if (uri.scheme !in setOf("http", "https") || uri.host in setOf("127.0.0.1", "localhost", "::1")) return play
        val sniffer = TvBoxSniffer(appContext)
        val parser = config.parses.firstOrNull { it.type == 0 }
        if ((play.parse || play.jx) && parser != null) {
            val address = if (parser.url.contains("url=")) parser.url + URLEncoder.encode(play.url, "UTF-8")
                else appendQuery(parser.url, mapOf("url" to play.url))
            sniffer.sniff(address, PublicNetwork.headersForRedirect(play.url, address, play.headers) + parser.headers, 6000)?.let { return it }
        }
        return sniffer.sniff(play.url, play.headers, if (parser == null) 9000 else 3000) ?: play
    }

    fun action(site: TvBoxSite, actionStr: String): String {
        if (site.type != 3) return ""
        if (site.isUnsupportedScriptSite() || site.isJavaScript()) throw IOException("不支持的 TVBox 脚本操作")
        if (plugins != null) return plugins.call("action", listOf(site.key, actionStr), String::class.java, approvedPlugin(site)).orEmpty()
        val spider = resolveSpider(site)
        return spider.action(actionStr).orEmpty()
    }

    /**
     * Bridges local HTTP `/proxy?...` requests directly into loaded CatVod DEX spiders.
     * Supports both standard `Proxy.proxy(Map)` and WexGuard `Init.proxyInvoke(Map)`.
     */
    fun handleProxy(params: Map<String, String>, onPlugin: (String) -> Unit = {}): Array<Any>? {
        if (plugins != null) return plugins.proxy(params)
        val proxyId = params[PROXY_JAR_PARAM]?.takeIf { it.isNotEmpty() }
        val scope = params[PROXY_SCOPE_PARAM]
        val loaded = synchronized(lock) {
            when {
                proxyId != null -> loaders.values.firstOrNull { it.proxyId == proxyId }
                scope == null -> primaryJar
                else -> loaders.entries.filter { it.key.scope == scope }.let { matches ->
                    (matches.firstOrNull { it.value === primaryJar } ?: matches.firstOrNull())?.value
                }
            }
        }?.takeIf { it.initialized } ?: return null
        onPlugin(loaded.sha256)
        val clean = params - PROXY_SCOPE_PARAM - PROXY_JAR_PARAM
        val siteKey = clean["siteKey"]
        if (clean["do"] == "jar" && !siteKey.isNullOrBlank()) {
            val spider = spiders.values.firstOrNull { it.siteKey == siteKey && it.javaClass.classLoader === loaded.loader }
            if (spider != null) runCatching { spider.proxy(clean) }.getOrNull()?.let { return it }
        }
        return invokeProxy(loaded.loader, clean)
    }

    private fun invokeProxy(loader: DexClassLoader, params: Map<String, String>): Array<Any>? {
        val mapArg = HashMap(params)
        try {
            val proxyClass = loader.loadClass("com.github.catvod.spider.Proxy")
            val method = proxyClass.getMethod("proxy", Map::class.java)
            @Suppress("UNCHECKED_CAST")
            val result = method.invoke(null, mapArg) as? Array<Any>
            if (result != null) return result
        } catch (t: Throwable) {
            Log.w(TAG, "Spider Proxy.proxy failed")
        }
        return try {
            val initClass = loader.loadClass("com.github.catvod.spider.Init")
            val method = initClass.getMethod("proxyInvoke", Map::class.java)
            @Suppress("UNCHECKED_CAST")
            method.invoke(null, mapArg) as? Array<Any>
        } catch (_: Throwable) {
            null
        }
    }

    fun destroyAll() {
        val retired = synchronized(lock) {
            if (activeConfigs.isNotEmpty()) plugins?.setConfigs(emptyList())
            activeConfig = null
            activeConfigs = emptyMap()
            siteConfigs = emptyMap()
            detachPlugins()
        }
        destroySpiders(retired)
    }

    private fun detachPlugins(): List<Spider> {
        val retired = spiders.values.toList()
        val sharedJars = loaders.values.filter { it.shareCloud }
        spiders.clear()
        spiderLocks.clear()
        loaders.clear()
        primaryJar = null
        jsRuntime?.close()
        jsRuntime = null
        for (loaded in sharedJars) clearCloud(loaded.context)
        return retired
    }

    private fun destroySpiders(retired: List<Spider>) {
        for (spider in retired) runCatching { spider.destroy() }
    }

    private fun normalizePlayUrl(raw: String, config: TvBoxConfig, proxyId: String? = null): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val binding = mapOf(PROXY_SCOPE_PARAM to config.pluginScope, PROXY_JAR_PARAM to proxyId.orEmpty())
        if (trimmed.startsWith("proxy://", ignoreCase = true)) {
            val query = trimmed.substring("proxy://".length).trimStart('?')
            val port = lanPortProvider().takeIf { it > 0 } ?: 9978
            val proxy = "http://127.0.0.1:$port/proxy"
            return appendQuery(if (query.isEmpty()) proxy else "$proxy?$query", binding)
        }
        val localQuery = localProxyQuery(trimmed)
        if (localQuery != null) {
            val proxy = "http://127.0.0.1:${lanPortProvider()}/proxy"
            return appendQuery(if (localQuery.isEmpty()) proxy else "$proxy?$localQuery", binding)
        }
        return trimmed
    }

    private fun looksDirectStream(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.startsWith("http://127.0.0.1") ||
            lower.startsWith("http://localhost") ||
            lower.contains(".m3u8") ||
            lower.contains(".mp4") ||
            lower.contains(".mkv") ||
            lower.contains(".flv") ||
            lower.contains(".ts") ||
            lower.contains(".mpd") ||
            lower.contains("/proxy?")
    }

    fun parse(site: TvBoxSite, pageUrl: String, flag: String, parserIndex: Int? = null): TvBoxPlayResult? =
        resolveViaJsonParses(pageUrl, flag, configFor(site), null, site, parserIndex)

    private fun resolveViaJsonParses(pageUrl: String, flag: String, config: TvBoxConfig, proxyId: String?, site: TvBoxSite, parserIndex: Int? = null): TvBoxPlayResult? {
        for ((index, parse) in config.parses.take(32).withIndex()) {
            if (parse.type !in setOf(1, 2, 3) || parserIndex != null && parserIndex != index) continue
            try {
                if (parse.type == 2 || parse.type == 3) {
                    if (plugins != null) {
                        val spec = config.parserJar() ?: config.jarFor(site) ?: continue
                        val plugin = trust.current(config.pluginScope, spec)?.sha256 ?: throw IOException("请在线路页确认 TVBox 解析插件")
                        val parsed = plugins.call("parse", listOf(site.key, pageUrl, flag, index.toString()), TvBoxPlayResult::class.java, plugin) ?: continue
                        plugins.rememberProxy(parsed.url, plugin)
                        if (looksDirectStream(parsed.url) && !parsed.parse && !parsed.jx) return parsed
                        continue
                    }
                    val spec = config.parserJar() ?: config.jarFor(site) ?: continue
                    val loaded = loadJar(config, spec)
                    val simple = parse.url.removePrefix("csp_")
                    require(simple.matches(Regex("[\\w$]+"))) { "TVBox 解析器入口无效" }
                    val json = if (parse.type == 2) {
                        val endpoints = java.util.LinkedHashMap<String, String>()
                        config.parses.filter { it.type == 1 }.forEach { endpoints[it.name] = it.url }
                        loaded.loader.loadClass("com.github.catvod.parser.Json$simple")
                            .getMethod("parse", java.util.LinkedHashMap::class.java, String::class.java)
                            .invoke(null, endpoints, pageUrl)
                    } else {
                        val endpoints = java.util.LinkedHashMap<String, HashMap<String, String>>()
                        config.parses.filter { it.type == 1 }.forEach { endpoints[it.name] = hashMapOf("url" to it.url, "type" to "1", "ext" to Json.stringify(it.ext)) }
                        loaded.loader.loadClass("com.github.catvod.parser.Mix$simple")
                            .getMethod("parse", java.util.LinkedHashMap::class.java, String::class.java, String::class.java, String::class.java)
                            .invoke(null, endpoints, parse.name, flag, pageUrl)
                    }
                    val parsed = parsePlayPayload(json?.toString().orEmpty(), "", parse.headers, config, loaded.proxyId, parse.url)
                    if (looksDirectStream(parsed.url) && !parsed.parse && !parsed.jx) return parsed
                    continue
                }
                val target = if (parse.url.contains("url=", ignoreCase = true)) {
                    "${parse.url}${URLEncoder.encode(pageUrl, "UTF-8")}"
                } else {
                    appendQuery(parse.url, mapOf("url" to pageUrl))
                }
                val text = httpGetText(target, parse.headers)
                val parsed = parsePlayPayload(text, "", parse.headers, config, proxyId, target)
                if (parsed.url.isNotBlank() && !parsed.parse && !parsed.jx && looksDirectStream(parsed.url)) {
                    return parsed
                }
            } catch (_: Throwable) {
                // Try next JSON parser.
            }
        }
        return null
    }

    private fun parsePlayPayload(
        rawJson: String, fallbackUrl: String, siteHeaders: Map<String, String>, config: TvBoxConfig, proxyId: String?, headerAddress: String,
    ): TvBoxPlayResult {
        return try {
            val root = Json.parseObject(TvBoxConfigParser.sanitizeTvBoxJson(rawJson))
            val url = selectPlayUrl(root["url"]) { normalizePlayUrl(it, config, proxyId) }
                .ifBlank { normalizePlayUrl(fallbackUrl, config, proxyId) }

            val headers = LinkedHashMap(PublicNetwork.headersForRedirect(headerAddress, url, siteHeaders))
            val headerField = root["header"] ?: root["headers"]
            val parsedHeaders = when (headerField) {
                is Map<*, *> -> headerField
                is String -> runCatching { Json.parseObject(headerField) }.getOrNull()
                else -> null
            }
            if (parsedHeaders != null) {
                for ((k, v) in parsedHeaders) {
                    val key = k?.toString()?.trim().orEmpty()
                    val value = v?.toString()?.trim().orEmpty()
                    if (key.isNotEmpty() && value.isNotEmpty()) headers[key] = value
                }
            }
            val parseFlag = (root["parse"] as? Number)?.toInt() == 1 || root["parse"] == "1" || root["parse"] == true
            val jxFlag = (root["jx"] as? Number)?.toInt() == 1 || root["jx"] == "1" || root["jx"] == true
            val danmaku = Json.text(root["danmaku"]).orEmpty()
            TvBoxPlayResult(
                url = url,
                headers = mergeHostHeaders(url, headers, config),
                parse = parseFlag,
                jx = jxFlag,
                danmaku = danmaku,
                format = Json.text(root["format"] ?: root["type"]).orEmpty().let {
                    when (it.lowercase()) { "hls", "m3u8", "application/vnd.apple.mpegurl", "application/x-mpegurl" -> "hls"; "mp4", "video/mp4" -> "mp4"; else -> "" }
                },
            )
        } catch (_: Exception) {
            val cleanFallback = normalizePlayUrl(fallbackUrl, config, proxyId)
            TvBoxPlayResult(url = cleanFallback, headers = mergeHostHeaders(cleanFallback, PublicNetwork.headersForRedirect(headerAddress, cleanFallback, siteHeaders), config))
        }
    }

    private fun mergeHostHeaders(url: String, existing: Map<String, String>, cfg: TvBoxConfig): Map<String, String> {
        val merged = LinkedHashMap<String, String>(existing)
        val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
        if (host.isNotEmpty()) {
            for (rule in cfg.hostHeaders) {
                if (host.equals(rule.host, ignoreCase = true) || host.endsWith(".${rule.host}", ignoreCase = true)) {
                    for ((k, v) in rule.headers) if (!merged.containsKey(k)) merged[k] = v
                }
            }
        }
        return merged
    }

    private fun httpGetBytes(url: String, headers: Map<String, String> = emptyMap(), quick: Boolean = false): ByteArray {
        val attempts = listOf(
            "okhttp/3.15" to false,
            "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36" to true,
        )
        val http = if (quick) searchClient else client
        var lastError: Throwable? = null
        for ((ua, closeConn) in attempts) {
            try {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                if (closeConn) builder.header("Connection", "close")
                for ((k, v) in headers) builder.header(k, v)
                http.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    return resp.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: IOException) {
                lastError = e
                if (quick && (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException)) break
            }
        }
        throw lastError ?: IOException("HTTP request failed")
    }

    private fun httpGetText(url: String, headers: Map<String, String> = emptyMap(), quick: Boolean = false): String {
        return httpGetBytes(url, headers, quick).toString(Charsets.UTF_8)
    }

    private fun downloadJar(url: String): ByteArray {
        val uri = PublicNetwork.validatePublicUrl(url)
        // Some TVBox configs still declare HTTP for plugin hosts that already serve the same file over HTTPS.
        val secureUrl = if (uri.scheme.equals("http", ignoreCase = true)) "https${uri.toString().substring(4)}" else uri.toString()
        val request = Request.Builder().url(secureUrl).build()
        jarClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("插件下载失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("插件下载为空")
            return body.byteStream().use { PublicNetwork.readLimited(it, body.contentLength(), SpiderJarTrust.MAX_JAR_BYTES) }
        }
    }

    companion object {
        internal fun jarHttpClient(client: OkHttpClient): OkHttpClient = client.newBuilder()
            .followSslRedirects(false)
            .dns(PublicNetwork.safeDns(client.dns))
            .build()

        private const val TAG = "PandaTvBox"
        private const val SEARCH_PLUGIN_TIMEOUT_MS = 9_000L
        private const val PLAY_PLUGIN_TIMEOUT_MS = 25_000L
        internal const val PROXY_SCOPE_PARAM = "panda_scope"
        internal const val PROXY_JAR_PARAM = "panda_jar"

        internal fun selectPlayUrl(rawUrl: Any?, normalize: (String) -> String = { it.trim() }): String {
            fun isHttpUrl(value: String): Boolean =
                value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)

            return when (rawUrl) {
                is String -> normalize(rawUrl)
                is List<*> -> {
                    val candidates = ArrayList<Pair<String, String>>()
                    var pendingLabel = ""
                    for (entry in rawUrl) {
                        val text = (entry as? String)?.trim().orEmpty()
                        if (text.isEmpty()) continue
                        val normalized = normalize(text)
                        if (isHttpUrl(normalized)) {
                            candidates.add(pendingLabel to normalized)
                            pendingLabel = ""
                        } else {
                            pendingLabel = text
                        }
                    }
                    fun qualityRank(label: String): Int {
                        val upper = label.uppercase(Locale.US)
                        return when {
                            "原画" in label -> 4
                            "4K" in upper || "2160" in upper -> 3
                            "蓝光" in label || "1080" in upper -> 2
                            "超清" in label -> 1
                            else -> 0
                        }
                    }
                    candidates.maxByOrNull { qualityRank(it.first) }?.second.orEmpty()
                }
                else -> ""
            }
        }

        internal fun localProxyQuery(url: String): String? {
            if (!Regex("^https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\])(?::(?:-1|[0-9]{1,5}))?/proxy(?:[?#]|$)",
                    RegexOption.IGNORE_CASE).containsMatchIn(url)) return null
            return url.substringBefore('#').substringAfter('?', "")
        }

        fun parsePlayLines(playFrom: String, playUrl: String): List<TvBoxPlayLine> {
            if (playUrl.isBlank()) return emptyList()
            val flags = playFrom.split("$$$")
            val groups = playUrl.split("$$$")
            val out = ArrayList<TvBoxPlayLine>(groups.size)
            for (i in groups.indices) {
                val flag = flags.getOrNull(i)?.trim().orEmpty().ifEmpty { "线路 ${i + 1}" }
                val episodes = ArrayList<TvBoxPlayEpisode>()
                for (entry in groups[i].split('#')) {
                    val trimmed = entry.trim()
                    if (trimmed.isEmpty()) continue
                    val sep = trimmed.indexOf('$')
                    val name = if (sep > 0) trimmed.substring(0, sep).trim() else "正片"
                    val url = if (sep >= 0) trimmed.substring(sep + 1).trim() else trimmed
                    if (url.isNotEmpty()) episodes.add(TvBoxPlayEpisode(name.ifEmpty { "第${episodes.size + 1}集" }, url))
                }
                if (episodes.isNotEmpty()) out.add(TvBoxPlayLine(flag, episodes))
            }
            return out
        }

        fun parseHomePayload(raw: String, siteKey: String): TvBoxHomeResult {
            if (raw.isBlank()) return TvBoxHomeResult(emptyList(), emptyList())
            return try {
                val root = Json.parseObject(TvBoxConfigParser.sanitizeTvBoxJson(raw))
                val categories = Json.list(root["class"]).mapNotNull { entry ->
                    val row = Json.row(entry)
                    val id = row["type_id"]?.toString()?.trim().orEmpty()
                    val name = row["type_name"]?.toString()?.trim().orEmpty()
                    if (id.isNotEmpty() && name.isNotEmpty()) TvBoxCategory(id, name) else null
                }
                val items = parseVodArray(Json.list(root["list"]), siteKey)
                TvBoxHomeResult(categories, items)
            } catch (_: Exception) {
                TvBoxHomeResult(emptyList(), emptyList())
            }
        }

        fun parseVodListPayload(raw: String, siteKey: String): List<TvBoxVod> {
            if (raw.isBlank()) return emptyList()
            return try {
                val root = Json.parseObject(TvBoxConfigParser.sanitizeTvBoxJson(raw))
                parseVodArray(Json.list(root["list"]), siteKey)
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun parseVodArray(list: List<Any?>, siteKey: String): List<TvBoxVod> {
            val out = ArrayList<TvBoxVod>(list.size)
            for (entry in list) {
                val row = Json.row(entry)
                val id = row["vod_id"]?.toString()?.trim().orEmpty()
                val name = row["vod_name"]?.toString()?.trim().orEmpty()
                if (id.isEmpty() && name.isEmpty()) continue
                out.add(
                    TvBoxVod(
                        id = id,
                        name = name.ifEmpty { id },
                        pic = row["vod_pic"]?.toString()?.trim().orEmpty(),
                        remarks = row["vod_remarks"]?.toString()?.trim().orEmpty(),
                        year = row["vod_year"]?.toString()?.trim().orEmpty(),
                        area = row["vod_area"]?.toString()?.trim().orEmpty(),
                        typeName = row["type_name"]?.toString()?.trim().orEmpty(),
                        content = row["vod_content"]?.toString()?.replace(Regex("<[^>]+>"), "")?.trim().orEmpty(),
                        actor = row["vod_actor"]?.toString()?.trim().orEmpty(),
                        director = row["vod_director"]?.toString()?.trim().orEmpty(),
                        playFrom = row["vod_play_from"]?.toString()?.trim().orEmpty(),
                        playUrl = row["vod_play_url"]?.toString()?.trim().orEmpty(),
                        tag = row["vod_tag"]?.toString()?.trim().orEmpty(),
                        siteKey = siteKey,
                        doubanId = row["vod_douban_id"]?.toString()?.trim().orEmpty(),
                        vodClass = row["vod_class"]?.toString()?.trim().orEmpty(),
                    )
                )
            }
            return out
        }

        fun parseXmlVodPayload(xml: String, siteKey: String): TvBoxHomeResult {
            val categories = Regex("""<ty\s+id="([^"]+)"[^>]*>(.*?)</ty>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml)
                .map { m -> TvBoxCategory(m.groupValues[1].trim(), stripCdata(m.groupValues[2])) }
                .toList()
            val items = Regex("""<video>(.*?)</video>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml)
                .mapNotNull { m ->
                    val block = m.groupValues[1]
                    fun tag(name: String): String = Regex("""<$name[^>]*>(.*?)</$name>""", RegexOption.DOT_MATCHES_ALL)
                        .find(block)?.groupValues?.get(1)?.let(::stripCdata).orEmpty()
                    val id = tag("id")
                    val name = tag("name")
                    if (id.isEmpty() && name.isEmpty()) return@mapNotNull null
                    val ddMatches = Regex("""<dd\s+flag="([^"]*)"[^>]*>(.*?)</dd>""", RegexOption.DOT_MATCHES_ALL).findAll(block).toList()
                    val playFrom = ddMatches.joinToString("$$$") { it.groupValues[1].trim() }
                    val playUrl = ddMatches.joinToString("$$$") { group ->
                        stripCdata(group.groupValues[2]).split('#').joinToString("#") { entry ->
                            val url = entry.substringAfter('$', "").substringBeforeLast('$', "")
                            val address = runCatching { java.net.URI(url.trim()) }.getOrNull()
                            val path = address?.path.orEmpty()
                            if ((path.endsWith(".m3u8", true) || path.endsWith(".mp4", true)) &&
                                entry.substringAfterLast('$').matches(Regex("[\\w.-]+"))) entry.substringBeforeLast('$') else entry
                        }
                    }
                    TvBoxVod(
                        id = id,
                        name = name,
                        pic = tag("pic"),
                        remarks = tag("note"),
                        year = tag("year"),
                        area = tag("area"),
                        typeName = tag("type"),
                        content = tag("des"),
                        actor = tag("actor"),
                        director = tag("director"),
                        playFrom = playFrom,
                        playUrl = playUrl,
                        siteKey = siteKey,
                    )
                }.toList()
            return TvBoxHomeResult(categories, items)
        }

        private fun stripCdata(value: String): String =
            value.trim().removePrefix("<![CDATA[").removeSuffix("]]>").trim()

        fun extractZipPayload(raw: ByteArray): ByteArray {
            // TVBox spider jars are sometimes disguised as PNG/JPG with ZIP appended after image bytes.
            for (i in 0 until raw.size - 3) {
                if (raw[i] == 0x50.toByte() && raw[i + 1] == 0x4B.toByte() && raw[i + 2] == 0x03.toByte() && raw[i + 3] == 0x04.toByte()) {
                    return if (i == 0) raw else raw.copyOfRange(i, raw.size)
                }
            }
            return raw
        }

        private fun appendQuery(base: String, params: Map<String, String>): String {
            val sep = if ('?' in base) '&' else '?'
            val qs = params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            return "$base$sep$qs"
        }

    }
}
