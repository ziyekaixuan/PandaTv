package app.panda.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.WebView

/**
 * WebView that can keep Chromium's media pipeline alive while the activity
 * is backgrounded or the screen is off.
 *
 * Why this exists: when the window hides, the framework propagates
 * GONE/INVISIBLE to the WebView and Chromium pauses media in the page.
 * The JS side spoofs document.hidden and auto-resumes, but on the first
 * backgrounding after autoplay (no user gesture on the video yet) the
 * hidden page's play() is refused by media policy, so no JS watchdog can
 * recover it. After a manual pause/play the media-engagement state lets
 * background playback through, which is why only the first time failed.
 *
 * While [keepMediaAlive] is true (a background-audio session exists,
 * playing or paused from the notification), window visibility and
 * screen-state changes are reported to Chromium as VISIBLE /
 * SCREEN_STATE_ON, so the pause never happens and a later notification
 * play() still runs in a live renderer. Releasing on pause was tried
 * (v1.2.20): the replayed GONE suspended the renderer, and the
 * notification's play() then never executed until the user returned to
 * the app and pressed play there. When the session ends, everything
 * propagates normally again; releasing the flag replays the real
 * visibility so a page hidden while kept alive still gets its GONE.
 * Arming (or [reassertMediaAlive]) while already hidden replays
 * VISIBLE / SCREEN_STATE_ON to wake a renderer that saw reality.
 */
// onScreenStateChanged/SCREEN_STATE_* are API 26+; minSdk is 24. On older
// devices the override is simply never invoked by the framework.
@SuppressLint("NewApi")
class BackgroundWebView(context: Context) : WebView(context) {
    // View.getScreenState() is not public API, so track the real state.
    private var realScreenState: Int = View.SCREEN_STATE_ON

    var keepMediaAlive: Boolean = false
        set(value) {
            if (field == value) {
                if (value) reassertMediaAlive()
                return
            }
            field = value
            if (value) {
                reassertMediaAlive()
            } else {
                // Session over: let Chromium see reality again (the
                // window may already be hidden behind us).
                super.onWindowVisibilityChanged(windowVisibility)
                super.onScreenStateChanged(realScreenState)
            }
        }

    /**
     * Tell Chromium the window is visible and the screen is on, even if
     * it currently is not. Called when the shield arms and before a
     * notification play command is sent into the page, so the renderer
     * is awake enough to execute play(). No-op replays are skipped when
     * reality already matches.
     */
    fun reassertMediaAlive() {
        if (!keepMediaAlive) return
        if (windowVisibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        }
        if (realScreenState != View.SCREEN_STATE_ON) {
            super.onScreenStateChanged(View.SCREEN_STATE_ON)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepMediaAlive && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    override fun onScreenStateChanged(screenState: Int) {
        realScreenState = screenState
        if (keepMediaAlive && screenState != View.SCREEN_STATE_ON) {
            super.onScreenStateChanged(View.SCREEN_STATE_ON)
        } else {
            super.onScreenStateChanged(screenState)
        }
    }
}
