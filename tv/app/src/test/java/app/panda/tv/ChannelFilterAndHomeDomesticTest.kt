package app.panda.tv

import app.panda.tv.data.DoubanDataSource
import app.panda.tv.data.HttpReply
import app.panda.tv.data.MetadataFetcher
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Json
import app.panda.tv.model.MediaType
import app.panda.tv.model.Shelf
import app.panda.tv.model.StateAction
import app.panda.tv.state.ChannelFilterStore
import app.panda.tv.state.UserStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLDecoder

class ChannelFilterAndHomeDomesticTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun `channel filter store persists per channel and drops invalid entries`() {
        val file = File(temporaryFolder.newFolder("filters"), "channel-filters.json")
        val store = ChannelFilterStore(file)
        assertEquals(ChannelQuery(), store.load(MediaType.TV))

        val tvQuery = ChannelQuery(
            sort = "score",
            genres = setOf("古装", "不存在的类型"),
            regions = setOf("中国大陆"),
            years = setOf("2025", "1800"),
        )
        store.save(MediaType.TV, tvQuery)
        store.save(MediaType.MOVIE, ChannelQuery(sort = "new", regions = setOf("华语")))

        val reopened = ChannelFilterStore(file)
        assertEquals(
            ChannelQuery(sort = "score", genres = setOf("古装"), regions = setOf("中国大陆"), years = setOf("2025")),
            reopened.load(MediaType.TV),
        )
        assertEquals(ChannelQuery(sort = "new", regions = setOf("华语")), reopened.load(MediaType.MOVIE))
        assertEquals(ChannelQuery(), reopened.load(MediaType.ANIME))

        reopened.save(MediaType.TV, ChannelQuery())
        assertEquals(ChannelQuery(), ChannelFilterStore(file).load(MediaType.TV))
    }

    @Test
    fun `home domestic setting defaults false and persists across restarts`() {
        val file = File(temporaryFolder.newFolder("user"), "user-state.json")
        val store = UserStore(file)
        assertFalse(store.get().settings.homeDomestic)

        store.dispatch(StateAction.UpdateSettings(homeDomestic = true))
        assertTrue(UserStore(file).get().settings.homeDomestic)
    }

    @Test
    fun `domestic home mode requests mainland hot tv and movie rank without reusing default cache`() = runBlocking {
        val seen = mutableListOf<String>()
        val cacheDir = temporaryFolder.newFolder("cache")
        val source = DoubanDataSource(
            cacheDir = cacheDir,
            fetcher = MetadataFetcher { raw, _ ->
                val url = URLDecoder.decode(raw, "UTF-8")
                seen.add(url)
                val chart = url.contains("subject_collection/")
                val type = if (url.contains("movie")) "movie" else "tv"
                val domestic = "中国大陆" in url
                val genre = when {
                    "综艺" in url -> "真人秀"
                    "动画" in url -> "动画"
                    "纪录片" in url -> "纪录片"
                    else -> "剧情"
                }
                val id = (url.hashCode().toLong() + 2147483648).toString()
                val row = mapOf(
                    "id" to id,
                    "title" to (if (domestic) "国产$id" else "默认$id"),
                    "type" to type,
                    "genres" to listOf(genre),
                    "card_subtitle" to (if (domestic) "2026 / 中国大陆 / $genre" else "2026 / 美国 / $genre"),
                    "cover_url" to "https://img1.doubanio.com/view/poster.jpg",
                )
                HttpReply(200, Json.stringify(mapOf((if (chart) "subject_collection_items" else "items") to listOf(row), "total" to 1, "count" to 1)))
            },
            homeRetryMs = emptyList(),
        )

        val defaultFeed = source.home(domesticOnly = false)
        val defaultTv = defaultFeed.shelves.filterIsInstance<Shelf.RowShelf>().first { it.id == "hot-tv" }.items
        assertTrue(defaultTv.first().title.startsWith("默认"))

        seen.clear()
        val domesticFeed = source.home(domesticOnly = true)
        val domesticTv = domesticFeed.shelves.filterIsInstance<Shelf.RowShelf>().first { it.id == "hot-tv" }.items
        val domesticMovies = domesticFeed.shelves.filterIsInstance<Shelf.RowShelf>().first { it.id == "new-movie" }.items
        val tvRank = domesticFeed.shelves.filterIsInstance<Shelf.RankShelf>().first().boards.first { it.moreType == MediaType.TV }.items
        val movieRank = domesticFeed.shelves.filterIsInstance<Shelf.RankShelf>().first().boards.first { it.moreType == MediaType.MOVIE }.items
        assertTrue(seen.any { "tv/recommend" in it && "中国大陆" in it })
        assertTrue(seen.any { "movie/recommend" in it && "中国大陆" in it })
        assertTrue(domesticTv.first().title.startsWith("国产"))
        assertTrue(domesticMovies.first().title.startsWith("国产"))
        assertTrue(tvRank.first().title.startsWith("国产"))
        assertTrue(movieRank.first().title.startsWith("国产"))
        assertTrue(domesticFeed.shelves.none { it is Shelf.RowShelf && it.id in setOf("variety", "anime", "doc") })
        assertTrue(domesticFeed.shelves.filterIsInstance<Shelf.RankShelf>().flatMap { it.boards }.none { it.moreType == MediaType.ANIME })

        val restartRequests = mutableListOf<String>()
        val restarted = DoubanDataSource(
            cacheDir = cacheDir,
            fetcher = MetadataFetcher { raw, _ ->
                restartRequests += raw
                error("Domestic home cache should be usable after restart")
            },
        )
        val cachedDomestic = restarted.home(domesticOnly = true)
        assertTrue(cachedDomestic.shelves.any { it is Shelf.RowShelf && it.id == "hot-tv" })
        assertTrue(restartRequests.isEmpty())
    }
}
