package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.Copy
import app.panda.tv.tvbox.CctvChannels
import app.panda.tv.tvbox.LiveChannel
import app.panda.tv.tvbox.LiveGuide
import app.panda.tv.tvbox.LiveProgramme
import app.panda.tv.tvbox.LiveSourceEntry
import app.panda.tv.tvbox.LiveStreamLine
import app.panda.tv.tvbox.ParsedLivePlaylist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
internal fun liveMediaSource(line: LiveStreamLine, id: String): androidx.media3.exoplayer.source.MediaSource {
    val headers = line.headers.toMutableMap()
    if (line.referer.isNotBlank()) headers["Referer"] = line.referer
    val factory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(10_000)
        .setReadTimeoutMs(20_000)
        .setUserAgent(line.userAgent.ifBlank { "Mozilla/5.0 (Linux; Android 11; TV) PandaTV/1.0" })
        .setDefaultRequestProperties(headers)
    val item = MediaItem.Builder().setUri(line.url).setMediaId(id)
    if (line.forceHls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
    return DefaultMediaSourceFactory(factory).createMediaSource(item.build())
}

/** A single muted preview follows the focused station, with the same artwork fades as Home. */
@OptIn(UnstableApi::class)
class LiveScreen(ctx: Context, nav: Navigator, restored: Bundle? = null) : Screen(ctx, nav) {
    override val activeTab = "live"
    private val m = Theme.metrics(ctx)
    private val large = Theme.fontScale(ctx) > 1f
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = FrameLayout(ctx).apply { setBackgroundColor(Theme.INK_950) }
    override val view: View get() = root
    private val content = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.INVISIBLE
        setPadding(0, 0, 0, m.safeV)
    }
    private val video = TextureView(ctx).apply { alpha = 0f }
    private val station = Theme.label(ctx, sp = 15f, color = Theme.BAMBOO_300, bold = true)
    private val title = Theme.label(ctx, sp = if (large) 22f else 30f, color = Theme.PAPER_50, bold = true, maxLines = 2)
    private val schedule = Theme.label(ctx, sp = 14f, color = Theme.PAPER_100)
    private val track = View(ctx).apply { background = Theme.box(Theme.BAMBOO_400, ctx = ctx) }
    private val progress = FrameLayout(ctx).apply {
        background = Theme.box(Theme.FILL_2, ctx = ctx)
        addView(track, FrameLayout.LayoutParams(1, -1))
    }
    private val next = Theme.label(ctx, sp = 13f, color = Theme.PAPER_70)
    private val watch = Theme.pillButton(ctx, "观看直播", primary = true, icon = TvIcon.PLAY, sp = 14f)
    private val guide = Theme.pillButton(ctx, "节目单", icon = TvIcon.EPISODES, sp = 14f)
    private val groups = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
    private val tabs = linkedMapOf<String?, TextView>()
    private val row = Theme.horizontalGrid(ctx).apply { setHorizontalSpacing(m.gridGapH) }
    private val groupFocus = mutableMapOf<String?, String>()
    private val loading = Theme.label(ctx, Copy.Live.LOADING, 15f, Theme.PAPER_70)
    private val retry = Theme.pillButton(ctx, Copy.Action.RETRY).apply {
        visibility = View.GONE
        setOnClickListener { load(nav.app.tvBox.liveStore.get().activeSource(), retry = true) }
    }
    private var source: LiveSourceEntry? = null
    private var playlist: ParsedLivePlaylist? = null
    private var selectedGroup = restored?.getString("group")
    private var channels = emptyList<LiveChannel>()
    private var selected: LiveChannel? = null
    private var shown = false
    private var unsubscribe: (() -> Unit)? = null
    private var loadJob: Job? = null
    private var programmeJob: Job? = null
    private var panel: ProgrammePanel? = null
    private var preview: ExoPlayer? = null
    private var previewJob: Job? = null
    private var previewLine = 0
    private var offAir = false

    init {
        restored?.getString("channelId")?.let { groupFocus[selectedGroup] = it }
        content.addView(buildHero(), LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(HorizontalScrollView(ctx).apply {
            isFocusable = false
            isHorizontalScrollBarEnabled = false
            addView(groups)
        }, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = m.pageH; rightMargin = m.pageH })
        content.addView(Theme.framedHorizontalRow(ctx, row, Theme.dp(ctx, if (large) 110 else 104), Theme.dp(ctx, 10), Theme.dp(ctx, 6)))
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        root.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(loading)
            addView(retry, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Theme.dp(ctx, 12) })
        }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        watch.setOnClickListener { selected?.let { nav.openLivePlayer(it.id) } }
        guide.setOnClickListener { openGuide() }
    }

    private fun buildHero(): View {
        val hero = FrameLayout(ctx)
        val width = (m.screenW * 0.6f).toInt()
        hero.addView(video, FrameLayout.LayoutParams(width, width * 9 / 16, Gravity.END or Gravity.CENTER_VERTICAL))
        fun fade(orientation: GradientDrawable.Orientation, colors: IntArray, height: Int, gravity: Int) {
            hero.addView(View(ctx).apply { background = GradientDrawable(orientation, colors) }, FrameLayout.LayoutParams(-1, height, gravity))
        }
        fade(GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Theme.INK_950, Theme.INK_950, Theme.INK_950, 0xDF0E0D0B.toInt(), 0x240E0D0B, Color.TRANSPARENT, Color.TRANSPARENT), -1, Gravity.TOP)
        fade(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Theme.INK_950, Color.TRANSPARENT), Theme.dp(ctx, 45), Gravity.TOP)
        fade(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Theme.INK_950, Color.TRANSPARENT), Theme.dp(ctx, 85), Gravity.BOTTOM)
        val details = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(m.pageH, 0, 0, Theme.dp(ctx, 6))
        }
        fun add(view: View, top: Int) {
            details.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Theme.dp(ctx, top) })
        }
        add(station, 0)
        add(title, if (large) 3 else 6)
        add(schedule, if (large) 4 else 8)
        details.addView(progress, LinearLayout.LayoutParams(Theme.dp(ctx, 220), Theme.dp(ctx, 3)).apply { topMargin = Theme.dp(ctx, 8) })
        add(next, 8)
        add(LinearLayout(ctx).apply {
            clipChildren = false
            gravity = Gravity.CENTER_VERTICAL
            addView(watch)
            addView(guide, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = Theme.dp(ctx, 12) })
        }, if (large) 12 else 16)
        hero.addView(details, FrameLayout.LayoutParams((m.screenW * 0.53f).toInt(), -2, Gravity.CENTER_VERTICAL))
        return hero
    }

    override fun saveRoute(): Bundle = super.saveRoute().apply {
        putString("page", "live")
        putString("sourceId", source?.id)
        putString("group", selectedGroup)
        putString("channelId", selected?.id)
    }

    override fun onShown() {
        if (shown) return
        shown = true
        val store = nav.app.tvBox.liveStore
        unsubscribe = store.subscribe {
            scope.launch {
                val active = store.get().activeSource()
                if (shown && source != active && (loadJob?.isActive != true || active?.id != source?.id)) load(active)
            }
        }
        val active = store.get().activeSource()
        if (active != source || playlist == null) load(active) else selected?.let { select(it, force = true) }
    }

    override fun onHidden() {
        shown = false
        unsubscribe?.invoke()
        unsubscribe = null
        loadJob?.cancel()
        programmeJob?.cancel()
        stopPreview()
    }

    override fun onDestroy() {
        onHidden()
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        panel?.let { it.close(); return true }
        return false
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        panel?.let { return it.key(event) }
        if (event.action != KeyEvent.ACTION_DOWN || !content.hasFocus()) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_MENU -> { if (event.repeatCount == 0) openGuide(); true }
            KeyEvent.KEYCODE_DPAD_UP -> when {
                row.hasFocus() -> tabs[selectedGroup]?.requestFocus() == true
                groups.hasFocus() -> watch.requestFocus()
                else -> { nav.focusTopBar(); true }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> when {
                row.hasFocus() -> true
                groups.hasFocus() -> row.requestFocus()
                else -> tabs[selectedGroup]?.requestFocus() == true
            }
            else -> false
        }
    }

    fun focusGuide(): Boolean = if (retry.isShown) retry.requestFocus() else watch.requestFocus()

    private fun load(active: LiveSourceEntry?, retry: Boolean = false) {
        panel?.close()
        loadJob?.cancel()
        programmeJob?.cancel()
        stopPreview()
        if (source != null && source?.id != active?.id) {
            groupFocus.clear()
            selectedGroup = null
        }
        source = active
        selected = null
        playlist = null
        content.visibility = View.INVISIBLE
        this.retry.visibility = View.GONE
        loading.visibility = View.VISIBLE
        loading.text = Copy.Live.LOADING
        loadJob = scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    if (retry && active != null) nav.app.tvBox.refreshLiveSourceBlocking(active.id)
                    else nav.app.tvBox.loadLivePlaylistBlocking(active?.id)
                }.getOrNull()
            }
            if (loaded == null || loaded.channels.isEmpty()) {
                loading.text = Copy.Live.SOURCE_UNAVAILABLE
                this@LiveScreen.retry.visibility = View.VISIBLE
                this@LiveScreen.retry.requestFocus()
                return@launch
            }
            source = nav.app.tvBox.liveStore.get().activeSource()
            playlist = loaded
            loading.visibility = View.GONE
            if (loaded.groups.none { it.name == selectedGroup }) selectedGroup = null
            groups.removeAllViews()
            tabs.clear()
            val names = listOf(null) + loaded.groups.map { it.name }
            for (name in names) {
                val tab = Theme.navPill(ctx, name ?: Copy.Live.ALL_GROUPS).apply {
                    isSelected = name == selectedGroup
                    maxWidth = Theme.dp(ctx, 190)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setOnFocusChangeListener { _, focused -> if (focused && name != selectedGroup) showGroup(name) }
                    setOnClickListener { if (name != selectedGroup) showGroup(name); row.requestFocus() }
                }
                groups.addView(tab, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = Theme.dp(ctx, 6) })
                tabs[name] = tab
            }
            showGroup(selectedGroup)
            content.visibility = View.VISIBLE
            watch.post { if (shown && !content.hasFocus()) watch.requestFocus() }
        }
    }

    private fun showGroup(group: String?) {
        selectedGroup = group
        tabs.forEach { (name, button) -> button.isSelected = name == group }
        val loaded = playlist ?: return
        channels = if (group == null) loaded.channels else loaded.groups.first { it.name == group }.channels
        val wanted = groupFocus[group] ?: nav.app.tvBox.liveStore.get().lastChannelId
        val index = channels.indexOfFirst { it.id == wanted }.coerceAtLeast(0)
        row.adapter = ChannelAdapter(channels)
        row.selectedPosition = index
        select(channels[index])
    }

    private fun select(channel: LiveChannel, force: Boolean = false) {
        if (!shown || (!force && channel == selected)) return
        selected = channel
        groupFocus[selectedGroup] = channel.id
        guide.visibility = if (LiveGuide.available(channel)) View.VISIBLE else View.GONE
        for (i in 0 until row.childCount) {
            val card = row.getChildAt(i)
            card.isSelected = channels.getOrNull(row.getChildAdapterPosition(card)) == channel
        }
        offAir = false
        startPreview(channel)
        programmeJob?.cancel()
        updateProgramme(channel, emptyList())
        if (!LiveGuide.available(channel)) return
        programmeJob = scope.launch {
            delay(180)
            while (true) {
                val now = LiveGuide.now()
                val shows = withContext(Dispatchers.IO) { runCatching { LiveGuide.currentSchedule(channel, now) }.getOrDefault(emptyList()) }
                updateProgramme(channel, shows)
                val remaining = shows.firstOrNull { it.playing(now) }?.let { it.end - now } ?: 30L
                delay(remaining.coerceIn(1, 30) * 1000)
            }
        }
    }

    private fun updateProgramme(channel: LiveChannel, shows: List<LiveProgramme>) {
        val now = LiveGuide.now()
        val onAir = shows.firstOrNull { it.playing(now) }
        val upcoming = shows.firstOrNull { it.start > now }
        station.text = if (onAir == null) channel.group else channel.name
        title.text = onAir?.title ?: channel.name
        val paused = onAir?.offAir == true
        if (paused != offAir) {
            offAir = paused
            if (paused) stopPreview() else startPreview(channel)
        }
        schedule.visibility = if (onAir == null || paused) View.GONE else View.VISIBLE
        progress.visibility = schedule.visibility
        if (onAir != null && !paused) {
            schedule.text = onAir.timeRange()
            val width = Theme.dp(ctx, 220) * (now - onAir.start) / (onAir.end - onAir.start)
            track.layoutParams = FrameLayout.LayoutParams(width.toInt().coerceAtLeast(1), -1)
        }
        next.visibility = if (upcoming == null) View.GONE else View.VISIBLE
        next.text = upcoming?.let {
            val label = if (paused) "开播" else "接下来"
            "$label   ${LiveGuide.time(it.start)}   ${it.title}"
        }
    }

    private fun openGuide() {
        val channel = selected ?: return
        if (!LiveGuide.available(channel) || panel != null) return
        val prior = content.findFocus()
        content.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        panel = ProgrammePanel(root, scope, channel, dismiss = {
            panel = null
            content.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            if (prior?.requestFocus() != true) guide.requestFocus()
        }, play = { nav.openLivePlayer(channel.id, it) }).also { it.show() }
    }

    private fun startPreview(channel: LiveChannel) {
        previewJob?.cancel()
        video.animate().cancel()
        video.alpha = 0f
        preview?.stop()
        previewLine = 0
        previewJob = scope.launch {
            delay(420)
            val player = preview ?: ExoPlayer.Builder(ctx).build().also {
                preview = it
                it.volume = 0f
                it.setVideoTextureView(video)
                it.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (preview === it && it.currentMediaItem?.mediaId == selected?.id) {
                            video.animate().alpha(1f).setDuration(if (TvMotion.enabled(ctx)) 180L else 0L).start()
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        val current = selected ?: return
                        if (preview !== it || it.currentMediaItem?.mediaId != current.id) return
                        video.animate().cancel()
                        video.alpha = 0f
                        playPreviewLine(it, current)
                    }
                })
            }
            playPreviewLine(player, channel)
        }
    }

    private fun playPreviewLine(player: ExoPlayer, channel: LiveChannel) {
        while (previewLine < channel.lines.size) {
            val line = channel.lines[previewLine++]
            try {
                player.setMediaSource(liveMediaSource(line, channel.id))
                player.prepare()
                player.play()
                return
            } catch (_: RuntimeException) {
                // Unsupported imported line. Try the next address for this channel.
            }
        }
    }

    private fun stopPreview() {
        previewJob?.cancel()
        video.animate().cancel()
        video.alpha = 0f
        preview?.release()
        preview = null
    }

    private inner class ChannelCard : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        val code = Theme.label(ctx, sp = 18f, color = Theme.PAPER_50, bold = true).apply { gravity = Gravity.CENTER }
        val label = Theme.label(ctx, sp = 13f, color = Theme.PAPER_70).apply { gravity = Gravity.CENTER }
        var bound: LiveChannel? = null
        init {
            (itemView as LinearLayout).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                val columns = if (large) 5 else 6
                layoutParams = RecyclerView.LayoutParams((m.innerW - (columns - 1) * m.gridGapH) / columns, -1)
                setPadding(Theme.dp(ctx, 8), 0, Theme.dp(ctx, 8), 0)
                isFocusable = true
                isFocusableInTouchMode = true
                background = Theme.focusBox(ctx, Theme.INK_850, Theme.INK_800, normalStroke = 0, radiusDp = 12)
                addView(code)
                addView(label, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Theme.dp(ctx, 4) })
                Theme.focusScale(this, 1.04f) { focused -> if (focused) bound?.let { select(it) } }
                setOnClickListener { bound?.let { nav.openLivePlayer(it.id) } }
            }
        }
    }

    private inner class ChannelAdapter(private val entries: List<LiveChannel>) : RecyclerView.Adapter<ChannelCard>() {
        override fun getItemCount() = entries.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ChannelCard()
        override fun onBindViewHolder(holder: ChannelCard, position: Int) {
            val channel = entries[position]
            holder.bound = channel
            val split = LiveGuide.station(channel) != null && ' ' in channel.name
            holder.code.text = if (split) channel.name.substringBefore(' ') else channel.name
            holder.label.text = when {
                split -> channel.name.substringAfter(' ')
                source?.id == CctvChannels.ID -> channel.lines.map { it.label }.distinct().joinToString(" / ")
                else -> channel.group
            }
            holder.itemView.contentDescription = channel.name
            holder.itemView.isSelected = selected == channel
        }
    }
}
