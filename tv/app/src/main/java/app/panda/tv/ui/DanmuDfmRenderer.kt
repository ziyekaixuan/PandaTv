package app.panda.tv.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import app.panda.tv.playback.DanmuComment
import master.flame.danmaku.danmaku.model.BaseDanmaku
import master.flame.danmaku.danmaku.model.Duration
import master.flame.danmaku.danmaku.model.FBDanmaku
import master.flame.danmaku.danmaku.model.FTDanmaku
import master.flame.danmaku.danmaku.model.IDisplayer
import master.flame.danmaku.danmaku.model.R2LDanmaku
import master.flame.danmaku.danmaku.model.android.AndroidDisplayer
import master.flame.danmaku.danmaku.model.android.DanmakuContext

internal class DanmuDfmScheduler(
    private var screenWidth: Int,
    private val height: Int,
    private val inset: Int,
    private val lineHeight: Float,
    private val lanes: Int,
    initialComments: List<DanmuComment>,
) {
    data class MeasuredSize(val width: Float, val height: Float)

    data class ActiveItem(
        val id: Int,
        val comment: DanmuComment,
        val lane: Int,
        val top: Float,
        val paintWidth: Float,
        val paintHeight: Float,
        var durationMs: Long,
    ) {
        val isScroll: Boolean get() = comment.mode == 1
        val endMs: Long get() = comment.atMs + durationMs
    }

    data class DrawCommand(
        val item: ActiveItem,
        val left: Float,
        val top: Float,
    )

    private data class CommentIdentity(val atMs: Long, val mode: Int, val color: Int, val text: String)
    private data class CommentKey(
        val atMs: Long,
        val mode: Int,
        val color: Int,
        val text: String,
        val ordinal: Int,
    )
    private data class IndexedComment(val comment: DanmuComment, val key: CommentKey)

    private val active = ArrayList<ActiveItem>()
    private val handled = HashSet<CommentKey>()
    private var comments: List<IndexedComment> = emptyList()
    private var cursor = 0
    private var nextId = 0
    private var previous = -1.0
    private var initialized = false

    init {
        updateComments(initialComments)
    }

    fun updateScreenWidth(nextWidth: Int) {
        if (nextWidth <= 0 || nextWidth == screenWidth) return
        screenWidth = nextWidth
        for (item in active) {
            if (item.isScroll) {
                item.durationMs = DanmuDfmPolicy.scrollDurationMs(screenWidth, item.paintWidth)
            }
        }
    }

    fun updateComments(next: List<DanmuComment>) {
        val identities = HashMap<CommentIdentity, Int>()
        comments = next.sortedBy { it.atMs }.map { comment ->
            val identity = CommentIdentity(comment.atMs, comment.mode, comment.color, comment.text)
            val ordinal = identities[identity] ?: 0
            identities[identity] = ordinal + 1
            IndexedComment(comment, CommentKey(comment.atMs, comment.mode, comment.color, comment.text, ordinal))
        }
        if (!initialized) {
            cursor = 0
            return
        }
        val start = DanmuDfmPolicy.initialSeedStartMs(previous)
        var index = lowerBound(start)
        while (index < comments.size && comments[index].key in handled) index++
        cursor = index
        handled.removeAll { it.atMs < start }
    }

    fun resetAt(nowMs: Double, onEvict: (ActiveItem) -> Unit = {}) {
        clearActive(onEvict)
        handled.clear()
        cursor = 0
        previous = -1.0
        initialized = false
    }

    fun release(onEvict: (ActiveItem) -> Unit = {}) {
        clearActive(onEvict)
        handled.clear()
        comments = emptyList()
        cursor = 0
        previous = -1.0
        initialized = false
    }

    fun step(
        nowMs: Double,
        blocked: IntRange?,
        measure: (DanmuComment) -> MeasuredSize,
        onEvict: (ActiveItem) -> Unit = {},
    ): List<DrawCommand> {
        val now = nowMs.coerceAtLeast(0.0)
        if (!initialized || DanmuDfmPolicy.shouldReset(previous, now)) {
            clearActive(onEvict)
            handled.clear()
            val start = DanmuDfmPolicy.initialSeedStartMs(now)
            cursor = lowerBound(start)
            initialized = true
        }
        advanceTo(now, blocked, measure)
        previous = now
        prune(now, onEvict)
        if (screenWidth <= 0 || active.isEmpty()) return emptyList()
        val commands = ArrayList<DrawCommand>(active.size)
        for (item in active) {
            val elapsedMs = now - item.comment.atMs.toDouble()
            if (elapsedMs < 0.0 || elapsedMs >= item.durationMs.toDouble()) continue
            if (item.top + item.paintHeight > height) continue
            val left = if (item.isScroll) {
                DanmuDfmPolicy.scrollLeft(screenWidth, elapsedMs)
            } else {
                DanmuDfmPolicy.fixedLeft(screenWidth, item.paintWidth)
            }
            if (left + item.paintWidth <= 0f || left >= screenWidth.toFloat()) continue
            commands.add(DrawCommand(item, left, item.top))
        }
        return commands
    }

    private fun advanceTo(now: Double, blocked: IntRange?, measure: (DanmuComment) -> MeasuredSize) {
        while (cursor < comments.size && comments[cursor].comment.atMs.toDouble() <= now) {
            val entry = comments[cursor++]
            if (!handled.add(entry.key)) continue
            place(entry.comment, now, blocked, measure)
        }
    }

    private fun place(
        comment: DanmuComment,
        now: Double,
        blocked: IntRange?,
        measure: (DanmuComment) -> MeasuredSize,
    ) {
        val size = measure(comment)
        val paintWidth = size.width.coerceAtLeast(0f)
        val paintHeight = size.height.coerceAtLeast(0f)
        val durationMs = if (comment.mode == 1) {
            DanmuDfmPolicy.scrollDurationMs(screenWidth, paintWidth)
        } else {
            DanmuDfmPolicy.FIXED_DURATION_MS
        }
        if (comment.atMs.toDouble() + durationMs.toDouble() <= now) return
        val lane = chooseLane(comment, blocked)
        if (lane < 0) return
        val top = DanmuDfmPolicy.laneTop(inset, lane, lineHeight)
        active.add(ActiveItem(nextId++, comment, lane, top, paintWidth, paintHeight, durationMs))
    }

    private fun chooseLane(comment: DanmuComment, blocked: IntRange?): Int {
        for (lane in DanmuDfmPolicy.laneOrder(lanes, comment.mode)) {
            if (DanmuDfmPolicy.isLaneBlocked(lane, inset, lineHeight, blocked)) continue
            if (fitsLane(comment, lane)) return lane
        }
        return -1
    }

    private fun fitsLane(comment: DanmuComment, lane: Int): Boolean {
        val candidateScroll = comment.mode == 1
        val atMs = comment.atMs
        for (other in active) {
            if (other.lane != lane) continue
            if (other.endMs <= atMs) continue
            if (!candidateScroll || !other.isScroll) return false
            if (!DanmuDfmPolicy.scrollTailCleared(screenWidth, other.comment.atMs, other.paintWidth, atMs)) {
                return false
            }
        }
        return true
    }

    private fun prune(now: Double, onEvict: (ActiveItem) -> Unit) {
        val iterator = active.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.endMs.toDouble() <= now) {
                onEvict(item)
                iterator.remove()
            }
        }
    }

    private fun clearActive(onEvict: (ActiveItem) -> Unit) {
        for (item in active) {
            onEvict(item)
        }
        active.clear()
    }

    private fun lowerBound(targetMs: Long): Int {
        var low = 0
        var high = comments.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (comments[mid].comment.atMs < targetMs) low = mid + 1 else high = mid
        }
        return low
    }
}

internal class DanmuDfmRenderer(
    private val width: Int,
    private val height: Int,
    private val inset: Int,
    private val lineHeight: Float,
    private val lanes: Int,
    private val textSizePx: Float,
    typeface: Typeface,
    private val stuffer: DanmuTextCacheStuffer,
    density: Float,
    densityDpi: Int,
    scaledDensity: Float,
    initialComments: List<DanmuComment>,
) {
    private class DanmuScrollItem(duration: Duration) : R2LDanmaku(duration) {
        fun positionAt(left: Float, top: Float) {
            x = left
            y = top
            setVisibility(true)
        }
    }

    private class DanmuFixedTopItem(duration: Duration) : FTDanmaku(duration) {
        private var customLeft = 0f

        fun positionAt(left: Float, top: Float) {
            customLeft = left
            y = top
            setVisibility(true)
        }

        override fun getLeft(): Float = customLeft
        override fun getRight(): Float = customLeft + paintWidth
    }

    private class DanmuFixedBottomItem(duration: Duration) : FBDanmaku(duration) {
        private var customLeft = 0f

        fun positionAt(left: Float, top: Float) {
            customLeft = left
            y = top
            setVisibility(true)
        }

        override fun getLeft(): Float = customLeft
        override fun getRight(): Float = customLeft + paintWidth
    }

    private val context = DanmakuContext.create().apply {
        setTypeface(typeface)
        setDanmakuTransparency(ALPHA / 255f)
        setDanmakuStyle(IDisplayer.DANMAKU_STYLE_NONE)
        setMarginTop(inset)
        setDanmakuMargin(0)
        setCacheStuffer(stuffer, null)
    }
    private val displayer = (context.getDisplayer() as AndroidDisplayer).apply {
        setHardwareAccelerated(false)
        setDensities(density, densityDpi, scaledDensity)
        setMargin(0)
        setAllMarginTop(inset)
        setSize(width, height)
    }
    private val scheduler = DanmuDfmScheduler(
        screenWidth = width,
        height = height,
        inset = inset,
        lineHeight = lineHeight,
        lanes = lanes,
        initialComments = initialComments,
    )
    private val measureProbe = DanmuScrollItem(Duration(DanmuDfmPolicy.SCROLL_CROSSING_MS)).apply {
        textShadowColor = Color.BLACK
        textSize = textSizePx
        flags = context.mGlobalFlagValues
        padding = 0
    }
    private val items = HashMap<Int, BaseDanmaku>()
    private var nextIndex = 0

    fun updateComments(next: List<DanmuComment>) {
        scheduler.updateComments(next)
    }

    fun resetAt(nowMs: Long) {
        scheduler.resetAt(nowMs.coerceAtLeast(0L).toDouble(), ::recycleItem)
    }

    fun draw(canvas: Canvas, nowMs: Double, blocked: IntRange?) {
        val targetWidth = width.takeIf { it > 0 } ?: canvas.width
        val targetHeight = height.takeIf { it > 0 } ?: canvas.height
        if (targetWidth <= 0 || targetHeight <= 0) return
        scheduler.updateScreenWidth(targetWidth)
        // Sync displayer size before measurement and again after attaching the canvas,
        // because AndroidDisplayer.setExtraData(canvas) overwrites width/height with canvas bounds.
        displayer.setExtraData(canvas)
        displayer.setSize(targetWidth, targetHeight)
        val commands = scheduler.step(
            nowMs = nowMs,
            blocked = blocked,
            measure = ::measureComment,
            onEvict = ::recycleItem,
        )
        for (command in commands) {
            val item = items.getOrPut(command.item.id) { createItem(command.item) }
            when (item) {
                is DanmuScrollItem -> item.positionAt(command.left, command.top)
                is DanmuFixedTopItem -> item.positionAt(command.left, command.top)
                is DanmuFixedBottomItem -> item.positionAt(command.left, command.top)
            }
            displayer.draw(item)
        }
    }

    fun release() {
        scheduler.release(::recycleItem)
        items.clear()
    }

    private fun measureComment(comment: DanmuComment): DanmuDfmScheduler.MeasuredSize {
        measureProbe.text = comment.text
        measureProbe.textColor = comment.color or Color.BLACK
        displayer.measure(measureProbe, false)
        return DanmuDfmScheduler.MeasuredSize(measureProbe.paintWidth, measureProbe.paintHeight)
    }

    private fun createItem(activeItem: DanmuDfmScheduler.ActiveItem): BaseDanmaku {
        val comment = activeItem.comment
        val item: BaseDanmaku = when {
            comment.mode == 1 -> DanmuScrollItem(Duration(activeItem.durationMs))
            comment.mode == 4 -> DanmuFixedBottomItem(Duration(activeItem.durationMs))
            else -> DanmuFixedTopItem(Duration(activeItem.durationMs))
        }
        item.text = comment.text
        item.textColor = comment.color or Color.BLACK
        item.textShadowColor = Color.BLACK
        item.textSize = textSizePx
        item.flags = context.mGlobalFlagValues
        item.setTime(comment.atMs)
        item.index = nextIndex++
        item.padding = 0
        item.paintWidth = activeItem.paintWidth
        item.paintHeight = activeItem.paintHeight
        item.prepare(displayer, false)
        return item
    }

    private fun recycleItem(activeItem: DanmuDfmScheduler.ActiveItem) {
        val item = items.remove(activeItem.id) ?: return
        item.setVisibility(false)
        displayer.recycle(item)
    }

    private companion object {
        const val ALPHA = 212
    }
}
