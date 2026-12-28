package app.panda.tv

import app.panda.tv.data.DoubanDataSource
import app.panda.tv.data.HttpReply
import app.panda.tv.data.MetadataFetcher
import app.panda.tv.model.Copy
import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.Rules
import app.panda.tv.playback.CatalogueFetcher
import app.panda.tv.playback.DefaultSourcesUnavailable
import app.panda.tv.playback.PlaybackService
import app.panda.tv.playback.repositorySourceRules
import app.panda.tv.playback.WarmMediaCache
import app.panda.tv.playback.WorkHints
import app.panda.tv.tvbox.BUNDLED_DRPY_JS_API
import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.tvbox.CustomRouteResolver
import app.panda.tv.tvbox.TvBoxConfig
import app.panda.tv.tvbox.TvBoxSite
import app.panda.tv.tvbox.TvBoxSpiderRuntime
import app.panda.tv.tvbox.TvBoxVod
import app.panda.tv.tvbox.TvBoxPlayResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PlaybackSearchTest {
    private val item = MediaItem("test-missing", "Test work", MediaType.TV, emptyList(), year = 2023)
    private val rules = repositorySourceRules().let { it.copy(sources = it.sources.filter { s -> s.enabled }.take(2)) }

    private fun found(id: String, episodes: String = "第1集\$https://cdn.example.com/1.m3u8") = Json.stringify(mapOf(
        "list" to listOf(mapOf(
            "vod_id" to id, "vod_name" to item.title, "vod_year" to "2023", "type_name" to "电视剧",
            "vod_play_from" to "hls", "vod_play_url" to episodes,
        )), "pagecount" to 1,
    ))

    private fun service(fetch: CatalogueFetcher) = PlaybackService(
        { rules }, WarmMediaCache(), fetch, searchGraceMs = 40L, requeryDelayMs = 10L,
    )

    @Test fun `search recovers a confirmed series before namesakes and keeps the listing usable`() = runBlocking {
        val title = "入戏"
        val firstHost = URI(rules.sources.first().api).host
        val playback = service(CatalogueFetcher { url, _ ->
            val first = URI(url).host == firstHost
            val row = mapOf("vod_id" to "ok", "vod_name" to if (first) title else title + "2026",
                "vod_year" to "2026", "type_name" to if (first) "泰国剧" else "台湾剧",
                "vod_actor" to "甲甲,乙乙", "vod_class" to "剧情,同性", "vod_douban_id" to if (first) 37659239 else 0)
            Json.stringify(mapOf("list" to listOf(row)))
        })
        for (blocked in listOf(false, true)) {
            val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
                when {
                    blocked -> HttpReply(403, "{}")
                    URI(url).path.endsWith("/search/movie") -> HttpReply(200, """{"items":[
                        {"id":"31","title":"入戏","type":"tv","year":"2025"},
                        {"id":"32","title":"入戏","type":"tv","year":"2023"}]}""")
                    URI(url).path == "/j/subject_suggest" -> HttpReply(200, "[]")
                    else -> HttpReply(404, "{}")
                }
            })
            val result = data.searchResults(title, findCredits = playback::findCredits)
            val item = result.items.first()
            assertEquals(blocked, result.incomplete)
            assertEquals(if (blocked) 1 else 3, result.items.size)
            assertEquals("db-37659239", item.id)
            assertEquals(MediaType.TV, item.type)
            assertEquals(listOf("剧情", "同性"), item.genres)
            assertEquals(2026, data.detail(item.id).year)
            assertEquals(item.id, data.searchResults(title, findCredits = playback::findCredits).items.first().id)
        }
    }

    @Test fun `independent listings with no id share a local key and cannot override filtered cards`() = runBlocking {
        val title = "请记住我的名字"
        val playback = service(CatalogueFetcher { url, _ ->
            val first = URI(url).host == URI(rules.sources.first().api).host
            val name = if (first) title else title + "泰语"
            val actor = if (first) "甲甲" else "乙乙"
            val genre = if (first) "剧情" else "喜剧"
            """{"list":[{"vod_id":"ok","vod_name":"$name","vod_douban_id":0,"vod_year":"2026","type_name":"泰国剧","vod_actor":"$actor","vod_class":"$genre"}]}"""
        })
        for (filtered in listOf(false, true)) {
            val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
                when {
                    URI(url).path.endsWith("/search/movie") -> HttpReply(200, if (filtered)
                        """{"items":[{"id":"42","title":"$title","type":"tv","genres":["情色"]}]}""" else """{"items":[]}""")
                    URI(url).path == "/j/subject_suggest" -> HttpReply(200, "[]")
                    else -> error("Unexpected lookup for local listing")
                }
            })
            val result = data.searchResults(title, findCredits = playback::findCredits)
            if (filtered) assertTrue(result.items.isEmpty()) else {
                val id = result.items.single().id
                assertEquals("vod-724d9b13196ca8cb43406f82", id)
                assertEquals(title, data.detail(id).title)
                assertEquals(listOf("甲甲"), result.items.single().cast?.map { it.name })
                assertEquals(listOf("剧情", "喜剧"), result.items.single().genres)
                assertTrue(data.related(id).isEmpty())
            }
        }
    }

    @Test fun `search never confirms a conflicting id or an excluded second listing`() = runBlocking {
        for (change in listOf("vod_class" to "情色", "type_name" to "伦理片", "vod_tag" to "成人",
            "vod_douban_id" to "11", "vod_year" to "2025", "type_name" to "预告片")) {
            val playback = service(CatalogueFetcher { url, _ ->
                val row = mutableMapOf("vod_id" to "ok", "vod_name" to "在途", "vod_year" to "2026",
                    "type_name" to "泰国剧", "vod_actor" to "甲甲", "vod_douban_id" to "10")
                if (URI(url).host == URI(rules.sources.last().api).host) row[change.first] = change.second
                Json.stringify(mapOf("list" to listOf(row)))
            })
            val credits = playback.findCredits("在途")
            assertTrue(credits.isNotEmpty())
            assertTrue(credits.none { it.series != null })
        }
    }

    @Test fun `missing series use bounded backup catalogues without overriding content or identity conflicts`() = runBlocking {
        val sources = (1..6).map { rules.sources.first().copy(key = "source$it", api = "https://s$it.example.org/vod") }
        for (mode in listOf("complete", "empty", "restricted", "conflict")) {
            val requests = AtomicInteger()
            val playback = PlaybackService({ rules.copy(sources = sources) }, WarmMediaCache(), CatalogueFetcher { url, _ ->
                requests.incrementAndGet()
                val host = URI(url).host
                val row = mutableMapOf("vod_id" to "ok", "vod_name" to "在途", "vod_year" to "2026",
                    "type_name" to "泰国剧", "vod_actor" to "甲甲", "vod_class" to "剧情,同性", "vod_douban_id" to "42")
                if (host == "s1.example.org") {
                    if (mode == "restricted") row["vod_tag"] = "成人"
                    if (mode == "conflict") row["vod_douban_id"] = "99"
                }
                val empty = mode == "empty" && host in listOf("s1.example.org", "s2.example.org")
                Json.stringify(mapOf("list" to if (empty) emptyList() else listOf(row)))
            })
            val credits = playback.findCredits("在途")
            assertEquals(mode in listOf("complete", "empty"), credits.any { it.series != null })
            assertEquals(if (mode == "complete") 2 else 5, requests.get())
        }
    }

    @Test fun `confirmation can use later hosts after failures and a conflicting year`() = runBlocking {
        val sources = (1..10).map { rules.sources.first().copy(key = "source$it", api = "https://s$it.example.org/vod") }
        for (id in listOf(42, 0)) {
            val requests = AtomicInteger()
            val playback = PlaybackService({ rules.copy(sources = sources) }, WarmMediaCache(), CatalogueFetcher { url, _ ->
                requests.incrementAndGet()
                val host = URI(url).host.substringBefore('.')
                if (host == "s1" || host == "s2") error("offline")
                val row = mapOf("vod_id" to "ok", "vod_name" to "在途", "vod_year" to if (host == "s3") "2028" else "2026",
                    "type_name" to "泰国剧", "vod_actor" to "甲甲", "vod_class" to "剧情,同性", "vod_douban_id" to id)
                Json.stringify(mapOf("list" to if (host in listOf("s3", "s7", "s9")) listOf(row) else emptyList()))
            })
            assertEquals(listOf(2026, 2026), playback.findCredits("在途").mapNotNull { it.series?.year })
            assertEquals(9, requests.get())
        }
    }

    @Test fun `confirmed years use distinct host votes and an available subject can resolve a disagreement`() = runBlocking {
        val hosts = listOf("minor", "minor", "other", "minor", "alpha", "beta", "gamma")
        for (order in listOf(hosts, hosts.reversed())) {
            val sources = (listOf("down1", "down2") + order).mapIndexed { i, host ->
                rules.sources.first().copy(key = "source$i", api = "https://$host.example.org/$i")
            }
            val playback = PlaybackService({ rules.copy(sources = sources) }, WarmMediaCache(), CatalogueFetcher { url, _ ->
                val host = URI(url).host.substringBefore('.')
                if (host.startsWith("down")) error("offline")
                val row = mapOf("vod_id" to 1, "vod_name" to "在途", "vod_douban_id" to 42, "type_name" to "国产剧")
                val minority = row + mapOf("vod_year" to 2024, "vod_actor" to "甲甲,乙乙,丙丙")
                val majority = row + mapOf("vod_year" to 2026, "vod_actor" to "丁丁")
                val listing = if (host == "minor" || host == "other") listOf(minority, minority) else listOf(majority)
                Json.stringify(mapOf("list" to listing))
            })
            for (detail in listOf(false, true)) {
                val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
                    when {
                        URI(url).path.endsWith("/search/movie") -> HttpReply(200, """{"items":[]}""")
                        URI(url).path == "/j/subject_suggest" -> HttpReply(200, "[]")
                        detail -> HttpReply(200, """{"id":"42","type":"tv","title":"在途","year":"2024"}""")
                        else -> HttpReply(403, "{}")
                    }
                })
                val item = data.searchResults("在途", findCredits = playback::findCredits).items.single()
                assertEquals(if (detail) 2024 else 2026, item.year)
                if (!detail) assertEquals(listOf("丁丁"), item.cast?.map { it.name })
            }
        }
    }

    @Test fun `catalogue credits respect enabled sources and record exclusions`() = runBlocking {
        val first = rules.sources.first().copy(enabled = false)
        val second = rules.sources.last().copy(excludedRecordIds = setOf("blocked"))
        val requests = AtomicInteger()
        val service = PlaybackService({ rules.copy(sources = listOf(first, second)) }, WarmMediaCache(), CatalogueFetcher { _, _ ->
            requests.incrementAndGet()
            """{"list":[
              {"vod_name":"剧名泰语","vod_id":"ok","vod_douban_id":50,"vod_actor":"甲甲/乙乙"},
              {"vod_name":"剧名","vod_id":"blocked","vod_douban_id":51,"vod_actor":"丙丙"},
              {"vod_name":"剧名","type_name":"伦理","vod_douban_id":52,"vod_actor":"丁丁"}]}"""
        })
        val credits = service.findCredits("剧名")
        assertEquals(1, requests.get())
        assertEquals(listOf("甲甲", "乙乙"), credits.map { it.name })
        assertTrue(credits.all { it.id == "db-50" })
    }

    @Test fun `suggestions require a matching enabled listing with a usable play line`() = runBlocking {
        val first = rules.sources.first().copy(enabled = false)
        val second = rules.sources.last().copy(excludedRecordIds = setOf("blocked"))
        val calls = AtomicInteger()
        val disabled = AtomicInteger()
        var payload = found("ok")
        val service = PlaybackService({ rules.copy(sources = listOf(first, second)) }, WarmMediaCache(), CatalogueFetcher { url, _ ->
            if (url.startsWith(first.api)) disabled.incrementAndGet()
            calls.incrementAndGet()
            payload
        })
        suspend fun suggest() = service.availableSuggestions(listOf(item, item.copy(id = "duplicate"))) { WorkHints() }
        assertEquals(listOf(item), suggest())
        assertEquals(listOf(item), suggest())
        assertEquals(1, calls.get())
        assertEquals(null, service.knownAvailability(item.id))
        service.invalidateCaches()
        for (bad in listOf(found("blocked"), found("other").replace(item.title, "Other"), found("wrong").replace("2023", "2010"),
            found("trailer", "预告片\$https://cdn.example.com/1.m3u8"), found("empty", ""))) {
            payload = bad
            assertTrue(suggest().isEmpty())
        }
        assertEquals(0, disabled.get())
    }

    @Test fun `suggestion cancellation releases pending catalogue requests`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val playback = service { _, _ ->
            started.complete(Unit)
            try {
                delay(30_000)
                found("late")
            } finally {
                stopped.complete(Unit)
            }
        }
        withTimeout(3000) {
            val suggestions = async { playback.availableSuggestions(listOf(item)) { WorkHints() } }
            started.await()
            suggestions.cancelAndJoin()
            stopped.await()
        }
        assertEquals(null, playback.knownAvailability(item.id))
    }

    @Test fun `suggestions share sequel lookups and publish earlier matches without waiting for a slow title`() = runBlocking {
        val series = listOf("复仇者联盟", "复仇者联盟3：无限战争", "复仇者联盟4：终局之战").mapIndexed { i, name ->
            item.copy(id = "film-$i", title = name, type = MediaType.MOVIE)
        }
        val slow = item.copy(title = "慢剧集")
        val published = CompletableDeferred<Unit>()
        val lookups = AtomicInteger()
        val singleSource = rules.copy(sources = rules.sources.take(1))
        val playback = PlaybackService({ singleSource }, WarmMediaCache(), CatalogueFetcher { url, _ ->
            val term = java.net.URLDecoder.decode(url.substringAfter("wd=").substringBefore('&'), "UTF-8")
            if (term == "慢剧集") {
                published.await()
                found("other").replace(item.title, slow.title)
            } else {
                lookups.incrementAndGet()
                val rows = if (term == "复仇者联盟") series.map { movie ->
                    mapOf("vod_id" to movie.id, "vod_name" to movie.title, "vod_year" to "2023",
                        "type_name" to "电影", "vod_play_url" to "正片\$https://cdn.example.com/1.m3u8")
                } else emptyList()
                Json.stringify(mapOf("list" to rows))
            }
        })
        val ranked = listOf(slow) + series
        val suggestions = playback.availableSuggestions(ranked, onUpdate = { results ->
            if (results == series) published.complete(Unit)
        }) { WorkHints() }
        assertTrue(published.isCompleted)
        assertEquals(ranked, suggestions)
        assertEquals(1, lookups.get())
    }

    @Test fun `series suggestions combine different catalogue pages with one request per source`() = runBlocking {
        val sources = repositorySourceRules().sources.filter { it.enabled }.sortedByDescending { it.priority }.take(3)
        val series = listOf("蜡笔小新", "蜡笔小新：我们的恐龙日记", "蜡笔小新：新次元").mapIndexed { index, name ->
            item.copy(id = "series-$index", title = name)
        }
        val calls = AtomicInteger()
        val playback = PlaybackService({ rules.copy(sources = sources) }, WarmMediaCache(), CatalogueFetcher { url, _ ->
            calls.incrementAndGet()
            val index = sources.indexOfFirst { url.startsWith(it.api) }
            val term = java.net.URLDecoder.decode(url.substringAfter("wd=").substringBefore('&'), "UTF-8")
            if (term == "蜡笔小新") found("show-$index").replace(item.title, series[index].title) else """{"list":[]}"""
        })
        assertEquals(series, playback.availableSuggestions(series) { WorkHints() })
        assertEquals(3, calls.get())
    }

    @Test fun `a series retains its first available episode with an upstream total`() = runBlocking {
        val playback = service { _, _ -> found("first-episode") }
        val available = playback.availability(item, WorkHints(totalEpisodes = 50), complete = true)
        assertEquals(1, available.episodes)
        val merged = item.copy(episodes = available.episodes, totalEpisodes = 50)
        assertEquals("1/50集", Rules.episodeCountText(merged))
        assertEquals("连载中", Rules.seriesStatusText(merged))
    }

    @Test fun `a sequel missing from the series page is retried by its subtitle`() = runBlocking {
        val sequel = item.copy(title = "蜡笔小新：我们的恐龙日记")
        val requests = mutableListOf<String>()
        val playback = service { url, _ ->
            val term = java.net.URLDecoder.decode(url.substringAfter("wd=").substringBefore('&'), "UTF-8")
            requests.add(term)
            if (term == "我们的恐龙日记") found("movie").replace(item.title, sequel.title) else """{"list":[]}"""
        }
        assertEquals(listOf(sequel), playback.availableSuggestions(listOf(sequel)) { WorkHints() })
        assertEquals(listOf("蜡笔小新", "我们的恐龙日记"), requests)
    }

    @Test fun `an imported catalogue carries the subject ID into year matching`() = runBlocking {
        val series = item.copy(id = "db-42")
        val site = TvBoxSite("station", "Station", 3, "csp_Station")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = TvBoxSpiderRuntime.parseVodListPayload(
                """{"list":[{"vod_id":"1","vod_name":"$keyword","vod_year":2025,"vod_douban_id":42,"type_name":"电视剧"}]}""", site.key)
            override fun detail(site: TvBoxSite, vodId: String) = TvBoxVod(vodId, series.title, siteKey = site.key,
                playFrom = "播放", playUrl = "第1集\$opaque")
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), customRoutes = routes)
        assertEquals("tvbox:station", playback.sources(series, 1).list.single().key)
    }

    @Test fun `a station exposes both flags and plays the selected flag for the correct episode`() = runBlocking {
        val site = TvBoxSite("station", "Station", 3, "csp_Station")
        val played = ArrayList<Pair<String, String>>()
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(TvBoxVod(
                "show", item.title, year = "2023", typeName = "电视剧", siteKey = site.key,
                playFrom = "first\$\$\$second", playUrl = "第1集\$opaque-1#第2集\$opaque-2\$\$\$第1集\$opaque-1#第2集\$opaque-2",
            ))
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String): TvBoxPlayResult {
                if (id == "opaque-1") Thread.sleep(11_000L)
                played.add(flag to id)
                return TvBoxPlayResult("https://media.example.org/$flag/$id.mp4", format = "mp4")
            }
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 10L, betterPictureMs = 10L, customRoutes = routes)
        assertEquals(listOf(item), playback.availableSuggestions(listOf(item)) { WorkHints() })
        assertTrue(played.isEmpty())
        val choices = playback.sources(item, 1).list
        assertEquals(listOf("Station / first", "Station / second"), choices.map { it.name })
        val second = choices[1]
        assertTrue(withTimeout(18_000L) { playback.resolve(item, 1, from = second.key) }.url.endsWith("/second/opaque-1.mp4"))
        assertEquals(second.key, playback.sources(item, 1).current)
        assertEquals(choices, playback.sources(item, 2).list)
        assertTrue(playback.resolve(item, 2).url.endsWith("/second/opaque-2.mp4"))
        assertEquals(second.key, playback.sources(item, 2).current)
        assertEquals(listOf("second" to "opaque-1", "second" to "opaque-2"), played)
    }

    @Test
    fun drpyRetriesTimeoutOnceAndReportsUnavailableDetailWithoutRetrying() = runBlocking {
        val site = TvBoxSite("script", "JS", 3, BUNDLED_DRPY_JS_API)
        var calls = 0
        var failure = "片源响应超时"
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                if (++calls == 1) error(failure)
                return listOf(TvBoxVod("show", item.title, year = "2023", typeName = "电视剧", siteKey = site.key,
                    playFrom = "主线", playUrl = "第1集\$opaque-1#第2集\$opaque-2"))
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        fun playback() = PlaybackService({ rules }, WarmMediaCache(), customRoutes = routes)
        assertEquals(2, playback().availability(item).episodes)
        assertEquals(2, calls)
        for ((message, expected) in listOf("站点请求失败（HTTP 403）" to Copy.Extra.DRPY_ACCESS_DENIED,
            "drpy 二级没有返回影片信息" to Copy.Extra.DRPY_MISSING_DETAIL)) {
            calls = 0
            failure = message
            assertEquals(expected, errorOf { playback().availability(item) }.message)
            assertEquals(1, calls)
        }
    }

    private suspend fun errorOf(block: suspend () -> Unit): Throwable = try {
        block()
        throw AssertionError("Expected a source verdict")
    } catch (error: IllegalStateException) {
        error
    }

    @Test
    fun `TVBox searches a playable station after the first sixteen entries`() = runBlocking {
        val sites = (1..24).map { number -> TvBoxSite("station-$number", "Station $number", 3, "csp_Station$number") }
        val asked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = sites)
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                asked.add(site.key)
                return if (site == sites.last()) listOf(TvBoxVod("1", item.title, year = "2023", typeName = "电视剧",
                    playFrom = "播放", playUrl = "1\$https://media.example.org/1.m3u8", siteKey = site.key)) else emptyList()
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 10L, customRoutes = routes)
        assertEquals(item.id, withTimeout(2_000L) { playback.prepareItem(item, 1) }.id)
        assertEquals("tvbox:station-24", playback.sources(item, 1).list.single().key)
        assertEquals(sites.map { it.key }.toSet(), asked)
    }

    @Test
    fun `verified TVBox series catalogue takes precedence over weak cloud file titles`() = runBlocking {
        val cloud = TvBoxSite("cloud", "Cloud", 3, "csp_Cloud")
        val verified = TvBoxSite("verified", "Verified", 3, "csp_Verified")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(cloud, verified))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                if (site == verified) Thread.sleep(100L)
                return listOf(
                if (site == cloud) TvBoxVod("cloud", item.title, playFrom = "云盘", siteKey = site.key,
                    playUrl = (1..69).joinToString("#") { "云盘文件 $it\$https://media.example.org/cloud/$it.mp4" })
                else TvBoxVod("series", item.title, year = "2023", typeName = "电视剧", playFrom = "播放", siteKey = site.key,
                    playUrl = (1..30).joinToString("#") { "第${it}集\$https://media.example.org/series/$it.m3u8" }),
                )
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 10L, customRoutes = routes)
        val catalogue = withTimeout(2_000L) { playback.availability(item) }
        assertEquals(30, catalogue.episodes)
        assertEquals(null, catalogue.episodeTitles)
    }

    @Test
    fun `mixed variety catalogue retains split issues for danmu in the numbered grid`() = runBlocking {
        val labels = listOf("第1期", "第2期上", "第2期下", "第3期")
        val episodes = labels.mapIndexed { index, label -> "$label\$https://cdn.example.com/$index.m3u8" }.joinToString("#")
        val playback = service { _, _ -> found("1", episodes).replace("电视剧", "综艺") }
        val show = item.copy(type = MediaType.VARIETY)
        val prepared = playback.availability(show).applyTo(show)
        assertEquals(null, prepared.episodeTitles)
        assertEquals(labels, prepared.danmuTitles)
    }

    @Test
    fun `explicit detail retry refreshes a confirmed empty catalogue`() = runBlocking {
        var empty = true
        val playback = service { _, _ -> if (empty) """{"list":[],"pagecount":1}""" else found("1") }
        assertEquals(Copy.Extra.SOURCE_UNAVAILABLE, errorOf { playback.availability(item) }.message)
        empty = false
        assertEquals(Copy.Extra.SOURCE_UNAVAILABLE, errorOf { playback.availability(item) }.message)
        assertEquals(1, playback.availability(item, userRetry = true).episodes)
    }

    @Test
    fun `confirmed empty catalogues reject admission without fabricating episodes`() = runBlocking {
        val playback = service { _, _ -> "{\"list\":[],\"pagecount\":1}" }
        assertEquals(Copy.Extra.SOURCE_UNAVAILABLE, errorOf { playback.prepareItem(item, 1) }.message)
        assertEquals(null, playback.knownAvailability(item.id))
    }

    @Test
    fun `a catalogue with only episode one rejects episode two before player entry`() = runBlocking {
        val playback = service { _, _ -> found("1") }
        assertEquals(item.id, playback.prepareItem(item, 1).id)
        assertEquals(Copy.Extra.NO_EPISODE, errorOf { playback.prepareItem(item, 2) }.message)
    }

    @Test
    fun `partial imported catalogue retains the download failure and can retry the missing episode`() = runBlocking {
        val finishDownload = CompletableDeferred<Unit>()
        val rulesError = DefaultSourcesUnavailable()
        val loads = AtomicInteger()
        val now = AtomicLong(System.currentTimeMillis())
        val site = TvBoxSite(key = "cms", name = "CMS", type = 1, api = "https://cms.example.org/vod", vodOnly = true)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = true
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = site.api, sites = listOf(site), vodOnly = true)
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(
                TvBoxVod(id = "1", name = item.title, year = "2023", typeName = "电视剧", playFrom = "hls",
                    playUrl = "第1集\$https://media.example.org/1.m3u8", siteKey = site.key),
            )
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("CMS uses direct media")
        }
        val playback = PlaybackService(
            loadDefaultRules = {
                if (loads.incrementAndGet() == 1) {
                    finishDownload.await()
                    throw rulesError
                }
                rules
            },
            warmCache = WarmMediaCache(),
            catalogueFetcher = CatalogueFetcher { _, _ -> found("2", "第1集\$https://cdn.example.com/1.m3u8#第2集\$https://cdn.example.com/2.m3u8") },
            searchGraceMs = 20L,
            catalogueClock = now::get,
            customRoutes = routes,
        )
        try {
            withTimeout(1500L) { assertEquals("tvbox:cms", playback.sources(item, 1).list.single().key) }
        } finally {
            finishDownload.complete(Unit)
        }
        assertTrue(runCatching { playback.prepareItem(item, 2, resume = true) }.exceptionOrNull() is DefaultSourcesUnavailable)
        assertTrue(runCatching { playback.sources(item, 2) }.exceptionOrNull() is DefaultSourcesUnavailable)
        assertTrue(runCatching { playback.resolve(item, 2) }.exceptionOrNull() is DefaultSourcesUnavailable)
        assertEquals(item.id, playback.prepareItem(item, 1).id)
        assertEquals(1, loads.get())

        now.addAndGet(5_001L)
        val prepared = playback.prepareItem(item, 2, resume = true)
        assertEquals(2, Rules.episodeToPlay(prepared, 2))
        assertTrue(playback.sources(item, 2).list.isNotEmpty())
        assertEquals(2, loads.get())
    }

    @Test
    fun `sparse lines expose only real episodes and resume past a missing history entry`() = runBlocking {
        val first = URI(rules.sources.first().api).host
        val playback = service { url, _ ->
            val number = if (URI(url).host == first) 3 else 103
            found("1", "第${number}集\$https://cdn.example.com/$number.m3u8")
        }
        val prepared = playback.prepareItem(item, 1, resume = true)
        assertEquals(listOf(3, 103), prepared.episodeNumbers)
        assertEquals(3, Rules.episodeToPlay(prepared, 1))
        assertEquals(103, Rules.nextEpisode(prepared, 3))
        assertEquals(Copy.Extra.NO_EPISODE, errorOf { playback.prepareItem(item, 4) }.message)
    }

    @Test
    fun `resume waits for the preferred episode in a late source before falling forward`() = runBlocking {
        val slow = URI(rules.sources.last().api).host
        val release = CompletableDeferred<Unit>()
        val playback = service { url, _ ->
            if (URI(url).host == slow) {
                release.await()
                found("2", "第2集\$https://cdn.example.com/2.m3u8")
            } else found("1", "第1集\$https://cdn.example.com/1.m3u8#第3集\$https://cdn.example.com/3.m3u8")
        }
        assertEquals(listOf(1, 3), playback.availability(item).episodeNumbers)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { playback.prepareItem(item, 2, resume = true) }
        release.complete(Unit)
        val prepared = withTimeout(2000L) { pending.await() }
        assertEquals(listOf(1, 2, 3), Rules.playableEpisodes(prepared))
        assertEquals(2, Rules.episodeToPlay(prepared, 2))
    }

    @Test
    fun `recent failed catalogue is retryable and never cached as absence`() = runBlocking {
        val failingHost = URI(rules.sources.last().api).host
        val calls = AtomicInteger()
        val playback = service { url, _ ->
            calls.incrementAndGet()
            if (URI(url).host == failingHost) throw IllegalStateException("connection timed out")
            "{\"list\":[],\"pagecount\":1}"
        }
        assertEquals(Copy.Extra.UNAVAILABLE, errorOf { playback.prepareItem(item, 1) }.message)
        val firstCalls = calls.get()
        assertEquals(Copy.Extra.UNAVAILABLE, errorOf { playback.prepareItem(item, 1) }.message)
        assertTrue("Failure must cause another lookup", calls.get() > firstCalls)
    }

    @Test
    fun `first playable answer returns without waiting for slow catalogue`() = runBlocking {
        val slowHost = URI(rules.sources.last().api).host
        val playback = service { url, _ ->
            if (URI(url).host == slowHost) {
                delay(650L)
                found("slow")
            } else {
                delay(15L)
                found("fast")
            }
        }
        val started = System.nanoTime()
        playback.prepareItem(item, 1)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("Playable answer waited ${elapsedMs}ms for a slow catalogue", elapsedMs < 400L)
    }

    @Test
    fun `a verified numbered catalogue does not spend the full grace period waiting for a slow site`() = runBlocking {
        val slowHost = URI(rules.sources.last().api).host
        val slow = CompletableDeferred<Unit>()
        val playback = PlaybackService({ rules }, WarmMediaCache(), CatalogueFetcher { url, _ ->
            if (URI(url).host == slowHost) slow.await()
            found("matched", "第1集\$https://cdn.example.com/1.m3u8#第2集\$https://cdn.example.com/2.m3u8")
        })
        try {
            assertEquals(2, withTimeout(900L) { playback.availability(item) }.episodes)
        } finally {
            slow.complete(Unit)
        }
    }

    @Test
    fun `late catalogue source is kept after the early answer is cached`() = runBlocking {
        val slowHost = URI(rules.sources.last().api).host
        val playback = service { url, _ ->
            if (URI(url).host == slowHost) delay(650L) else delay(15L)
            found(if (URI(url).host == slowHost) "slow" else "fast")
        }
        playback.prepareItem(item, 1)
        delay(750L)
        assertEquals("Late source must be present in the cache", 2, playback.sources(item, 1).list.size)
    }

    @Test
    fun `last bundled fallback starts while first eight catalogues are waiting`() = runBlocking {
        val allRules = repositorySourceRules().let { it.copy(sources = it.sources.filter { source -> source.enabled }) }
        assertEquals(9, allRules.sources.size)
        val waiting = List(8) { CompletableDeferred<Unit>() }
        val release = CompletableDeferred<Unit>()
        val fallbackStarted = CompletableDeferred<Unit>()
        val lastHost = URI(allRules.sources.last().api).host
        val answer = found("last-fallback")
        val playback = PlaybackService({ allRules }, WarmMediaCache(), CatalogueFetcher { url, _ ->
            if (URI(url).host == lastHost) {
                fallbackStarted.complete(Unit)
                answer
            } else {
                val index = allRules.sources.indexOfFirst { URI(it.api).host == URI(url).host }
                waiting[index].complete(Unit)
                release.await()
                "{\"list\":[],\"pagecount\":1}"
            }
        }, searchGraceMs = 30L, requeryDelayMs = 10L)

        val lookup = async(start = CoroutineStart.UNDISPATCHED) { playback.prepareItem(item, 1) }
        for (started in waiting) withTimeout(1_000L) { started.await() }
        withTimeout(500L) { fallbackStarted.await() }
        release.complete(Unit)
        assertEquals(item.id, withTimeout(1_000L) { lookup.await() }.id)
    }

    @Test
    fun `cancelling one screen does not cancel a shared playback admission`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val playback = service { _, _ ->
            calls.incrementAndGet()
            asked.complete(Unit)
            answer.await()
            found("1")
        }
        val first = async { playback.prepareItem(item, 1) }
        asked.await()
        val second = async { playback.prepareItem(item, 1) }
        delay(15L)
        first.cancelAndJoin()
        answer.complete(Unit)
        assertEquals(item.id, withTimeout(800L) { second.await() }.id)
        assertEquals("Screens share one request per enabled source", 2, calls.get())
    }

    @Test
    fun `cancelling a preload does not cancel an active resolver awaiting it`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val playback = service { _, _ ->
            asked.complete(Unit)
            answer.await()
            "{\"list\":[],\"pagecount\":1}"
        }
        val preload = async { playback.resolve(item, 1) }
        asked.await()
        val active = async { runCatching { playback.resolve(item, 1) }.exceptionOrNull() }
        delay(20L)
        preload.cancelAndJoin()
        answer.complete(Unit)
        val result = withTimeout(1_000L) { active.await() }
        assertEquals("An active request must recover the cancelled shared resolution", Copy.Extra.NO_EPISODE, result?.message)
    }

    @Test
    fun `weak custom route candidates stay ahead of verified default route when custom route is primary`() = runBlocking {
        val site = TvBoxSite("route-a:station", "Custom Station", 3, "csp_Custom")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = true
            override fun enabledRouteOrder() = listOf("route-a", null)
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(
                TvBoxVod("1", item.title, playFrom = "线路", playUrl = "第1集\$https://custom.example.org/1.m3u8", siteKey = site.key),
            )
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            CatalogueFetcher { _, _ -> found("builtin") },
            searchGraceMs = 20L, weakSearchGraceMs = 40L, customRoutes = routes,
        )
        val listed = withTimeout(2_000L) { playback.sources(item, 1, complete = true).list }
        assertEquals("tvbox:route-a:station", listed.first().key)
        assertTrue("Built-in fallback must remain available", listed.any { !it.key.startsWith("tvbox:") })
    }

    @Test
    fun `weak TVBox result publishes after weak grace without waiting for slow sites`() = runBlocking {
        val fast = TvBoxSite("fast", "Fast", 3, "csp_Fast")
        val hung = TvBoxSite("hung", "Hung", 3, "csp_Hung")
        val releaseHung = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(fast, hung))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                if (site == hung) {
                    releaseHung.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return emptyList()
                }
                return listOf(TvBoxVod("1", item.title, playFrom = "播放", playUrl = "第1集\$https://media.example.org/1.m3u8", siteKey = site.key))
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            searchGraceMs = 15L, weakSearchGraceMs = 40L, catalogueTimeoutMs = 250, customRoutes = routes,
        )
        val started = System.nanoTime()
        try {
            assertEquals(item.id, withTimeout(1_000L) { playback.prepareItem(item, 1) }.id)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("Weak custom match waited ${elapsedMs}ms for hung site", elapsedMs < 450L)
            assertEquals("tvbox:fast", playback.sources(item, 1).list.first().key)
        } finally {
            releaseHung.countDown()
        }
    }

    @Test
    fun `TVBox detail omitting title and year preserves search metadata`() = runBlocking {
        val site = TvBoxSite("detail-loss", "Detail Loss", 3, "csp_DetailLoss")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(
                TvBoxVod("42", item.title, year = "2023年", typeName = "电视剧", siteKey = site.key),
            )
            override fun detail(site: TvBoxSite, vodId: String) = TvBoxVod(
                id = vodId, name = vodId, playFrom = "主线",
                playUrl = "第1集\$https://media.example.org/42-1.m3u8", siteKey = site.key,
            )
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 15L, weakSearchGraceMs = 40L, customRoutes = routes)
        assertEquals(item.id, withTimeout(1_500L) { playback.prepareItem(item, 1) }.id)
        assertEquals("tvbox:detail-loss", playback.sources(item, 1).list.single().key)
    }

    @Test
    fun `unapproved TVBox plugins surface plugin approval error instead of generic unavailable`() = runBlocking {
        val sites = listOf(
            TvBoxSite("jar-a", "Jar A", 3, "csp_JarA"),
            TvBoxSite("jar-b", "Jar B", 3, "csp_JarB"),
        )
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = sites)
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> =
                throw IllegalStateException(Copy.Extra.PLUGIN_APPROVAL_REQUIRED)
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 15L, customRoutes = routes)
        assertEquals(Copy.Extra.PLUGIN_APPROVAL_REQUIRED, errorOf { playback.prepareItem(item, 1) }.message)
    }

    @Test
    fun `unapproved TVBox plugins surface approval error when default route is primary and empty`() = runBlocking {
        val site = TvBoxSite("route-a:jar", "Jar", 3, "csp_Jar")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = true
            override fun enabledRouteOrder() = listOf(null, "route-a")
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> =
                throw IllegalStateException(Copy.Extra.PLUGIN_APPROVAL_REQUIRED)
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(), CatalogueFetcher { _, _ -> "{\"list\":[],\"pagecount\":1}" },
            searchGraceMs = 15L, customRoutes = routes,
        )
        assertEquals(Copy.Extra.PLUGIN_APPROVAL_REQUIRED, errorOf { playback.prepareItem(item, 1) }.message)
        assertEquals(Copy.Extra.PLUGIN_APPROVAL_REQUIRED, Copy.errorText(IllegalStateException(Copy.Extra.PLUGIN_APPROVAL_REQUIRED)))
    }

    @Test
    fun `built-in primary route publishes early without waiting for slow custom route`() = runBlocking {
        val slowSite = TvBoxSite("route-slow:station", "Slow Station", 3, "csp_Slow")
        val releaseCustom = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = true
            override fun enabledRouteOrder() = listOf(null, "route-slow")
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(slowSite))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                releaseCustom.await(3, java.util.concurrent.TimeUnit.SECONDS)
                return emptyList()
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            CatalogueFetcher { _, _ -> found("builtin-fast") },
            searchGraceMs = 20L, weakSearchGraceMs = 40L, customRoutes = routes,
        )
        val started = System.nanoTime()
        try {
            assertEquals(item.id, withTimeout(1_000L) { playback.prepareItem(item, 1) }.id)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("Built-in primary route waited ${elapsedMs}ms for slow custom route", elapsedMs < 400L)
        } finally {
            releaseCustom.countDown()
        }
    }

    @Test
    fun `TVBox detail with conflicting year is rejected instead of falling back to search record`() = runBlocking {
        val site = TvBoxSite("year-conflict", "Year Conflict", 3, "csp_YearConflict")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(
                TvBoxVod("42", item.title, year = "2023", typeName = "电视剧", siteKey = site.key),
            )
            override fun detail(site: TvBoxSite, vodId: String) = TvBoxVod(
                id = vodId, name = item.title, year = "1990", typeName = "电视剧",
                playFrom = "主线", playUrl = "第1集\$https://wrong.example.org/1990.m3u8", siteKey = site.key,
            )
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 15L, weakSearchGraceMs = 40L, customRoutes = routes)
        assertEquals(Copy.Extra.SOURCE_UNAVAILABLE, errorOf { playback.prepareItem(item, 1) }.message)
    }

    @Test
    fun `timed out blocking TVBox calls keep semaphore permits until completion`() = runBlocking {
        val sites = (1..24).map { number -> TvBoxSite("blocked-$number", "Blocked $number", 3, "csp_Blocked$number") }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = sites)
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                val nowActive = active.incrementAndGet()
                peak.accumulateAndGet(nowActive, Math::max)
                try {
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(180L)
                    while (release.count > 0 && System.nanoTime() < deadline) {
                        try {
                            release.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            // Simulate a synchronous spider call that ignores thread interruption.
                        }
                    }
                    return emptyList()
                } finally {
                    active.decrementAndGet()
                }
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            searchGraceMs = 15L, weakSearchGraceMs = 30L, catalogueTimeoutMs = 40, customRoutes = routes,
        )
        try {
            assertEquals(Copy.Extra.UNAVAILABLE, errorOf { playback.prepareItem(item, 1) }.message)
            assertTrue("Peak custom concurrency ${peak.get()} exceeded 12", peak.get() <= 12)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `fast TVBox site keeps its permit through detail while twelve slow sites saturate searches`() = runBlocking {
        val fast = TvBoxSite("fast-detail", "Fast Detail", 3, "csp_FastDetail")
        val slow = (1..12).map { number -> TvBoxSite("slow-$number", "Slow $number", 3, "csp_Slow$number") }
        val sites = listOf(fast) + slow
        val releaseSlow = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = sites)
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                if (site == fast) return listOf(TvBoxVod("42", item.title, year = "2023", typeName = "电视剧", siteKey = site.key))
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(300L)
                while (releaseSlow.count > 0 && System.nanoTime() < deadline) {
                    try {
                        releaseSlow.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                    }
                }
                return emptyList()
            }
            override fun detail(site: TvBoxSite, vodId: String) = if (site == fast) TvBoxVod(
                id = vodId, name = item.title, year = "2023", typeName = "电视剧",
                playFrom = "主线", playUrl = "第1集\$https://media.example.org/42.m3u8", siteKey = site.key,
            ) else null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            searchGraceMs = 15L, weakSearchGraceMs = 30L, catalogueTimeoutMs = 100, customRoutes = routes,
        )
        try {
            assertEquals(item.id, withTimeout(1_000L) { playback.prepareItem(item, 1) }.id)
            assertEquals("tvbox:fast-detail", playback.sources(item, 1).list.single().key)
        } finally {
            releaseSlow.countDown()
        }
    }

    @Test
    fun `route-ordered ranking still aligns episode runs globally across custom and default routes`() = runBlocking {
        val hints = WorkHints(aliases = listOf("合辑 第11-20集"))
        val site = TvBoxSite("route-a:ranged", "Ranged Station", 3, "csp_Ranged")
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = true
            override fun enabledRouteOrder() = listOf("route-a", null)
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(
                TvBoxVod(
                    id = "c1", name = "合辑", year = "2023", typeName = "电视剧",
                    playFrom = "线路",
                    playUrl = (1..20).joinToString("#") { "第${it}集\$https://custom.example.org/$it.m3u8" },
                    siteKey = site.key,
                ),
            )
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val builtInTwelve = (1..12).joinToString("#") { "第${it}集\$https://cdn.example.com/$it.m3u8" }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            CatalogueFetcher { _, _ -> found("builtin-12", builtInTwelve) },
            searchGraceMs = 20L, weakSearchGraceMs = 40L, customRoutes = routes,
        )
        val availability = withTimeout(2_000L) { playback.availability(item, hints = hints, complete = true) }
        assertEquals(10, availability.episodes)
        assertEquals(Copy.Extra.NO_EPISODE, errorOf { playback.prepareItem(item, 11, hints = hints) }.message)
    }

    @Test
    fun `complete TVBox search still queries aliases for queued sites after early publish`() = runBlocking {
        val alias = "测试剧别名"
        val hints = WorkHints(aliases = listOf(alias))
        val fastWeak = TvBoxSite("fast-weak", "Fast Weak", 3, "csp_FastWeak")
        val slow = (1..12).map { number -> TvBoxSite("slow-$number", "Slow $number", 3, "csp_Slow$number") }
        val fallback = TvBoxSite("fallback", "Fallback Alias", 3, "csp_Fallback")
        val sites = listOf(fastWeak) + slow + listOf(fallback)
        val headPublished = java.util.concurrent.CountDownLatch(1)
        val fallbackTerms = java.util.concurrent.CopyOnWriteArrayList<String>()
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig(sourceUrl = "https://config.example.org/tv", sites = sites)
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> = when (site) {
                fastWeak -> if (keyword == item.title) listOf(
                    TvBoxVod(
                        id = "weak-1", name = item.title, year = "", typeName = "",
                        playFrom = "弱线", playUrl = "第1集\$https://weak.example.org/1.m3u8", siteKey = site.key,
                    ),
                ) else emptyList()
                fallback -> {
                    fallbackTerms.add(keyword)
                    if (keyword == alias) listOf(
                        TvBoxVod(
                            id = "fb-1", name = alias, year = "2023", typeName = "电视剧",
                            playFrom = "备线", playUrl = "第1集\$https://fallback.example.org/1.m3u8", siteKey = site.key,
                        ),
                    ) else emptyList()
                }
                else -> {
                    headPublished.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    emptyList()
                }
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            searchGraceMs = 15L, weakSearchGraceMs = 25L, catalogueTimeoutMs = 3_000, customRoutes = routes,
        )
        try {
            assertEquals(item.id, withTimeout(1_000L) { playback.prepareItem(item, 1, hints = hints) }.id)
            headPublished.countDown()
            val full = withTimeout(2_000L) { playback.sources(item, 1, hints = hints, complete = true) }
            val keys = full.list.map { it.key }
            assertTrue("Expected fallback alias site in complete sources, got $keys (queried=$fallbackTerms)", "tvbox:fallback" in keys)
            assertTrue("Expected alias query on fallback site, got $fallbackTerms", alias in fallbackTerms)
            val cached = withTimeout(1_000L) { playback.sources(item, 1, hints = hints, complete = true) }
            assertTrue("Expected cached complete sources to retain tvbox:fallback", "tvbox:fallback" in cached.list.map { it.key })
        } finally {
            headPublished.countDown()
        }
    }

    @Test
    fun `early custom route snapshot preserves run alignment from already completed fallback route`() = runBlocking {
        val hints = WorkHints(aliases = listOf("合辑 第11-20集"))
        val primary = TvBoxSite("route-a:plain", "Plain", 3, "csp_Plain")
        val ranged = TvBoxSite("route-b:ranged", "Ranged", 3, "csp_Ranged")
        val slow = TvBoxSite("route-b:slow", "Slow", 3, "csp_Slow")
        val rangedReturned = java.util.concurrent.CountDownLatch(1)
        val releaseSlow = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override fun enabledRouteOrder() = listOf("route-a", "route-b")
            override suspend fun loadActiveConfig() = TvBoxConfig(
                sourceUrl = "https://config.example.org/tv", sites = listOf(primary, ranged, slow),
            )
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                if (site == slow) {
                    releaseSlow.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    return emptyList()
                }
                if (site == primary) {
                    rangedReturned.await(1, java.util.concurrent.TimeUnit.SECONDS)
                    Thread.sleep(60L)
                } else {
                    rangedReturned.countDown()
                }
                return listOf(
                    TvBoxVod(
                        id = site.key,
                        name = if (site == ranged) "合辑" else item.title,
                        year = "2023",
                        typeName = "电视剧",
                        playFrom = "播放",
                        playUrl = (1..20).joinToString("#") { "第${it}集\$https://media.example.org/${site.key}/$it.m3u8" },
                        siteKey = site.key,
                    ),
                )
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(), customRoutes = routes,
            searchGraceMs = 20L, weakSearchGraceMs = 30L, catalogueTimeoutMs = 2_000,
        )
        try {
            val early = withTimeout(1_000L) { playback.availability(item, hints) }
            assertEquals(10, early.episodes)
            assertEquals("tvbox:route-a:plain", withTimeout(1_000L) { playback.sources(item, 1, hints).list.single().key })
            releaseSlow.countDown()
            val complete = withTimeout(1_000L) { playback.availability(item, hints, complete = true) }
            assertEquals(10, complete.episodes)
            assertEquals(Copy.Extra.NO_EPISODE, errorOf { playback.prepareItem(item, 11, hints) }.message)
        } finally {
            releaseSlow.countDown()
        }
    }

    @Test
    fun `early mixed built-in snapshot preserves run alignment from completed fallback custom route`() = runBlocking {
        val hints = WorkHints(aliases = listOf("合辑 第11-20集"))
        val primaryCustom = TvBoxSite("route-a:plain", "Plain", 3, "csp_Plain")
        val ranged = TvBoxSite("route-b:ranged", "Ranged", 3, "csp_Ranged")
        val slow = TvBoxSite("route-b:slow", "Slow", 3, "csp_Slow")
        val customReady = java.util.concurrent.CountDownLatch(2)
        val releaseSlow = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = true
            override fun enabledRouteOrder() = listOf(null, "route-a", "route-b")
            override suspend fun loadActiveConfig() = TvBoxConfig(
                sourceUrl = "https://config.example.org/tv", sites = listOf(primaryCustom, ranged, slow),
            )
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                if (site == slow) {
                    releaseSlow.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    return emptyList()
                }
                val result = listOf(
                    TvBoxVod(
                        id = site.key,
                        name = if (site == ranged) "合辑" else item.title,
                        year = "2023",
                        typeName = "电视剧",
                        playFrom = "播放",
                        playUrl = (1..20).joinToString("#") { "第${it}集\$https://media.example.org/${site.key}/$it.m3u8" },
                        siteKey = site.key,
                    ),
                )
                customReady.countDown()
                return result
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val builtInTwenty = (1..20).joinToString("#") { "第${it}集\$https://cdn.example.com/$it.m3u8" }
        val playback = PlaybackService(
            { rules }, WarmMediaCache(),
            CatalogueFetcher { _, _ ->
                customReady.await(1, java.util.concurrent.TimeUnit.SECONDS)
                delay(60L)
                found("builtin-20", builtInTwenty)
            },
            searchGraceMs = 15L, weakSearchGraceMs = 25L, catalogueTimeoutMs = 2_000, customRoutes = routes,
        )
        try {
            val early = withTimeout(1_000L) { playback.availability(item, hints) }
            assertEquals(10, early.episodes)
            releaseSlow.countDown()
            val complete = withTimeout(1_000L) { playback.availability(item, hints, complete = true) }
            assertEquals(10, complete.episodes)
            assertEquals(Copy.Extra.NO_EPISODE, errorOf { playback.prepareItem(item, 11, hints) }.message)
        } finally {
            releaseSlow.countDown()
        }
    }

    @Test
    fun `TVBox site selection ignores route UUID and URL digits while preserving direct playback`() = runBlocking {
        val direct = TvBoxSite(
            "11111111-1115-4111-8115-111111111115:normal",
            "普通秒播",
            3,
            "https://api.example.org/115/189/123",
            crawlerKey = "normal",
        )
        val cloud = TvBoxSite(
            "11111111-4115-4116-8115-111111111116:mouou",
            "木偶4K",
            3,
            "csp_AiNewMuOu",
            crawlerKey = "csp_AiNewMuOu",
        )
        val baidu = TvBoxSite(
            "11111111-4115-4117-8115-111111111117:baidu",
            "百度网盘",
            3,
            "csp_Baidu",
            crawlerKey = "csp_Baidu",
        )
        var loggedIn = emptySet<CloudDriveProvider>()
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override fun configuredCloudProviders() = loggedIn
            override suspend fun loadActiveConfig() = TvBoxConfig("https://config.example.org/tv", sites = listOf(direct, cloud, baidu))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(TvBoxVod(
                id = site.key,
                name = item.title,
                year = "2023",
                typeName = "电视剧",
                siteKey = site.key,
                playFrom = if (site == direct) "普通" else "夸克原画\$\$\$普通",
                playUrl = if (site == direct) "第1集\$https://media.example.org/115.mp4"
                else "第1集\$quark_ep1\$\$\$第1集\$https://pan.baidu.com/s/share",
            ))
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = TvBoxPlayResult("https://media.example.org/play.mp4")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 15L, customRoutes = routes)
        assertEquals(listOf("tvbox:${direct.key}"), playback.sources(item, 1, complete = true).list.map { it.key })

        loggedIn = setOf(CloudDriveProvider.QUARK)
        playback.invalidateCaches()
        assertEquals(
            setOf("tvbox:${direct.key}", "tvbox:${cloud.key}"),
            playback.sources(item, 1, complete = true).list.map { it.key }.toSet(),
        )
    }

    @Test
    fun `credential changes clear cached catalogue and discard stale inflight results`() = runBlocking {
        val site = TvBoxSite("route:station", "Station", 3, "csp_Station", crawlerKey = "csp_Station")
        val generation = AtomicInteger(0)
        val oldStarted = java.util.concurrent.CountDownLatch(1)
        val releaseOld = java.util.concurrent.CountDownLatch(1)
        val newStarted = java.util.concurrent.CountDownLatch(1)
        val releaseNew = java.util.concurrent.CountDownLatch(1)
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override suspend fun loadActiveConfig() = TvBoxConfig("https://config.example.org/tv", sites = listOf(site))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> {
                val episodes = if (generation.get() == 0) {
                    oldStarted.countDown()
                    releaseOld.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    (1..2).joinToString("#") { "第${it}集\$https://media.example.org/old/$it.m3u8" }
                } else {
                    newStarted.countDown()
                    releaseNew.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    (1..3).joinToString("#") { "第${it}集\$https://media.example.org/new/$it.m3u8" }
                }
                return listOf(TvBoxVod(
                    id = "1",
                    name = item.title,
                    year = "2023",
                    typeName = "电视剧",
                    playFrom = "播放",
                    playUrl = episodes,
                    siteKey = site.key,
                ))
            }
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = error("Only catalogue lookup is needed")
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 10L, customRoutes = routes)
        val stale = async(Dispatchers.Default) { playback.availability(item, complete = true) }
        assertTrue(oldStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        generation.set(1)
        playback.invalidateCaches()
        val fresh = async(Dispatchers.Default) { playback.availability(item, complete = true) }
        assertTrue(newStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        releaseOld.countDown()
        releaseNew.countDown()
        assertEquals(3, withTimeout(2_000L) { fresh.await() }.episodes)
        assertEquals(3, withTimeout(2_000L) { stale.await() }.episodes)
        assertEquals(3, playback.knownAvailability(item.id)?.episodes)
        playback.invalidateCaches()
        assertEquals(null, playback.knownAvailability(item.id))
    }

    @Test
    fun `non-drpy tvbox cloud 4k playback disables publicMedia to preserve redirect headers`() = runBlocking {
        val cloudSite = TvBoxSite("wex:Wogg", "玩偶4K", 3, "csp_Wogg", crawlerKey = "csp_Wogg")
        val cloudUrl = "https://dl.example.org/download/ep1.mkv?auth=1"
        val cloudHeaders = mapOf(
            "Cookie" to "__pus=token123",
            "User-Agent" to "Mozilla/5.0 Quark",
            "Referer" to "https://pan.quark.cn/",
        )
        val routes = object : CustomRouteResolver {
            override fun hasActiveRoute() = true
            override fun usesBuiltInRoutes() = false
            override fun configuredCloudProviders() = setOf(CloudDriveProvider.QUARK)
            override suspend fun loadActiveConfig() = TvBoxConfig("https://config.example.org/wex", sites = listOf(cloudSite))
            override fun search(site: TvBoxSite, keyword: String, quick: Boolean) = listOf(
                TvBoxVod(
                    id = "wogg-1",
                    name = item.title,
                    year = "2023",
                    typeName = "电视剧",
                    playFrom = "夸克原画",
                    playUrl = "第1集\$quark-file-1",
                    siteKey = site.key,
                ),
            )
            override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? = null
            override fun play(site: TvBoxSite, flag: String, id: String) = TvBoxPlayResult(
                url = cloudUrl,
                headers = cloudHeaders,
                parse = false,
                jx = false,
            )
        }
        val playback = PlaybackService({ rules }, WarmMediaCache(), searchGraceMs = 10L, customRoutes = routes)
        val resolved = playback.resolve(item, 1, from = "tvbox:${cloudSite.key}")
        assertEquals(cloudUrl, resolved.url)
        assertEquals("mp4", resolved.format)
        assertEquals(false, resolved.publicMedia)
        assertEquals(cloudHeaders, resolved.headers)
    }
}
