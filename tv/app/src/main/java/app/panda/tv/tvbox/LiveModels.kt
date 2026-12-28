package app.panda.tv.tvbox

/**
 * One playable address for a live channel. A channel may carry several lines; the player
 * fails over between them when a stream dies.
 */
data class LiveStreamLine(
    val url: String,
    val label: String = "",
    val userAgent: String = "",
    val referer: String = "",
    val headers: Map<String, String> = emptyMap(),
    val catchupSource: String = "",
    val catchupDays: Int = 7,
    // Some entry points redirect to a playlist without an HLS extension in the original URL.
    val forceHls: Boolean = false,
)

data class LiveChannel(
    val id: String,
    val name: String,
    val group: String = "",
    val logo: String = "",
    val number: Int = 0,
    val tvgId: String = "",
    val epg: String = "",
    val lines: List<LiveStreamLine> = emptyList(),
)

data class LiveChannelGroup(
    val name: String,
    val channels: List<LiveChannel> = emptyList(),
)

data class ParsedLivePlaylist(
    val channels: List<LiveChannel> = emptyList(),
    val groups: List<LiveChannelGroup> = emptyList(),
    val format: String = "playlist",
) {
    val channelCount: Int get() = channels.size
    val groupCount: Int get() = groups.size
}

/** A persisted live source chosen/imported by the user. */
data class LiveSourceEntry(
    val id: String,
    val name: String,
    val url: String = "",
    val kind: String = "playlist",
    val rawText: String? = null,
    val channelCount: Int = 0,
    val groupCount: Int = 0,
    /** Set when the source was auto-extracted from a TVBox route (`lives`); cleared for manual imports. */
    val ownerRouteId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val enabled: Boolean = true,
)

data class LiveSourceState(
    val sources: List<LiveSourceEntry> = emptyList(),
    val activeSourceId: String? = null,
    val lastChannelId: String? = null,
) {
    fun enabledSources(): List<LiveSourceEntry> = sources.filter { it.enabled }
    fun activeSource(): LiveSourceEntry? = sources.firstOrNull { it.id == activeSourceId && it.enabled }
        ?: sources.firstOrNull { it.enabled }
}

/** A `lives` entry from a TVBox JSON config. */
data class TvBoxLiveSpec(
    val name: String = "",
    val type: String = "",
    val url: String = "",
    val userAgent: String = "",
    val headers: Map<String, String> = emptyMap(),
    val epg: String = "",
    val logo: String = "",
    val inlineChannels: List<TvBoxLiveSeed> = emptyList(),
)

data class TvBoxLiveSeed(
    val name: String,
    val group: String = "",
    val urls: List<String> = emptyList(),
    val logo: String = "",
)
