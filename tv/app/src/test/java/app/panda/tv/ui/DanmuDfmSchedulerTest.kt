package app.panda.tv.ui

import app.panda.tv.playback.DanmuComment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmuDfmSchedulerTest {
    private val defaultMeasure: (DanmuComment) -> DanmuDfmScheduler.MeasuredSize = { comment ->
        DanmuDfmScheduler.MeasuredSize(comment.text.length * 24f, 30f)
    }

    @Test fun `initial frame only seeds recent 300ms comments and skips old left-edge leftovers`() {
        val comments = listOf(
            DanmuComment(2_000L, 1, 0xffffff, "很久之前"),
            DanmuComment(9_699L, 1, 0xffffff, "超出首帧窗口"),
            DanmuComment(9_700L, 1, 0xffffff, "首帧边界内"),
            DanmuComment(9_950L, 1, 0xffffff, "刚刚出现"),
        )
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1024,
            height = 180,
            inset = 20,
            lineHeight = 48f,
            lanes = 3,
            initialComments = comments,
        )

        val commands = scheduler.step(10_000.0, blocked = null, measure = defaultMeasure)
        assertEquals(listOf("首帧边界内", "刚刚出现"), commands.map { it.item.comment.text })
        for (command in commands) {
            assertTrue("expected near right edge, got ${command.left}", command.left > 980f)
        }
    }

    @Test fun `reset and discontinuity skip stale comments instead of replaying 24s history`() {
        val comments = listOf(
            DanmuComment(1_000L, 1, 0xffffff, "开场旧弹幕"),
            DanmuComment(15_000L, 1, 0xffffff, "中段旧弹幕"),
            DanmuComment(24_800L, 1, 0xffffff, "跳转后近期弹幕"),
        )
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1024,
            height = 180,
            inset = 20,
            lineHeight = 48f,
            lanes = 3,
            initialComments = comments,
        )

        scheduler.step(1_050.0, blocked = null, measure = defaultMeasure)
        val afterJump = scheduler.step(25_000.0, blocked = null, measure = defaultMeasure)
        assertEquals(listOf("跳转后近期弹幕"), afterJump.map { it.item.comment.text })

        scheduler.resetAt(25_000.0)
        val afterReset = scheduler.step(25_050.0, blocked = null, measure = defaultMeasure)
        assertEquals(listOf("跳转后近期弹幕"), afterReset.map { it.item.comment.text })
    }

    @Test fun `same-timestamp and burst comments never overlap on the same lane`() {
        val comments = listOf(
            DanmuComment(1_000L, 1, 0xffffff, "第一条长弹幕内容"),
            DanmuComment(1_000L, 1, 0xffffff, "同毫秒第二条"),
            DanmuComment(1_000L, 1, 0xffffff, "同毫秒第三条"),
            DanmuComment(1_000L, 1, 0xffffff, "同毫秒第四条溢出丢弃"),
            DanmuComment(1_050L, 1, 0xffffff, "紧随其后仍应丢弃"),
        )
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1024,
            height = 180,
            inset = 20,
            lineHeight = 48f,
            lanes = 3,
            initialComments = comments,
        )

        val commands = scheduler.step(1_100.0, blocked = null, measure = defaultMeasure)
        assertEquals(3, commands.size)
        assertEquals(listOf(0, 1, 2), commands.map { it.item.lane })
    }

    @Test fun `second comment enters same lane only after previous tail clears gap`() {
        val fixedWidthMeasure: (DanmuComment) -> DanmuDfmScheduler.MeasuredSize = {
            DanmuDfmScheduler.MeasuredSize(256f, 30f)
        }
        val comments = listOf(
            DanmuComment(1_000L, 1, 0xffffff, "前一条"),
            DanmuComment(3_500L, 1, 0xffffff, "间距不足丢弃"),
            DanmuComment(3_600L, 1, 0xffffff, "间距足够进入同轨"),
        )
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1024,
            height = 100,
            inset = 20,
            lineHeight = 48f,
            lanes = 1,
            initialComments = comments,
        )

        var nowMs = 1_050.0
        while (nowMs < 3_550.0) {
            scheduler.step(nowMs, blocked = null, measure = fixedWidthMeasure)
            nowMs += 500.0
        }
        val at3550 = scheduler.step(3_550.0, blocked = null, measure = fixedWidthMeasure)
        assertEquals(listOf("前一条"), at3550.map { it.item.comment.text })

        val at3700 = scheduler.step(3_700.0, blocked = null, measure = fixedWidthMeasure)
        assertEquals(listOf("前一条", "间距足够进入同轨"), at3700.map { it.item.comment.text })
        val gapPx = at3700[1].left - (at3700[0].left + at3700[0].item.paintWidth)
        assertTrue(
            "gap=$gapPx should be >= ${DanmuDfmPolicy.scrollGapPx(1024)}",
            gapPx >= DanmuDfmPolicy.scrollGapPx(1024) - 0.1f,
        )

        val at4200 = scheduler.step(4_200.0, blocked = null, measure = fixedWidthMeasure)
        val laterGapPx = at4200[1].left - (at4200[0].left + at4200[0].item.paintWidth)
        assertEquals(gapPx, laterGapPx, 0.05f)
    }

    @Test fun `expired comments are evicted and release their lane`() {
        val fixedWidthMeasure: (DanmuComment) -> DanmuDfmScheduler.MeasuredSize = {
            DanmuDfmScheduler.MeasuredSize(200f, 30f)
        }
        val comments = listOf(
            DanmuComment(0L, 5, 0xffffff, "置顶"),
            DanmuComment(4_000L, 5, 0xffffff, "后置顶"),
        )
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1000,
            height = 100,
            inset = 20,
            lineHeight = 48f,
            lanes = 1,
            initialComments = comments,
        )
        val evicted = mutableListOf<String>()

        val first = scheduler.step(200.0, blocked = null, measure = fixedWidthMeasure) { evicted.add(it.comment.text) }
        assertEquals(listOf("置顶"), first.map { it.item.comment.text })
        assertEquals(400f, first.single().left, 0.01f)

        var currentMs = 1_100.0
        while (currentMs < 4_000.0) {
            scheduler.step(currentMs, blocked = null, measure = fixedWidthMeasure) { evicted.add(it.comment.text) }
            currentMs += 900.0
        }
        val second = scheduler.step(4_050.0, blocked = null, measure = fixedWidthMeasure) { evicted.add(it.comment.text) }
        assertEquals(listOf("置顶"), evicted)
        assertEquals(listOf("后置顶"), second.map { it.item.comment.text })
    }

    @Test fun `updating screen width recomputes scroll duration and keeps uniform speed`() {
        val fixedWidthMeasure: (DanmuComment) -> DanmuDfmScheduler.MeasuredSize = {
            DanmuDfmScheduler.MeasuredSize(200f, 30f)
        }
        val comments = listOf(DanmuComment(0L, 1, 0xffffff, "缩放测试"))
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1000,
            height = 100,
            inset = 20,
            lineHeight = 48f,
            lanes = 1,
            initialComments = comments,
        )

        val beforeResize = scheduler.step(100.0, blocked = null, measure = fixedWidthMeasure)
        assertEquals(10_800L, beforeResize.single().item.durationMs)

        scheduler.updateScreenWidth(2000)
        val afterResize = scheduler.step(200.0, blocked = null, measure = fixedWidthMeasure)
        assertEquals(9_900L, afterResize.single().item.durationMs)
        assertEquals(DanmuDfmPolicy.scrollLeft(2000, 200.0), afterResize.single().left, 0.01f)
    }

    @Test fun `late comment update does not inject stale comments from previous 24 seconds`() {
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1024,
            height = 180,
            inset = 20,
            lineHeight = 48f,
            lanes = 3,
            initialComments = listOf(DanmuComment(10_000L, 1, 0xffffff, "初始")),
        )
        scheduler.step(10_050.0, blocked = null, measure = defaultMeasure)
        scheduler.updateComments(
            listOf(
                DanmuComment(5_000L, 1, 0xffffff, "旧弹幕不应注入"),
                DanmuComment(10_000L, 1, 0xffffff, "初始"),
                DanmuComment(10_100L, 1, 0xffffff, "新弹幕"),
            ),
        )
        val commands = scheduler.step(10_150.0, blocked = null, measure = defaultMeasure)
        assertEquals(listOf("初始", "新弹幕"), commands.map { it.item.comment.text })
    }

    @Test fun `blocked notice band and bottom-fixed lane ordering remain intact`() {
        val fixedWidthMeasure: (DanmuComment) -> DanmuDfmScheduler.MeasuredSize = {
            DanmuDfmScheduler.MeasuredSize(160f, 30f)
        }
        val comments = listOf(
            DanmuComment(1_000L, 1, 0xffffff, "跳过屏蔽行"),
            DanmuComment(1_010L, 4, 0xffffff, "底部固定"),
        )
        val scheduler = DanmuDfmScheduler(
            screenWidth = 1000,
            height = 200,
            inset = 20,
            lineHeight = 48f,
            lanes = 3,
            initialComments = comments,
        )

        val commands = scheduler.step(1_050.0, blocked = 20..68, measure = fixedWidthMeasure)
        assertEquals(listOf(1, 2), commands.map { it.item.lane })
        assertEquals(420f, commands[1].left, 0.01f)
    }
}
