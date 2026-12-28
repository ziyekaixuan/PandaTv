package app.panda.tv.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import androidx.core.content.FileProvider
import app.panda.tv.R
import app.panda.tv.data.TvRelease
import app.panda.tv.data.TvUpdates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.model.Constants
import app.panda.tv.model.Copy
import app.panda.tv.model.LiveRenderMode
import app.panda.tv.model.Rules
import app.panda.tv.model.StateAction
import app.panda.tv.model.TvFontSize
import java.io.File

class SettingsScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val chromeFocusKey = "settings"
    override val showTopBar = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var updateJob: Job? = null
    private val m = Theme.metrics(ctx)
    private val scroll = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        clipChildren = true
        clipToPadding = false
        setBackgroundColor(Theme.INK_950)
    }
    private val outer = FrameLayout(ctx).apply {
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, m.safeV + Theme.dp(ctx, 4), m.pageH, Theme.dp(ctx, 48))
    }
    private val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        val colW = minOf(m.innerW, Theme.dp(ctx, 740))
        layoutParams = FrameLayout.LayoutParams(colW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
    }

    private lateinit var autoNextSwitch: SwitchView
    private lateinit var historySwitch: SwitchView
    private lateinit var skipIntroSwitch: SwitchView
    private lateinit var homeDomesticSwitch: SwitchView
    private lateinit var qualityValueTv: TextView
    private lateinit var speedValueTv: TextView
    private lateinit var liveRenderModeValueTv: TextView
    private lateinit var tvBoxValueTv: TextView
    private lateinit var cloudValueTv: TextView
    private lateinit var firstRow: LinearLayout

    override val view: View get() = scroll

    init {
        Theme.configureScrollView(ctx, scroll)
        outer.addView(col)
        scroll.addView(outer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        buildContent()
    }

    override fun onShown() {
        syncValues()
    }

    override fun onDestroy() { scope.cancel() }

    private fun buildContent() {
        val s = nav.app.userStore.get().settings

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 6)
            }
        }
        head.addView(Theme.label(ctx, Copy.SettingsCopy.TITLE, sp = 26f, color = Theme.PAPER_50, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val backBtn = Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 15, padV = 7, sp = 13.5f, quiet = true).apply {
            setOnClickListener { nav.back() }
        }
        head.addView(backBtn)
        col.addView(head)

        col.addView(sectionLabel("线路与账号"))
        tvBoxValueTv = Theme.label(ctx, "管理", sp = 14f, color = Theme.BAMBOO_400, bold = true)
        firstRow = rowShell("线路与直播", trailing = tvBoxValueTv) { nav.openTvBoxConfig() }
        col.addView(firstRow)
        cloudValueTv = Theme.label(ctx, "未登录", sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell("网盘账号", trailing = cloudValueTv) { nav.openCloudDrives() })

        col.addView(sectionLabel("显示与声音"))
        liveRenderModeValueTv = Theme.label(ctx, s.liveRenderMode.label, sp = 14f, color = Theme.PAPER_70, bold = true)
        val liveRenderModeRow = rowShell("直播渲染方式", trailing = liveRenderModeValueTv) {
            setLiveRenderMode(nav.app.userStore.get().settings.liveRenderMode.next())
        }
        liveRenderModeRow.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    setLiveRenderMode(LiveRenderMode.SURFACE_VIEW)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    setLiveRenderMode(LiveRenderMode.TEXTURE_VIEW)
                    true
                }
                else -> false
            }
        }
        col.addView(liveRenderModeRow)
        col.addView(fontSizeRow(s.fontSize))
        homeDomesticSwitch = SwitchView(ctx, s.homeDomestic)
        col.addView(rowShell("首页仅推荐国产剧集与电影", trailing = homeDomesticSwitch) {
            nav.saveUser({ StateAction.UpdateSettings(homeDomestic = !it.settings.homeDomestic) }) { syncValues() }
        })
        val launchSound = SwitchView(ctx, LaunchIntro.soundEnabled(ctx))
        col.addView(rowShell("启动音效", trailing = launchSound) {
            val enabled = !LaunchIntro.soundEnabled(ctx)
            LaunchIntro.setSoundEnabled(ctx, enabled)
            launchSound.setChecked(enabled)
        })

        col.addView(sectionLabel(Copy.SettingsCopy.PLAYBACK))

        autoNextSwitch = SwitchView(ctx, s.autoNext)
        col.addView(rowShell(Copy.SettingsCopy.AUTO_NEXT, trailing = autoNextSwitch) {
            nav.saveUser({ StateAction.UpdateSettings(autoNext = !it.settings.autoNext) }) { syncValues() }
        })

        skipIntroSwitch = SwitchView(ctx, s.skipIntro)
        col.addView(rowShell(Copy.SettingsCopy.SKIP_INTRO, trailing = skipIntroSwitch) {
            nav.saveUser({ StateAction.UpdateSettings(skipIntro = !it.settings.skipIntro) }) { syncValues() }
        })

        qualityValueTv = Theme.label(ctx, s.quality.label, sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell(Copy.SettingsCopy.QUALITY, trailing = qualityValueTv) {
            nav.saveUser({
                val idx = Constants.QUALITIES.indexOf(it.settings.quality)
                StateAction.UpdateSettings(quality = Constants.QUALITIES[(idx + 1) % Constants.QUALITIES.size])
            }) { syncValues() }
        })

        speedValueTv = Theme.label(ctx, Rules.speedLabel(s.speed), sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell(Copy.SettingsCopy.SPEED, trailing = speedValueTv) {
            nav.saveUser({
                val idx = Constants.SPEEDS.indexOf(it.settings.speed)
                StateAction.UpdateSettings(speed = Constants.SPEEDS[(idx + 1) % Constants.SPEEDS.size])
            }) { syncValues() }
        })

        col.addView(sectionLabel(Copy.SettingsCopy.DATA))
        historySwitch = SwitchView(ctx, s.lanHistory)
        col.addView(rowShell(Copy.Me.SHARING, trailing = historySwitch) {
            if (nav.app.userStore.get().settings.lanHistory) {
                nav.saveUser(StateAction.UpdateSettings(lanHistory = false)) { syncValues() }
            } else nav.confirm(Copy.Me.SYNC_DESCRIPTION, "开启") {
                nav.saveUser(StateAction.UpdateSettings(lanHistory = true)) { syncValues() }
            }
        })
        col.addView(rowShell(Copy.SettingsCopy.CLEAR_HISTORY, trailing = Theme.label(ctx, Copy.Action.CLEAR, sp = 14f, color = Theme.CINNABAR_400, bold = true), danger = true) {
            nav.confirm(Copy.Me.CLEAR_HISTORY_TITLE, Copy.Action.CLEAR, destructive = true) {
                nav.saveUser(StateAction.ClearHistory) { nav.toast(Copy.Toast.CLEARED) }
            }
        })
        col.addView(rowShell(Copy.SettingsCopy.CLEAR_SEARCHES, trailing = Theme.label(ctx, Copy.Action.CLEAR, sp = 14f, color = Theme.CINNABAR_400, bold = true), danger = true) {
            nav.confirm(Copy.SettingsCopy.CLEAR_SEARCHES_TITLE, Copy.Action.CLEAR, destructive = true) {
                nav.saveUser(StateAction.ClearSearches) { nav.toast(Copy.Toast.CLEARED) }
            }
        })

        @Suppress("DEPRECATION")
        val verName = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
            .getOrNull()?.takeIf { it.isNotBlank() }
        col.addView(sectionLabel(Copy.SettingsCopy.ABOUT))
        val versionLabel = verName?.let { Copy.fmt(Copy.App.VERSION, "v" to it) } ?: Copy.App.NAME
        val updateLabel = Theme.label(ctx, Copy.SettingsCopy.CHECK_UPDATE, sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell(versionLabel, trailing = updateLabel) {
            if (updateJob?.isActive != true && verName != null) {
                updateLabel.setText(R.string.update_checking)
                updateJob = scope.launch {
                    try {
                        val release = awaitScreenRequest(scope, 20_000L) { TvUpdates.latest() }
                        if (release == null) {
                            updateLabel.setText(R.string.update_no_release)
                        } else if (TvUpdates.compareVersions(release.version, verName) <= 0) {
                            updateLabel.setText(R.string.update_current)
                        } else {
                            val announcement = ctx.getString(R.string.update_available, release.version)
                            updateLabel.text = announcement
                            if (scroll.isShown) {
                                val action = if (release.asset != null) R.string.update_download else R.string.update_open_release
                                nav.confirm(announcement, ctx.getString(action)) {
                                    if (release.asset != null) downloadUpdate(release, updateLabel) else openRelease(release)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { updateLabel.setText(R.string.update_failed) }
                }
            }
        })

        col.addView(rowShell(Copy.SettingsCopy.OPEN_SOURCE_LICENSES, trailing = documentAction()) {
            nav.openAboutDocument(AboutDocument.LICENSES)
        })
        col.addView(rowShell(Copy.SettingsCopy.THIRD_PARTY_SOURCES, trailing = documentAction()) {
            nav.openAboutDocument(AboutDocument.SOURCES)
        })
        firstRow.post { firstRow.requestFocus() }
    }

    private fun documentAction() = Theme.label(ctx, Copy.SettingsCopy.VIEW_DOCUMENT, sp = 14f, color = Theme.PAPER_70)

    private fun openRelease(release: TvRelease) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.page))) }
        catch (_: ActivityNotFoundException) { nav.toast(ctx.getString(R.string.update_no_browser)) }
    }

    private fun downloadUpdate(release: TvRelease, label: TextView) {
        val asset = release.asset ?: return
        if (updateJob?.isActive == true) return
        label.setText(R.string.update_downloading)
        updateJob = scope.launch {
            try {
                val archive = awaitScreenRequest(scope, 300_000L) {
                    TvUpdates.download(asset, File(ctx.cacheDir, "updates"))
                }
                label.setText(R.string.update_downloaded)
                if (scroll.isShown) {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", archive)
                    ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        clipData = ClipData.newRawUri(archive.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ActivityNotFoundException) {
                offerRelease(release, label, R.string.update_no_installer)
            } catch (_: Exception) {
                offerRelease(release, label, R.string.update_download_failed)
            }
        }
    }

    private fun offerRelease(release: TvRelease, label: TextView, message: Int) {
        label.setText(message)
        if (scroll.isShown) nav.confirm(ctx.getString(message), ctx.getString(R.string.update_open_release)) {
            openRelease(release)
        }
    }

    private fun syncValues() {
        val s = nav.app.userStore.get().settings
        autoNextSwitch.setChecked(s.autoNext)
        historySwitch.setChecked(s.lanHistory)
        skipIntroSwitch.setChecked(s.skipIntro)
        homeDomesticSwitch.setChecked(s.homeDomestic)
        qualityValueTv.text = s.quality.label
        speedValueTv.text = Rules.speedLabel(s.speed)
        liveRenderModeValueTv.text = s.liveRenderMode.label
        tvBoxValueTv.text = "管理"
        val cloudCount = nav.app.tvBox.cloudStore.all().size
        cloudValueTv.text = if (cloudCount > 0) "已登录 $cloudCount 个网盘" else "未登录"
    }

    private fun setLiveRenderMode(mode: LiveRenderMode) {
        if (nav.app.userStore.get().settings.liveRenderMode == mode) return
        nav.saveUser({ StateAction.UpdateSettings(liveRenderMode = mode) }) { syncValues() }
    }

    private fun sectionLabel(title: String): TextView {
        return Theme.label(ctx, title, sp = 13.5f, color = Theme.BAMBOO_400, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 15)
                bottomMargin = Theme.dp(ctx, 9)
            }
        }
    }

    private fun fontSizeRow(size: TvFontSize): LinearLayout {
        val sizes = TvFontSize.entries
        val smaller = sizes.getOrNull(size.ordinal - 1)
        val larger = sizes.getOrNull(size.ordinal + 1)
        val value = Theme.label(ctx, Copy.SettingsCopy.fontSizeLabel(size), sp = 14f, bold = true, maxLines = 1).apply {
            gravity = Gravity.CENTER
            minWidth = Theme.sp(ctx, 90f)
        }
        val arrows = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            val iconSize = Theme.dp(ctx, 22)
            val leftTint = if (smaller != null) Theme.BAMBOO_400 else Theme.PAPER_32
            val rightTint = if (larger != null) Theme.BAMBOO_400 else Theme.PAPER_32
            addView(TvIconView(ctx, TvIcon.CHEVRON_LEFT, leftTint), iconSize, iconSize)
            addView(value)
            addView(TvIconView(ctx, TvIcon.CHEVRON_RIGHT, rightTint), iconSize, iconSize)
        }
        val dots = LinearLayout(ctx).apply {
            val diameter = Theme.dp(ctx, 7)
            val gap = Theme.dp(ctx, 4)
            for (option in sizes) {
                val selected = option == size
                val dot = View(ctx).apply {
                    background = Theme.box(
                        if (selected) Theme.BAMBOO_400 else Color.TRANSPARENT,
                        stroke = if (selected) Color.TRANSPARENT else Theme.PAPER_52,
                        radiusDp = 99,
                        ctx = ctx,
                    )
                }
                addView(dot, LinearLayout.LayoutParams(diameter, diameter).apply {
                    setMargins(gap, 0, gap, 0)
                })
            }
        }
        val control = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
            addView(arrows, LinearLayout.LayoutParams(wrap, wrap))
            addView(dots, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = Theme.dp(ctx, 5) })
        }
        return rowShell(Copy.SettingsCopy.FONT_SIZE, trailing = control, onClick = {
            nav.updateFontSize(larger ?: sizes.first())
        }).apply {
            setOnKeyListener { _, keyCode, event ->
                val target = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> smaller
                    KeyEvent.KEYCODE_DPAD_RIGHT -> larger
                    else -> return@setOnKeyListener false
                }
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    target?.let(nav::updateFontSize)
                }
                true
            }
        }
    }

    private fun rowShell(
        title: String,
        trailing: View,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(Theme.dp(ctx, 18), Theme.dp(ctx, 12), Theme.dp(ctx, 18), Theme.dp(ctx, 12))
            background = Theme.focusBox(
                ctx,
                normalBg = Theme.INK_900,
                focusedBg = Theme.INK_850,
                normalStroke = 0,
                focusedStroke = if (danger) Theme.CINNABAR_400 else Theme.BAMBOO_400,
                radiusDp = 14,
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 8)
            }
            Theme.focusScale(this, 1.012f)
            setOnClickListener { onClick() }
        }
        row.addView(
            Theme.label(ctx, title, sp = 15f, color = Theme.PAPER_100),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = Theme.dp(ctx, 16)
            }
        )
        row.addView(trailing)
        return row
    }
}
