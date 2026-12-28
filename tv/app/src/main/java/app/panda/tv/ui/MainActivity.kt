package app.panda.tv.ui

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.PandaTvApp
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaType
import app.panda.tv.model.Rules
import app.panda.tv.model.StateAction
import app.panda.tv.model.TvFontSize
import app.panda.tv.model.UserState
import app.panda.tv.tvbox.LiveProgramme
import app.panda.tv.tvbox.TvBoxRemoteEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class MainActivity : Activity(), Navigator {
    override lateinit var app: PandaTvApp
        private set
    internal var fontSize: TvFontSize = TvFontSize.STANDARD
        private set
    private var fontSizeChangePending = false

    private lateinit var rootLayout: FrameLayout
    private lateinit var mainCol: LinearLayout
    private lateinit var topBarWrap: LinearLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var toastView: TextView
    private var modalOverlay: View? = null
    private var channelMenu: ChannelMenu? = null
    private var intro: LaunchIntro? = null
    private var introSkipKey: Int? = null
    private var lastChannel = MediaType.TV

    private val navPills = LinkedHashMap<String, TextView>()
    private val launchers = HashMap<String, View>()
    private val stack = ArrayList<Screen>()
    private val rootCache = LinkedHashMap<String, Screen>(4, .75f, true)
    private val channelPages = HashMap<MediaType, ChannelPageState>()
    private var resumeRootContent = false
    private var rememberFocusChanges = true
    private var focusObserver: ViewTreeObserver? = null
    private val focusMemory = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
        if (rememberFocusChanges) stack.lastOrNull()?.rememberContentFocus(focused)
    }
    private val focusAttachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = bindFocusMemory()
        override fun onViewDetachedFromWindow(view: View) = unbindFocusMemory()
    }
    private val handler = Handler(Looper.getMainLooper())
    private var toastHideRunnable: Runnable? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var playerCheckJob: Job? = null
    private var playerCheckOverlay: View? = null
    private var playerCheckTarget: Triple<String, Int?, String?>? = null
    private var playerCheckGeneration = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as PandaTvApp
        val needsRecovery = app.userStore.recovery().needed
        if (!needsRecovery) fontSize = app.userStore.get().settings.fontSize

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Theme.INK_950)
        }
        mainCol = Theme.headerFirstColumn(this).apply {
            clipChildren = true
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        topBarWrap = buildTopBar()
        contentFrame = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        mainCol.addView(topBarWrap)
        mainCol.addView(contentFrame)
        rootLayout.addView(mainCol)

        toastView = Theme.label(this, sp = 14f, color = Theme.PAPER_100, bold = true, maxLines = 2).apply {
            visibility = View.GONE
            maxWidth = Theme.dp(this@MainActivity, 560)
            setPadding(Theme.dp(this@MainActivity, 20), Theme.dp(this@MainActivity, 10), Theme.dp(this@MainActivity, 20), Theme.dp(this@MainActivity, 10))
            background = Theme.box(Theme.GLASS_STRONG, Theme.BAMBOO_LINE, radiusDp = 999, strokeDp = 1, ctx = this@MainActivity)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = Theme.dp(this@MainActivity, 36)
            }
        }
        rootLayout.addView(toastView)
        rootLayout.addOnAttachStateChangeListener(focusAttachment)
        setContentView(rootLayout)
        if (rootLayout.isAttachedToWindow) bindFocusMemory()

        rootLayout.viewTreeObserver.addOnGlobalLayoutListener { stack.lastOrNull()?.restoreRouteFocus() }
        app.tvBox.onRemoteEvent = { event ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (event) {
                    is TvBoxRemoteEvent.RoutePushed -> {
                        val result = event.result
                        when {
                            result.warning != null -> toast("点播线路已保存。" + result.warning)
                            result.hasRoute && result.hasLive -> toast("已导入「${result.route?.name}」：${result.channelCount} 个直播频道")
                            result.hasLive -> toast("已导入「${result.liveSource?.name}」：${result.channelCount} 个频道")
                            else -> toast("已启用自定义线路：${result.route?.name}")
                        }
                    }
                    is TvBoxRemoteEvent.RouteActivated -> toast("已切换自定义播放线路")
                    is TvBoxRemoteEvent.BuiltInActivated -> toast("已切回默认播放线路")
                    is TvBoxRemoteEvent.RouteDeleted -> toast("已删除自定义线路")
                    is TvBoxRemoteEvent.LiveSourcePushed -> toast("已导入「${event.source.name}」：${event.source.channelCount} 个频道")
                    is TvBoxRemoteEvent.LiveSourceWarning -> toast(event.message)
                    is TvBoxRemoteEvent.LiveSourceActivated -> toast("已切换直播源")
                    is TvBoxRemoteEvent.LiveSourceDeleted -> toast("已删除直播源")
                    is TvBoxRemoteEvent.CloudUpdated -> toast("${event.account.provider.displayName}凭证已同步")
                    is TvBoxRemoteEvent.CloudRemoved -> toast("已退出 ${event.provider.displayName}")
                    is TvBoxRemoteEvent.SearchPushed -> {
                        toast("收到搜索推送：${event.query}")
                        openSearch(event.query)
                    }
                }
            }
        }
        if (needsRecovery) openRecovery()
        else if (!restoreNavigation(savedInstanceState?.getBundle("navigation"))) openHome()
        if (app.firstLaunch && savedInstanceState == null && !needsRecovery && LaunchIntro.enabled(this)) {
            intro = LaunchIntro(this, ::dismissIntro).also { rootLayout.addView(it) }
        }
        app.firstLaunch = false
    }

    private fun dismissIntro() {
        val current = intro ?: return
        intro = null
        rootLayout.removeView(current)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val pages = Bundle()
        stack.forEachIndexed { index, screen ->
            val route = screen.saveRoute()
            route.putString("focus", screen.saveFocusKey())
            pages.putBundle(index.toString(), route)
        }
        pages.putInt("size", stack.size)
        val chrome = (launchers + navPills).entries.firstOrNull { it.value === currentFocus }?.key
        pages.putString("chrome", if (channelMenu != null) "channels" else chrome)
        pages.putString("lastChannel", lastChannel.wire)
        outState.putBundle("navigation", pages)
    }

    private fun restoreNavigation(pages: Bundle?): Boolean {
        if (pages == null) return false
        lastChannel = MediaType.fromWire(pages.getString("lastChannel")) ?: MediaType.TV
        for (i in 0 until pages.getInt("size")) {
            val route = pages.getBundle(i.toString()) ?: break
            val key = route.getString("page") ?: break
            val type = MediaType.fromWire(key)
            when {
                i == 0 && type != null -> replaceRoot(key) { ChannelScreen(this, this, type, saved = route) }
                i == 0 && key == "home" -> replaceRoot(key) { HomeScreen(this, this, route) }
                i == 0 && key == "me" -> replaceRoot(key) { MeScreen(this, this, route.getString("tab")) }
                i == 0 && key == "live" -> replaceRoot("live") { LiveScreen(this, this, route) }
                i == 0 -> return false
                key == "detail" -> pushScreen(DetailScreen(this, this, route.getString("id") ?: break, route))
                key == "person" -> openPerson(route.getString("id") ?: break, route.getString("name"), route.getString("photo"))
                key == "search" -> {
                    val query = route.getString("query").orEmpty()
                    pushScreen(SearchScreen(this, this, query))
                    // Older saved routes combined the editor and the results page.
                    if (route.getBoolean("results") && query.isNotBlank()) {
                        pushScreen(SearchResultsScreen(this, this, query, route))
                    }
                }
                key == "searchResults" -> pushScreen(SearchResultsScreen(this, this, route.getString("query") ?: break, route))
                key == "settings" -> openSettings()
                key == "about" -> openAboutDocument(AboutDocument.entries.firstOrNull { it.name == route.getString("document") } ?: break)
                key == "tvbox" -> openTvBoxConfig()
                key == "cloud" -> openCloudDrives()
                key == "player" -> {
                    openPlayer(route.getString("id") ?: break, route.getInt("episode", 1), route.getString("episodeKey"), route)
                    break
                }
                key == "liveplayer" -> {
                    pushScreen(LivePlayerScreen(this, this, route.getString("channelId"), route))
                    break
                }
                else -> break
            }
            stack.lastOrNull()?.pendingFocus = route.getString("focus")
        }
        val chrome = pages.getString("chrome")
        if (chrome != null) {
            stack.lastOrNull()?.pendingFocus = null
            topBarWrap.post { chromeView(chrome)?.requestFocus() }
        }
        return stack.isNotEmpty()
    }

    override fun onStart() {
        super.onStart()
        app.updateHistorySharing(true)
    }

    override fun onStop() {
        app.updateHistorySharing(false)
        super.onStop()
    }

    override fun onPause() {
        dismissIntro()
        introSkipKey = null
        super.onPause()
        cancelPlayerCheck()
        stack.lastOrNull()?.onHidden()
        app.flushAll()
    }

    override fun onResume() {
        super.onResume()
        stack.lastOrNull()?.onShown()
    }

    override fun onDestroy() {
        super.onDestroy()
        app.tvBox.onRemoteEvent = null
        cancelPlayerCheck()
        scope.cancel()
        toastHideRunnable?.let { handler.removeCallbacks(it) }
        unbindFocusMemory()
        rootLayout.removeOnAttachStateChangeListener(focusAttachment)
        for (s in stack.asReversed()) s.onDestroy()
        stack.clear()
        rootCache.values.forEach { it.onDestroy() }
        rootCache.clear()
        channelPages.clear()
    }

    private fun bindFocusMemory() {
        val observer = rootLayout.viewTreeObserver
        if (focusObserver === observer) return
        unbindFocusMemory()
        observer.addOnGlobalFocusChangeListener(focusMemory)
        focusObserver = observer
    }

    private fun unbindFocusMemory() {
        focusObserver?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusMemory)
        focusObserver = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (introSkipKey == event.keyCode) {
            if (event.action == KeyEvent.ACTION_UP) introSkipKey = null
            return true
        }
        if (intro != null && event.action == KeyEvent.ACTION_DOWN) {
            dismissIntro()
            when (event.keyCode) {
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK -> {
                    introSkipKey = event.keyCode
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) stack.lastOrNull()?.pendingFocus = null
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        ) return true
        if (playerCheckOverlay != null || modalOverlay != null) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && topBarWrap.hasFocus()) {
            when {
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && channelMenu != null -> {
                    channelMenu?.focusChannel()
                    return true
                }
                event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && currentFocus === navPills["home"] ->
                    return event.repeatCount > 0 || launchers.getValue("settings").requestFocus()
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && currentFocus === launchers["settings"] ->
                    return event.repeatCount > 0 || navPills.getValue("home").requestFocus()
            }
        }
        if (channelMenu == null && stack.lastOrNull()?.dispatchRemoteKey(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (intro != null) {
            dismissIntro()
            return
        }
        if (channelMenu != null) {
            closeChannels()
            return
        }
        if (playerCheckTarget != null) {
            cancelPlayerCheck()
            return
        }
        if (modalOverlay != null) {
            closeModal()
            return
        }
        val top = stack.lastOrNull()
        if (top != null && top.onBackPressed()) return
        if (top is RecoveryScreen) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        if (stack.size > 1) {
            back()
            return
        }
        if (top !is HomeScreen) {
            openHome()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun buildTopBar(): LinearLayout {
        val m = Theme.metrics(this)
        val largeText = fontSize != TvFontSize.STANDARD
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.INK_950)
            setPadding(0, (m.safeV - Theme.dp(this@MainActivity, 11)).coerceAtLeast(0), 0, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(m.pageH, Theme.dp(this@MainActivity, 11), m.pageH, Theme.dp(this@MainActivity, 9))
            minimumHeight = Theme.dp(this@MainActivity, 64)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val logo = PandaLogoView(this).apply {
            val sz = Theme.dp(this@MainActivity, 27)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { rightMargin = Theme.dp(this@MainActivity, 9) }
        }
        val brand = Theme.label(this, Copy.App.NAME, sp = 18.5f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, if (largeText) 12 else 20)
            }
        }
        bar.addView(logo)
        bar.addView(brand)

        val navDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            val pad = Theme.dp(this@MainActivity, 4)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        fun addTab(key: String, label: String, last: Boolean = false, onClick: () -> Unit) {
            val pill = Theme.topTab(this, label, dropdown = key == "channels").apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (!last) rightMargin = Theme.dp(this@MainActivity, 2)
                }
                setOnClickListener { onClick() }
                setOnKeyListener { _, code, event ->
                    val screen = stack.lastOrNull()
                    if (event.action != KeyEvent.ACTION_DOWN || code != KeyEvent.KEYCODE_DPAD_DOWN) return@setOnKeyListener false
                    if (key == "channels" && screen !is ChannelScreen) {
                        if (event.repeatCount == 0) showChannels()
                        return@setOnKeyListener true
                    }
                    if (stack.size != 1 || screen == null || chromeView(screen.activeTab) !== this) return@setOnKeyListener false
                    if (resumeRootContent) {
                        resumeRootContent = false
                        if (screen.restoreContentFocus()) return@setOnKeyListener true
                    }
                    if (screen is LiveScreen) screen.focusGuide() else (screen as? ChannelScreen)?.focusFilter() == true
                }
            }
            navPills[key] = pill
            navDock.addView(pill)
        }

        addTab("home", Copy.Nav.HOME) { openHome() }
        addTab("channels", Copy.Nav.CHANNELS) { showChannels() }
        addTab("live", Copy.Nav.LIVE) { openLive() }
        addTab("me", Copy.Nav.ME, last = true) { openMe() }
        bar.addView(navDock)

        bar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        val launcherPad = if (largeText) 10 else 13
        val searchBtn = Theme.pillButton(this, Copy.Search.LABEL, icon = TvIcon.SEARCH, padH = launcherPad, padV = 7, sp = 14f, quiet = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, 8)
            }
            setOnClickListener { openSearch() }
        }
        val settingsBtn = Theme.pillButton(this, Copy.Nav.SETTINGS, icon = TvIcon.SETTINGS, padH = launcherPad, padV = 7, sp = 14f, quiet = true).apply {
            setOnClickListener { openSettings() }
        }
        bar.addView(searchBtn)
        bar.addView(settingsBtn)
        launchers["search"] = searchBtn
        launchers["settings"] = settingsBtn
        wrap.addView(bar)
        return wrap
    }

    private fun chromeView(key: String?): View? = when {
        MediaType.fromWire(key) != null -> navPills["channels"]
        key == "tvbox" -> launchers["settings"]
        else -> launchers[key] ?: navPills[key]
    }

    private fun showChannels() {
        channelMenu?.let { it.focusChannel(); return }
        val menu = ChannelMenu(this, lastChannel, { navPills.getValue("channels").requestFocus() }, ::closeChannels, ::openChannel)
        channelMenu = menu
        contentFrame.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        contentFrame.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        rootLayout.addView(menu, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            topMargin = topBarWrap.height
        })
        stack.lastOrNull()?.let(::syncChrome)
        menu.focusChannel()
        Theme.reveal(menu, Theme.dp(this, 4))
    }

    private fun closeChannels() {
        val menu = channelMenu ?: return
        channelMenu = null
        contentFrame.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        contentFrame.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        navPills["channels"]?.requestFocus()
        rootLayout.removeView(menu)
        stack.lastOrNull()?.let(::syncChrome)
    }

    private fun revealScreen(screen: Screen, returning: Boolean = false) {
        // Move the content under the fixed navigation bar without blending an
        // entire screen or moving a live video surface.
        val view = screen.view
        view.animate().cancel()
        view.translationY = 0f
        if (screen is PlayerScreen || screen is LivePlayerScreen || screen is LiveScreen || !TvMotion.enabled(this)) return
        view.translationY = Theme.dp(this, if (returning) -4 else 6).toFloat()
        view.animate().translationY(0f).setDuration(175L).setInterpolator(Theme.settle).start()
    }

    private fun replaceRoot(key: String, create: () -> Screen) {
        closeChannels()
        if (app.userStore.recovery().needed) { openRecovery(); return }
        cancelPlayerCheck()
        val hadPrior = stack.isNotEmpty()
        if (stack.size == 1 && stack[0].activeTab == key) return
        val cached = rootCache.remove(key)
        stack.lastOrNull()?.onHidden()
        val previousRoot = stack.firstOrNull()
        for (index in stack.lastIndex downTo 1) stack[index].onDestroy()
        stack.clear()
        contentFrame.removeAllViews()
        previousRoot?.activeTab?.let { rootCache[it] = previousRoot }
        while (rootCache.size > 2) {
            val entry = rootCache.entries.firstOrNull { it.value is ChannelScreen } ?: rootCache.entries.first()
            val evicted = entry.value
            rootCache.remove(entry.key)
            if (evicted is ChannelScreen) channelPages[evicted.type] = evicted.savePageState()
            evicted.onDestroy()
        }
        val screen = cached ?: create()
        rememberFocusChanges = false
        try {
            stack.add(screen)
            contentFrame.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            syncChrome(screen)
            if (hadPrior) revealScreen(screen)
            screen.onShown()
            resumeRootContent = cached != null || screen.hasContentFocusMemory()
            if (hadPrior) chromeView(screen.activeTab)?.requestFocus()
        } finally {
            rememberFocusChanges = true
        }
    }

    private fun pushScreen(screen: Screen) {
        dismissIntro()
        closeChannels()
        cancelPlayerCheck()
        stack.lastOrNull()?.let { prev ->
            prev.lastFocused = currentFocus
            prev.rememberContentFocus(currentFocus)
            prev.onHidden()
        }
        stack.add(screen)
        contentFrame.removeAllViews()
        contentFrame.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        syncChrome(screen)
        revealScreen(screen)
        screen.onShown()
    }

    private fun syncChrome(screen: Screen) {
        topBarWrap.visibility = if (screen.showTopBar) View.VISIBLE else View.GONE
        if (screen is ChannelScreen) lastChannel = screen.type
        val active = if (channelMenu != null) navPills["channels"] else chromeView(screen.activeTab)
        for (tab in navPills.values) tab.isSelected = tab === active
    }

    override fun openHome() {
        replaceRoot("home") { HomeScreen(this, this) }
    }

    override fun openChannel(type: MediaType) {
        replaceRoot(type.wire) { ChannelScreen(this, this, type, channelPages.remove(type)) }
    }

    override fun openMe() {
        replaceRoot("me") { MeScreen(this, this) }
    }

    override fun openLive() {
        replaceRoot("live") { LiveScreen(this, this) }
    }

    override fun openLivePlayer(channelId: String?, replay: LiveProgramme?) {
        pushScreen(LivePlayerScreen(this, this, channelId, initialReplay = replay))
    }

    override fun openSearch(initialQuery: String?) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (initialQuery.isNullOrBlank() && stack.lastOrNull() is SearchScreen) return
        val query = initialQuery.orEmpty().trim().take(100)
        pushScreen(SearchScreen(this, this, query))
        if (query.isNotEmpty()) openSearchResults(query)
    }

    override fun openSearchResults(query: String) {
        pushScreen(SearchResultsScreen(this, this, query))
    }

    override fun openSettings() {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (stack.lastOrNull() is SettingsScreen) return
        pushScreen(SettingsScreen(this, this))
    }

    override fun updateFontSize(size: TvFontSize) {
        if (fontSizeChangePending || size == fontSize) return
        fontSizeChangePending = true
        app.userWriter.dispatch({ StateAction.UpdateSettings(fontSize = size) }) { result ->
            if (isFinishing || isDestroyed) return@dispatch
            result.fold(onSuccess = { recreate() }, onFailure = {
                fontSizeChangePending = false
                toast(Copy.Extra.SAVE_ERROR)
            })
        }
    }

    override fun openTvBoxConfig() {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (stack.lastOrNull() is TvBoxConfigScreen) return
        pushScreen(TvBoxConfigScreen(this, this))
    }

    override fun openAboutDocument(document: AboutDocument) {
        pushScreen(AboutDocumentScreen(this, this, document))
    }

    override fun openCloudDrives() {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (stack.lastOrNull() is CloudDriveScreen) return
        pushScreen(CloudDriveScreen(this, this))
    }

    override fun openDetail(id: String) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        pushScreen(DetailScreen(this, this, id))
    }

    override fun openPerson(id: String, nameHint: String?, photoHint: String?) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        pushScreen(PersonScreen(this, this, id, nameHint, photoHint))
    }

    override fun openPlayer(id: String, episode: Int?, episodeKey: String?) = openPlayer(id, episode, episodeKey, null)

    private fun openPlayer(id: String, episode: Int?, episodeKey: String?, restored: Bundle?) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        val targetRequest = Triple(id, episode, episodeKey)
        if (playerCheckTarget == targetRequest) return
        val origin = stack.lastOrNull() ?: return
        cancelPlayerCheck()
        val generation = playerCheckGeneration
        playerCheckTarget = targetRequest
        val originFocus = currentFocus
        val cancel = Theme.pillButton(this, Copy.Action.CANCEL).apply {
            setOnClickListener { cancelPlayerCheck() }
        }
        val overlay = Theme.loadingBox(this, Copy.Extra.CHECKING_SOURCES).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
            isFocusable = false
            val card = getChildAt(0) as LinearLayout
            card.addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(this@MainActivity, 15)
            })
            tag = originFocus
        }
        playerCheckOverlay = overlay
        mainCol.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        rootLayout.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        cancel.requestFocus()
        playerCheckJob = scope.launch {
            try {
                val metadata = awaitScreenRequest(scope, timeoutMs = 22_000L) { app.douban.subject(id) }
                val history = app.userStore.get().history.firstOrNull { it.id == id }
                val preferred = episode ?: history?.episode?.coerceIn(1, 10000) ?: 1
                val key = if (episode == null) history?.episodeKey else episodeKey
                val resume = episode == null || restored != null
                val item = app.playback.prepareItem(metadata, preferred, app.douban.workHints(id), resume = resume, episodeKey = key)
                val target = if (resume || key != null) Rules.episodeToPlay(item, preferred, key) else preferred
                coroutineContext.ensureActive()
                if (generation != playerCheckGeneration || stack.lastOrNull() !== origin) return@launch
                clearPlayerCheck()
                val playerState = restored?.takeIf { if (key != null) item.episodeKey(target) == key else target == preferred && item.episodeKey(target) == null }
                pushScreen(PlayerScreen(this@MainActivity, this@MainActivity, item, target, playerState).apply { pendingFocus = playerState?.getString("focus") })
            } catch (timeout: TimeoutCancellationException) {
                if (generation == playerCheckGeneration) toast(Copy.Extra.TIMEOUT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (generation == playerCheckGeneration) {
                    toast(if (error.message == Copy.Extra.SOURCE_UNAVAILABLE) Copy.Extra.NO_SOURCE_YET else Copy.errorText(error))
                }
            } finally {
                if (generation == playerCheckGeneration) clearPlayerCheck()
            }
        }
    }

    private fun clearPlayerCheck() {
        playerCheckOverlay?.let {
            mainCol.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            rootLayout.removeView(it)
            val origin = it.tag as? View
            if (origin?.isAttachedToWindow != true || !origin.isShown || !origin.requestFocus()) {
                if (stack.lastOrNull()?.restoreContentFocus() != true) focusTopBar()
            }
        }
        playerCheckOverlay = null
        playerCheckTarget = null
        playerCheckJob = null
    }

    private fun cancelPlayerCheck() {
        playerCheckGeneration++
        playerCheckJob?.cancel()
        clearPlayerCheck()
    }

    override fun back() {
        cancelPlayerCheck()
        if (stack.size <= 1) {
            openHome()
            return
        }
        rememberFocusChanges = false
        var focusRestoreQueued = false
        try {
            val popped = stack.removeAt(stack.lastIndex)
            popped.onHidden()
            popped.onDestroy()
            contentFrame.removeAllViews()
            val prev = stack.last()
            contentFrame.addView(prev.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            syncChrome(prev)
            revealScreen(prev, returning = true)
            prev.onShown()
            focusRestoreQueued = prev.view.post {
                try {
                    if (stack.lastOrNull() !== prev) return@post
                    val target = prev.lastFocused
                    if (target != null && (target in launchers.values || target in navPills.values) && target.isShown) target.requestFocus()
                    else if (prev.pendingFocus != null) prev.restoreRouteFocus()
                    else if (!prev.restoreContentFocus() && prev.view.findFocus() == null) focusTopBar()
                } finally {
                    rememberFocusChanges = true
                }
            }
        } finally {
            if (!focusRestoreQueued) rememberFocusChanges = true
        }
    }

    override fun toast(text: String) {
        toastHideRunnable?.let { handler.removeCallbacks(it) }
        toastView.text = text
        toastView.visibility = View.VISIBLE
        Theme.reveal(toastView, Theme.dp(this, 4))
        val r = Runnable { toastView.visibility = View.GONE }
        toastHideRunnable = r
        handler.postDelayed(r, 2400L)
    }

    override fun saveUser(action: (UserState) -> StateAction, onSaved: (UserState) -> Unit) {
        app.userWriter.dispatch(action) { result ->
            if (isFinishing || isDestroyed) return@dispatch
            result.fold(onSuccess = onSaved, onFailure = { toast(Copy.Extra.SAVE_ERROR) })
        }
    }

    private fun openRecovery() {
        if (stack.lastOrNull() is RecoveryScreen) return
        cancelPlayerCheck()
        stack.lastOrNull()?.onHidden()
        stack.asReversed().forEach { it.onDestroy() }
        stack.clear()
        rootCache.values.forEach { it.onDestroy() }
        rootCache.clear()
        contentFrame.removeAllViews()
        val screen = RecoveryScreen(this, this) {
            app.updateHistorySharing()
            if (app.userStore.get().settings.fontSize != fontSize) {
                recreate()
                return@RecoveryScreen
            }
            stack.forEach { it.onDestroy() }
            stack.clear()
            contentFrame.removeAllViews()
            openHome()
        }
        stack.add(screen)
        contentFrame.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        syncChrome(screen)
        screen.onShown()
    }

    override fun confirm(title: String, confirmText: String, destructive: Boolean, onConfirm: () -> Unit) {
        closeModal()
        val m = Theme.metrics(this)
        val returnFocus = currentFocus
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
            isFocusable = false
        }
        val cardW = minOf(Theme.dp(this, 440), m.innerW)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(this@MainActivity, 28), Theme.dp(this@MainActivity, 26), Theme.dp(this@MainActivity, 28), Theme.dp(this@MainActivity, 24))
            background = Theme.box(Theme.GLASS_STRONG, Theme.LINE_2, radiusDp = 18, ctx = this@MainActivity)
            layoutParams = FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(Theme.label(this, title, sp = 17.5f, color = Theme.PAPER_100, bold = true, maxLines = 3).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(this@MainActivity, 22)
            }
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            clipChildren = false
        }
        val cancelBtn = Theme.pillButton(this, Copy.Action.CANCEL).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, 12)
            }
            setOnClickListener {
                closeModal()
                returnFocus?.requestFocus()
            }
        }
        val okBtn = Theme.pillButton(this, confirmText, primary = !destructive, danger = destructive).apply {
            setOnClickListener {
                closeModal()
                onConfirm()
                returnFocus?.requestFocus()
            }
        }
        row.addView(cancelBtn)
        row.addView(okBtn)
        card.addView(row)
        scrim.addView(card)
        scrim.tag = returnFocus
        modalOverlay = scrim
        mainCol.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        rootLayout.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (TvMotion.enabled(this)) {
            card.alpha = 0.78f
            card.scaleX = 0.975f
            card.scaleY = 0.975f
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(175L).setInterpolator(Theme.settle).start()
        }
        cancelBtn.requestFocus()
    }

    override fun focusTopBar() {
        if (!topBarWrap.isShown) return
        val key = stack.lastOrNull()?.chromeFocusKey
        (chromeView(key) ?: navPills["home"])?.requestFocus()
    }

    private fun closeModal() {
        val m = modalOverlay ?: return
        modalOverlay = null
        mainCol.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        rootLayout.removeView(m)
        (m.tag as? View)?.requestFocus()
    }
}
