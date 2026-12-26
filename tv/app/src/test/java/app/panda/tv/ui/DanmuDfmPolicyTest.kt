package app.panda.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmuDfmPolicyTest {
    @Test fun `computes lanes inside top quarter without exceeding height`() {
        assertEquals(5, DanmuDfmPolicy.laneCount(300, 20, 50f))
        assertEquals(0, DanmuDfmPolicy.laneCount(20, 20, 50f))
        assertEquals(0, DanmuDfmPolicy.laneCount(300, 20, 0f))
        assertEquals(120f, DanmuDfmPolicy.laneTop(20, 2, 50f), 0f)
    }

    @Test fun `notice band keeps exact former boundary behavior`() {
        val band = 70..120
        assertFalse(DanmuDfmPolicy.isLaneBlocked(0, 20, 50f, band))
        assertTrue(DanmuDfmPolicy.isLaneBlocked(1, 20, 50f, band))
        assertFalse(DanmuDfmPolicy.isLaneBlocked(2, 20, 50f, band))
        assertFalse(DanmuDfmPolicy.isLaneBlocked(1, 20, 50f, null))
    }

    @Test fun `scrolling stays at former constant speed including tail`() {
        assertEquals(13_500L, DanmuDfmPolicy.scrollDurationMs(1000, 500f))
        assertEquals(9000L, DanmuDfmPolicy.scrollDurationMs(1000, 0f))
        assertEquals(1000f / 9000f, DanmuDfmPolicy.scrollStepPxPerMs(1000), 0.000001f)
        assertEquals(1000f * 350f / 9000f, DanmuDfmPolicy.scrollGapPx(1000), 0.0001f)
        assertEquals(1000f, DanmuDfmPolicy.scrollLeft(1000, 0.0), 0.001f)
        assertEquals(500f, DanmuDfmPolicy.scrollLeft(1000, 4500.0), 0.001f)
        assertEquals(250f, DanmuDfmPolicy.fixedLeft(1000, 500f), 0.001f)
    }

    @Test fun `same-speed tail clearance requires full width plus gap`() {
        // width=1024, step=1024/9000 px/ms, gap=350ms worth of travel
        // For paintWidth=256 (quarter screen = 2250ms), clearance occurs at 2250 + 350 = 2600ms.
        assertFalse(DanmuDfmPolicy.scrollTailCleared(1024, 1000L, 256f, 1000L))
        assertFalse(DanmuDfmPolicy.scrollTailCleared(1024, 1000L, 256f, 3599L))
        assertTrue(DanmuDfmPolicy.scrollTailCleared(1024, 1000L, 256f, 3600L))
    }

    @Test fun `seek replay window and clock discontinuities match timeline`() {
        assertEquals(0L, DanmuDfmPolicy.seekStartMs(10_000.0))
        assertEquals(17_500L, DanmuDfmPolicy.seekStartMs(41_500.75))
        assertEquals(0L, DanmuDfmPolicy.initialSeedStartMs(200.0))
        assertEquals(9_700L, DanmuDfmPolicy.initialSeedStartMs(10_000.0))
        assertFalse(DanmuDfmPolicy.shouldReset(20_000.0, 20_000.0))
        assertFalse(DanmuDfmPolicy.shouldReset(20_000.0, 20_990.0))
        assertTrue(DanmuDfmPolicy.shouldReset(20_000.0, 19_999.0))
        assertTrue(DanmuDfmPolicy.shouldReset(20_000.0, 21_001.0))
        assertTrue(DanmuDfmPolicy.shouldReset(-1.0, 0.0))
    }

    @Test fun `bottom fixed comments choose the last lane first`() {
        assertEquals(listOf(0, 1, 2), DanmuDfmPolicy.laneOrder(3, 1).toList())
        assertEquals(listOf(2, 1, 0), DanmuDfmPolicy.laneOrder(3, 4).toList())
        assertEquals(listOf(0, 1, 2), DanmuDfmPolicy.laneOrder(3, 5).toList())
        assertTrue(DanmuDfmPolicy.laneOrder(0, 4).none())
    }
}
