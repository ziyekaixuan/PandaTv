package app.panda.tv.data

import app.panda.tv.model.Base64Codec
import app.panda.tv.model.CatalogueIdentity
import app.panda.tv.model.ChannelFilters
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Copy
import app.panda.tv.model.Credit
import app.panda.tv.model.HomeFeed
import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.Page
import app.panda.tv.model.PersonInfo
import app.panda.tv.model.RankBoard
import app.panda.tv.model.Shelf
import app.panda.tv.playback.PlaybackMatchers
import app.panda.tv.playback.WorkHints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

class PartialPage(val rows: Int, val total: Int, val response: Map<String, Any?>) :
    RuntimeException("Listing incomplete: $rows of $total titles")

data class LibraryFailure(val id: String, val code: DataErrorCode)
data class LibraryPage(val items: List<MediaItem>, val next: String?, val failures: List<LibraryFailure>, val pending: List<String>)
data class SearchResults(
    val items: List<MediaItem>,
    val incomplete: Boolean = false,
    val topic: String? = null,
    val keyword: String? = null,
    val exactId: String? = null,
    private val movieIds: Set<String> = emptySet(),
    val actors: List<ActorMatch> = emptyList(),
) {
    // Animation is a genre. Keep the original catalogue format for the result filters.
    fun category(item: MediaItem): String = when {
        item.type != MediaType.ANIME -> Copy.Nav.of(item.type)
        item.id in movieIds -> Copy.Search.ANIMATED_FILM
        else -> Copy.Search.ANIMATED_SERIES
    }
}

private data class SearchRows(
    val values: List<Normalized>,
    val warning: Throwable? = null,
    val topic: String? = null,
    val keyword: String? = null,
    val people: List<PersonInfo>? = null,
    val cards: List<Any?> = emptyList(),
)

class DoubanDataSource(
    private val cacheDir: File? = null,
    fetcher: MetadataFetcher? = null,
    private val partialWaitMs: Long = 800L,
    private val homeRetryMs: List<Long> = listOf(2000L, 6000L),
    private val titleIndex: (() -> TitleSearchIndex)? = null,
    private val onSearchDiagnostic: (String) -> Unit = {},
    private val historyListing: ((String) -> CatalogueIdentity?)? = null,
    private val historyCredits: (suspend (String) -> List<CatalogueCredit>)? = null,
    private val onWarning: (DataWarning) -> Unit = {},
) {
    private val http = DoubanHttp(fetcher = fetcher)
    private val topicHttp = DoubanHttp(fetcher = fetcher, timeoutMs = TOPIC_REQUEST_TIMEOUT_MS, retries = 0, maxConcurrent = 2)
    private val fallbackHttp = DoubanHttp(fetcher = fetcher, intervalMs = 1000L, burst = 1, maxConcurrent = 2, maxEntries = 64, maxBytes = 2 * 1024 * 1024)
    private val store = MetadataStore(cacheDir, ::warn)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val warnings = ArrayList<DataWarning>()
    private val flights = HashMap<String, CompletableDeferred<MediaItem>>()
    private val searchTitles by lazy { titleIndex?.invoke() }
    @Volatile private var searchFallbackFailure: SearchFallbackFailure? = null

    private data class SearchFallbackFailure(val until: Long, val error: DataError)

    @Volatile
    private var homeState: CachedHome? = null
    @Volatile
    private var homeLoaded = false
    @Volatile
    private var homeInFlight = false
    @Volatile
    private var channelsLoaded = false
    private val channelCache = LinkedHashMap<String, CachedChannel>()

    private data class CachedHome(val at: Long, val lists: Map<String, List<MediaItem>>, val domesticOnly: Boolean = false)
    private data class CachedChannel(val at: Long, val items: List<MediaItem>)

    private data class Cursor(
        val fingerprint: String,
        val offsets: MutableList<Int>,
        val done: MutableList<Boolean>,
        var start: Int = 0,
    )

    fun getWarnings(): List<DataWarning> = synchronized(lock) { warnings.toList() }

    fun workHints(id: String): WorkHints {
        val rec = store.get(Normalize.mediaKey(id))
        return WorkHints(
            single = rec?.kind == "movie",
            aliases = rec?.aliases,
            totalEpisodes = rec?.totalEpisodes,
        )
    }

    suspend fun flush() {
        store.flush()
    }

    private fun warn(w: DataWarning) {
        synchronized(lock) {
            if (warnings.size >= 50) warnings.removeAt(0)
            warnings.add(w)
        }
        onWarning(w)
    }

    private fun diagnostic(op: String, t: Throwable) {
        val code = if (t is DataError) t.code.name else "UPSTREAM"
        val msg = if (t is DataError) t.message ?: "Upstream error" else "Optional metadata unavailable"
        warn(DataWarning(code, op, msg, System.currentTimeMillis()))
    }

    private fun endpoint(path: String, params: Map<String, String> = emptyMap()): String {
        if (params.isEmpty()) return "$BASE/$path"
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$BASE/$path?$query"
    }

    private suspend fun page(
        path: String,
        params: Map<String, String>,
        start: Int,
        count: Int,
        field: String,
    ): Map<String, Any?> {
        val merged = LinkedHashMap<String, String>().apply {
            put("start", start.toString())
            put("count", count.toString())
            putAll(params)
        }
        return http.json(endpoint(path, merged), LIST_TTL, { value ->
            val rows = Normalize.requiredArray(value, field)
            val response = Json.row(value)
            val total = Json.positiveInt(response["total"]) ?: 0
            if (rows.size < min(count, total - start)) {
                throw PartialPage(rows.size, total, response)
            }
            response
        }, patient = true)
    }

    private suspend fun listing(
        path: String,
        params: Map<String, String>,
        start: Int,
        field: String = "items",
    ): Map<String, Any?> {
        suspend fun read(offset: Int, level: Int): Map<String, Any?> {
            val size = READ_SIZES[level]
            val firstPartial: PartialPage = try {
                return page(path, params, offset, size, field)
            } catch (e: PartialPage) {
                e
            }
            val expected = min(size, maxOf(0, firstPartial.total - offset))
            // Warm Douban listings regularly omit 1-7 server-filtered/chart cards (e.g. 25-29 of 30);
            // accept near-complete pages immediately without wasting a second request.
            if (firstPartial.rows >= PAGE_TARGET && firstPartial.rows >= kotlin.math.ceil(expected * 0.75).toInt()) {
                return firstPartial.response
            }
            // On sub-slices (level > 0), accept any non-empty result directly instead of cascading retries.
            if (level > 0) {
                if (firstPartial.rows > 0) return firstPartial.response
                throw DataError(DataErrorCode.TIMEOUT, firstPartial.message ?: "Listing incomplete", retryable = true)
            }
            var best = firstPartial
            if (partialWaitMs > 0L) delay(partialWaitMs)
            try {
                return page(path, params, offset, size, field)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: PartialPage) {
                if (e.rows >= best.rows) best = e
            } catch (e: Throwable) {
                if (best.rows > 0) return best.response
                throw e
            }
            if (best.rows >= min(expected, PAGE_TARGET) || best.rows >= kotlin.math.ceil(expected * 0.5).toInt()) {
                return best.response
            }
            val nextLevel = level + 1
            if (nextLevel >= READ_SIZES.size) {
                if (best.rows > 0) return best.response
                throw DataError(DataErrorCode.TIMEOUT, best.message ?: "Listing incomplete", retryable = true)
            }
            val smaller = READ_SIZES[nextLevel]
            val offsets = ArrayList<Int>()
            var at = offset
            val limit = min(offset + size, best.total)
            while (at < limit) {
                offsets.add(at)
                at += smaller
            }
            val settled = supervisorScope {
                offsets.map { o ->
                    async {
                        try {
                            Result.success(read(o, nextLevel))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Throwable) {
                            Result.failure<Map<String, Any?>>(e)
                        }
                    }
                }.map { it.await() }
            }
            val parts = settled.mapNotNull { it.getOrNull() }
            val combinedRows = parts.flatMap { Normalize.requiredArray(it, field) }
            if (combinedRows.size > best.rows && parts.isNotEmpty()) {
                val out = LinkedHashMap(parts.first())
                out["count"] = size
                out[field] = combinedRows
                return out
            }
            if (best.rows > 0) return best.response
            val firstError = settled.firstOrNull { it.isFailure }?.exceptionOrNull()
            if (firstError is DataError) throw firstError
            throw DataError(DataErrorCode.TIMEOUT, best.message ?: "Listing incomplete", retryable = true)
        }
        return read(start, 0)
    }

    private suspend fun enrichHeroBackdrops(items: List<MediaItem>, limit: Int): List<MediaItem> = coroutineScope {
        val heroes = items.take(limit).map { item ->
            async(Dispatchers.IO) {
                // A known listing preview has a large counterpart. The loader can use it
                // immediately and keep the original URL available for offline fallback.
                if (item.backdrop != null && Normalize.largeStill(item.backdrop) != item.backdrop) return@async item
                val existing = store.get(item.id) ?: return@async item
                try {
                    val rawId = Normalize.subjectId(item.id)
                    val backdrop = landscapeStill("${existing.kind}/$rawId") ?: return@async item
                    store.setBackdrop(item.id, backdrop)
                    item.copy(backdrop = backdrop)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { item }
            }
        }.map { it.await() }
        heroes + items.drop(limit)
    }

    private suspend fun landscapeStill(path: String): String? =
        http.json(endpoint("$path/photos", mapOf("count" to "16")), DETAIL_TTL, Normalize::landscapePhoto)

    private fun keep(values: List<Normalized>): List<MediaItem> {
        store.set(values)
        return values.mapNotNull { store.get(it.item.id)?.item }
    }

    internal fun recommendedItems(items: List<MediaItem>) = items.filterNot {
        it.hideFromRecommendations || store.get(it.id)?.item?.hideFromRecommendations == true
    }

    internal fun cachedHome(domesticOnly: Boolean) =
        homeState?.takeIf { it.domesticOnly == domesticOnly }?.let { buildFeed(it.lists) }

    suspend fun home(domesticOnly: Boolean = false, onUpdate: ((HomeFeed) -> Unit)? = null): HomeFeed {
        ensureHomeLoaded()
        val known = homeState
        if (known != null && known.domesticOnly == domesticOnly) {
            if (System.currentTimeMillis() - known.at >= LIST_TTL) {
                refreshHomeInBackground(known.lists, domesticOnly, onUpdate)
            }
            return buildFeed(known.lists)
        }
        return loadFreshHome(domesticOnly, onUpdate)
    }

    private fun refreshHomeInBackground(
        saved: Map<String, List<MediaItem>>,
        domesticOnly: Boolean,
        onUpdate: ((HomeFeed) -> Unit)?,
    ) {
        synchronized(lock) {
            if (homeInFlight) return
            homeInFlight = true
        }
        scope.launch {
            try {
                val results = fetchAllHomeLists(saved = true, domesticOnly = domesticOnly)
                if (results.errors.isNotEmpty()) {
                    warn(DataWarning("CACHED", "home", "Showing saved shelves whose refresh failed", System.currentTimeMillis()))
                }
                val refreshed = saved + results.lists.filterKeys { it !in results.errors }
                val at = if (results.errors.isEmpty()) System.currentTimeMillis() else homeState?.at ?: 0L
                val updated = CachedHome(at, refreshed, domesticOnly)
                homeState = updated
                if (results.errors.isEmpty() || refreshed != saved) saveHome(updated)
                if (refreshed != saved) onUpdate?.invoke(buildFeed(refreshed))
            } finally {
                synchronized(lock) { homeInFlight = false }
            }
        }
    }

    private suspend fun loadFreshHome(domesticOnly: Boolean, onUpdate: ((HomeFeed) -> Unit)?): HomeFeed {
        val result = fetchAllHomeLists(saved = false, domesticOnly = domesticOnly, onUpdate = onUpdate)
        if (result.lists.values.all { it.isEmpty() } && result.errors.isNotEmpty()) {
            throw result.errors.values.first()
        }
        if (result.errors.isEmpty()) {
            val complete = CachedHome(System.currentTimeMillis(), result.lists, domesticOnly)
            homeState = complete
            saveHome(complete)
        } else {
            result.errors.forEach { (name, error) -> diagnostic("home:$name", error) }
        }
        return buildFeed(result.lists)
    }

    private data class AllListsResult(
        val lists: Map<String, List<MediaItem>>,
        val errors: Map<String, Throwable>,
    )

    private suspend fun fetchAllHomeLists(
        saved: Boolean,
        domesticOnly: Boolean = false,
        onUpdate: ((HomeFeed) -> Unit)? = null,
    ): AllListsResult = coroutineScope {
        val tvQuery = if (domesticOnly) ChannelQuery(sort = "hot", regions = setOf("中国大陆")) else ChannelQuery(sort = "hot")
        val tasks = linkedMapOf<String, suspend () -> List<MediaItem>>(
            "tv" to { channel(MediaType.TV, tvQuery).items.take(14) },
            "movies" to {
                if (domesticOnly) channel(MediaType.MOVIE, ChannelQuery(sort = "new", regions = setOf("中国大陆"))).items.take(14)
                else chartItems("movie_latest", 20).take(14)
            },
            "tvRank" to {
                if (domesticOnly) channel(MediaType.TV, ChannelQuery(sort = "score", regions = setOf("中国大陆"))).items.take(5)
                else chartItems("tv_hot").take(5)
            },
            "movieRank" to {
                if (domesticOnly) channel(MediaType.MOVIE, ChannelQuery(sort = "hot", regions = setOf("中国大陆"))).items.take(5)
                else chartItems("movie_real_time_hotest").take(5)
            },
        )
        if (!domesticOnly) {
            tasks["animeRank"] = { chartItems("tv_animation").take(5) }
            tasks["variety"] = { channel(MediaType.VARIETY, ChannelQuery(sort = "hot")).items.take(14) }
            tasks["anime"] = { channel(MediaType.ANIME, ChannelQuery(sort = "hot")).items.take(14) }
            tasks["doc"] = { channel(MediaType.DOC, ChannelQuery(sort = "hot")).items.take(14) }
        }
        val replies = Channel<Pair<String, Result<List<MediaItem>>>>(tasks.size)
        for ((name, read) in tasks) launch(Dispatchers.IO) {
            val result = try {
                val pauses = if (saved || name == "tv" || name == "movies") emptyList() else homeRetryMs
                var attempt = 0
                var rows: List<MediaItem>
                while (true) {
                    try {
                        rows = read()
                        break
                    } catch (e: DataError) {
                        if (!e.retryable || attempt >= pauses.size) throw e
                        delay(pauses[attempt++])
                    }
                }
                Result.success(rows)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Result.failure(error) }
            replies.send(name to result)
        }
        val lists = LinkedHashMap<String, List<MediaItem>>()
        val errors = LinkedHashMap<String, Throwable>()
        val artwork = mutableMapOf<String, Deferred<List<MediaItem>>>()
        repeat(tasks.size) {
            val (name, result) = replies.receive()
            val rows = result.getOrElse { error -> errors[name] = error; emptyList() }
            lists[name] = rows
            val limit = HERO_LIMITS[name]
            if (limit != null && rows.isNotEmpty()) {
                artwork[name] = async { enrichHeroBackdrops(rows, limit) }
            }
            // Publish on the caller's context in receive order. The final return contains all replies.
            if (onUpdate != null && ("tv" in lists && "movies" in lists) && lists.values.any { it.isNotEmpty() }) {
                onUpdate(buildFeed(lists))
            }
        }
        for ((name, job) in artwork) {
            val updated = job.await()
            if (updated == lists[name]) continue
            lists[name] = updated
            onUpdate?.invoke(buildFeed(lists))
        }
        AllListsResult(lists, errors)
    }

    private fun buildFeed(snapshot: Map<String, List<MediaItem>>): HomeFeed {
        val lists = snapshot.mapValues { recommendedItems(it.value) }
        val tv = lists["tv"] ?: emptyList()
        val movies = lists["movies"] ?: emptyList()
        val hero = HERO_LIMITS.flatMap { (name, limit) -> lists[name].orEmpty().take(limit) }
            .filter { it.poster != null || it.backdrop != null }
        val boards = listOf(
            RankBoard(Copy.Data.RANK_TV, MediaType.TV, lists["tvRank"] ?: emptyList()),
            RankBoard(Copy.Data.RANK_MOVIE, MediaType.MOVIE, lists["movieRank"] ?: emptyList()),
            RankBoard(Copy.Data.RANK_ANIME, MediaType.ANIME, lists["animeRank"] ?: emptyList()),
        ).filter { it.items.isNotEmpty() }

        val shelves = ArrayList<Shelf>()
        shelves.add(Shelf.ContinueShelf())
        if (tv.isNotEmpty()) shelves.add(Shelf.RowShelf("hot-tv", "poster", Copy.Data.HOME_HOT_TV, MediaType.TV, tv))
        if (boards.isNotEmpty()) shelves.add(Shelf.RankShelf("rank", boards))
        if (movies.isNotEmpty()) shelves.add(Shelf.RowShelf("new-movie", "poster", Copy.Data.HOME_NEW_MOVIE, MediaType.MOVIE, movies))
        val variety = lists["variety"] ?: emptyList()
        if (variety.isNotEmpty()) shelves.add(Shelf.RowShelf("variety", "wide", Copy.Nav.VARIETY, MediaType.VARIETY, variety))
        val anime = lists["anime"] ?: emptyList()
        if (anime.isNotEmpty()) shelves.add(Shelf.RowShelf("anime", "poster", Copy.Nav.ANIME, MediaType.ANIME, anime))
        val doc = lists["doc"] ?: emptyList()
        if (doc.isNotEmpty()) shelves.add(Shelf.RowShelf("doc", "wide", Copy.Nav.DOC, MediaType.DOC, doc))
        return HomeFeed(hero, shelves)
    }

    private suspend fun saveHome(cached: CachedHome) {
        val dir = cacheDir ?: return
        store.flush()
        withContext(Dispatchers.IO) {
            try {
                val listsObj = linkedMapOf<String, Any?>()
                for (name in HOME_LISTS) {
                    listsObj[name] = (cached.lists[name] ?: emptyList()).map { it.id }
                }
                val body = Json.stringify(
                    linkedMapOf(
                        "version" to 1,
                        "at" to cached.at,
                        "domesticOnly" to cached.domesticOnly,
                        "lists" to listsObj,
                    )
                )
                dir.mkdirs()
                val path = File(dir, HOME_FILE)
                val tmp = File(dir, "$HOME_FILE.${UUID.randomUUID()}.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(path)) {
                    path.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
                warn(DataWarning("STORAGE", "home:save", "Home feed could not be saved", System.currentTimeMillis()))
            }
        }
    }

    private fun ensureHomeLoaded() {
        if (homeLoaded) return
        synchronized(lock) {
            if (homeLoaded) return
            homeLoaded = true
            val dir = cacheDir ?: return
            val file = File(dir, HOME_FILE)
            if (!file.exists()) return
            try {
                val saved = Json.parseObject(file.readText(Charsets.UTF_8))
                val at = (saved["at"] as? Number)?.toLong()?.takeIf { it > 0L } ?: return
                if ((saved["version"] as? Number)?.toInt() != 1) return
                store.ensureLoaded()
                val rawLists = Json.row(saved["lists"])
                val domesticOnly = (saved["domesticOnly"] as? Boolean) ?: false
                val lists = LinkedHashMap<String, List<MediaItem>>()
                val requiredLists = if (domesticOnly) DOMESTIC_HOME_LISTS else HOME_LISTS
                for (name in requiredLists) {
                    val ids = Json.list(rawLists[name]).mapNotNull { it as? String }.take(14)
                    val items = ids.mapNotNull { store.get(it)?.item }
                    if (items.size * 2 < ids.size) return
                    lists[name] = items
                }
                if (lists.values.all { it.isEmpty() }) return
                val now = System.currentTimeMillis()
                homeState = CachedHome(if (at > now) 0L else at, lists, domesticOnly)
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun readChart(collection: String, count: Int): List<MediaItem> {
        val values = http.json(
            endpoint("subject_collection/$collection/items", mapOf("start" to "0", "count" to count.toString())),
            LIST_TTL,
            { Normalize.requiredArray(it, "subject_collection_items") },
        )
        return keep(values.mapNotNull { Normalize.normalize(it) })
    }

    private suspend fun chartItems(collection: String, count: Int = 10): List<MediaItem> =
        recommendedItems(readChart(collection, count))

    private fun ensureChannelsLoaded() {
        if (channelsLoaded) return
        synchronized(lock) {
            if (channelsLoaded) return
            channelsLoaded = true
            val dir = cacheDir ?: return
            val file = File(dir, CHANNELS_FILE)
            if (!file.exists()) return
            try {
                val saved = Json.parseObject(file.readText(Charsets.UTF_8))
                if ((saved["version"] as? Number)?.toInt() != 1) return
                store.ensureLoaded()
                val now = System.currentTimeMillis()
                val raw = Json.row(saved["channels"])
                for ((key, entry) in raw) {
                    val obj = Json.row(entry)
                    val at = (obj["at"] as? Number)?.toLong()?.takeIf { it > 0L } ?: 0L
                    val ids = Json.list(obj["ids"]).mapNotNull { it as? String }.take(PAGE_SIZE)
                    val items = ids.mapNotNull { store.get(it)?.item }
                    if (items.isNotEmpty() && items.size * 2 >= ids.size) {
                        channelCache[key] = CachedChannel(if (at > now) 0L else at, items)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun saveChannelsAsync() {
        val dir = cacheDir ?: return
        val snapshot = synchronized(lock) {
            if (channelCache.isEmpty()) return
            channelCache.mapValues { (_, v) -> v.at to v.items.take(PAGE_SIZE).map { it.id } }
        }
        scope.launch(Dispatchers.IO) {
            try {
                store.flush()
                val entries = linkedMapOf<String, Any?>()
                for ((key, pair) in snapshot) {
                    entries[key] = linkedMapOf("at" to pair.first, "ids" to pair.second)
                }
                val body = Json.stringify(linkedMapOf("version" to 1, "channels" to entries))
                dir.mkdirs()
                val path = File(dir, CHANNELS_FILE)
                val tmp = File(dir, "$CHANNELS_FILE.${UUID.randomUUID()}.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(path)) {
                    path.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
                warn(DataWarning("STORAGE", "channel:save", "Channel cache could not be saved", System.currentTimeMillis()))
            }
        }
    }

    private fun fallbackCollectionsFor(type: MediaType, sort: String): List<String> = when (type) {
        MediaType.MOVIE -> if (sort == "new") listOf("movie_latest", "movie_hot_gaia") else listOf("movie_hot_gaia", "movie_latest")
        MediaType.TV -> listOf("tv_hot")
        MediaType.VARIETY -> listOf("tv_variety_show")
        MediaType.ANIME -> listOf("tv_animation")
        MediaType.DOC -> listOf("tv_documentary")
    }

    fun channelPreview(type: MediaType): MediaItem? {
        val items = recommendedItems(homeState?.lists?.get(homePartFor(type)).orEmpty())
        return items.firstOrNull { it.backdrop != null } ?: items.firstOrNull { it.poster != null }
    }

    private fun homePartFor(type: MediaType): String = when (type) {
        MediaType.MOVIE -> "movies"
        MediaType.TV -> "tv"
        MediaType.VARIETY -> "variety"
        MediaType.ANIME -> "anime"
        MediaType.DOC -> "doc"
    }

    private suspend fun channelFallback(type: MediaType, sort: String): Page<MediaItem>? {
        for (collection in fallbackCollectionsFor(type, sort)) {
            val rows = try {
                readChart(collection, PAGE_SIZE)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyList()
            }
            if (rows.isNotEmpty()) {
                val items = when (sort) {
                    "score" -> rows.sortedByDescending { it.score ?: 0.0 }
                    "new" -> rows.sortedByDescending { it.year ?: 0 }
                    else -> rows
                }
                synchronized(lock) {
                    channelCache["${type.wire}:$sort"] = CachedChannel(System.currentTimeMillis(), items)
                }
                saveChannelsAsync()
                warn(DataWarning("PARTIAL", "channel:${type.wire}:fallback", "Serving $collection while recommend endpoint is slow", System.currentTimeMillis()))
                return Page(recommendedItems(items), null)
            }
        }
        ensureChannelsLoaded()
        ensureHomeLoaded()
        val cached = synchronized(lock) { channelCache["${type.wire}:$sort"]?.items }
            ?: if (sort == "hot") homeState?.lists?.get(homePartFor(type)) else null
        if (!cached.isNullOrEmpty()) {
            warn(DataWarning("CACHED", "channel:${type.wire}:cached", "Showing saved channel titles while upstream is slow", System.currentTimeMillis()))
            return Page(recommendedItems(cached), null)
        }
        return null
    }

    fun filters(type: MediaType): ChannelFilters = ChannelFilters(
        genres = Taxonomy.GENRES[type] ?: emptyList(),
        regions = Taxonomy.REGIONS[type] ?: emptyList(),
        years = Taxonomy.yearChoices(),
    )

    suspend fun channel(type: MediaType, query: ChannelQuery, cursor: String? = null): Page<MediaItem> {
        if (query.sort !in setOf("hot", "new", "score")) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid channel query")
        }
        val badFilter = Regex("[,，\\s]")
        for (value in query.genres + query.regions + query.years) {
            if (value.isEmpty() || value.length > 40 || badFilter.containsMatchIn(value)) {
                throw DataError(DataErrorCode.INVALID_INPUT, "Invalid channel filter")
            }
        }
        if (query.years.any { Taxonomy.yearSpan(it) == null }) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid year filter")
        }
        val bases = Taxonomy.LANES.getValue(type)
        val genres = query.genres.sorted()
        val regions = query.regions.sorted()
        val years = query.years.sortedDescending()
        if (genres.size > Taxonomy.GENRES.getValue(type).size) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid channel genres")
        }
        // The provider intersects tags. Keep genres and named region groups on the
        // server. For large unions use the actual countries/year on each result
        // instead of multiplying requests for every country × year combination.
        val countries = regions - Taxonomy.REGION_GROUPS.toSet()
        val remoteYears = years.takeIf { it.size <= 1 || it.size * genres.size.coerceAtLeast(1) * bases.size <= CHANNEL_BATCH }.orEmpty()
        val splitCountries = regions.size <= 1 ||
            regions.size * remoteYears.size.coerceAtLeast(1) * genres.size.coerceAtLeast(1) * bases.size <= CHANNEL_BATCH
        val remoteRegions = if (splitCountries || countries.isEmpty()) regions else (regions - countries.toSet()) + ""
        val lanes = buildList {
            for (year in remoteYears.ifEmpty { listOf("") }) {
                for (region in remoteRegions.ifEmpty { listOf("") }) {
                    for (genre in genres.ifEmpty { listOf("") }) {
                        for (base in bases) {
                            val tags = (base.tags + listOf(genre, region, year)).filter { it.isNotEmpty() }.distinct()
                            add(Lane(base.kind, tags) to region)
                        }
                    }
                }
            }
        }
        val identity = Json.stringify(listOf(type.wire, query.sort, genres, regions, years))
        val fingerprint = Base64Codec.encodeUrl(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()))
        val state = if (cursor != null) {
            decodeCursor(cursor, fingerprint, lanes.size)
        } else {
            Cursor(fingerprint, MutableList(lanes.size) { 0 }, MutableList(lanes.size) { false })
        }

        val sortCode = when (query.sort) {
            "new" -> "R"
            "score" -> "S"
            else -> "U"
        }

        suspend fun readLane(index: Int): List<Normalized> {
            val (lane, region) = lanes[index]
            val response = listing(
                "${lane.kind}/recommend",
                mapOf("sort" to sortCode, "tags" to lane.tags.joinToString(",")),
                state.offsets[index],
            )
            val rows = Normalize.requiredArray(response, "items")
            val total = Json.positiveInt(response["total"])
            val next = state.offsets[index].toLong() + (Json.positiveInt(response["count"]) ?: PAGE_SIZE)
            state.offsets[index] = minOf(next, MAX_CHANNEL_OFFSET.toLong()).toInt()
            state.done[index] = rows.isEmpty() || total == null || next >= total || next > MAX_CHANNEL_OFFSET
            return rows.mapNotNull { Normalize.normalize(it, lane.kind) }.filter { value ->
                val it = value.item
                val typeOk = if (type == MediaType.MOVIE) value.kind == "movie" else it.type == type
                typeOk && (years.isEmpty() || years.any { year -> Taxonomy.matchesYear(it.year, year) }) &&
                    when {
                        region.isNotEmpty() -> Taxonomy.matchesRegion(it.region, region)
                        regions.isEmpty() -> true
                        else -> countries.any { country -> Taxonomy.matchesRegion(it.region, country) }
                    }
            }
        }

        val isDefaultInitial = cursor == null && !query.filtered
        val startedAt = System.currentTimeMillis()
        val merged = ArrayList<Normalized>()
        val seen = HashSet<String>()
        for (round in 0 until PAGE_ROUNDS) {
            if (merged.size >= PAGE_TARGET || state.done.all { it }) break
            if (round > 0 && merged.isNotEmpty()) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed >= CHANNEL_FILL_BUDGET_MS || (merged.size >= CHANNEL_FAST_ENOUGH_ITEMS && elapsed >= CHANNEL_FAST_ENOUGH_MS)) break
            }
            val open = lanes.indices.asSequence().map { (state.start + it) % lanes.size }
                .filterNot { state.done[it] }.take(CHANNEL_BATCH).toList()
            state.start = (open.last() + 1) % lanes.size
            val results = supervisorScope {
                open.map { idx ->
                    async {
                        try {
                            Result.success(readLane(idx))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Throwable) {
                            Result.failure<List<Normalized>>(e)
                        }
                    }
                }.map { it.await() }
            }
            val failed = results.filter { it.isFailure }
            val buckets = results.map { it.getOrElse { emptyList() } }
            if (failed.isNotEmpty() && merged.isEmpty() && buckets.all { it.isEmpty() }) {
                val reason = failed.first().exceptionOrNull()!!
                if (isDefaultInitial && reason is DataError && reason.retryable) {
                    val fallback = channelFallback(type, query.sort)
                    if (fallback != null) return fallback
                }
                throw reason
            }
            for (i in results.indices) {
                val err = results[i].exceptionOrNull()
                if (err != null) diagnostic("channel:${type.wire}:${lanes[open[i]].first.kind}", err)
            }
            val maxLen = buckets.maxOfOrNull { it.size } ?: 0
            for (i in 0 until maxLen) {
                for (bucket in buckets) {
                    val v = bucket.getOrNull(i) ?: continue
                    if (seen.add(v.item.id)) merged.add(v)
                }
            }
            if (failed.isNotEmpty()) break
        }
        if (lanes.size > 1 && query.sort == "score") merged.sortByDescending { it.item.score ?: 0.0 }
        if (lanes.size > 1 && query.sort == "new") merged.sortByDescending { it.item.year ?: 0 }
        val items = keep(merged)
        if (isDefaultInitial && items.isNotEmpty()) {
            synchronized(lock) {
                channelCache["${type.wire}:${query.sort}"] = CachedChannel(System.currentTimeMillis(), items)
            }
            saveChannelsAsync()
        }
        val next = if (state.done.all { it }) null else encodeCursor(state)
        return Page(recommendedItems(items), next)
    }

    private fun encodeCursor(state: Cursor): String {
        val raw = Json.stringify(
            linkedMapOf(
                "fingerprint" to state.fingerprint,
                "offsets" to state.offsets,
                "done" to state.done,
                "start" to state.start,
            )
        )
        return Base64Codec.encodeUrl(raw.toByteArray(Charsets.UTF_8))
    }

    private fun decodeCursor(cursor: String, fingerprint: String, laneCount: Int): Cursor {
        try {
            if (cursor.length > 2000 + laneCount * 16) error("too long")
            val decoded = Json.parseObject(Base64Codec.decode(cursor).toString(Charsets.UTF_8))
            if (decoded["fingerprint"] != fingerprint) error("mismatch")
            val offsetsRaw = Json.list(decoded["offsets"])
            val doneRaw = Json.list(decoded["done"])
            if (offsetsRaw.size != laneCount || doneRaw.size != laneCount) error("size")
            val offsets = offsetsRaw.map { n ->
                val v = (n as? Number)?.toInt() ?: error("offset")
                if (v !in 0..MAX_CHANNEL_OFFSET || n.toDouble() != v.toDouble()) error("range")
                v
            }.toMutableList()
            val done = doneRaw.map { it as? Boolean ?: error("done") }.toMutableList()
            val start = (decoded["start"] as? Number)?.toInt() ?: 0
            if (start !in offsets.indices) error("start")
            return Cursor(fingerprint, offsets, done, start)
        } catch (_: Exception) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid or outdated channel cursor")
        }
    }

    fun cachedListing(id: String): CatalogueIdentity? {
        val item = store.get(id)?.item ?: return null
        return PlaybackMatchers.catalogueIdentity(item)
    }

    suspend fun subject(id: String): MediaItem {
        if (Normalize.isCatalogueId(id)) {
            store.get(id)?.let { return it.item }
            val listing = historyListing?.invoke(id)
            val record = listing?.let {
                Normalize.normalize(mapOf("id" to id, "type" to "tv", "title" to it.title, "year" to it.year), allowCatalogue = true)
            } ?: throw DataError(DataErrorCode.NOT_FOUND, "Catalogue listing no longer available")
            val item = record.item.copy(hideFromRecommendations = listing.hideFromRecommendations)
            return keep(listOf(record.copy(item = item))).firstOrNull() ?: item
        }
        val rawId = Normalize.subjectId(id)
        val (norm, fromListing) = readSubject(rawId)
        currentCoroutineContext().ensureActive()
        if (fromListing) return norm.item
        val item = norm.item.copy(cast = norm.item.cast?.take(LEAD_ACTORS))
        return keep(listOf(norm.copy(item = item))).firstOrNull() ?: item
    }

    suspend fun detail(id: String): MediaItem {
        if (Normalize.isCatalogueId(id)) return subject(id)
        val rawId = Normalize.subjectId(id)
        while (true) {
        currentCoroutineContext().ensureActive()
        var existing: CompletableDeferred<MediaItem>?
        var created: CompletableDeferred<MediaItem>? = null
        synchronized(flights) {
            existing = flights[rawId]
            if (existing == null) {
                created = CompletableDeferred()
                flights[rawId] = created!!
            }
        }
        if (existing != null) {
            try { return existing!!.await() }
            catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                synchronized(flights) { if (flights[rawId] === existing) flights.remove(rawId) }
                continue
            }
        }
        val deferred = created!!
        return try {
            val loaded = loadDetail(rawId)
            deferred.complete(loaded)
            loaded
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(flights) {
                if (flights[rawId] === deferred) flights.remove(rawId)
            }
        }
        }
    }

    private data class Subject(val record: Normalized, val fromListing: Boolean = false)

    private suspend fun readSubject(rawId: String): Subject {
        val known = store.get("db-$rawId")
        val first = known?.kind ?: "movie"
        val kinds = listOf(first, if (first == "movie") "tv" else "movie")
        for (kind in kinds) {
            try {
                val detail = http.json(endpoint("$kind/$rawId"), DETAIL_TTL, { value ->
                    val normalized = Normalize.normalize(value, kind)
                    if (normalized == null || normalized.item.id != "db-$rawId") {
                        throw DataError(DataErrorCode.NOT_FOUND, "Douban subject not found")
                    }
                    normalized
                })
                return Subject(detail)
            } catch (e: DataError) {
                currentCoroutineContext().ensureActive()
                if (e.status == 404 && kind == first) continue
                if (known == null && e.missingMetadata() && historyCredits != null) {
                    val id = "db-$rawId"
                    val hint = historyListing?.invoke(id)
                    if (hint?.catalogueFallback == true) {
                        val restored = withTimeoutOrNull(5000L) {
                            val credits = historyCredits.invoke(hint.title)
                            http.checkSeries(id, credits, hint.title, DETAIL_TTL, missingTvDetail = kind == "tv").record
                        } ?: throw e
                        val record = if (hint.hideFromRecommendations && restored.item.type != MediaType.ANIME)
                            restored.copy(item = restored.item.copy(hideFromRecommendations = true)) else restored
                        keep(listOf(record))
                        return Subject(record, fromListing = true)
                    }
                }
                val unavailable = e.status == 403 || e.status == 404 || e.code == DataErrorCode.NETWORK ||
                    e.code == DataErrorCode.TIMEOUT || e.code == DataErrorCode.RATE_LIMITED ||
                    (e.code == DataErrorCode.UPSTREAM && e.retryable)
                if (!unavailable || known == null) throw e
                return Subject(Normalized(known.item, known.kind, known.totalEpisodes, known.tags, known.aliases), fromListing = true)
            }
        }
        throw DataError(DataErrorCode.NOT_FOUND, "Douban subject not found")
    }

    private suspend fun loadDetail(rawId: String): MediaItem = coroutineScope {
        val (norm, fromListing) = readSubject(rawId)
        if (fromListing) return@coroutineScope norm.item
        val path = "${norm.kind}/$rawId"
        val creditsTask = async {
            runCatching {
                http.json(endpoint("$path/credits"), DETAIL_TTL, { Normalize.principalCredits(it) })
            }
        }
        val photosTask = async { runCatching { landscapeStill(path) } }
        val creditsRes = creditsTask.await()
        val photosRes = photosTask.await()

        val principal = creditsRes.getOrNull()
        creditsRes.exceptionOrNull()?.let { diagnostic("credits:$rawId", it) }

        val cast = if (principal != null && principal.cast.isNotEmpty()) principal.cast else norm.item.cast?.take(LEAD_ACTORS)
        val backdrop = photosRes.fold(
            onSuccess = { it ?: norm.item.backdrop },
            onFailure = { diagnostic("photos:$rawId", it); norm.item.backdrop },
        )
        val mergedItem = norm.item.copy(
            cast = cast ?: norm.item.cast,
            backdrop = backdrop,
        )
        val stored = keep(listOf(norm.copy(item = mergedItem))).firstOrNull() ?: mergedItem
        val people: List<Credit>? = principal?.people?.takeIf { it.isNotEmpty() }
        if (people != null) stored.copy(people = people) else stored
    }

    suspend fun person(id: String): PersonInfo {
        val rawId = Normalize.personId(id)
        return try {
            val profile = http.personProfile(rawId, DETAIL_TTL)
            PersonInfo(rawId, profile.name, profile.photo)
        } catch (e: DataError) {
            if (e.code == DataErrorCode.NOT_FOUND) throw DataError(DataErrorCode.UNAVAILABLE, Copy.Extra.PERSON_NOT_FOUND)
            throw e
        }
    }

    suspend fun personWorks(id: String, cursor: String? = null): Page<MediaItem> {
        val rawId = Normalize.personId(id)
        val collectionCursor = cursor?.startsWith("f") == true
        val offset = cursor?.removePrefix("f") ?: "0"
        val start = offset.toIntOrNull()
        if (!Regex("^\\d{1,5}$").matches(offset) || start == null || start % PAGE_SIZE != 0 || (collectionCursor && start == 0)) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid works cursor")
        }
        return try {
            if (!collectionCursor) {
                val response = listing("celebrity/$rawId/works", emptyMap(), start, field = "works")
                val rawWorks = Normalize.requiredArray(response, "works")
                if (start > 0 || rawWorks.isNotEmpty()) {
                    val listed = rawWorks.mapNotNull { entry -> Normalize.normalize(Json.row(entry)["work"]) }
                    val total = Json.positiveInt(response["total"]) ?: 0
                    val next = if (start + PAGE_SIZE < total) (start + PAGE_SIZE).toString() else null
                    return Page(keep(listed), next)
                }
            }
            val profile = http.personProfile(rawId, LIST_TTL)
            val (filmsResult, billedResult) = supervisorScope {
                val films = async {
                    try { Result.success(http.personCollectionEntries(profile, LIST_TTL)) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) { Result.failure<List<CollectionEntry>>(e) }
                }
                val billed = async {
                    try {
                        val people = http.suggestPeople(profile.name, LIST_TTL)
                        val actor = people.firstOrNull { it.id == rawId }
                        if (actor == null) {
                            Result.success(emptyList())
                        } else {
                            val rows = withTimeoutOrNull(5000L) {
                                searchRows(profile.name, 50, paginate = true, maxPages = 12)
                            }
                            Result.success(billedTitles(rows?.cards.orEmpty(), actor, people.size == 1))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Result.failure<List<Normalized>>(e)
                    }
                }
                films.await() to billed.await()
            }
            val values = mergeCredits(
                filmsResult.getOrDefault(emptyList()),
                billedResult.getOrDefault(emptyList()),
            )
            if (values.isEmpty() && filmsResult.isFailure) throw filmsResult.exceptionOrNull()!!
            if (values.isEmpty() && billedResult.isFailure) throw billedResult.exceptionOrNull()!!
            if (start >= values.size && start != 0) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid works cursor")
            val end = minOf(start + PAGE_SIZE, values.size)
            val next = if (end < values.size) "f$end" else null
            return Page(keep(values.subList(start, end)), next)
        } catch (e: DataError) {
            if (e.code == DataErrorCode.NOT_FOUND) throw DataError(DataErrorCode.UNAVAILABLE, Copy.Extra.PERSON_NOT_FOUND)
            throw e
        }
    }

    suspend fun related(id: String): List<MediaItem> {
        if (Normalize.isCatalogueId(id)) return emptyList()
        val rawId = Normalize.subjectId(id)
        if (store.get("db-$rawId") == null) subject(rawId)
        val kind = store.get("db-$rawId")?.kind ?: "movie"
        val values = try {
            http.json(endpoint("$kind/$rawId/recommendations", mapOf("count" to "14")), LIST_TTL, { Normalize.requiredArray(it) })
        } catch (e: DataError) {
            if (e.status == 403 || e.status == 404) return emptyList()
            throw e
        }
        val items = keep(values.mapNotNull { Normalize.normalize(it, kind) }.filter { it.item.id != "db-$rawId" }.take(14))
        return recommendedItems(items)
    }

    suspend fun byIds(ids: List<String>): List<MediaItem> {
        // The user library holds up to 10000 IDs; the cache budget does not
        // limit how many saved IDs can be read, including uncached titles.
        if (ids.size > 10000) throw DataError(DataErrorCode.INVALID_INPUT, "Too many metadata IDs")
        val output = ArrayList<MediaItem>()
        var cursor: String? = null
        var firstFailure: LibraryFailure? = null
        do {
            val page = libraryPage(ids, cursor)
            output.addAll(page.items)
            if (firstFailure == null) firstFailure = page.failures.firstOrNull { it.code != DataErrorCode.NOT_FOUND }
            cursor = page.next
        } while (cursor != null)
        if (output.isEmpty() && firstFailure != null) throw DataError(firstFailure.code, "Library metadata could not be read", true)
        return output
    }

    suspend fun libraryPage(ids: List<String>, cursor: String? = null, cachedOnly: Boolean = false): LibraryPage = coroutineScope {
        if (ids.size > 10000) throw DataError(DataErrorCode.INVALID_INPUT, "Too many metadata IDs")
        val start = cursor?.toIntOrNull() ?: 0
        if (cursor != null && (!Regex("^\\d{1,5}$").matches(cursor) || start % PAGE_SIZE != 0 || start >= ids.size)) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid library cursor")
        val end = minOf(start + PAGE_SIZE, ids.size)
        val chunk = ids.subList(start, end).map { Normalize.mediaKey(it) }
        val rows = arrayOfNulls<MediaItem>(chunk.size)
        val errors = arrayOfNulls<LibraryFailure>(chunk.size)
        val pending = arrayOfNulls<String>(chunk.size)
        val position = AtomicInteger(0)
        List(minOf(3, chunk.size)) {
            launch {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val at = position.getAndIncrement()
                    if (at >= chunk.size) break
                    val id = chunk[at]
                    val cached = store.get(id)
                    if (cached != null) {
                        if (System.currentTimeMillis() - cached.updatedAt > DETAIL_TTL) warn(DataWarning("CACHED", "byIds:$id", "Showing saved metadata; freshness is not guaranteed", System.currentTimeMillis()))
                        rows[at] = cached.item
                    } else if (cachedOnly) pending[at] = id
                    else {
                        try { rows[at] = subject(id) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Throwable) {
                            errors[at] = LibraryFailure(id, (error as? DataError)?.code ?: DataErrorCode.UNAVAILABLE)
                            diagnostic("byIds:$id", error)
                        }
                    }
                }
            }
        }.forEach { it.join() }
        currentCoroutineContext().ensureActive()
        val failures = errors.filterNotNull()
        if (failures.isNotEmpty()) warn(DataWarning("PARTIAL", "library", "Some saved titles could not be read", System.currentTimeMillis()))
        LibraryPage(rows.filterNotNull(), if (end < ids.size) end.toString() else null, failures, pending.filterNotNull())
    }

    private suspend fun searchPage(q: String, start: Int, count: Int): Map<String, Any?> {
        return http.json(endpoint("search/movie", mapOf("q" to q, "start" to start.toString(), "count" to count.toString())), SEARCH_TTL, { value ->
            Normalize.requiredArray(value, "items")
            val r = Json.row(value)
            if (Json.text(r["banned"]) != null) throw DataError(DataErrorCode.UPSTREAM, "Search query was rejected")
            r
        })
    }

    private suspend fun searchRows(q: String, count: Int, paginate: Boolean, maxPages: Int = 4): SearchRows {
        val fallbackFailure = searchFallbackFailure
        if (!paginate && fallbackFailure != null && fallbackFailure.until > System.currentTimeMillis()) return searchFallback(q, count, fallbackFailure.error)
        val first = try { searchPage(q, 0, count) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (e: DataError) {
            if (e.code == DataErrorCode.INVALID_INPUT || e.message == "Search query was rejected") throw e
            synchronized(lock) { searchFallbackFailure = SearchFallbackFailure(System.currentTimeMillis() + 60_000L, e) }
            diagnostic("search:primary", e)
            return searchFallback(q, count, e, submitted = paginate)
        }
        synchronized(lock) {
            if (searchFallbackFailure === fallbackFailure) searchFallbackFailure = null
        }
        val total = Json.positiveInt(first["total"]) ?: 0
        val extraStarts = if (paginate) (1 until maxPages).map { it * count }.filter { it < total } else emptyList()
        val rest = supervisorScope {
            extraStarts.map { s -> async {
                try { Result.success(searchPage(q, s, count)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { Result.failure<Map<String, Any?>>(e) }
            } }.map { it.await() }
        }
        for (reply in rest) reply.exceptionOrNull()?.let { diagnostic("search:page", it) }
        val pages = listOf(first) + rest.mapNotNull { it.getOrNull() }
        val cards = pages.flatMap { Normalize.requiredArray(it, "items") }
        val values = cards.mapNotNull { Normalize.normalize(it) }
        return SearchRows(values, rest.firstNotNullOfOrNull { it.exceptionOrNull() }, cards = cards)
    }

    private suspend fun searchFallback(q: String, count: Int, primaryError: DataError, submitted: Boolean = false): SearchRows {
        try {
            val hints = fallbackHttp.json("https://movie.douban.com/j/subject_suggest?q=${URLEncoder.encode(q, "UTF-8")}", SEARCH_TTL, { Normalize.requiredArray(it) }, emptyTtlMs = 1000L)
            val people = if (submitted) suggestedPeople(hints, q) else emptyList()
            var ids = TitleSearchIndex.suggestedSubjectIds(hints).take(count)
            onSearchDiagnostic("fallback hints=${hints.size} identities=${ids.size}")
            if (ids.isEmpty() && people.isEmpty()) {
                val cards = fallbackHttp.json("https://www.douban.com/j/search_suggest?q=${URLEncoder.encode(q, "UTF-8")}", SEARCH_TTL, { Normalize.requiredArray(it, "cards") }, emptyTtlMs = 1000L)
                ids = TitleSearchIndex.suggestedSubjectIds(cards).take(count)
                onSearchDiagnostic("global-fallback hints=${cards.size} identities=${ids.size}")
                if (ids.isEmpty()) throw primaryError
            }
            val replies = supervisorScope {
                ids.map { id -> async {
                    try { Result.success(readSubject(id).record) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) { Result.failure<Normalized>(e) }
                } }.map { it.await() }
            }
            val values = replies.mapNotNull { it.getOrNull() }
            if (values.isEmpty() && people.isEmpty()) throw requireNotNull(replies.first().exceptionOrNull())
            for (reply in replies) reply.exceptionOrNull()?.let { diagnostic("search:subject", it) }
            return SearchRows(values, primaryError, people = people)
        } catch (error: Exception) {
            synchronized(lock) {
                if (searchFallbackFailure?.error === primaryError) searchFallbackFailure = null
            }
            throw error
        }
    }

    private suspend fun topicRecommendations(topic: String): List<Normalized> {
        // A blocking read can outlive cancellation. Bound the wait independently of the socket timeout.
        val request = scope.async {
            val type = if (topic in Taxonomy.GENRES.getValue(MediaType.MOVIE)) MediaType.MOVIE else MediaType.ANIME
            val lane = Taxonomy.LANES.getValue(type).first()
            val tags = (lane.tags + topic).joinToString(",")
            val params = mapOf("start" to "0", "count" to PAGE_SIZE.toString(), "sort" to "U", "tags" to tags)
            val rows = topicHttp.json(endpoint("${lane.kind}/recommend", params), LIST_TTL, { Normalize.requiredArray(it, "items") })
            rows.mapNotNull { Normalize.normalize(it, lane.kind) }
        }
        return try {
            withTimeoutOrNull(TOPIC_REQUEST_TIMEOUT_MS.toLong()) { request.await() }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            diagnostic("search:topic", error)
            emptyList()
        } finally {
            request.cancel()
        }
    }

    private suspend fun topicRows(topic: String, suggestions: Boolean): SearchRows {
        // A studio or series name often doesn't occur in the titles of its best-known
        // works. Use the same catalogue tag for suggestions and submitted searches.
        return coroutineScope {
            val tagged = async { topicRecommendations(topic) }
            val matches = try {
                searchRows(topic, if (suggestions) 8 else 50, paginate = !suggestions)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                SearchRows(emptyList(), error)
            }
            val related = tagged.await().sortedByDescending { it.item.score != null }
            val direct = matches.values.filter { topic in it.item.title || topic in it.tags.orEmpty() }
            val ranked = when {
                related.isEmpty() -> direct + matches.values
                suggestions -> direct + related
                else -> direct.take(1) + related + matches.values
            }
            SearchRows(ranked, matches.warning, topic)
        }
    }

    private fun Normalized.matchesTitle(key: String): Boolean =
        key in TitleSearchIndex.titleKey(item.title) ||
            item.originalTitle?.let { key in TitleSearchIndex.titleKey(it) } == true ||
            aliases.orEmpty().any { key in TitleSearchIndex.titleKey(it) }

    private suspend fun searchTitlesRows(q: String, suggestions: Boolean): SearchRows = withContext(Dispatchers.IO) {
        val count = if (suggestions) 20 else 50
        val initials = TitleSearchIndex.initialQuery(q)
        val topic = TitleSearchIndex.topicFor(q)
        if (topic != null) return@withContext topicRows(topic, suggestions)
        if (initials == null) {
            if (!suggestions) return@withContext searchRows(q, count, paginate = true)
            val key = TitleSearchIndex.titleKey(q)
            if (key.isEmpty()) return@withContext SearchRows(emptyList())
            val rows = searchRows(q, count, paginate = false)
            return@withContext rows.copy(values = rows.values.filter { it.matchesTitle(key) })
        }
        val vocabulary = try { searchTitles } catch (e: Exception) { diagnostic("search:initials", e); null }
        if (vocabulary == null) return@withContext searchRows(q, if (suggestions) 8 else count, !suggestions)
        val limit = if (suggestions) 3 else 6
        val terms = vocabulary.terms(q, limit)
        val completeTerms = vocabulary.completeTerms(q, limit)
        suspend fun lookup(term: String): Result<SearchRows> = try {
            Result.success(searchRows(term, count, !suggestions))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
        val baseQueries = when {
            !suggestions || terms.size <= 1 -> listOf(q) + terms
            initials.length <= 3 -> terms
            else -> terms.take(1)
        }
        val queries = (baseQueries + if (suggestions) completeTerms.take(1) else completeTerms).distinct()
        onSearchDiagnostic("initials vocabulary=${vocabulary.size} candidates=${queries.size}")
        val responses = supervisorScope {
            queries.map { term -> async { lookup(term) } }.map { it.await() }
        }
        // A single expansion can still collide with an English title (Up / U盘).
        // A pinyin match in the raw response alone doesn't confirm a literal title.
        val candidate = terms.singleOrNull()
        if (candidate != null) {
            val raw = responses.first().getOrNull()
            val literal = TitleSearchIndex.titleKey(q)
            val hits = raw?.values.orEmpty().filter { it.matchesTitle(literal) }
            if (raw != null && hits.isNotEmpty()) return@withContext raw.copy(values = hits)
            val expanded = responses.getOrNull(1)?.getOrNull()
            val key = TitleSearchIndex.titleKey(candidate)
            if (expanded != null && expanded.values.any { TitleSearchIndex.titleKey(it.item.title) == key }) {
                return@withContext expanded.copy(keyword = candidate, people = raw?.people)
            }
        }
        val scores = HashMap<String, Double>()
        fun score(value: Normalized): Double = (listOfNotNull(value.item.title, value.item.originalTitle) + value.aliases.orEmpty())
            .minOf { title -> scores.getOrPut(title) { vocabulary.score(title, q) } }
        val saved = store.values().map { Normalized(it.item, it.kind, it.totalEpisodes, it.tags, it.aliases) }.filter { score(it).isFinite() }
        val values = responses.flatMap { it.getOrNull()?.values.orEmpty() }
            .filter { terms.isEmpty() || score(it).isFinite() }
        onSearchDiagnostic("results returned=${values.size}")
        val failure = responses.firstNotNullOfOrNull { it.exceptionOrNull() ?: it.getOrNull()?.warning }
        if (saved.isNotEmpty() && responses.all { it.isFailure }) warn(DataWarning("CACHED", "search:initials", "Showing saved title matches while metadata queries are unavailable", System.currentTimeMillis()))
        val merged = LinkedHashMap<String, Normalized>()
        for (value in saved + values) merged[value.item.id] = value
        val ranked = merged.values.sortedBy { score(it) }
        val relevant = if (suggestions && terms.isNotEmpty()) {
            ranked.filter { value -> queries.any { it in value.item.title } }.ifEmpty { ranked }
        } else ranked
        SearchRows(relevant, failure, people = responses.firstOrNull()?.getOrNull()?.people)
    }

    suspend fun searchResults(
        query: String,
        suggestions: Boolean = false,
        preview: (suspend (SearchResults) -> Unit)? = null,
        findCredits: (suspend (String) -> List<CatalogueCredit>)? = null,
    ): SearchResults {
        if (query.length > 100) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid search query")
        val q = TitleSearchIndex.queryText(query)
        if (q.isEmpty()) return SearchResults(emptyList())
        val rows = try {
            searchTitlesRows(q, suggestions)
        } catch (e: DataError) {
            if (suggestions || findCredits == null || !e.missingMetadata()) throw e
            SearchRows(emptyList(), warning = e, people = emptyList())
        }
        val keyword = rows.topic ?: rows.keyword ?: q
        val key = TitleSearchIndex.titleKey(keyword)
        val literal = TitleSearchIndex.titleKey(q)
        val submitted = !suggestions && rows.topic == null && key.length >= 2
        if (rows.values.isEmpty() && rows.warning != null && rows.people.isNullOrEmpty() &&
            !(submitted && findCredits != null && rows.warning.missingMetadata())) throw rows.warning
        val seenIds = rows.cards.mapTo(HashSet()) { card -> "db-" + Json.row(Json.row(card)["target"] ?: card)["id"] }
        rows.values.mapTo(seenIds) { it.item.id }
        val plain = if (submitted) TitleSearchIndex.titleKey(PlaybackMatchers.normalizedTitle(keyword)).ifEmpty { key } else key
        val allowLocal = submitted && rows.values.none {
            it.kind == "tv" && TitleSearchIndex.titleKey(it.item.title) in setOf(key, plain)
        } && rows.cards.none { card ->
            val title = Json.text(Json.row(Json.row(card)["target"] ?: card)["title"])
            title != null && PlaybackMatchers.normalizedTitle(title) == PlaybackMatchers.normalizedTitle(keyword) &&
                Normalize.normalize(card) == null
        }
        val saved = if (!submitted) emptyList() else store.values().filter { record ->
            if (record.item.id in seenIds || (!allowLocal && Normalize.isCatalogueId(record.item.id))) return@filter false
            val title = TitleSearchIndex.titleKey(record.item.title)
            title == key || title == plain || record.item.originalTitle?.let { TitleSearchIndex.titleKey(it) == key } == true ||
                record.aliases.orEmpty().any { TitleSearchIndex.titleKey(it) == key }
        }.map { Normalized(it.item, it.kind, it.totalEpisodes, it.tags, it.aliases) }
        val titlesForSearch = (rows.values + saved).distinctBy { it.item.id }
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val recheck = saved.filter { it.kind == "tv" && (it.item.year ?: 0) > currentYear &&
            !Normalize.isCatalogueId(it.item.id) && TitleSearchIndex.titleKey(it.item.title) in setOf(key, plain)
        }.mapTo(HashSet()) { it.item.id }
        fun results(credits: Filmography?, excluded: Set<String>): SearchResults {
            val unique = (credits?.works.orEmpty() + titlesForSearch.filterNot { it.item.id in excluded }).distinctBy { it.item.id }
            if (unique.isEmpty() && rows.warning != null) throw rows.warning
            if (unique.isEmpty() && credits?.incomplete == true) {
                throw DataError(DataErrorCode.UPSTREAM, Copy.Search.PARTIAL, retryable = true)
            }
            val titles = unique.associate { it.item.id to TitleSearchIndex.titleKey(it.item.title) }
            val exact = unique.filter { key.isNotEmpty() && titles[it.item.id] == key }
            // Once a title is known, drop fuzzy recommendations. Keep names, aliases and
            // series entries. A topic or a cast search can legitimately have no literal hits.
            val relevant = if (exact.isEmpty() || rows.topic != null || !credits?.actors.isNullOrEmpty()) unique else unique.filter { it.matchesTitle(key) }
            val selected = relevant.sortedBy {
                val title = titles.getValue(it.item.id)
                when {
                    title == key -> 0
                    title == literal -> 1
                    rows.topic == null && title.startsWith(key) -> 2
                    else -> 3
                }
            }.take(if (suggestions) 8 else 200)
            return SearchResults(
                items = keep(selected), incomplete = rows.warning != null || credits?.incomplete == true, topic = rows.topic,
                keyword = keyword, exactId = exact.singleOrNull()?.item?.id,
                movieIds = selected.filter { it.kind == "movie" }.mapTo(HashSet()) { it.item.id },
                actors = credits?.actors.orEmpty(),
            )
        }
        if (submitted && preview != null && findCredits != null && rows.people.isNullOrEmpty() &&
            titlesForSearch.any { it.kind == "movie" && TitleSearchIndex.titleKey(it.item.title) in setOf(key, plain) }) {
            preview(results(null, recheck))
        }
        val credits = if (submitted) http.filmography(q, SEARCH_TTL, titlesForSearch,
            findCredits, rows.people, rows.cards, seenIds, rows.warning, allowLocal, recheck,
            searchMore = { name -> searchRows(name, 50, paginate = true, maxPages = 12).cards }) else null
        val rejected = credits?.rejectedIds.orEmpty()
        for (entry in saved) if (entry.item.id in rejected) store.discard(entry)
        return results(credits, rejected)
    }

    suspend fun search(query: String): List<MediaItem> = searchResults(query).items

    suspend fun suggest(query: String): List<MediaItem> = searchResults(query, suggestions = true).items

    suspend fun titleHints(query: String): List<String> = withContext(Dispatchers.IO) {
        if (query.length > 100) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid search query")
        TitleSearchIndex.topicFor(query)?.let { return@withContext listOf(it) }
        if (TitleSearchIndex.initialQuery(query) == null) emptyList() else searchTitles?.hints(query).orEmpty()
    }

    // This is a search action. A missing or slow playback listing must never remove it.
    suspend fun suggestedKeyword(query: String): String {
        val q = TitleSearchIndex.queryText(query)
        return titleHints(q).firstOrNull() ?: q
    }

    suspend fun hotSearches(): List<String> = coroutineScope {
        val replies = listOf("movie", "teleplay").map { board ->
            async {
                try {
                    Result.success(http.json("https://top.baidu.com/api/board?platform=wise&tab=$board", HOT_TTL, { HotSearch.hotQueries(it, board) }))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                }
            }
        }.map { it.await() }
        val boards = replies.mapNotNull { it.getOrNull() }
        if (boards.isEmpty()) throw requireNotNull(replies.first().exceptionOrNull())
        HotSearch.combineHotQueries(boards)
    }

    companion object {
        private const val BASE = "https://m.douban.com/rexxar/api/v2"
        private const val LIST_TTL = 10 * 60_000L
        private const val DETAIL_TTL = 24 * 60 * 60_000L
        private const val SEARCH_TTL = 2 * 60_000L
        private const val HOT_TTL = 15 * 60_000L
        private const val TOPIC_REQUEST_TIMEOUT_MS = 1800
        private const val PAGE_SIZE = 30
        private const val MAX_CHANNEL_OFFSET = 10000
        private const val PAGE_TARGET = 18
        private const val PAGE_ROUNDS = 4
        private const val CHANNEL_BATCH = 4
        private const val CHANNEL_FILL_BUDGET_MS = 9_000L
        private const val CHANNEL_FAST_ENOUGH_MS = 4_500L
        private const val CHANNEL_FAST_ENOUGH_ITEMS = 12
        private const val LEAD_ACTORS = 6
        private const val HOME_FILE = "home-v1.json"
        private const val CHANNELS_FILE = "channels-v1.json"
        private val READ_SIZES = listOf(PAGE_SIZE, 10)
        private val HERO_LIMITS = mapOf("tv" to 3, "movies" to 2)
        private val DOMESTIC_HOME_LISTS = listOf("tv", "movies", "tvRank", "movieRank")
        private val HOME_LISTS = listOf("tv", "movies", "variety", "anime", "doc", "tvRank", "movieRank", "animeRank")
    }
}
