package app.panda.mobile

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.net.Inet4Address
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MainActivity : Activity() {
    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: BackgroundWebView
    private var proxyServer: LocalProxyServer? = null
    private var mobileUpdater: MobileUpdater? = null
    private var pendingInstallApk: File? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var webFullscreen = false
    private var phoneWebFullscreen = false
    private var phoneNativeFullscreen = false
    private var orientationBeforeFullscreen: Int? = null
    private var lastInsetsCss: String = ""
    private var backInvokedCallback: Any? = null
    private var backInFlight: Boolean = false
    private var lastBackExitPromptMs: Long = 0L
    private var exitToast: Toast? = null
    private var cloudLoginDialog: CloudDriveLoginDialog? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var notificationPermissionRequested: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        configureEdgeToEdge()
        if (isPhone()) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.ink_950))
        }
        setContentView(rootLayout)

        val storageDir = File(filesDir, "panda-storage")
        val updatesDir = File(cacheDir, "updates")
        val versionName = readAppVersion()
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val updater = MobileUpdater(updatesDir = updatesDir, appVersion = versionName)
        mobileUpdater = updater
        val server = LocalProxyServer(
            staticAssetProvider = { relPath -> readWebAsset(relPath) },
            storageRoot = storageDir,
            appVersion = versionName,
            arch = abi,
            onNativeAction = { action -> runOnUiThread { handleNativeAction(action) } },
            updater = updater,
            onInstallApk = { apk -> requestInstallApkSync(apk) },
            context = applicationContext,
        )
        val dlna = Dlna()
        server.casting = MobileCasting({ discoverReceivers(dlna) }, dlna, server::prepareCast)
        server.start()
        proxyServer = server

        webView = createWebView(server)
        rootLayout.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            val top = bars.top / density
            val bottom = bars.bottom / density
            val left = bars.left / density
            val right = bars.right / density
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom / density
            val insetsCss = String.format(
                Locale.US,
                "if(document.documentElement){" +
                    "document.documentElement.style.setProperty('--android-sat','%.1fpx');" +
                    "document.documentElement.style.setProperty('--android-sab','%.1fpx');" +
                    "document.documentElement.style.setProperty('--android-sal','%.1fpx');" +
                    "document.documentElement.style.setProperty('--android-sar','%.1fpx');" +
                    "document.documentElement.style.setProperty('--android-ime','%.1fpx');" +
                    "}",
                top,
                bottom,
                left,
                right,
                ime,
            )
            if (insetsCss != lastInsetsCss) {
                lastInsetsCss = insetsCss
                evaluateJavascript(insetsCss, null)
            }
            insets
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback { handleBackNavigation() }
            backInvokedCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
        }

        // Ask once at startup; asking mid-playback pops a system dialog over
        // the player. Denied permission only hides the media notification.
        requestNotificationPermissionIfNeeded()
        webView.loadUrl("${server.origin}/index.html")
        BackgroundAudioService.control = { action ->
            // Explicit play/pause/stop are idempotent; retry delivery in
            // case evaluateJavascript is queued behind a frozen hidden page.
            runOnUiThread {
                if (action == "play" && ::webView.isInitialized) {
                    // Wake the renderer before play() is sent into the
                    // page: re-arm the visibility shield and replay
                    // VISIBLE/SCREEN_STATE_ON, or a suspended hidden
                    // page silently swallows the command (v1.2.20 bug:
                    // notification pause worked, play did nothing).
                    backgroundSessionActive = true
                    cancelShieldRelease()
                    webView.keepMediaAlive = true
                    webView.reassertMediaAlive()
                    try {
                        webView.onResume()
                    } catch (_: Exception) {
                        // WebView may be tearing down.
                    }
                }
                sendBackgroundAudioControl(action)
                for (delayMs in longArrayOf(300, 1000)) {
                    backgroundHandler.postDelayed({ sendBackgroundAudioControl(action) }, delayMs)
                }
            }
        }
    }

    // Background audio: never webView.onPause(). Chromium still suspends
    // media when the page hides, so counter it here: webView.onResume()
    // keeps the renderer/timers alive, and the JS side auto-resumes any
    // hidden-page pause while playback is desired. BackgroundAudioService
    // (foreground, mediaPlayback) keeps the process alive.
    private var backgroundPlaying: Boolean = false
    // A background-audio session exists from the first playing/paused
    // report until stopped (ended, emptied, exit player, notification
    // stop). The visibility shield follows the session, not the playing
    // flag: releasing it on notification pause replayed window GONE,
    // suspended the renderer, and the next notification play() never
    // ran. Shield armed != auto-play: desiredPlaying in JS is still
    // cleared by explicit pause, so watchdogs never fight the user.
    private var backgroundSessionActive: Boolean = false
    private var backgroundTitle: String = "PandaTv"
    private var backgroundCover: String = ""
    private val backgroundHandler = Handler(Looper.getMainLooper())
    private val backgroundResumeRetries = mutableListOf<Runnable>()
    private var activityBackgrounded: Boolean = false
    // Watchdog driven by the native handler (hidden-page JS timers can be
    // throttled or frozen): while backgrounded with playback desired, keep
    // re-asserting resume. JS only plays when desiredPlaying is still true,
    // so explicit user/notification pause is never fought.
    private val backgroundWatchdog: Runnable = object : Runnable {
        override fun run() {
            if (!activityBackgrounded || isFinishing || isDestroyed) return
            try {
                webView.onResume()
            } catch (_: Exception) {
                // WebView may be tearing down.
            }
            sendBackgroundAudioControl("resume")
            backgroundHandler.postDelayed(this, 3000)
        }
    }

    // Battery trade-off: keeping the shield armed while background-paused
    // keeps the renderer (and its timers) awake. That is the price of a
    // working notification play button, but not forever: after 10 minutes
    // paused in background, release the shield and let Chromium suspend.
    // The session/notification stay; a later notification play re-arms
    // and replays VISIBLE before sending play() (see control handler),
    // and returning to the app always restores normal behavior.
    private val shieldRelease: Runnable = Runnable {
        if (activityBackgrounded && backgroundSessionActive && !backgroundPlaying
            && ::webView.isInitialized
        ) {
            webView.keepMediaAlive = false
        }
    }

    private fun cancelShieldRelease() {
        backgroundHandler.removeCallbacks(shieldRelease)
    }

    private fun scheduleShieldReleaseIfPausedInBackground() {
        cancelShieldRelease()
        if (activityBackgrounded && backgroundSessionActive && !backgroundPlaying) {
            backgroundHandler.postDelayed(shieldRelease, 10 * 60 * 1000L)
        }
    }

    override fun onPause() {
        super.onPause()
        keepWebMediaAlive()
    }

    override fun onStop() {
        super.onStop()
        keepWebMediaAlive()
    }

    private fun cancelBackgroundResumeRetries() {
        for (retry in backgroundResumeRetries) backgroundHandler.removeCallbacks(retry)
        backgroundResumeRetries.clear()
        backgroundHandler.removeCallbacks(backgroundWatchdog)
    }

    private fun keepWebMediaAlive() {
        // Deliberately not gated on backgroundPlaying: if the JS playing
        // report was lost during autoplay startup, gating here meant the
        // background signal/watchdog never ran and playback just stopped.
        // JS adopts desired state from the still-playing video on the
        // background signal and stands down after explicit pause, so
        // running this unconditionally cannot fight user intent.
        if (!::webView.isInitialized || isFinishing || isDestroyed) return
        // First-background race: the foreground service may not have finished
        // starting when the user backgrounds right after pressing play, and
        // Chromium's hidden-page pause can land before document.hidden
        // flips. Re-assert the service now, tell JS it is backgrounding
        // before that pause arrives, and retry from native timers (JS
        // timers can be frozen in a hidden page; these cannot).
        if (backgroundPlaying) {
            BackgroundAudioService.update(this, backgroundTitle, playing = true, cover = backgroundCover)
        }
        if (backgroundSessionActive) {
            // Arm the visibility shield now, in onPause/onStop, before the
            // framework propagates window GONE to the WebView. Session-
            // level, not playing-level: backgrounding while paused must
            // keep the renderer reachable for notification play.
            webView.keepMediaAlive = true
        }
        sendBackgroundAudioControl("background")
        cancelBackgroundResumeRetries()
        for (delayMs in longArrayOf(200, 600, 1500, 3000, 5000, 8000)) {
            val retry = Runnable {
                if (!activityBackgrounded || isFinishing || isDestroyed) return@Runnable
                try {
                    webView.onResume()
                } catch (_: Exception) {
                    // WebView may be tearing down; JS auto-resume is the fallback.
                }
                sendBackgroundAudioControl("resume")
            }
            backgroundResumeRetries.add(retry)
            backgroundHandler.postDelayed(retry, delayMs)
        }
        try {
            webView.onResume()
        } catch (_: Exception) {
            // WebView may be tearing down; JS auto-resume is the fallback.
        }
        activityBackgrounded = true
        scheduleShieldReleaseIfPausedInBackground()
        backgroundHandler.removeCallbacks(backgroundWatchdog)
        backgroundHandler.postDelayed(backgroundWatchdog, 3000)
    }

    private fun sendBackgroundAudioControl(action: String) {
        evaluateJavascript(
            "window.__pandaBackgroundAudioControl&&window.__pandaBackgroundAudioControl('$action')",
            null,
        )
    }

    override fun onResume() {
        super.onResume()
        activityBackgrounded = false
        cancelBackgroundResumeRetries()
        cancelShieldRelease()
        // Back in foreground with nothing playing: the shield has no job
        // (window is really visible); release it so a later backgrounding
        // without a session suspends normally. keepWebMediaAlive re-arms
        // it if a paused session backgrounds again.
        if (!backgroundPlaying && ::webView.isInitialized) {
            webView.keepMediaAlive = false
        }
        sendBackgroundAudioControl("foreground")
        val pending = pendingInstallApk
        val updater = mobileUpdater
        if (pending != null && updater != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            Thread({
                try {
                    val verified = updater.verifiedReadyFile()
                    if (verified != null && verified.canonicalPath == pending.canonicalPath) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                launchSystemInstaller(verified)
                            }
                        }
                    }
                } catch (_: Exception) {
                    // A stale update file must never terminate the app.
                }
            }, "panda-install-resume").apply {
                isDaemon = true
                start()
            }
        }
    }

    override fun onDestroy() {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (backInvokedCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            backInvokedCallback = null
        }
        exitToast?.cancel()
        exitToast = null
        pendingInstallApk = null
        cloudLoginDialog?.dismiss()
        cloudLoginDialog = null
        proxyServer?.stop()
        proxyServer = null
        cancelBackgroundResumeRetries()
        BackgroundAudioService.control = null
        BackgroundAudioService.stop(this)
        mobileUpdater = null
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    private fun handleBackNavigation() {
        if (isFinishing || isDestroyed) return
        cloudLoginDialog?.takeIf { it.isShowing }?.let { it.onBackPressed(); return }
        if (customView != null) {
            lastBackExitPromptMs = 0L
            hideCustomView()
            return
        }
        if (!::webView.isInitialized) {
            confirmBackExit()
            return
        }
        if (backInFlight) return
        backInFlight = true
        try {
            webView.evaluateJavascript(
                "(function(){try{if(typeof window.__pandaHandleBack==='function'){var r=window.__pandaHandleBack();if(r==='handled'||r==='back'||r==='exit')return r;}var h=location.hash||'';if(h&&h!=='#/'&&h!=='#'){history.back();return 'back';}return 'exit';}catch(e){return 'exit';}})()",
            ) { result ->
                backInFlight = false
                if (isFinishing || isDestroyed) return@evaluateJavascript
                if (result == "\"handled\"" || result == "\"back\"") {
                    lastBackExitPromptMs = 0L
                    return@evaluateJavascript
                }
                confirmBackExit()
            }
        } catch (_: Exception) {
            backInFlight = false
            confirmBackExit()
        }
    }

    private fun confirmBackExit() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBackExitPromptMs <= BACK_EXIT_WINDOW_MS) {
            exitToast?.cancel()
            exitToast = null
            finish()
            return
        }
        lastBackExitPromptMs = now
        exitToast?.cancel()
        exitToast = Toast.makeText(this, "再按一次返回退出", Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun evaluateJavascript(script: String, callback: ((String?) -> Unit)?) {
        try {
            if (!::webView.isInitialized || isFinishing || isDestroyed) return
            webView.evaluateJavascript(script) { value -> callback?.invoke(value) }
        } catch (_: Exception) {
            // The WebView can be torn down between the check and the call.
        }
    }

    private fun isPhone(): Boolean = resources.configuration.smallestScreenWidthDp < 600

    @Suppress("DEPRECATION")
    private fun discoverReceivers(dlna: Dlna): List<DlnaDevice> {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val links = connectivity.allNetworks.flatMap { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@flatMap emptyList()
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@flatMap emptyList()
            connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { link ->
                (link.address as? Inet4Address)?.let { CastLink(it, link.prefixLength, network.socketFactory, network::bindSocket) }
            }
        }.distinctBy { it.address }
        if (links.isEmpty()) return emptyList()
        val lock = applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("panda-cast")
        lock?.acquire()
        return try {
            links.flatMap { link -> runCatching { dlna.discover(link) }.getOrDefault(emptyList()) }.distinctBy { it.id }
        } finally {
            lock?.release()
        }
    }

    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (isPhone()) {
            window.attributes = window.attributes.apply {
                rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_JUMPCUT
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    private fun createWebView(server: LocalProxyServer): BackgroundWebView = BackgroundWebView(this).apply {
        setBackgroundColor(getColor(R.color.ink_950))
        overScrollMode = View.OVER_SCROLL_NEVER
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val host = uri.host ?: ""
                if (host == "127.0.0.1" || host == "localhost") return false
                val scheme = uri.scheme?.lowercase(Locale.US) ?: ""
                if (scheme == "http" || scheme == "https") {
                    openExternalUrl(uri.toString())
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (lastInsetsCss.isNotEmpty()) {
                    this@MainActivity.evaluateJavascript(lastInsetsCss, null)
                }
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                if (filePathCallback == null) return false
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf("text/javascript", "application/javascript", "application/x-javascript", "text/plain", "application/octet-stream"),
                    )
                }
                return try {
                    startActivityForResult(Intent.createChooser(picker, "选择 JS 文件"), FILE_CHOOSER_REQUEST)
                    true
                } catch (_: Exception) {
                    fileChooserCallback = null
                    filePathCallback.onReceiveValue(null)
                    false
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                customView?.let { rootLayout.removeView(it) }
                customView = view
                customViewCallback = callback
                rootLayout.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                updateFullscreenMode()
            }

            override fun onHideCustomView() = hideCustomView()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_CHOOSER_REQUEST) return
        val callback = fileChooserCallback
        fileChooserCallback = null
        val uri = if (resultCode == RESULT_OK) data?.data ?: data?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri else null
        callback?.onReceiveValue(uri?.let { arrayOf(it) })
    }

    private fun hideCustomView() {
        val view = customView ?: return
        val callback = customViewCallback
        customView = null
        customViewCallback = null
        rootLayout.removeView(view)
        updateFullscreenMode()
        callback?.onCustomViewHidden()
    }

    private fun handleNativeAction(action: NativeAction) {
        when (action.name) {
            "cloud-login" -> {
                val provider = app.panda.tv.tvbox.CloudDriveProvider.fromId(action.payload.get("provider")?.asString) ?: return
                cloudLoginDialog?.dismiss()
                cloudLoginDialog = CloudDriveLoginDialog(this, provider) { credential ->
                    checkNotNull(proxyServer) { "网盘服务不可用" }.saveCloudLogin(action.payload, credential)
                }.also { it.show() }
            }
            "fullscreen" -> {
                webFullscreen = action.payload.get("enabled")?.asBoolean ?: false
                updateFullscreenMode()
            }
            "fullscreen-orientation" -> requestNativeFullscreenOrientation()
            "open-url" -> {
                val url = action.payload.get("url")?.asString ?: return
                if (LocalProxyServer.isHttpUrl(url)) {
                    openExternalUrl(url)
                }
            }
            "background-audio" -> handleBackgroundAudio(action)
        }
    }

    private fun handleBackgroundAudio(action: NativeAction) {
        when (action.payload.get("state")?.asString) {
            "playing", "paused" -> {
                backgroundPlaying = action.payload.get("state")?.asString == "playing"
                backgroundSessionActive = true
                // Drive the window-visibility shield from the session, not
                // the playing flag: pause keeps it armed so the renderer
                // stays reachable for notification play (releasing here
                // was the v1.2.20 notification-play bug). Only stopped
                // releases immediately; background-paused releases after
                // a 10-minute grace (see shieldRelease).
                if (::webView.isInitialized) webView.keepMediaAlive = true
                if (backgroundPlaying) {
                    cancelShieldRelease()
                } else {
                    cancelBackgroundResumeRetries()
                    scheduleShieldReleaseIfPausedInBackground()
                }
                backgroundTitle = action.payload.get("title")?.asString?.takeIf { it.isNotBlank() } ?: "PandaTv"
                backgroundCover = action.payload.get("cover")?.asString.orEmpty()
                runCatching {
                    BackgroundAudioService.update(
                        this,
                        backgroundTitle,
                        playing = backgroundPlaying,
                        cover = backgroundCover,
                    )
                }
            }
            "stopped" -> {
                backgroundPlaying = false
                backgroundSessionActive = false
                if (::webView.isInitialized) webView.keepMediaAlive = false
                cancelShieldRelease()
                cancelBackgroundResumeRetries()
                BackgroundAudioService.stop(this)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || notificationPermissionRequested) return
        notificationPermissionRequested = true
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            // Denied permission only hides the notification; background
            // playback still runs via the foreground service.
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST,
            )
        }
    }

    private fun updateFullscreenMode() {
        if (webFullscreen && customView == null && isPhone()) {
            if (!phoneWebFullscreen) {
                phoneWebFullscreen = true
                phoneNativeFullscreen = false
                orientationBeforeFullscreen?.let {
                    requestedOrientation = it
                    orientationBeforeFullscreen = null
                }
                val controller = WindowInsetsControllerCompat(window, window.decorView)
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            return
        }
        if (phoneWebFullscreen) {
            phoneWebFullscreen = false
            phoneNativeFullscreen = false
            orientationBeforeFullscreen?.let {
                requestedOrientation = it
                orientationBeforeFullscreen = null
            }
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val enabled = webFullscreen || customView != null
        val previousOrientation = orientationBeforeFullscreen
        if (enabled == (previousOrientation != null)) return

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enabled) {
            orientationBeforeFullscreen = requestedOrientation
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else if (previousOrientation != null) {
            orientationBeforeFullscreen = null
            requestedOrientation = previousOrientation
            controller.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun requestNativeFullscreenOrientation() {
        if (!phoneWebFullscreen || phoneNativeFullscreen || !webFullscreen || customView != null) return
        phoneNativeFullscreen = true
        orientationBeforeFullscreen = requestedOrientation
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            // No browser installed
        }
    }

    private fun requestInstallApkSync(apk: File): String {
        if (isFinishing || isDestroyed) return "failed"
        val result = AtomicReference("failed")
        val latch = CountDownLatch(1)
        runOnUiThread {
            try {
                result.set(installApkOnMainThread(apk))
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return result.get()
    }

    private fun installApkOnMainThread(apk: File): String {
        if (!apk.isFile) return "failed"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apk
            val opened = try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
            if (opened) return "permission"
            pendingInstallApk = null
        }
        return if (launchSystemInstaller(apk)) "launched" else "failed"
    }

    private fun launchSystemInstaller(apk: File): Boolean = try {
        val uri = FileProvider.getUriForFile(this, "$packageName.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri(apk.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    private fun readWebAsset(relPath: String): ByteArray? = try {
        assets.open("web/$relPath").use { it.readBytes() }
    } catch (_: Exception) {
        null
    }

    private fun readAppVersion(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.2.3"
    } catch (_: Exception) {
        "1.2.3"
    }

    companion object {
        private const val BACK_EXIT_WINDOW_MS = 2000L
        private const val FILE_CHOOSER_REQUEST = 4107
        private const val NOTIFICATION_PERMISSION_REQUEST = 4109
    }
}
