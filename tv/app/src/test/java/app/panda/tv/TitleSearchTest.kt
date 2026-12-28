package app.panda.tv

import app.panda.tv.data.CatalogueCredit
import app.panda.tv.data.CatalogueSeries
import app.panda.tv.data.DoubanDataSource
import app.panda.tv.data.DataError
import app.panda.tv.data.DataErrorCode
import app.panda.tv.data.HttpReply
import app.panda.tv.data.MetadataFetcher
import app.panda.tv.data.TitleSearchIndex
import app.panda.tv.model.Copy
import app.panda.tv.model.Json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TitleSearchTest {
    @Test fun exactMovieVisibleBeforeCheckingNamesakeSeries() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            when {
                URI(url).path.endsWith("/search/movie") -> HttpReply(200,
                    """{"items":[{"id":"30","title":"逆爱","type":"movie","year":"2016"}]}""")
                URI(url).path == "/j/subject_suggest" -> HttpReply(200, "[]")
                else -> HttpReply(404, "{}")
            }
        })
        val order = mutableListOf<String>()
        val result = data.searchResults("逆爱", preview = { order.add(it.items.first().id) }) {
            order.add("catalogues")
            listOf(CatalogueCredit("db-42", "甲甲", CatalogueSeries("逆爱", 2025, listOf("剧情"), listOf("甲甲"))))
        }
        assertEquals(listOf("db-30", "catalogues"), order)
        assertEquals(listOf("db-42", "db-30"), result.items.map { it.id })
    }

    @Test fun `filtered cards and detail responses stay hidden even with independent listings`() = runBlocking {
        val filtered = """{"id":"42","title":"在途","type":"tv","genres":["情色"]}"""
        for (card in listOf(true, false)) {
            val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
                when {
                    URI(url).path.endsWith("/search/movie") -> HttpReply(200,
                        if (card) """{"items":[{"target":$filtered}]}""" else """{"items":[]}""")
                    URI(url).path == "/j/subject_suggest" -> HttpReply(200, "[]")
                    card -> HttpReply(403, "{}")
                    else -> HttpReply(200, filtered)
                }
            })
            val series = CatalogueSeries("在途", 2026, listOf("剧情", "同性"), listOf("甲甲"))
            val result = data.searchResults("在途") { listOf(CatalogueCredit("db-42", "甲甲", series)) }
            assertTrue(result.items.isEmpty())
        }
    }

    @Test fun recheckedSeriesKeepsItsCacheOnlyDuringAnOutage() = runBlocking {
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) + 1
        val series = CatalogueSeries("在途", year, listOf("剧情"), listOf("甲甲"))
        val credits = listOf(CatalogueCredit("db-42", "甲甲", series))
        for (outage in listOf(false, true)) {
            var missing = true
            val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
                when {
                    URI(url).path.endsWith("/search/movie") -> HttpReply(200,
                        """{"items":[{"id":"30","title":"在途","type":"movie"}]}""")
                    URI(url).path == "/j/subject_suggest" -> HttpReply(200, "[]")
                    missing -> HttpReply(404, "{}")
                    outage -> HttpReply(503, "{}")
                    else -> HttpReply(200, """{"id":"42","title":"在途","type":"tv","genres":["情色"]}""")
                }
            })
            assertTrue(data.searchResults("在途") { credits }.items.first().catalogueFallback)
            missing = false
            val preview = mutableListOf<String>()
            val result = data.searchResults("在途", preview = { rows -> preview.addAll(rows.items.map { it.id }) }) { credits }
            val expected = if (outage) listOf("db-30", "db-42") else listOf("db-30")
            assertEquals(expected, result.items.map { it.id })
            assertEquals(listOf("db-30"), preview)
            assertEquals(expected, data.searchResults("在途") { emptyList() }.items.map { it.id })
        }
    }

    private fun asset(name: String): String = listOf(File("src/main/assets/$name"), File("app/src/main/assets/$name"))
        .first { it.exists() }.readText(Charsets.UTF_8)

    private val index by lazy { TitleSearchIndex(asset("search-initials.json"), asset("search-titles.tsv")) }

    @Test
    fun `a missing page preserves results and a fallback can retry the primary immediately`() = runBlocking {
        var blocked = true
        var missing = true
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            when {
                uri.path == "/j/subject_suggest" -> HttpReply(200, """[{"id":"41","type":"movie","url":"https://movie.douban.com/subject/41/"}]""")
                uri.path.endsWith("/movie/41") -> HttpReply(200, """{"id":"41","title":"回归"}""")
                blocked -> HttpReply(403, "{}")
                uri.rawQuery.contains("start=0") -> HttpReply(200, """{"total":51,"items":[{"id":"41","title":"回归"},{"id":"41","title":"回归"}]}""")
                missing -> HttpReply(404, "{}")
                else -> HttpReply(200, """{"total":51,"items":[{"id":"42","title":"回归续集"}]}""")
            }
        })
        assertTrue(data.searchResults("回归").incomplete)
        blocked = false
        val partial = data.searchResults("回归")
        assertTrue(partial.incomplete)
        assertEquals(listOf("db-41"), partial.items.map { it.id })
        missing = false
        val complete = data.searchResults("回归")
        assertFalse(complete.incomplete)
        assertEquals(listOf("db-41", "db-42"), complete.items.map { it.id })
        assertEquals(listOf("db-41"), data.suggest("回归").map { it.id })
    }

    @Test
    fun `confirmed actor credits restore a missing listing and an unavailable detail`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            when {
                uri.path.endsWith("/search/movie") -> HttpReply(200, """{"items":[]}""")
                uri.path == "/j/subject_suggest" -> if (uri.query == "q=测试演员") HttpReply(200,
                    """[{"id":"91","type":"celebrity","title":"测试演员","url":"https://movie.douban.com/celebrity/91/"}]""") else HttpReply(200, "[]")
                uri.path.endsWith("/celebrity/91/works") -> HttpReply(200, """{"total":3,"works":[
                    {"roles":["演员 (饰 主角)"],"work":{"id":"50","title":"剧名","type":"tv"}},
                    {"roles":["演员"],"work":{"id":"51","title":"剧名","type":"tv"}},
                    {"roles":["导演"],"work":{"id":"52","title":"导演作品","type":"tv"}}]}""")
                else -> HttpReply(403, "{}")
            }
        })
        val title = data.searchResults("剧名泰语") { listOf(CatalogueCredit("db-50", "测试演员")) }
        assertEquals("db-50", title.items.single().id)
        assertEquals("db-50", data.searchResults("剧名（国语版）").items.single().id)
        assertEquals("剧名", data.detail("db-50").title)
        assertTrue(data.related("db-50").isEmpty())
        val result = data.searchResults("测试演员")
        assertEquals(setOf("db-50", "db-51"), result.actors.single().workIds)
        assertEquals(3, data.personWorks("91").items.size)
        assertEquals("导演作品", data.subject("db-52").title)
        assertEquals("db-52", data.searchResults("导演作品").items.single().id)
    }

    @Test
    fun `empty actor works recovers from film collection and cast billing and paginates it`() = runBlocking {
        fun film(id: String, title: String, role: String = "演员") =
            """{"roles":["$role"],"subject":{"id":"$id","title":"$title","subtype":"movie","type":"subject","extra":{"short_info":"1985 / 中国香港 / 喜剧 动作 / 成龙 / 成龙 林青霞","rating_group":{"rating":{"value":8.3}}},"cover":{"large":{"url":"https://img3.doubanio.com/view/poster.jpg"}}}}"""
        fun card(id: String, title: String, line: String) =
            """{"target_type":"movie","target":{"id":"$id","title":"$title","card_subtitle":"$line"}}"""
        val extraCards = (0 until 28).joinToString(",") { i ->
            card("${100 + i}", "影片$i", "1990 / 中国香港 / 动作 / 导演 / 成龙")
        }
        val primaryItems = listOf(
            card("1", "警察故事", "中国香港 / 动作 / 成龙 / 成龙 林青霞"),
            card("2", "望夫成龙", "中国香港 / 喜剧 / 梁家树 / 周星驰 吴君如"),
            card("3", "仅导演", "中国大陆 / 动作 / 成龙 / 甲 乙"),
            card("4", "同名片段", "中国大陆 / 剧情 / 导演 / 李成龙"),
            card("5", "角色冲突", "中国大陆 / 动作 / 导演 / 成龙"),
            card("6", "缺少一栏", "中国大陆 / 动作 / 成龙"),
            """{"id":"7","title":"不同演员","actors":[{"name":"成龙","id":"11"}]}""",
            """{"id":"8","title":"确切人物","actors":[{"name":"Jackie Chan","id":"1054531"}]}""",
            extraCards,
        ).joinToString(",")
        val collectionWorks = listOf(
            film("1", "警察故事"),
            film("9", "功夫熊猫", "演员 - 配音"),
            film("5", "角色冲突", "导演"),
            film("invalid", "无效编号"),
            """{"roles":["演员"],"subject":{"id":"99","subtype":"book","title":"图书"}}""",
            """{"roles":["演员"],"subject":{"id":"98","subtype":"tv","title":"过滤","genres":["情色"]}}""",
        ).joinToString(",")
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            when (URI(url).path) {
                "/rexxar/api/v2/celebrity/1054531/works" -> HttpReply(200, """{"total":0,"works":[]}""")
                "/rexxar/api/v2/celebrity/1054531" -> HttpReply(200, """{"id":"27260298","subtype":"person","title":"成龙"}""")
                "/rexxar/api/v2/elessar/subject/27260298/" -> HttpReply(200,
                    """{"id":"27260298","title":"成龙","subtype":"person","modules":[{"type":"work_collections","payload":{"collections":[{"title":"音乐","works":[${film("90", "非影视")}]},{"title":"影视","total":327,"works":[$collectionWorks]}]}}]}""")
                "/j/subject_suggest" -> HttpReply(200,
                    """[{"id":"1054531","type":"celebrity","title":"成龙","url":"https://movie.douban.com/celebrity/1054531/"}]""")
                "/rexxar/api/v2/search/movie" -> HttpReply(200, """{"items":[$primaryItems]}""")
                else -> HttpReply(403, "{}")
            }
        })

        val results = data.searchResults("成龙")
        assertFalse(results.incomplete)
        val ids = results.actors.single().workIds
        assertEquals(31, ids.size)
        assertTrue(setOf("db-1", "db-9", "db-8").all { it in ids })
        assertEquals(setOf("db-2", "db-3", "db-4", "db-5", "db-6", "db-7"), results.items.map { it.id }.filter { it !in ids }.toSet())
        val featured = results.items.first { it.id == "db-1" }
        assertEquals(1985, featured.year)
        assertEquals(8.3, featured.score)
        assertEquals("https://img3.doubanio.com/view/poster.jpg", featured.poster)
        val first = data.personWorks("1054531")
        assertEquals(30, first.items.size)
        assertEquals("f30", first.next)
        val second = data.personWorks("1054531", first.next)
        assertEquals(2, second.items.size)
        assertEquals(null, second.next)
        val all = (first.items + second.items).map { it.id }.toSet()
        assertEquals(ids + "db-5", all)
        val invalidZero = runCatching { data.personWorks("1054531", "f0") }.exceptionOrNull()
        assertTrue(invalidZero is DataError && invalidZero.code == DataErrorCode.INVALID_INPUT)
        val invalidStep = runCatching { data.personWorks("1054531", "f2") }.exceptionOrNull()
        assertTrue(invalidStep is DataError && invalidStep.code == DataErrorCode.INVALID_INPUT)
        val invalid = runCatching { data.personWorks("1054531", "f60") }.exceptionOrNull()
        assertTrue(invalid is DataError && invalid.code == DataErrorCode.INVALID_INPUT)
    }

    @Test
    fun `does not assign name-only credits to namesakes and retries a mismatched person collection`() = runBlocking {
        var mismatch = true
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            when (URI(url).path) {
                "/rexxar/api/v2/search/movie" -> HttpReply(200, """{"items":[
                    {"id":"42","title":"在途","type":"tv","actors":[{"name":"同名演员"}]},
                    {"id":"43","title":"在途二","type":"tv","actors":[{"id":"22","name":"同名演员"}]}]}""")
                "/j/subject_suggest" -> HttpReply(200, """[
                    {"id":"21","type":"celebrity","title":"同名演员","url":"https://movie.douban.com/celebrity/21/"},
                    {"id":"22","type":"celebrity","title":"同名演员","url":"https://movie.douban.com/celebrity/22/"}]""")
                "/rexxar/api/v2/celebrity/21/works", "/rexxar/api/v2/celebrity/22/works" -> HttpReply(200, """{"total":0,"works":[]}""")
                "/rexxar/api/v2/celebrity/21" -> HttpReply(200, """{"id":"321","subtype":"person","title":"同名演员"}""")
                "/rexxar/api/v2/celebrity/22" -> HttpReply(200, """{"title":"同名演员"}""")
                "/rexxar/api/v2/elessar/subject/321/" -> HttpReply(200,
                    """{"id":"${if (mismatch) "322" else "321"}","subtype":"person","title":"同名演员","modules":[{"type":"work_collections","payload":{"collections":[{"title":"影视","works":[{"roles":["主演"],"subject":{"id":"42","title":"在途","subtype":"tv"}}]}]}}]}""")
                else -> HttpReply(403, "{}")
            }
        })
        val partial = data.searchResults("同名演员")
        assertTrue(partial.incomplete)
        assertEquals(listOf(emptySet(), setOf("db-43")), partial.actors.map { it.workIds })
        mismatch = false
        val recovered = data.searchResults("同名演员")
        assertFalse(recovered.incomplete)
        assertEquals(listOf(setOf("db-42"), setOf("db-43")), recovered.actors.map { it.workIds })
        assertEquals(listOf("db-43"), data.personWorks("22").items.map { it.id })
    }

    @Test
    fun `actor results retain working credits and retry a missing works page`() = runBlocking {
        var failed = true
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            when (val path = URI(url).path) {
                "/j/subject_suggest" -> HttpReply(200, """[
                    {"id":"91","type":"celebrity","title":"测试演员","url":"https://movie.douban.com/celebrity/91/"},
                    {"id":"92","type":"celebrity","title":"测试演员","url":"https://movie.douban.com/celebrity/92/"}]""")
                "/rexxar/api/v2/search/movie" -> HttpReply(200, """{"items":[]}""")
                else -> {
                    val id = path.substringBeforeLast('/').substringAfterLast('/')
                    if (id == "91" && failed) HttpReply(403, "{}")
                    else HttpReply(200, """{"works":[{"roles":["演员"],"work":{"id":"$id","title":"剧名","type":"tv"}}]}""")
                }
            }
        })
        val partial = data.searchResults("测试演员")
        assertTrue(partial.incomplete)
        assertEquals("db-92", partial.items.single().id)
        failed = false
        val result = data.searchResults("测试演员")
        assertFalse(result.incomplete)
        assertEquals(listOf("db-91", "db-92"), result.items.map { it.id })
    }

    @Test
    fun `verified actor credits survive a title outage`() = runBlocking {
        for (brokenTitle in listOf(false, true)) {
            var lookups = 0
            val hints = mutableListOf(mapOf("id" to "91", "type" to "celebrity", "title" to "测试演员",
                "url" to "https://movie.douban.com/celebrity/91/"))
            if (brokenTitle) hints.add(mapOf("id" to "99", "type" to "movie", "url" to "https://movie.douban.com/subject/99/"))
            val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
                when (URI(url).path) {
                    "/j/subject_suggest" -> {
                        lookups++
                        HttpReply(200, Json.stringify(hints))
                    }
                    "/rexxar/api/v2/celebrity/91/works" -> HttpReply(200,
                        """{"works":[{"roles":["演员"],"work":{"id":"50","title":"剧名","type":"tv"}}]}""")
                    else -> HttpReply(403, "{}")
                }
            })
            val result = data.searchResults("测试演员")
            assertTrue(result.incomplete)
            assertEquals("db-50", result.items.single().id)
            assertEquals(setOf("db-50"), result.actors.single().workIds)
            assertEquals(1, lookups)
        }
    }

    @Test
    fun `hot searches retain a valid chart if its sibling fails`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            if (url.endsWith("tab=movie")) HttpReply(404, "{}")
            else HttpReply(200, """{"success":true,"data":{"cards":[{"component":"tabImgInfoList","content":[{"content":[{"title":"三体","Sa":"fyb_teleplay","hotScore":{"value":100,"desc":"热搜指数"}}]}]}]}}""")
        })
        assertEquals(listOf("三体"), data.hotSearches())
    }

    @Test
    fun `initial matching and query vocabulary match desktop golden cases`() {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("golden-vectors.json"))
        val vectors = Json.parseObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        val cases = Json.row(vectors["titleSearch"])
        assertEquals(Json.list(cases["topics"]), TitleSearchIndex.searchTopics.toList())
        for (raw in Json.list(cases["suggestions"])) {
            val test = Json.row(raw)
            assertEquals(Json.list(test["ids"]), TitleSearchIndex.suggestedSubjectIds(test["input"]))
        }
        assertTrue("A fresh install needs a complete title index", index.size > 20_000)
        assertEquals("蜡笔小新", index.hints("LBXX").first())
        assertEquals("蜡笔小新", index.hints("LABIXIAOXIN").first())
        assertEquals("甄嬛传", index.hints("zhenhuanzhuan").first())
        assertEquals("重庆森林", index.hints("chong qing sen lin").first())
        assertEquals("长安的荔枝", index.hints("chang'andelizhi").first())
        assertEquals("名侦探柯南百万美元的五棱星", index.hints("mingzhentankenanbaiwanmeiyuandewulengxing").first())
        assertEquals("你却爱着一个他泰语", index.completeTerms("nqaz").first())
        for (raw in Json.list(cases["queries"])) {
            val test = Json.row(raw)
            val query = test["query"] as String
            assertEquals(query, test["initial"], TitleSearchIndex.initialQuery(query))
            assertEquals(query, Json.list(test["terms"]), index.terms(query))
        }
        for (raw in Json.list(cases["matches"])) {
            val test = Json.row(raw)
            val score = index.score(test["title"] as String, test["query"] as String)
            if (test["score"] == null) assertFalse("${test["title"]}/${test["query"]}", score.isFinite())
            else assertEquals("${test["title"]}/${test["query"]}", (test["score"] as Number).toDouble(), score, .000001)
        }
    }

    @Test
    fun `the first search action is independent of metadata and playback responses`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { _, _ -> error("Unexpected network request") }, titleIndex = { index })
        for (query in listOf("LBXX", "labixiaoxin", "蜡笔小新", " 《蜡笔小新》 ")) {
            assertEquals("蜡笔小新", data.suggestedKeyword(query))
        }
        for (query in listOf("ＭＶ", "mw", "man wei", "Marvel", "漫威")) {
            assertEquals("漫威", data.suggestedKeyword(query))
        }
        assertEquals("未收录的片名", data.suggestedKeyword("未收录的片名"))
    }

    @Test
    fun `an exact series found after the suggestions cap beats films and removes fuzzy recommendations`() = runBlocking {
        val sequels = (1..10).map {
            mapOf("id" to it.toString(), "title" to "蜡笔小新：剧场版$it", "type" to "movie", "genres" to listOf("动画"))
        }
        val rows = sequels + listOf(
            mapOf("id" to "11", "title" to "大嘴巴嘟嘟"),
            mapOf("id" to "12", "title" to "蜡笔小新", "type" to "tv", "genres" to listOf("动画")),
            mapOf("id" to "13", "title" to "小白", "aka" to listOf("蜡笔小新外传")),
        )
        val data = DoubanDataSource(fetcher = MetadataFetcher { _, _ ->
            HttpReply(200, Json.stringify(mapOf("total" to rows.size, "items" to rows)))
        }, titleIndex = { index })
        for (query in listOf("蜡笔小新", "LBXX", "labixiaoxin", "《蜡笔小新》")) {
            val result = data.searchResults(query)
            assertEquals("蜡笔小新", result.keyword)
            assertEquals("db-12", result.exactId)
            assertEquals("db-12", result.items.first().id)
            assertEquals(Copy.Search.ANIMATED_SERIES, result.category(result.items.first()))
            assertEquals(Copy.Search.ANIMATED_FILM, result.category(result.items[1]))
            assertTrue(result.items.none { it.id == "db-11" })
            assertTrue(result.items.any { it.id == "db-13" })
            assertEquals("db-12", data.suggest(query).first().id)
        }
    }

    @Test
    fun `different works with the same exact title stay together without picking an arbitrary version`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { _, _ ->
            HttpReply(200, """{"total":3,"items":[{"id":"1","title":"三体：动画版"},
                {"id":"2","title":"三体","type":"tv"},{"id":"3","title":"三体","type":"movie"}]}""")
        })
        val found = data.searchResults("三体")
        assertEquals(null, found.exactId)
        assertEquals(listOf("db-2", "db-3", "db-1"), found.items.map { it.id })
    }

    @Test
    fun `LBXX searches real Chinese titles without a prepopulated metadata cache`() = runBlocking {
        val fetcher = MetadataFetcher { url, _ ->
            val q = URI(url).rawQuery.split('&').associate {
                val pair = it.split('=', limit = 2)
                pair[0] to URLDecoder.decode(pair[1], "UTF-8")
            }["q"]
            val items = if (q == "蜡笔小新") listOf(
                mapOf("target_type" to "tv", "target" to mapOf("id" to "1431683", "title" to "蜡笔小新", "type" to "tv", "genres" to listOf("动画"))),
                mapOf("target_type" to "movie", "target" to mapOf("id" to "35693381", "title" to "蜡笔小新：好别致的影分身", "type" to "movie", "genres" to listOf("动画"))),
            ) else emptyList()
            HttpReply(200, Json.stringify(mapOf("total" to items.size, "items" to items)))
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })
        assertEquals(listOf("db-1431683", "db-35693381"), data.search("LBXX").map { it.id })
        assertEquals(listOf("db-1431683", "db-35693381"), data.suggest("lbxx").map { it.id })
        assertEquals(listOf("db-1431683", "db-35693381"), data.search("labixiaoxin").map { it.id })
    }

    @Test
    fun `topic initials and pinyin retain related films from the Chinese query only`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            if (URI(url).path.endsWith("/movie/recommend")) return@MetadataFetcher HttpReply(200, """{"items":[]}""")
            val query = URI(url).rawQuery.split('&').first { it.startsWith("q=") }.substringAfter('=')
            val titles = when (URLDecoder.decode(query, "UTF-8")) {
                "漫威" -> listOf("1" to "复仇者联盟", "2" to "漫威丧尸")
                "MW", "manwei", "man wei" -> listOf("3" to "无关结果")
                else -> emptyList()
            }
            HttpReply(200, Json.stringify(mapOf("total" to titles.size, "items" to titles.map { (id, title) ->
                mapOf("id" to id, "title" to title, "type" to "movie")
            })))
        }, titleIndex = { index })
        for (query in listOf("MW", "MV", "manwei", "man wei", "漫威")) {
            assertEquals("漫威", data.titleHints(query).first())
            assertEquals(listOf("漫威丧尸", "复仇者联盟"), data.search(query).map { it.title })
        }
    }

    @Test
    fun `a topic results page includes popular tagged films alongside literal matches`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            if (URI(url).path.endsWith("/movie/recommend")) {
                HttpReply(200, """{"items":[{"id":"3","title":"复仇者联盟5"},
                    {"id":"4","title":"复仇者联盟","rating":{"value":8.3}}]}""")
            } else {
                HttpReply(200, """{"total":3,"items":[{"id":"1","title":"漫威丧尸"},
                    {"id":"2","title":"漫威616"},{"id":"4","title":"复仇者联盟"}]}""")
            }
        })
        for (query in listOf("MV", "漫威")) {
            val result = data.searchResults(query)
            assertEquals("漫威", result.keyword)
            assertEquals(listOf("db-1", "db-4", "db-3", "db-2"), result.items.map { it.id })
        }
    }

    @Test
    fun `a topic suggestion combines literal titles with tagged films without expanding unrelated initials`() = runBlocking {
        val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            val params = uri.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val titles = if (uri.path.endsWith("/movie/recommend")) {
                requested.add("tag=" + params["tags"])
                listOf("1" to "复仇者联盟", "2" to "漫威丧尸", "3" to "钢铁侠")
            } else {
                requested.add("q=" + params["q"])
                listOf("2" to "漫威丧尸", "4" to "魔屋", "5" to "美味")
            }
            HttpReply(200, Json.stringify(mapOf("total" to titles.size, "items" to titles.map { (id, title) ->
                mapOf("id" to id, "title" to title, "type" to "movie")
            })))
        }, titleIndex = { index })
        for (query in listOf("MW", "m v", "ＭＶ", "manwei", "man wei", "漫威")) {
            val result = data.searchResults(query, suggestions = true)
            assertEquals("漫威", result.topic)
            assertEquals(listOf("漫威丧尸", "复仇者联盟", "钢铁侠"), result.items.map { it.title })
        }
        assertEquals(listOf("q=漫威", "tag=漫威"), requested.sorted())
    }

    @Test
    fun `Chinese autocomplete accepts a partial title or alias and discards unrelated cards`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { _, _ ->
            HttpReply(200, """{"total":3,"items":[{"id":"1","title":"银河护卫队：圣诞特别篇"},
                {"id":"2","title":"星际异攻队","aka":["银河护卫队"]},{"id":"3","title":"无关作品"}]}""")
        })
        assertEquals(listOf("db-1", "db-2"), data.suggest("银河 护卫").map { it.id })
        assertTrue(data.suggest("：").isEmpty())
        assertEquals(3, data.search("银河 护卫").size)
    }

    @Test
    fun `an unavailable tag service still yields related suggestions from the topic query`() = runBlocking {
        val timeouts = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, timeout ->
            if (URI(url).path.endsWith("/movie/recommend")) {
                timeouts.add(timeout)
                HttpReply(503, "{}")
            } else HttpReply(200, """{"total":1,"items":[{"id":"1","title":"惊奇队长"}]}""")
        })
        assertEquals(listOf("惊奇队长"), data.suggest("MW").map { it.title })
        assertEquals(listOf(1800), timeouts.toList())
    }

    @Test
    fun `a blocking tag read cannot delay available topic results past the recommendation budget`() = runBlocking {
        val release = CountDownLatch(1)
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            if (URI(url).path.endsWith("/movie/recommend")) {
                release.await(6, TimeUnit.SECONDS)
                HttpReply(200, """{"items":[{"id":"2","title":"钢铁侠"}]}""")
            } else HttpReply(200, """{"total":1,"items":[{"id":"1","title":"漫威丧尸"}]}""")
        })
        try {
            val items = withTimeout(3500L) { data.suggest("MW") }
            assertEquals(listOf("漫威丧尸"), items.map { it.title })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `initial queries reject unrelated raw matches and keep English search`() = runBlocking {
        val fetcher = MetadataFetcher { url, _ ->
            val q = URI(url).rawQuery.split('&').associate {
                val pair = it.split('=', limit = 2)
                pair[0] to URLDecoder.decode(pair[1], "UTF-8")
            }["q"]
            val titles = when (q) {
                "LBXX" -> listOf("1" to "蜡笔小新", "9" to "暗域魔舰")
                "蜡笔小新" -> listOf("1" to "蜡笔小新")
                "Interstellar" -> listOf("10" to "星际穿越", "11" to "星际穿越：从科学到银幕")
                else -> emptyList()
            }
            HttpReply(200, Json.stringify(mapOf("total" to titles.size, "items" to titles.map { (id, title) ->
                mapOf("id" to id, "title" to title, "type" to "tv", "genres" to listOf("动画"))
            })))
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })
        assertEquals(listOf("db-1"), data.search("LBXX").map { it.id })
        assertEquals(listOf("db-10", "db-11"), data.search("Interstellar").map { it.id })
    }

    @Test
    fun `a topic at the top of ambiguous initials keeps the other matching titles`() = runBlocking {
        val fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            val query = uri.rawQuery?.split('&')?.associate {
                val pair = it.split('=', limit = 2)
                pair[0] to URLDecoder.decode(pair[1], "UTF-8")
            }?.get("q")
            val titles = when (query) {
                "高达" -> listOf("1" to "高达")
                "归队" -> listOf("2" to "归队")
                "光点" -> listOf("3" to "光点")
                else -> emptyList()
            }
            HttpReply(200, Json.stringify(mapOf("total" to titles.size, "items" to titles.map { (id, title) ->
                mapOf("id" to id, "title" to title, "type" to "movie")
            })))
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })

        val result = data.searchResults("GD")
        assertEquals(null, result.topic)
        assertEquals("GD", result.keyword)
        assertEquals(setOf("高达", "归队", "光点"), result.items.map { it.title }.toSet())
        assertTrue(data.suggest("GD").any { it.title == "归队" })
    }

    @Test
    fun `literal titles, original names and aliases take precedence over a single expansion`() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { url, _ ->
            val query = URI(url).rawQuery.substringAfter("q=").substringBefore('&')
            val items = when (URLDecoder.decode(query, "UTF-8")) {
                "Up" -> """[{"id":"1","title":"飞屋环游记","original_title":"Up"},{"id":"2","title":"UP"}]"""
                "U盘" -> """[{"id":"3","title":"U盘"}]"""
                "Dune" -> """[{"id":"4","title":"沙丘","aka":["Dune"]}]"""
                "敦厄" -> """[{"id":"5","title":"敦厄"}]"""
                else -> "[]"
            }
            HttpReply(200, """{"items":$items}""")
        }, titleIndex = { index })
        for (suggestions in listOf(false, true)) {
            val up = data.searchResults("Up", suggestions)
            assertEquals("Up", up.keyword)
            assertEquals(listOf("UP", "飞屋环游记"), up.items.map { it.title })
            val dune = data.searchResults("Dune", suggestions)
            assertEquals("Dune", dune.keyword)
            assertEquals(listOf("沙丘"), dune.items.map { it.title })
        }
    }

    @Test
    fun `blocked search falls back to identity hints and reads canonical TV metadata`() = runBlocking {
        val requested = ArrayList<String>()
        val fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            requested.add(uri.path)
            val q = uri.rawQuery?.split('&')?.associate {
                val pair = it.split('=', limit = 2)
                pair[0] to URLDecoder.decode(pair[1], "UTF-8")
            }?.get("q")
            when {
                uri.path.endsWith("/search/movie") -> HttpReply(403, "{}")
                uri.path == "/j/subject_suggest" -> HttpReply(200, Json.stringify(if (q == "蜡笔小新") listOf(
                    mapOf("id" to "1431683", "type" to "movie", "url" to "https://movie.douban.com/subject/1431683/"),
                    mapOf("id" to "100", "type" to "celebrity", "url" to "https://movie.douban.com/subject/100/"),
                ) else emptyList()))
                uri.path.endsWith("/movie/1431683") -> HttpReply(200, Json.stringify(mapOf("id" to "1431683", "title" to "蜡笔小新", "type" to "tv", "genres" to listOf("动画"), "episodes_count" to 10)))
                else -> error("Unexpected request ${uri.path}")
            }
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })
        val found = data.search("LBXX")
        assertEquals(listOf("db-1431683"), found.map { it.id })
        assertEquals("anime", found.first().type.wire)
        assertEquals(null, found.first().episodes)
        assertFalse(requested.contains("/rexxar/api/v2/movie/100"))
    }

    @Test
    fun `an empty raw initials response cannot hide a failed Chinese query`() = runBlocking {
        val fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            val query = uri.rawQuery?.split('&')?.associate {
                val pair = it.split('=', limit = 2)
                pair[0] to URLDecoder.decode(pair[1], "UTF-8")
            }?.get("q")
            when {
                uri.path.endsWith("/search/movie") -> if (query == "LBXX")
                    HttpReply(200, Json.stringify(mapOf("total" to 0, "items" to emptyList<Any>()))) else HttpReply(403, "{}")
                uri.path == "/j/subject_suggest" -> HttpReply(200, Json.stringify(listOf(
                    mapOf("id" to "1431683", "type" to "movie", "url" to "https://movie.douban.com/subject/1431683/"),
                )))
                uri.path.endsWith("/movie/1431683") -> HttpReply(400, "{}")
                else -> error("Unexpected request ${uri.path}")
            }
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })
        val failure = runCatching { data.search("LBXX") }.exceptionOrNull()
        assertTrue("A failed Chinese query must remain an error", failure is DataError)
        assertEquals(DataErrorCode.UPSTREAM, (failure as DataError).code)
    }

    @Test
    fun `empty suggestion fallbacks do not turn blocked searches into empty results`() = runBlocking {
        val fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            when {
                uri.path.endsWith("/search/movie") -> HttpReply(403, "{}")
                uri.path == "/j/subject_suggest" -> HttpReply(200, "[]")
                uri.path == "/j/search_suggest" -> HttpReply(200, "{\"cards\":[]}")
                else -> error("Unexpected request ${uri.path}")
            }
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })
        for (query in listOf("未命中的查询", "另一个查询")) {
            val failure = runCatching { data.search(query) }.exceptionOrNull()
            assertTrue("A blocked request must retain its retry action", failure is DataError)
            assertEquals(DataErrorCode.UPSTREAM, (failure as DataError).code)
        }
    }

    @Test
    fun `a search with no verified fallback retries the primary query immediately`() = runBlocking {
        var blocked = true
        val fetcher = MetadataFetcher { url, _ ->
            val uri = URI(url)
            when {
                uri.path.endsWith("/search/movie") -> if (blocked) HttpReply(403, "{}") else HttpReply(200, Json.stringify(mapOf(
                    "total" to 1, "items" to listOf(mapOf("id" to "26647087", "title" to "三体", "type" to "tv")),
                )))
                uri.path == "/j/subject_suggest" -> HttpReply(200, "[]")
                uri.path == "/j/search_suggest" -> HttpReply(200, "{\"cards\":[]}")
                else -> error("Unexpected request ${uri.path}")
            }
        }
        val data = DoubanDataSource(fetcher = fetcher, titleIndex = { index })
        assertTrue(runCatching { data.search("三体") }.exceptionOrNull() is DataError)
        blocked = false
        assertEquals(listOf("db-26647087"), data.search("三体").map { it.id })
    }
}
