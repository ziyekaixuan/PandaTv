package app.panda.tv.state

import app.panda.tv.model.Constants
import app.panda.tv.model.CatalogueIdentity
import app.panda.tv.playback.PlaybackMatchers
import app.panda.tv.model.HistoryEntry
import app.panda.tv.model.Json
import app.panda.tv.model.LiveRenderMode
import app.panda.tv.model.Quality
import app.panda.tv.model.Settings
import app.panda.tv.model.StateAction
import app.panda.tv.model.TvFontSize
import app.panda.tv.model.UserState
import app.panda.tv.net.HistoryChannel
import app.panda.tv.storage.writeAtomic
import java.io.File
import java.io.IOException
import java.util.UUID

data class StateRecovery(val needed: Boolean, val canRestore: Boolean)

class UserStore(private val file: File, private val cachedListing: ((String) -> CatalogueIdentity?)? = null) {
    private val lock = Any()
    private val listeners = ArrayList<(UserState) -> Unit>()
    private var state: UserState = initialUserState()
    private var loadError: Exception? = null
    private val backup = File(file.parentFile, "${file.name}.bak")

    init {
        if (file.exists()) {
            try { state = parse(file.readText(Charsets.UTF_8)) }
            catch (error: Exception) { loadError = error }
        }
    }

    fun get(): UserState = synchronized(lock) { requireHealthy(); state }

    fun restoreFavoriteListings() {
        val cached = cachedListing ?: return
        val listings = get().missingFavoriteListings { id -> if (id.startsWith("vod-")) cached(id) else null }
        if (listings.isNotEmpty()) dispatch(StateAction.RestoreFavoriteListings(listings))
    }

    fun recovery(): StateRecovery = synchronized(lock) {
        if (loadError == null) StateRecovery(false, false) else StateRecovery(true, backupState() != null)
    }

    fun recover(restoreBackup: Boolean): UserState = synchronized(lock) {
        if (loadError == null) throw IllegalStateException("INVALID_INPUT")
        val next = if (restoreBackup) backupState() ?: throw IOException("STATE_CORRUPT") else initialUserState()
        // Recovery is explicit. Keep the original bytes before replacing the active file.
        if (file.exists()) writeAtomic(File(file.parentFile, "${file.name}.corrupt-${UUID.randomUUID()}"), file.readBytes())
        if (backup.exists()) writeAtomic(File(file.parentFile, "${backup.name}.recovery-${UUID.randomUUID()}"), backup.readBytes())
        writeAtomic(file, serialize(next).toByteArray(Charsets.UTF_8))
        state = next
        loadError = null
        next
    }

    private fun requireHealthy() {
        loadError?.let { throw IllegalStateException("STATE_CORRUPT", it) }
    }

    private fun backupState(): UserState? = try { parse(backup.readText(Charsets.UTF_8)) } catch (_: Exception) { null }

    fun subscribe(listener: (UserState) -> Unit): () -> Unit {
        synchronized(lock) { listeners.add(listener) }
        return { synchronized(lock) { listeners.remove(listener) } }
    }

    fun dispatch(action: StateAction): UserState {
        val snapshot: UserState
        val targets: List<(UserState) -> Unit>
        synchronized(lock) {
            requireHealthy()
            val next = reduce(state, action)
            if (next === state) return state
            saveAtomic(next, if (file.exists()) state else next)
            state = next
            snapshot = next
            targets = listeners.toList()
        }
        for (listener in targets) listener(snapshot)
        return snapshot
    }

    fun exchangeHistory(raw: String?): String {
        val known = hashSetOf<String>()
        val snapshot = if (raw == null) get() else {
            require(raw.toByteArray(Charsets.UTF_8).size <= HistoryChannel.MAX_PAYLOAD_BYTES) { "INVALID_INPUT" }
            val list = Json.parse(raw) as? List<*> ?: error("INVALID_INPUT")
            require(list.size <= 10000)
            val entries = list.map {
                val row = Json.row(it)
                val entry = requireNotNull(parseHistory(it))
                require((row["episode"] as Number).toDouble() == entry.episode.toDouble())
                require((row["at"] as Number).toDouble() == entry.at.toDouble())
                require("episodeKey" !in row || row["episodeKey"] is String)
                if (entry.catalogue != null) known.add(entry.id)
                entry
            }
            dispatch(StateAction.MergeHistory(entries))
        }
        check(snapshot.settings.lanHistory)
        // A clock rollback can leave valid local progress ahead of the sync window.
        val latest = latestHistoryTime()
        val rows = snapshot.history.filter { it.at <= latest }
        // Reserve every progress row and the array delimiters. Progress contains only ASCII.
        val encoded = rows.map { Json.stringify(it.toRow(null)) }.toMutableList()
        var remaining = HistoryChannel.MAX_PAYLOAD_BYTES - 2 - (rows.size - 1).coerceAtLeast(0) - encoded.sumOf { it.length }
        check(remaining >= 0) { "SYNC_SIZE" }
        // Prefer recent titles the other device didn't supply. Never trim the stored history.
        for (echo in listOf(false, true)) {
            for ((index, entry) in rows.withIndex()) {
                if ((entry.id in known) != echo) continue
                val identity = entry.catalogue ?: snapshot.favoriteListings[entry.id]
                    ?: (if (entry.id.startsWith("vod-")) cachedListing?.invoke(entry.id) else null) ?: continue
                val full = Json.stringify(entry.toRow(identity))
                val cost = full.toByteArray(Charsets.UTF_8).size - encoded[index].length
                if (cost <= remaining) {
                    encoded[index] = full
                    remaining -= cost
                }
            }
        }
        return encoded.joinToString(",", "[", "]")
    }

    private fun parse(text: String): UserState {
            val root = Json.parseObject(text)
            require(root["favorites"] is List<*> && root["history"] is List<*> && root["searches"] is List<*> && root["settings"] is Map<*, *>) { "STATE_CORRUPT" }
            val favs = Json.list(root["favorites"]).mapNotNull { it as? String }.filter { VALID_ID.matches(it) }.distinct().take(10000)
            val hist = Json.list(root["history"]).mapNotNull { parseHistory(it) }
                .sortedByDescending { it.at }.distinctBy { it.id }.take(10000)
            val searches = Json.list(root["searches"]).filterIsInstance<String>().filter { it.length <= 200 }
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(Constants.RECENT_SEARCH_MAX)
            val settings = parseSettings(Json.row(root["settings"]))
            val saved = Json.row(root["favoriteListings"])
            val historyById = hist.associateBy { it.id }
            return UserState(favs, hist, searches, settings).withFavoriteListings { id ->
                parseListing(id, saved[id]) ?: historyById[id]?.catalogue
            }
    }

    private fun saveAtomic(next: UserState, previous: UserState) {
        // Back up a known valid snapshot before committing the active file.
        writeAtomic(backup, serialize(previous).toByteArray(Charsets.UTF_8))
        writeAtomic(file, serialize(next).toByteArray(Charsets.UTF_8))
    }


    companion object {
        private val progressOrder = compareBy<HistoryEntry>({ it.at }, { it.episode }, { it.position }, { it.duration }, { it.episodeKey.orEmpty() })

        private fun mergeProgress(old: HistoryEntry?, incoming: HistoryEntry, local: Boolean = false): HistoryEntry {
            if (old == null) return incoming
            val replace = local && old.at > latestHistoryTime()
            val winner = if (replace || progressOrder.compare(incoming, old) > 0) incoming else old
            val catalogue = old.catalogue ?: incoming.catalogue
            return if (winner.catalogue == null && catalogue != null) winner.copy(catalogue = catalogue) else winner
        }

        private val EPISODE_KEY = Regex("[a-f0-9]{64}")
        private val VALID_ID = Regex("^(?:db-\\d{1,16}|vod-[a-f0-9]{24})$")

        fun initialUserState(): UserState =
            UserState(emptyList(), emptyList(), emptyList(), Constants.DEFAULT_SETTINGS)

        fun reduce(state: UserState, action: StateAction): UserState = when (action) {
            is StateAction.ToggleFavorite -> {
                requireValidId(action.id)
                if (action.id in state.favorites) removeFavorite(state, action.id)
                else {
                    val next = (listOf(action.id) + state.favorites).take(10000)
                    val listings = state.favoriteListings.toMutableMap()
                    if (state.favorites.size == 10000) listings.remove(state.favorites.last())
                    val listing = action.catalogue?.validated(action.id) ?: state.savedListing(action.id)
                    if (listing != null) listings[action.id] = listing
                    state.copy(favorites = next, favoriteListings = listings)
                }
            }
            is StateAction.RemoveFavorite -> {
                requireValidId(action.id)
                removeFavorite(state, action.id)
            }
            is StateAction.RestoreFavoriteListings -> state.withFavoriteListings { id ->
                action.listings[id]?.validated(id)
            }
            is StateAction.RecordHistory -> {
                val e = validateHistory(action.entry)
                val old = state.history.firstOrNull { it.id == e.id }
                val merged = mergeProgress(old, e, local = true)
                if (merged === old) state
                else {
                    val next = state.copy(history = (listOf(merged) + state.history.filter { it.id != e.id })
                        .sortedByDescending { it.at }.take(10000))
                    if (merged.catalogue != null && merged.id !in state.favoriteListings && merged.id in state.favorites) {
                        next.copy(favoriteListings = state.favoriteListings + (merged.id to merged.catalogue))
                    } else next
                }
            }
            is StateAction.RemoveHistory -> {
                requireValidId(action.id)
                state.copy(history = state.history.filter { it.id != action.id })
            }
            StateAction.ClearHistory -> state.copy(history = emptyList())
            is StateAction.MergeHistory -> {
                require(state.settings.lanHistory && action.entries.size <= 10000)
                val latest = latestHistoryTime()
                val byId = state.history.associateByTo(linkedMapOf()) { it.id }
                var changed = false
                for (item in action.entries) {
                    validateHistory(item, latest)
                    val old = byId[item.id]
                    val merged = mergeProgress(old, item)
                    if (merged !== old) {
                        byId[item.id] = merged
                        changed = true
                    }
                }
                if (!changed) state else state.copy(history = byId.values
                    .sortedWith(compareByDescending<HistoryEntry> { it.at }.thenBy { it.id }).take(10000))
                    .withFavoriteListings { id -> byId[id]?.catalogue }
            }
            is StateAction.AddSearch -> {
                require(action.query.length <= 200) { "INVALID_INPUT" }
                val q = action.query.trim()
                if (q.isEmpty()) state
                else state.copy(searches = (listOf(q) + state.searches.filter { it != q }).take(Constants.RECENT_SEARCH_MAX))
            }
            StateAction.ClearSearches -> state.copy(searches = emptyList())
            is StateAction.UpdateSettings -> {
                val cur = state.settings
                val speed = action.speed?.also { require(it in Constants.SPEEDS) { "INVALID_INPUT" } } ?: cur.speed
                val vol = action.volume?.also { require(it.isFinite() && it in 0.0..1.0) { "INVALID_INPUT" } } ?: cur.volume
                state.copy(
                    settings = cur.copy(
                        autoNext = action.autoNext ?: cur.autoNext,
                        skipIntro = action.skipIntro ?: cur.skipIntro,
                        quality = action.quality ?: cur.quality,
                        speed = speed,
                        volume = vol,
                        muted = action.muted ?: cur.muted,
                        fontSize = action.fontSize ?: cur.fontSize,
                        liveRenderMode = action.liveRenderMode ?: cur.liveRenderMode,
                        homeDomestic = action.homeDomestic ?: cur.homeDomestic,
                        lanHistory = action.lanHistory ?: cur.lanHistory,
                    )
                )
            }
        }

        private fun UserState.missingFavoriteListings(lookup: (String) -> CatalogueIdentity?) = favorites.mapNotNull { id ->
            if (id in favoriteListings) return@mapNotNull null
            lookup(id)?.let { id to it }
        }.toMap()

        private fun UserState.withFavoriteListings(lookup: (String) -> CatalogueIdentity?): UserState {
            val additions = missingFavoriteListings(lookup)
            return if (additions.isEmpty()) this else copy(favoriteListings = favoriteListings + additions)
        }

        private fun removeFavorite(state: UserState, id: String) = state.copy(
            favorites = state.favorites.filter { it != id }, favoriteListings = state.favoriteListings - id,
        )

        private fun requireValidId(id: String) {
            require(VALID_ID.matches(id)) { "INVALID_INPUT" }
        }

        private fun latestHistoryTime() = System.currentTimeMillis() + 60_000L

        private fun validateHistory(e: HistoryEntry, maxTime: Long = latestHistoryTime()): HistoryEntry {
            requireValidId(e.id)
            require(e.episode in 1..100000) { "INVALID_INPUT" }
            require(e.duration.isFinite() && e.duration in 0.0..604800.0) { "INVALID_INPUT" }
            require(e.position.isFinite() && e.position in 0.0..e.duration) { "INVALID_INPUT" }
            require(e.episodeKey == null || EPISODE_KEY.matches(e.episodeKey)) { "INVALID_INPUT" }
            require(e.at in 0L..maxTime) { "INVALID_INPUT" }
            e.catalogue?.let { require(it.validated(e.id) == it) }
            return e
        }

        private fun CatalogueIdentity.validated(id: String) =
            PlaybackMatchers.catalogueIdentity(id, title, year, catalogueFallback, hideFromRecommendations)

        private fun parseListing(id: String, raw: Any?): CatalogueIdentity? {
            val listing = Json.row(raw)
            val year = (listing["year"] as? Number)?.toDouble()?.takeIf { it == it.toInt().toDouble() }?.toInt()
            return PlaybackMatchers.catalogueIdentity(id, listing["title"] as? String, year,
                listing["catalogueFallback"] == true, listing["hideFromRecommendations"] == true)
        }

        private fun parseHistory(raw: Any?): HistoryEntry? {
            val m = Json.row(raw)
            val id = m["id"] as? String ?: return null
            if (!VALID_ID.matches(id)) return null
            val ep = (m["episode"] as? Number)?.toInt() ?: return null
            val pos = (m["position"] as? Number)?.toDouble() ?: return null
            val dur = (m["duration"] as? Number)?.toDouble() ?: return null
            val at = (m["at"] as? Number)?.toLong() ?: return null
            val identity = parseListing(id, m["catalogue"])
            return try {
                validateHistory(HistoryEntry(id, ep, pos, dur, at, m["episodeKey"] as? String, identity), Long.MAX_VALUE)
            } catch (_: Exception) {
                null
            }
        }

        private fun parseSettings(m: Map<String, Any?>): Settings {
            val d = Constants.DEFAULT_SETTINGS
            val autoNext = (m["autoNext"] as? Boolean) ?: d.autoNext
            val skipIntro = (m["skipIntro"] as? Boolean) ?: d.skipIntro
            val quality = Quality.fromWire(m["quality"] as? String) ?: d.quality
            val speed = (m["speed"] as? Number)?.toDouble()?.takeIf { it in Constants.SPEEDS } ?: d.speed
            val volume = (m["volume"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it in 0.0..1.0 } ?: d.volume
            val muted = (m["muted"] as? Boolean) ?: d.muted
            val fontSize = TvFontSize.fromWire(m["fontSize"] as? String) ?: d.fontSize
            val liveRenderMode = LiveRenderMode.fromWire(m["liveRenderMode"] as? String) ?: d.liveRenderMode
            val homeDomestic = (m["homeDomestic"] as? Boolean) ?: d.homeDomestic
            return Settings(autoNext, skipIntro, quality, speed, volume, muted, fontSize, liveRenderMode, homeDomestic, m["lanHistory"] == true)
        }

        private fun CatalogueIdentity.toRow() = buildMap<String, Any> {
            put("title", title)
            put("year", year)
            if (catalogueFallback) put("catalogueFallback", true)
            if (hideFromRecommendations) put("hideFromRecommendations", true)
        }

        private fun HistoryEntry.toRow(identity: CatalogueIdentity? = catalogue) =
            linkedMapOf<String, Any>(
                "id" to id,
                "episode" to episode,
                "position" to position,
                "duration" to duration,
                "at" to at,
            ).apply {
                if (episodeKey != null) put("episodeKey", episodeKey)
                if (identity != null) put("catalogue", identity.toRow())
            }

        fun serialize(state: UserState): String {
            val root = linkedMapOf<String, Any?>(
                "favorites" to state.favorites,
                "favoriteListings" to state.favoriteListings.mapValues { it.value.toRow() },
                "history" to state.history.map { it.toRow() },
                "searches" to state.searches,
                "settings" to linkedMapOf(
                    "autoNext" to state.settings.autoNext,
                    "skipIntro" to state.settings.skipIntro,
                    "quality" to state.settings.quality.label,
                    "speed" to state.settings.speed,
                    "volume" to state.settings.volume,
                    "muted" to state.settings.muted,
                    "fontSize" to state.settings.fontSize.wire,
                    "liveRenderMode" to state.settings.liveRenderMode.wire,
                    "homeDomestic" to state.settings.homeDomestic,
                    "lanHistory" to state.settings.lanHistory,
                ),
            )
            return Json.stringify(root)
        }
    }
}
