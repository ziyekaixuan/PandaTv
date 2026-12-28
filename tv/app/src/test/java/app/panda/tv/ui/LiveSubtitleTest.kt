package app.panda.tv.ui

import androidx.media3.common.VideoSize
import app.panda.tv.tvbox.CctvChannels
import app.panda.tv.tvbox.LiveChannel
import app.panda.tv.tvbox.LiveStreamLine
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveSubtitleTest {
    @Test fun bundledLinesShowTheirOwnHintUntilDecodedAndFollowQualityChanges() {
        val channel = CctvChannels.playlist.channels.single { it.id == "suzhou-4k" }
        fun subtitle(index: Int, size: VideoSize? = null) = liveSubtitle(channel, index, CctvChannels.ID, size)
        assertEquals("4K  ·  线路 1/2", subtitle(0))
        assertEquals("3840 × 2160  ·  线路 1/2", subtitle(0, VideoSize(3840, 2160)))
        assertEquals("720p  ·  线路 2/2", subtitle(1))
        assertEquals("720p  ·  线路 2/2", subtitle(1, VideoSize.UNKNOWN))
        assertEquals("1280 × 720  ·  线路 2/2", subtitle(1, VideoSize(1280, 720)))
        assertEquals("960 × 540  ·  线路 2/2", subtitle(1, VideoSize(960, 540)))
    }

    @Test fun aChannelNameDoesNotImplyDecodedQualityOrOverrideImportedLabels() {
        val channel = CctvChannels.playlist.channels.single { it.id == "cctv-8k" }
        val size = VideoSize(1920, 1080)
        assertEquals("1920 × 1080", liveSubtitle(channel, 0, CctvChannels.ID, size))
        val imported = LiveChannel("local", "示例", "收藏", lines = listOf(LiveStreamLine("https://example.org/live.m3u8", "主线")))
        assertEquals("收藏  ·  主线", liveSubtitle(imported, 0, "imported", size))
    }
}
