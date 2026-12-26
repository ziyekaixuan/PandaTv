package app.panda.tv.ui

import kotlin.math.roundToLong

internal object DanmuDfmPolicy {
    const val SCROLL_CROSSING_MS = 9000L
    const val SCROLL_GAP_MS = 350L
    const val FIXED_DURATION_MS = 4000L
    const val MAX_LIFETIME_MS = 24000L
    const val INITIAL_SEED_WINDOW_MS = 300L
    const val MAX_DISCONTINUITY_MS = 1000.0

    fun laneCount(height: Int, inset: Int, lineHeight: Float): Int {
        if (height <= inset || lineHeight <= 0f) return 0
        return ((height - inset) / lineHeight).toInt().coerceAtLeast(0)
    }

    fun laneTop(inset: Int, lane: Int, lineHeight: Float): Float =
        inset + lane * lineHeight

    fun isLaneBlocked(lane: Int, inset: Int, lineHeight: Float, blocked: IntRange?): Boolean {
        if (blocked == null) return false
        val laneTop = laneTop(inset, lane, lineHeight).toInt()
        val laneBottom = (laneTop + lineHeight).toInt()
        return laneBottom > blocked.first && laneTop < blocked.last
    }

    fun scrollDurationMs(screenWidth: Int, paintWidth: Float): Long {
        if (screenWidth <= 0) return SCROLL_CROSSING_MS
        val distance = screenWidth + paintWidth.coerceAtLeast(0f)
        return (SCROLL_CROSSING_MS * distance / screenWidth)
            .roundToLong()
            .coerceAtLeast(SCROLL_CROSSING_MS)
    }

    fun scrollStepPxPerMs(screenWidth: Int): Float =
        if (screenWidth > 0) screenWidth / SCROLL_CROSSING_MS.toFloat() else 0f

    fun scrollGapPx(screenWidth: Int): Float =
        if (screenWidth > 0) screenWidth * SCROLL_GAP_MS.toFloat() / SCROLL_CROSSING_MS else 0f

    fun scrollLeft(screenWidth: Int, elapsedMs: Double): Float {
        if (screenWidth <= 0) return 0f
        return (screenWidth.toDouble() - elapsedMs * screenWidth.toDouble() / SCROLL_CROSSING_MS.toDouble()).toFloat()
    }

    fun fixedLeft(screenWidth: Int, paintWidth: Float): Float =
        (screenWidth - paintWidth.coerceAtLeast(0f)) / 2f

    fun scrollTailCleared(
        screenWidth: Int,
        previousAtMs: Long,
        previousWidth: Float,
        candidateAtMs: Long,
    ): Boolean {
        if (screenWidth <= 0) return false
        val elapsedMs = (candidateAtMs - previousAtMs).toDouble()
        if (elapsedMs <= 0.0) return false
        val previousRight = scrollLeft(screenWidth, elapsedMs) + previousWidth.coerceAtLeast(0f)
        return previousRight <= screenWidth - scrollGapPx(screenWidth)
    }

    fun seekStartMs(nowMs: Double): Long =
        (nowMs - MAX_LIFETIME_MS).coerceAtLeast(0.0).toLong()

    fun initialSeedStartMs(nowMs: Double): Long =
        (nowMs - INITIAL_SEED_WINDOW_MS).coerceAtLeast(0.0).toLong()

    fun shouldReset(previousMs: Double, nowMs: Double): Boolean =
        previousMs < 0.0 || nowMs < previousMs || nowMs - previousMs > MAX_DISCONTINUITY_MS

    fun laneOrder(lanes: Int, mode: Int): IntProgression =
        if (mode == 4) lanes - 1 downTo 0 else 0 until lanes
}
