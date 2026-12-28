package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.Copy
import app.panda.tv.model.LiveRenderMode
import app.panda.tv.model.Rules
import app.panda.tv.tvbox.CctvChannels
import app.panda.tv.tvbox.LiveChannel
import app.panda.tv.tvbox.LiveGuide
import app.panda.tv.tvbox.LiveProgramme
import app.panda.tv.tvbox.LiveStreamLine
import app.panda.tv.tvbox.ParsedLivePlaylist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LIVE_STARTUP_TIMEOUT_MS = 15_000L

internal fun liveSubtitle(channel: LiveChannel, lineIndex: Int, sourceId: String?, size: VideoSize? = null): String {
    val line = channel.lines.getOrNull(lineIndex) ?: return ""
    // Imported labels can identify a provider. Only replace bundled quality hints with decoded dimensions.
    val bundled = sourceId == CctvChannels.ID
    val quality = if (bundled && size != null && size.width > 0 && size.height > 0) {
        "${size.width} × ${size.height}"
    } else line.label
    return listOfNotNull(
        channel.group.takeIf { it.isNotBlank() && !bundled },
        quality.takeIf { it.isNotBlank() },
        if (channel.lines.size > 1) "${Copy.Live.LINE} ${lineIndex + 1}/${channel.lines.size}" else null,
    ).joinToString("  ·  ")
}

/**
 * Full-screen live television player with D-pad channel zapping, multi-line failover,
 * behind-live-window recovery and a translucent channel drawer.
 */
@OptIn(UnstableApi::class)
class LivePlayerScreen(
    ctx: Context,
    nav: Navigator,
    private val startChannelId: String? = null,
    private val restored: Bundle? = null,
    private val initialReplay: LiveProgramme? = null,
) : Screen(ctx, nav) {
    override val showTopBar: Boolean = false

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = FrameLayout(ctx).apply {
        setBackgroundColor(Color.BLACK)
        keepScreenOn = true
    }
    private val liveRenderMode = nav.app.userStore.get().settings.liveRenderMode
    private val videoView: View = when (liveRenderMode) {
        LiveRenderMode.SURFACE_VIEW -> SurfaceView(ctx).apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
        LiveRenderMode.TEXTURE_VIEW -> TextureView(ctx).apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
    }
    private val videoShutter = View(ctx).apply { setBackgroundColor(Color.BLACK) }
    private val centerSpinner = ProgressBar(ctx).apply {
        indeterminateTintList = android.content.res.ColorStateList.valueOf(Theme.BAMBOO_400)
    }
    private val topShade = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, m.safeV + Theme.dp(ctx, 4), m.pageH, Theme.dp(ctx, 46))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xF2070908.toInt(), 0xDA070908.toInt(), 0xB0070908.toInt(), Color.TRANSPARENT))
    }
    private val titleTv = Theme.label(ctx, "", sp = 21f, color = Theme.PAPER_100, bold = true, maxLines = 1)
    private val subtitleTv = Theme.label(ctx, "", sp = 13f, color = Theme.PAPER_70, maxLines = 1)
    private val channelBtn = Theme.pillButton(ctx, Copy.Live.CHANNEL_LIST, icon = TvIcon.EPISODES, padH = 14, padV = 7, sp = 13f)
    private val bottomShade = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, Theme.dp(ctx, 44), m.pageH, m.safeV + Theme.dp(ctx, 4))
        background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0xF2070908.toInt(), 0xD0070908.toInt(), 0x96070908.toInt(), Color.TRANSPARENT))
    }
    private val hintTv = Theme.label(ctx, Copy.Live.PLAYER_HINT, sp = 13f, color = Theme.PAPER_70, maxLines = 1)
    private val programmeTv = Theme.label(ctx, sp = 16f, bold = true)
    private val progress = View(ctx).apply { background = Theme.box(Theme.BAMBOO_400, ctx = ctx) }
    private val rail = FrameLayout(ctx).apply {
        background = Theme.box(Theme.FILL_2, ctx = ctx)
        addView(progress, FrameLayout.LayoutParams(1, -1))
        visibility = View.GONE
    }
    private val scheduleBtn = Theme.pillButton(ctx, "节目单", icon = TvIcon.EPISODES, padH = 10, padV = 6)
    private val toLive = Theme.pillButton(ctx, "返回直播", icon = TvIcon.PLAY, padH = 10, padV = 6).apply {
        visibility = View.GONE
        setOnClickListener { closeDrawer(); playChannel(channelIndex, 0) }
    }
    private val osdBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(Theme.dp(ctx, 20), Theme.dp(ctx, 10), Theme.dp(ctx, 20), Theme.dp(ctx, 10))
        background = Theme.box(Theme.GLASS_STRONG, Theme.LINE_2, radiusDp = 999, ctx = ctx)
    }
    private val osdIcon = TvIconView(ctx, TvIcon.PLAY, Theme.BAMBOO_400).apply {
        val size = Theme.dp(ctx, 17)
        layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = Theme.dp(ctx, 8) }
    }
    private val osdTv = Theme.label(ctx, sp = 15f, color = Theme.PAPER_100, bold = true, maxLines = 1)
    private val errorBox = FrameLayout(ctx).apply {
        visibility = View.GONE
        setBackgroundColor(0xE00E0D0B.toInt())
    }
    private val drawerScrim = View(ctx).apply {
        visibility = View.GONE
        setBackgroundColor(0x66000000)
        setOnClickListener { closeDrawer() }
    }
    private val drawerPanel = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setBackgroundColor(Theme.GLASS_STRONG)
        setPadding(Theme.dp(ctx, 22), m.safeV + Theme.dp(ctx, 10), Theme.dp(ctx, 18), m.safeV + Theme.dp(ctx, 10))
        layoutParams = FrameLayout.LayoutParams(Theme.dp(ctx, if (Theme.fontScale(ctx) > 1f) 610 else 530), -1, Gravity.START)
    }
    private val drawerTitle = Theme.label(ctx, Copy.Live.CHANNEL_LIST, sp = 18f, color = Theme.PAPER_100, bold = true)
    private val drawerGroups = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Theme.dp(ctx, 4), Theme.dp(ctx, 10), Theme.dp(ctx, 4), Theme.dp(ctx, 12))
    }
    private val drawerGroupButtons = linkedMapOf<String?, TextView>()
    private var drawerGroup: String? = null
    private var drawerChannels: List<LiveChannel> = emptyList()
    private val drawerGrid = Theme.verticalGrid(ctx).apply {
        setNumColumns(1)
        setVerticalSpacing(Theme.dp(ctx, 5))
        setPadding(0, Theme.dp(ctx, 10), Theme.dp(ctx, 4), Theme.dp(ctx, 12))
        clipToPadding = false
        clipChildren = false
    }

    private var playlist: ParsedLivePlaylist? = null
    private var channels: List<LiveChannel> = emptyList()
    private var channelIndex = -1
    private var lineIndex = 0
    private var attemptedLines = 0
    private var playRequested = true
    private var destroyed = false
    private var screenShown = false
    private var drawerOpen = false
    private var overlayVisible = true
    private var playbackGeneration = 0L
    private var activeMediaId: String? = null
    private var recoveredLiveWindow = false
    private var sourceStarted = false
    private var watchJob: Job? = null
    private var exoPlayer: ExoPlayer? = null
    private var osdJob: Job? = null
    private var idleJob: Job? = null
    private var loadJob: Job? = null
    private val picture = PictureControl(root, videoView, "live")
    private var guide: ProgrammePanel? = null
    private var programmeJob: Job? = null
    private var replayJob: Job? = null
    private var replay: LiveProgramme? = null
    private var replayLines: List<LiveStreamLine> = emptyList()
    private var schedule: List<LiveProgramme> = emptyList()
    private var resumeReplayMs = 0L
    private val sourceId = restored?.getString("sourceId") ?: nav.app.tvBox.liveStore.get().activeSourceId

    override val view: View get() = root

    init {
        buildLayout()
        buildPlayer()
        startPlaylistLoad()
    }

    private fun startPlaylistLoad() {
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val loaded = nav.app.tvBox.loadLivePlaylist(sourceId)
                if (destroyed) return@launch
                if (loaded == null || loaded.channels.isEmpty()) {
                    showError(Copy.Live.SOURCE_UNAVAILABLE)
                    return@launch
                }
                playlist = loaded
                channels = loaded.channels
                errorBox.visibility = View.GONE
                val wantedChannel = startChannelId ?: restored?.getString("channelId")
                val index = channels.indexOfFirst { it.id == wantedChannel }.takeIf { it >= 0 }
                    ?: channels.indexOfFirst { it.id == nav.app.tvBox.liveStore.get().lastChannelId }.takeIf { it >= 0 }
                    ?: 0
                buildDrawer(loaded)
                val programme = initialReplay ?: restored?.getString("programmeTitle")?.let { title ->
                    LiveProgramme(title, restored.getLong("start"), restored.getLong("end"), restored.getString("column"))
                }
                if (programme != null && channels[index].id == wantedChannel) {
                    playReplay(index, programme, restored?.getLong("position") ?: 0L)
                } else playChannel(index, 0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!destroyed) showError(Copy.Live.SOURCE_UNAVAILABLE)
            }
        }
    }

    override fun saveRoute(): Bundle = super.saveRoute().apply {
        putString("page", "liveplayer")
        putString("channelId", currentChannel()?.id)
        putString("sourceId", sourceId)
        replay?.let {
            putString("programmeTitle", it.title)
            putString("column", it.column)
            putLong("start", it.start)
            putLong("end", it.end)
            putLong("position", if (activeMediaId == null) resumeReplayMs else exoPlayer?.currentPosition ?: resumeReplayMs)
        }
    }

    override fun onShown() {
        screenShown = true
        updateProgramme()
        exoPlayer?.let { player ->
            if (playRequested && activeMediaId != null) player.play()
            watchPlayback(player)
        }
    }

    override fun onHidden() {
        screenShown = false
        programmeJob?.cancel()
        watchJob?.cancel()
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        destroyed = true
        playbackGeneration++
        loadJob?.cancel()
        osdJob?.cancel()
        idleJob?.cancel()
        exoPlayer?.let { player ->
            player.release()
        }
        exoPlayer = null
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        guide?.let { it.close(); return true }
        if (picture.isOpen) { picture.close(); return true }
        if (drawerOpen) {
            closeDrawer()
            return true
        }
        if (replay != null) playChannel(channelIndex, 0) else nav.back()
        return true
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        guide?.let { return it.key(event) }
        if (picture.isOpen) return false
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.keyCode == KeyEvent.KEYCODE_GUIDE) {
            if (event.repeatCount == 0) openGuide()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.repeatCount == 0) {
                if (errorBox.isShown) toggleDrawer() else openPicture()
            }
            return true
        }
        if (drawerOpen && drawerGrid.hasFocus() && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            drawerGroupButtons[drawerGroup]?.requestFocus()
            return true
        }
        if (drawerOpen) return false
        if (replay != null && !errorBox.isShown) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { seekReplay(-10_000); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekReplay(10_000); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount == 0) setPlaying(!playRequested)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { openDrawer(); return true }
            }
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                zap(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                zap(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                switchLine(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                switchLine(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (errorBox.visibility == View.VISIBLE) return false
                if (event.repeatCount == 0) openDrawer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount == 0) setPlaying(!playRequested)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                setPlaying(true)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                setPlaying(false)
                return true
            }
        }
        return false
    }

    private fun buildLayout() {
        root.addView(videoView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(videoShutter, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(centerSpinner, FrameLayout.LayoutParams(Theme.dp(ctx, 46), Theme.dp(ctx, 46), Gravity.CENTER))

        osdBox.addView(osdIcon)
        osdBox.addView(osdTv)
        root.addView(osdBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = m.safeV + Theme.dp(ctx, 58)
        })

        topShade.addView(Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 15, padV = 7, sp = 13.5f).apply {
            isFocusable = false
            background = Theme.focusBox(ctx, Theme.GLASS_STRONG, Theme.FILL_2, Theme.LINE_2, Theme.BAMBOO_400, radiusDp = 999)
            setOnClickListener { onBackPressed() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 18)
            }
        })
        val heading = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        heading.addView(titleTv)
        heading.addView(subtitleTv.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 2)
            }
        })
        topShade.addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        channelBtn.isFocusable = false
        channelBtn.setOnClickListener { toggleDrawer() }
        topShade.addView(channelBtn)
        root.addView(topShade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        bottomShade.addView(programmeTv)
        bottomShade.addView(rail, LinearLayout.LayoutParams(-1, Theme.dp(ctx, 3)).apply {
            topMargin = Theme.dp(ctx, 8)
            bottomMargin = Theme.dp(ctx, 10)
        })
        bottomShade.addView(hintTv)
        root.addView(bottomShade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        val drawerHeader = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        drawerHeader.addView(drawerTitle, LinearLayout.LayoutParams(0, -2, 1f))
        val pictureBtn = Theme.pillButton(ctx, "画面比例", icon = TvIcon.ASPECT, padH = 10, padV = 6).apply {
            setOnClickListener { openPicture() }
        }
        scheduleBtn.setOnClickListener { openGuide() }
        for (button in listOf(toLive, scheduleBtn, pictureBtn)) {
            button.setOnKeyListener { _, code, event ->
                event.action == KeyEvent.ACTION_DOWN && when (code) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> drawerGrid.requestFocus()
                    KeyEvent.KEYCODE_DPAD_UP -> true
                    else -> false
                }
            }
            drawerHeader.addView(button, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = Theme.dp(ctx, 6) })
        }
        drawerPanel.addView(drawerHeader)
        val drawerBody = LinearLayout(ctx)
        drawerBody.addView(ScrollView(ctx).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            addView(drawerGroups)
        }, LinearLayout.LayoutParams(Theme.dp(ctx, 140), -1).apply { rightMargin = Theme.dp(ctx, 12) })
        drawerBody.addView(drawerGrid, LinearLayout.LayoutParams(0, -1, 1f))
        drawerPanel.addView(drawerBody, LinearLayout.LayoutParams(-1, 0, 1f))
        drawerPanel.addView(Theme.label(ctx, Copy.Live.DRAWER_HINT, sp = 11f, color = Theme.PAPER_52))
        drawerGrid.setOnKeyInterceptListener { event ->
            event.action == KeyEvent.ACTION_DOWN && when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { openGuide(); true }
                KeyEvent.KEYCODE_DPAD_UP -> drawerGrid.selectedPosition <= 0 && (toLive.takeIf { it.isShown } ?: scheduleBtn.takeIf { it.isShown } ?: pictureBtn).requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> drawerGrid.selectedPosition >= drawerChannels.lastIndex
                else -> false
            }
        }
        root.addView(errorBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(drawerScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(drawerPanel)
    }

    private fun buildPlayer() {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_000, 20_000, 1_000, 2_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val player = ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true))
            .setLoadControl(loadControl)
            .experimentalSetDynamicSchedulingEnabled(true)
            .build()
        attachVideoOutput(player)
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                picture.update(videoSize)
                if (sourceStarted && isActiveLine(player)) updateLiveSubtitle(videoSize)
            }

            override fun onRenderedFirstFrame() {
                if (!isActiveLine(player)) return
                currentChannel()?.let { nav.app.tvBox.rememberChannel(it.id) }
                sourceStarted = true
                updateLiveSubtitle(player.videoSize)
                videoShutter.visibility = View.GONE
                centerSpinner.visibility = View.GONE
                showOverlay()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isActiveLine(player)) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> centerSpinner.visibility = View.VISIBLE
                    Player.STATE_READY -> centerSpinner.visibility = View.GONE
                    Player.STATE_ENDED -> if (replay != null) playChannel(channelIndex, 0) else failLine(player)
                    else -> Unit
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) scheduleIdleHide()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (isActiveLine(player)) handlePlaybackError(player, error)
            }
        })
        exoPlayer = player
    }

    private fun attachVideoOutput(player: ExoPlayer) {
        when (liveRenderMode) {
            LiveRenderMode.SURFACE_VIEW -> player.setVideoSurfaceView(videoView as SurfaceView)
            LiveRenderMode.TEXTURE_VIEW -> player.setVideoTextureView(videoView as TextureView)
        }
    }

    private fun currentChannel(): LiveChannel? = channels.getOrNull(channelIndex)

    private fun playChannel(index: Int, line: Int) {
        val channel = channels.getOrNull(index) ?: return
        if (channel.lines.isEmpty()) return
        replayJob?.cancel()
        replayLines = emptyList()
        replay = null
        resumeReplayMs = 0
        picture.selectChannel("live:$sourceId:${channel.id}")
        toLive.visibility = View.GONE
        hintTv.text = if (channel.lines.size > 1) Copy.Live.PLAYER_HINT else Copy.Live.SINGLE_LINE_HINT
        channelIndex = index
        playRequested = true
        lineIndex = line.coerceIn(0, channel.lines.size - 1)
        attemptedLines = 0
        titleTv.text = channel.name
        schedule = emptyList()
        updateProgramme()
        exoPlayer?.let(::startLine)
        if (drawerOpen) filterDrawer(drawerGroup?.takeIf { channel.group == it })
    }

    private fun playReplay(index: Int, programme: LiveProgramme, positionMs: Long = 0L) {
        val channel = channels.getOrNull(index) ?: return
        replayJob?.cancel()
        programmeJob?.cancel()
        watchJob?.cancel()
        activeMediaId = null
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        channelIndex = index
        picture.selectChannel("live:$sourceId:${channel.id}")
        replay = programme
        replayLines = emptyList()
        resumeReplayMs = positionMs
        playRequested = true
        lineIndex = 0
        attemptedLines = 0
        titleTv.text = programme.title
        subtitleTv.text = listOf("回放", channel.name, LiveGuide.time(programme.start, "MM/dd HH:mm")).joinToString("  ·  ")
        hintTv.text = "左右快进快退   确认播放或暂停   上下选台   返回看直播"
        toLive.visibility = View.VISIBLE
        errorBox.visibility = View.GONE
        videoShutter.visibility = View.VISIBLE
        centerSpinner.visibility = View.VISIBLE
        showOverlay()
        replayJob = scope.launch {
            replayLines = withContext(Dispatchers.IO) { runCatching { LiveGuide.replay(channel, programme) }.getOrDefault(emptyList()) }
            if (replayLines.isEmpty()) showError("回放暂不可用") else exoPlayer?.let(::startLine)
        }
    }

    private fun updateProgramme() {
        programmeJob?.cancel()
        val channel = currentChannel() ?: return
        if (!screenShown || replay != null || !LiveGuide.available(channel)) return
        programmeJob = scope.launch {
            delay(220)
            while (true) {
                schedule = withContext(Dispatchers.IO) { runCatching { LiveGuide.currentSchedule(channel, LiveGuide.now()) }.getOrDefault(emptyList()) }
                if (overlayVisible) updateRail()
                delay(30_000)
            }
        }
    }

    private fun updateRail() {
        val player = exoPlayer ?: return
        val now = LiveGuide.now()
        val live = schedule.firstOrNull { it.playing(now) }
        val fraction = when {
            replay != null && player.duration > 0 -> {
                programmeTv.text = listOf(player.currentPosition, player.duration).joinToString(" / ") { Rules.clock(it / 1000.0) }
                player.currentPosition.toDouble() / player.duration
            }
            replay == null && live != null -> {
                programmeTv.text = listOf(live.timeRange(), live.title).joinToString("    ")
                (now - live.start).toDouble() / (live.end - live.start)
            }
            else -> null
        }
        rail.visibility = if (fraction == null) View.GONE else View.VISIBLE
        programmeTv.visibility = rail.visibility
        if (fraction != null) progress.layoutParams = FrameLayout.LayoutParams((m.innerW * fraction.coerceIn(0.0, 1.0)).toInt(), -1)
    }

    private fun seekReplay(offset: Long) {
        val player = exoPlayer ?: return
        if (player.duration > 0 && player.isCurrentMediaItemSeekable) {
            player.seekTo((player.currentPosition + offset).coerceIn(0L, player.duration))
            watchPlayback(player)
        }
        showOverlay()
    }

    private fun openGuide() {
        val channel = if (drawerOpen) drawerChannels.getOrNull(drawerGrid.selectedPosition) else currentChannel()
        if (channel == null || guide != null) return
        if (!LiveGuide.available(channel)) { nav.toast("暂无节目单"); return }
        val index = channels.indexOfFirst { it.id == channel.id }
        val inDrawer = drawerOpen
        if (inDrawer) drawerPanel.visibility = View.GONE
        setOverlayVisible(false)
        osdBox.visibility = View.GONE
        guide = ProgrammePanel(root, scope, channel, dismiss = {
            guide = null
            if (inDrawer) {
                drawerPanel.visibility = View.VISIBLE
                drawerGrid.requestFocus()
            } else showOverlay()
        }, play = { programme ->
            closeDrawer()
            if (programme == null) playChannel(index, 0) else playReplay(index, programme)
        }).also { it.show() }
    }

    private fun updateLiveSubtitle(size: VideoSize? = null) {
        if (replay != null) return
        val channel = currentChannel() ?: return
        subtitleTv.text = liveSubtitle(channel, lineIndex, sourceId, size)
    }

    private fun startLine(player: ExoPlayer) {
        val channel = currentChannel() ?: return
        val lines = if (replay != null) replayLines else channel.lines
        activeMediaId = null
        recoveredLiveWindow = false
        sourceStarted = false
        videoShutter.visibility = View.VISIBLE
        centerSpinner.visibility = View.VISIBLE
        errorBox.visibility = View.GONE

        while (attemptedLines < lines.size) {
            val line = lines[lineIndex]
            val mediaId = "${channel.id}:$lineIndex:${++playbackGeneration}"
            attemptedLines++
            val source = try {
                liveMediaSource(line, mediaId)
            } catch (_: RuntimeException) {
                lineIndex = (lineIndex + 1) % lines.size
                continue
            }
            updateLiveSubtitle()
            activeMediaId = mediaId
            if (replay != null) player.setMediaSource(source, resumeReplayMs) else player.setMediaSource(source)
            player.prepare()
            player.playWhenReady = playRequested && screenShown
            watchPlayback(player)
            showOverlay()
            return
        }
        watchJob?.cancel()
        player.stop()
        showError(if (replay != null) "回放暂不可用" else Copy.Live.SOURCE_UNAVAILABLE)
    }

    private fun isActiveLine(player: ExoPlayer): Boolean =
        !destroyed && activeMediaId?.let { it == player.currentMediaItem?.mediaId } == true

    private fun watchPlayback(player: ExoPlayer) {
        watchJob?.cancel()
        val mediaId = activeMediaId ?: return
        if (!screenShown || !playRequested) return
        watchJob = scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            var progress = PlaybackProgressSample(player.currentPosition, startedAt)
            var started = sourceStarted
            while (true) {
                delay(1_000)
                if (activeMediaId != mediaId || !isActiveLine(player) || !player.playWhenReady) return@launch
                if (overlayVisible) updateRail()
                val now = SystemClock.elapsedRealtime()
                if (player.isPlaying) {
                    val previous = progress
                    progress = PlaybackProgressPolicy.observe(player.currentPosition, now, progress)
                    if (progress.positionMs > previous.positionMs) sourceStarted = true
                }
                if (sourceStarted && !started) {
                    started = true
                    progress = PlaybackProgressSample(player.currentPosition, now)
                }
                val timedOut = if (started) PlaybackProgressPolicy.isStalled(now, progress)
                    else now - startedAt >= LIVE_STARTUP_TIMEOUT_MS
                if (timedOut) {
                    failLine(player)
                    return@launch
                }
            }
        }
    }

    private fun handlePlaybackError(player: ExoPlayer, error: PlaybackException) {
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && !recoveredLiveWindow) {
            recoveredLiveWindow = true
            player.seekToDefaultPosition()
            player.prepare()
            return
        }
        failLine(player)
    }

    private fun failLine(player: ExoPlayer) {
        if (!isActiveLine(player)) return
        if (replay != null) resumeReplayMs = player.currentPosition.coerceAtLeast(0L)
        val channel = currentChannel() ?: return
        val total = if (replay == null) channel.lines.size else replayLines.size
        lineIndex = (lineIndex + 1) % total
        startLine(player)
    }

    private fun showError(message: String) {
        picture.close()
        centerSpinner.visibility = View.GONE
        videoShutter.visibility = View.VISIBLE
        errorBox.removeAllViews()
        val box = Theme.emptyOrErrorBox(ctx, message, Copy.Action.RETRY, focusRetry = !drawerOpen && guide == null) {
            val programme = replay
            if (programme != null) playReplay(channelIndex, programme, resumeReplayMs)
            else if (channels.isEmpty()) {
                errorBox.visibility = View.GONE
                startPlaylistLoad()
            } else {
                lineIndex = 0
                attemptedLines = 0
                errorBox.visibility = View.GONE
                exoPlayer?.let(::startLine)
            }
        }
        box.addView(Theme.label(ctx, if (replay == null) Copy.Live.ERROR_HINT else "按返回键观看直播", sp = 13f, color = Theme.PAPER_70, maxLines = 2).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Theme.dp(ctx, 12)
            }
        })
        errorBox.addView(box)
        errorBox.visibility = View.VISIBLE
    }

    private fun setPlaying(value: Boolean) {
        val player = exoPlayer ?: return
        playRequested = value
        if (playRequested && activeMediaId != null && screenShown) player.play() else player.pause()
        watchPlayback(player)
        showOverlay()
        showOsd(if (playRequested) Copy.Player.PLAY else Copy.Player.PAUSE)
    }

    private fun zap(delta: Int) {
        if (channels.isEmpty()) return
        val next = (channelIndex + delta + channels.size) % channels.size
        playChannel(next, 0)
        showOverlay()
    }

    private fun switchLine(delta: Int) {
        val channel = currentChannel() ?: return
        if (replay != null || channel.lines.size <= 1) return
        lineIndex = (lineIndex + delta + channel.lines.size) % channel.lines.size
        attemptedLines = 0
        exoPlayer?.let(::startLine)
    }

    private fun buildDrawer(loaded: ParsedLivePlaylist) {
        drawerGroups.removeAllViews()
        drawerGroupButtons.clear()
        for (name in listOf<String?>(null) + loaded.groups.filter { it.channels.isNotEmpty() }.map { it.name }) {
            val button = Theme.navPill(ctx, name ?: Copy.Live.ALL_GROUPS).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 1
                setOnFocusChangeListener { _, focused -> if (focused) filterDrawer(name) }
                setOnClickListener { filterDrawer(name); drawerGrid.requestFocus() }
                setOnKeyListener { _, key, event ->
                    event.action == KeyEvent.ACTION_DOWN && when (key) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { drawerGrid.requestFocus(); true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> true
                        KeyEvent.KEYCODE_DPAD_UP -> name == null
                        else -> false
                    }
                }
            }
            drawerGroupButtons[name] = button
            drawerGroups.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Theme.dp(ctx, 5) })
        }
        filterDrawer(null)
    }

    private fun filterDrawer(group: String?) {
        drawerGroup = group
        drawerGroupButtons.forEach { (name, button) -> button.isSelected = group == name }
        drawerChannels = if (group == null) channels else channels.filter { it.group == group }
        drawerGrid.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = drawerChannels.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
                object : RecyclerView.ViewHolder(drawerRow()) {}
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val channel = drawerChannels[position]
                val row = holder.itemView as TextView
                row.text = channel.name
                row.isSelected = channel.id == currentChannel()?.id
                row.setOnClickListener {
                    closeDrawer()
                    playChannel(channels.indexOfFirst { it.id == channel.id }, 0)
                }
            }
        }
        drawerGrid.selectedPosition = drawerChannels.indexOfFirst { it.id == currentChannel()?.id }.coerceAtLeast(0)
    }

    private fun drawerRow(): TextView = TextView(ctx).apply {
        Theme.applyTypeface(this)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.textPx(ctx, 14f))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 11), Theme.dp(ctx, 14), Theme.dp(ctx, 11))
        background = Theme.focusBox(ctx, Theme.INK_900, Theme.FILL_2, Theme.LINE, Theme.BAMBOO_400, radiusDp = 10)
        setTextColor(
            android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(Theme.PAPER_50, Theme.BAMBOO_400, Theme.PAPER_100),
            )
        )
        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun toggleDrawer() {
        if (drawerOpen) closeDrawer() else openDrawer()
    }

    private fun openPicture() {
        closeDrawer()
        setOverlayVisible(false)
        osdBox.visibility = View.GONE
        picture.open { showOverlay() }
    }

    private fun openDrawer() {
        if (playlist == null) return
        setOverlayVisible(false)
        osdBox.visibility = View.GONE
        drawerOpen = true
        errorBox.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        drawerTitle.text = Copy.Live.CHANNEL_LIST
        filterDrawer(drawerGroup?.takeIf { currentChannel()?.group == it })
        drawerScrim.visibility = View.VISIBLE
        drawerPanel.visibility = View.VISIBLE
        Theme.revealPanel(drawerPanel, -16)
        drawerGrid.requestFocus()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        drawerPanel.animate().cancel()
        drawerScrim.visibility = View.GONE
        drawerPanel.visibility = View.GONE
        drawerPanel.alpha = 1f
        drawerPanel.translationX = 0f
        errorBox.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (errorBox.visibility == View.VISIBLE) errorBox.requestFocus()
        setOverlayVisible(true)
    }

    private fun showOverlay() {
        if (drawerOpen || picture.isOpen || guide != null) return
        setOverlayVisible(true)
    }

    private fun setOverlayVisible(value: Boolean) {
        val entering = value && !overlayVisible
        overlayVisible = value
        val vis = if (value) View.VISIBLE else View.GONE
        topShade.visibility = vis
        bottomShade.visibility = vis
        if (value) {
            updateRail()
            if (entering) {
                Theme.reveal(topShade, -Theme.dp(ctx, 4))
                Theme.reveal(bottomShade, Theme.dp(ctx, 4))
            }
            scheduleIdleHide()
        } else {
            idleJob?.cancel()
        }
    }

    private fun scheduleIdleHide() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(4_500L)
            if (!destroyed && overlayVisible && !drawerOpen && errorBox.visibility != View.VISIBLE &&
                playRequested && exoPlayer?.playbackState != Player.STATE_IDLE
            ) {
                setOverlayVisible(false)
            }
        }
    }

    private fun showOsd(text: String) {
        if (destroyed) return
        osdIcon.setIcon(if (playRequested) TvIcon.PLAY else TvIcon.PAUSE)
        osdTv.text = text
        osdBox.visibility = View.VISIBLE
        osdJob?.cancel()
        osdJob = scope.launch {
            delay(2_200L)
            if (!destroyed) osdBox.visibility = View.GONE
        }
    }
}
