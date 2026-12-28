package app.panda.tv

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.system.Os
import android.util.Log
import android.webkit.WebView
import app.panda.tv.data.DoubanDataSource
import app.panda.tv.data.TitleSearchIndex
import app.panda.tv.image.ImageLoader
import app.panda.tv.net.TlsCompat
import app.panda.tv.net.LanHistory
import app.panda.tv.playback.PlaybackService
import app.panda.tv.playback.RuleCalibration
import app.panda.tv.playback.RuleCalibrationLoader
import app.panda.tv.playback.RemoteSourceRules
import app.panda.tv.playback.WarmMediaCache
import app.panda.tv.state.ChannelFilterStore
import app.panda.tv.state.SourceHealthStore
import app.panda.tv.state.UserStore
import app.panda.tv.state.UserStateWriter
import app.panda.tv.model.StateAction
import app.panda.tv.tvbox.TVBOX_PLUGIN_PROCESS
import app.panda.tv.tvbox.TvBoxManager
import app.panda.tv.ui.PlaybackPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

class PandaTvApp : Application() {
    internal var firstLaunch = true
    lateinit var userStore: UserStore
        private set
    lateinit var channelFilters: ChannelFilterStore
        private set
    lateinit var userWriter: UserStateWriter
        private set
    lateinit var douban: DoubanDataSource
        private set
    lateinit var warmCache: WarmMediaCache
        private set
    lateinit var playback: PlaybackService
        private set
    var sourceHealth: SourceHealthStore? = null
        private set
    var ruleCalibration: RuleCalibration? = null
        private set
    lateinit var images: ImageLoader
        private set
    lateinit var tvBox: TvBoxManager
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val historyLan by lazy { LanHistory(this, userStore::exchangeHistory) }
    @Volatile private var historyVisible = false
    private val historyLock = Any()

    fun updateHistorySharing(visible: Boolean = historyVisible) {
        historyVisible = visible
        appScope.launch(Dispatchers.IO) { runCatching { configureSharing() } }
    }

    private fun configureSharing() = synchronized(historyLock) {
        if (historyVisible && runCatching { userStore.get().settings.lanHistory }.getOrDefault(false)) {
            historyLan.start()
        } else historyLan.stop()
    }

    fun syncHistory(): LanHistory.Result {
        configureSharing()
        return historyLan.sync()
    }

    override fun onCreate() {
        super.onCreate()
        // Prevent Go c-shared spider proxy libs (soproxy/libwexproxy) from crashing Android ART threads with SIGURG / sigaltstack fatal errors.
        runCatching { Os.setenv("GODEBUG", "asyncpreemptoff=1", false) }
        TlsCompat.installAsync(this)

        val process = if (Build.VERSION.SDK_INT >= 28) getProcessName() else {
            runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrNull()
        }
        if (process == packageName + TVBOX_PLUGIN_PROCESS) return

        WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)

        val metaDir = File(filesDir, "cache").apply { mkdirs() }
        userStore = UserStore(File(filesDir, "user-state.json")) { id -> douban.cachedListing(id) }
        channelFilters = ChannelFilterStore(File(filesDir, "channel-filters.json"))
        userWriter = UserStateWriter(userStore, appScope, onCommitted = { action, _ ->
            if (action is StateAction.UpdateSettings && action.lanHistory != null) updateHistorySharing()
            if (action is StateAction.UpdateSettings) PlaybackPreferences.defaultsSaved(action)
        })
        douban = DoubanDataSource(cacheDir = metaDir, historyCredits = { playback.findCredits(it) }, historyListing = { id ->
            userStore.get().savedListing(id)
        }, titleIndex = {
            val dictionary = assets.open("search-initials.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val titles = assets.open("search-titles.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
            TitleSearchIndex(dictionary, titles)
        }, onSearchDiagnostic = { event -> Log.i("PandaTV", "[search] $event") }) { w ->
            Log.w("PandaTV", "[douban] ${w.operation}: ${w.code} (${w.message})")
        }
        appScope.launch(Dispatchers.IO) {
            runCatching { userStore.restoreFavoriteListings() }.onFailure { Log.w("PandaTV", "无法恢复收藏信息", it) }
        }
        val sourceRules = RemoteSourceRules(appScope, File(filesDir, "default-sources-v1.json"),
            report = { Log.i("PandaTV", "[rules] $it") },
            bundled = { assets.open("play-sources.json").bufferedReader(Charsets.UTF_8).use { it.readText() } },
            overrideFile = File(filesDir, "play-sources.json"),
            updated = { if (::playback.isInitialized) playback.invalidateCaches() })
        warmCache = WarmMediaCache { src, res ->
            if (res.removedSegments > 0 || res.reason !in setOf("clean-or-unverified")) {
                Log.i("PandaTV", "[ad] $src: ${res.reason} (-${res.removedSegments} segs, ${res.removedSeconds}s, ${res.evidence})")
            }
        }
        ruleCalibration = RuleCalibrationLoader.load(assets)
        sourceHealth = ruleCalibration?.let { calibration ->
            SourceHealthStore(
                File(filesDir, "source-health-v1.json"),
                calibration.health,
                calibration.budget,
                onWriteFailure = { message -> Log.w("PandaTV", "[health] $message") },
            )
        }
        tvBox = TvBoxManager(this, filesDir, appScope) {
            runBlocking { sourceRules.load().sources.filter { it.enabled }.map { it.name } }
        }
        playback = PlaybackService(
            sourceRules::load,
            warmCache,
            health = sourceHealth,
            alignment = ruleCalibration?.alignment,
            customRoutes = tvBox,
            loadSuggestionRules = sourceRules::loadForSuggestions,
        ) { src, reason, ms ->
            Log.i("PandaTV", "[source] $src (${ms}ms): $reason")
        }
        tvBox.onActiveRouteChanged = { playback.invalidateCaches() }
        images = ImageLoader(this)
        watchPhoneManagementNetwork()
    }

    private fun watchPhoneManagementNetwork() {
        fun refresh() { appScope.launch(Dispatchers.IO) { tvBox.startPhoneManagement() } }

        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching {
            connectivity?.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refresh()
                override fun onLost(network: Network) = refresh()
            })
        }.onFailure { Log.w("PandaTV", "无法监听局域网变化", it) }
        refresh()
    }

    fun flushAll() {
        appScope.launch(Dispatchers.IO) {
            douban.flush()
            sourceHealth?.flush()
        }
    }
}
