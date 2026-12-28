package app.panda.tv

import app.panda.tv.data.*
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Json
import app.panda.tv.model.MediaType
import app.panda.tv.model.Shelf
import app.panda.tv.net.PublicResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

class HomeAndUpdatesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun homeSource(gate: CompletableDeferred<Unit>, missingMovies: Boolean = false) = DoubanDataSource(
        fetcher = MetadataFetcher { raw, _ ->
            val url = URLDecoder.decode(raw, "UTF-8")
            // A single delayed chart can still leave the rank shelf visible via the other two.
            if (url.contains("综艺")) gate.await()
            if (url.contains("movie_latest") && missingMovies) return@MetadataFetcher HttpReply(404, "{}")
            val chart = url.contains("subject_collection/")
            val type = if (url.contains("movie")) "movie" else "tv"
            val genre = when {
                "综艺" in url -> "真人秀"
                "动画" in url -> "动画"
                "纪录片" in url -> "纪录片"
                else -> "剧情"
            }
            val id = (url.hashCode().toLong() + 2147483648).toString()
            val row = mapOf("id" to id, "title" to "片名$id", "type" to type, "genres" to listOf(genre),
                "cover_url" to "https://img1.doubanio.com/view/poster.jpg")
            HttpReply(200, Json.stringify(mapOf((if (chart) "subject_collection_items" else "items") to listOf(row), "total" to 1, "count" to 1)))
        }, homeRetryMs = emptyList())

    @Test fun coldHomeKeepsEveryPublishedShelf() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val snapshots = mutableListOf<List<String>>()
        val feed = withTimeout(5000) {
            homeSource(gate).home { update -> snapshots.add(update.shelves.map { it.id }); gate.complete(Unit) }
        }
        val finalIds = feed.shelves.map { it.id }
        assertEquals(setOf("continue","hot-tv","new-movie","rank","variety","anime","doc"), finalIds.toSet())
        assertFalse("variety" in snapshots.first())
        assertTrue(snapshots.first().size < finalIds.size)
        assertTrue(snapshots.zipWithNext().all { (a,b) -> b.containsAll(a) })
        assertEquals(finalIds, snapshots.last())
    }

    @Test fun coldHomeKeepsUsableSectionsWhenOnePrimaryFeedFails() = runBlocking {
        val feed = homeSource(CompletableDeferred(Unit), missingMovies = true).home()
        assertTrue(feed.shelves.any { it.id == "hot-tv" })
        assertFalse(feed.shelves.any { it.id == "new-movie" })
    }

    @Test fun animeKeepsGenreFiltersAndTheirResults() = runBlocking {
        for (tags in listOf(listOf("动漫", "百合"), listOf("动画 BL"), listOf("动漫,同性"))) {
            val item = Normalize.normalize(mapOf("id" to "46", "title" to "动画作品", "type" to "tv", "tags" to tags))!!.item
            assertFalse(item.hideFromRecommendations)
        }
        val data = DoubanDataSource(fetcher = MetadataFetcher { _, _ ->
            HttpReply(200, """{"items":[{"id":"45","title":"动画作品","genres":["动画","同性"],"tags":["百合","耽美"]}]}""")
        })
        for (genre in listOf("百合", "耽美")) {
            assertTrue(genre in data.filters(MediaType.ANIME).genres)
            val page = data.channel(MediaType.ANIME, ChannelQuery(genres = setOf(genre)))
            assertEquals("db-45", page.items.single().id)
        }
    }

    @Test fun genreTagsHideRecommendationsWithoutBlockingSearchOrDetail() = runBlocking {
        val marked = mapOf("id" to "42", "type" to "tv", "title" to "在途", "genres" to listOf("剧情", "同性"),
            "cover_url" to "https://img1.doubanio.com/view/42.jpg")
        val plain = marked + mapOf("id" to "43", "title" to "对照", "genres" to listOf("剧情"))
        val offsets = CopyOnWriteArrayList<String>()
        val data = DoubanDataSource(homeRetryMs = emptyList(), fetcher = MetadataFetcher { raw, _ ->
            val uri = URI(raw)
            val path = uri.path
            val body = when {
                path.endsWith("/search/movie") -> mapOf("items" to listOf(marked))
                path.endsWith("/tv/42") -> marked + ("genres" to emptyList<String>())
                path.endsWith("/recommendations") -> listOf(marked + ("genres" to emptyList<String>()))
                "/subject_collection/" in path -> mapOf("subject_collection_items" to listOf(marked, plain))
                path.endsWith("/tv/recommend") && uri.query.substringAfter("tags=").substringBefore('&') == "电视剧,剧情" -> {
                    val start = uri.query.substringAfter("start=").substringBefore('&')
                    offsets.add(start)
                    val items = if (start == "0") (100..129).map { id ->
                        marked + mapOf("id" to id.toString(), "title" to "其他剧集$id")
                    } else listOf(marked, plain)
                    mapOf("items" to items, "count" to 30, "total" to 32)
                }
                else -> mapOf("items" to listOf(marked, plain), "photos" to emptyList<Any>())
            }
            HttpReply(200, Json.stringify(body))
        })

        val query = ChannelQuery(genres = setOf("剧情"))
        val first = data.channel(MediaType.TV, query)
        assertTrue(first.items.isEmpty())
        assertEquals(listOf("0"), offsets.toList())
        val second = data.channel(MediaType.TV, query, requireNotNull(first.next))
        assertEquals(listOf("db-43"), second.items.map { it.id })
        assertEquals(listOf("0", "30"), offsets.toList())
        assertNull(second.next)

        val feed = data.home()
        assertTrue(feed.hero.any { it.id == "db-43" })
        assertFalse(feed.toString().contains("在途"))
        assertTrue(feed.shelves.filterIsInstance<Shelf.RankShelf>().isNotEmpty())
        assertEquals("db-43", data.channelPreview(MediaType.TV)?.id)
        assertEquals(listOf("db-42"), data.search("在途").map { it.id })
        assertTrue(data.subject("db-42").hideFromRecommendations)
        assertTrue(data.related("db-43").isEmpty())
        assertEquals(listOf("db-42"), data.byIds(listOf("db-42")).map { it.id })
    }

    @Test fun fullyFilteredFallbackChartDoesNotFetchAnotherCollection() = runBlocking {
        val collections = CopyOnWriteArrayList<String>()
        val data = DoubanDataSource(fetcher = MetadataFetcher { raw, _ ->
            val path = URI(raw).path
            if (path.endsWith("/recommend")) return@MetadataFetcher HttpReply(503, "{}")
            collections.add(path)
            val row = mapOf("id" to "42", "type" to "movie", "title" to "在途", "tags" to listOf("BL"))
            HttpReply(200, Json.stringify(mapOf("subject_collection_items" to listOf(row))))
        })
        val page = data.channel(MediaType.MOVIE, ChannelQuery())
        assertTrue(page.items.isEmpty())
        assertNull(page.next)
        assertEquals(listOf("/rexxar/api/v2/subject_collection/movie_hot_gaia/items"), collections.toList())
    }

    @Test fun heroUpgradesKnownPreviewsWithoutChangingOtherImagePaths() {
        val preview = "https://img2.doubanio.com/view/photo/m/public/p1.jpg?source=listing"
        assertEquals("https://img2.doubanio.com/view/photo/l/public/p1.jpg?source=listing", Normalize.largeStill(preview))
        val poster = "https://img2.doubanio.com/view/photo/m_ratio_poster/public/p1.jpg"
        assertEquals(poster, Normalize.largeStill(poster))
        val large = mapOf("width" to 960, "height" to 540, "url" to "https://img2.doubanio.com/medium.jpg")
        val raw = mapOf("width" to 1920, "height" to 1080, "url" to "https://img2.doubanio.com/full.jpg")
        val image = mapOf("large" to large, "raw" to raw)
        assertEquals(raw["url"], Normalize.landscapePhoto(mapOf("photos" to listOf(mapOf("image" to image)))))
    }

    @Test fun warmStablePartialListingEnrichesTvAndMovieHeroesAndKeepsUsableFallbacks() = runBlocking {
        val tvRows = (0 until 27).map { i ->
            mapOf(
                "id" to (100 + i).toString(),
                "title" to "剧集$i",
                "type" to "tv",
                "genres" to listOf("剧情"),
                "cover_url" to "https://img1.doubanio.com/view/tv-$i.jpg",
                "photos" to listOf("https://img1.doubanio.com/view/tv-still-$i.jpg"),
            )
        }
        val movieRows = (0 until 3).map { i ->
            mapOf(
                "id" to (200 + i).toString(),
                "title" to "电影$i",
                "type" to "movie",
                "genres" to listOf("剧情"),
                "cover_url" to "https://img1.doubanio.com/view/mv-$i.jpg",
            )
        }
        val source = DoubanDataSource(
            fetcher = MetadataFetcher { raw, _ ->
                val url = URLDecoder.decode(raw, "UTF-8")
                when {
                    url.contains("tv/100/photos") -> HttpReply(200, """{"photos":[{"image":{"large":{"url":"https://img1.doubanio.com/view/hd.jpg","width":1600,"height":900}}}]}""")
                    url.contains("tv/101/photos") -> HttpReply(404, "{}")
                    url.contains("movie/200/photos") -> HttpReply(
                        200,
                        Json.stringify(
                            mapOf(
                                "photos" to listOf(
                                    mapOf(
                                        "image" to mapOf(
                                            "large" to mapOf(
                                                "url" to "https://img1.doubanio.com/view/mv-200-wide.jpg",
                                                "width" to 1920,
                                                "height" to 1080,
                                            )
                                        )
                                    )
                                )
                            )
                        ),
                    )
                    url.contains("subject_collection/movie_latest/") -> HttpReply(
                        200,
                        Json.stringify(mapOf("subject_collection_items" to movieRows, "total" to 20, "count" to 20)),
                    )
                    url.contains("subject_collection/") -> HttpReply(
                        200,
                        Json.stringify(mapOf("subject_collection_items" to listOf(tvRows.first()), "total" to 1, "count" to 1)),
                    )
                    else -> HttpReply(
                        200,
                        Json.stringify(mapOf("items" to tvRows, "total" to 500, "count" to 30)),
                    )
                }
            },
            partialWaitMs = 0L,
            homeRetryMs = emptyList(),
        )
        val feed = source.home()
        assertTrue(feed.shelves.any { it.id == "hot-tv" })
        assertTrue(feed.hero.size >= 4)
        assertEquals("https://img1.doubanio.com/view/hd.jpg", feed.hero.first { it.id == "db-100" }.backdrop)
        assertEquals("https://img1.doubanio.com/view/tv-still-1.jpg", feed.hero.first { it.id == "db-101" }.backdrop)
        val heroMovie = feed.hero.firstOrNull { it.id == "db-200" }
        assertEquals("https://img1.doubanio.com/view/mv-200-wide.jpg", heroMovie?.backdrop)
    }

    @Test fun finishedChannelLaneKeepsTheOtherLanePageable() = runBlocking {
        val data = DoubanDataSource(fetcher = MetadataFetcher { raw, _ ->
            val uri = URI(raw)
            val movie = uri.path.endsWith("/movie/recommend")
            val start = uri.query.substringAfter("start=").substringBefore('&').toInt()
            val items = (1..30).map { index ->
                val id = (if (movie) 100 else 0) + start + index
                mapOf("id" to id.toString(), "title" to "动画$id", "genres" to listOf("动画"))
            }
            val count = if (movie) 10001 else 30
            HttpReply(200, Json.stringify(mapOf("total" to 20000, "count" to count, "items" to items)))
        })
        val first = data.channel(MediaType.ANIME, ChannelQuery())
        assertEquals(60, first.items.size)
        val second = data.channel(MediaType.ANIME, ChannelQuery(), requireNotNull(first.next))
        assertEquals((31..60).map { "db-$it" }, second.items.map { it.id })
    }

    @Test fun channelCombinesGenresAndYearsWithCountriesAndKeepsTheirOwnPageOffsets() = runBlocking {
        val query = ChannelQuery(genres = setOf("剧情", "喜剧"), regions = setOf("中国大陆", "中国香港"),
            years = setOf("2023", "2024"))
        val requests = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val source = DoubanDataSource(fetcher = MetadataFetcher { raw, _ ->
            val params = URI(raw).query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            val tags = params.getValue("tags")
            val offset = params.getValue("start").toInt()
            requests.add("$tags/$offset")
            val year = tags.substringAfterLast(',')
            val rows = (0 until 30).map { i ->
                val id = year.toInt() * 1000 + offset + i
                val country = when (i % 3) { 0 -> "中国大陆"; 1 -> "中国香港"; else -> "法国" }
                mapOf("id" to id.toString(), "title" to "电影$id", "type" to "movie", "countries" to listOf(country),
                    "genres" to listOf("剧情", "喜剧"), "year" to if (i == 0) "2020" else year,
                    "cover_url" to "https://img1.doubanio.com/view/$id.jpg")
            }
            HttpReply(200, Json.stringify(mapOf("items" to rows, "total" to 60, "count" to 30)))
        })
        val first = source.channel(MediaType.MOVIE, query)
        assertEquals(setOf("剧情,2023/0", "剧情,2024/0", "喜剧,2023/0", "喜剧,2024/0"), requests)
        assertEquals(38, first.items.size)
        assertEquals(setOf(2023, 2024), first.items.map { it.year }.toSet())
        assertEquals(query.regions, first.items.map { it.region }.toSet())
        val cursor = requireNotNull(first.next)
        val changed = runCatching { source.channel(MediaType.MOVIE, query.copy(years = setOf("2024")), cursor) }
        assertEquals(DataErrorCode.INVALID_INPUT, (changed.exceptionOrNull() as DataError).code)
        val second = source.channel(MediaType.MOVIE, query.copy(genres = query.genres.reversed().toSet()), cursor)
        assertEquals(8, requests.size)
        assertEquals(38, second.items.size)
        assertEquals(76, (first.items + second.items).distinctBy { it.id }.size)
        assertNull(second.next)
    }

    @Test fun secondaryChannelRetriesPatientTimeoutKeepsPartialPageAndFallsBackToCollection() = runBlocking {
        val movieRows = (0 until 17).map { i ->
            mapOf(
                "id" to (300 + i).toString(),
                "title" to "电影$i",
                "type" to "movie",
                "genres" to listOf("动作"),
                "cover_url" to "https://img1.doubanio.com/view/mv-$i.jpg",
            )
        }
        var recommendCalls = 0
        val partialSource = DoubanDataSource(
            fetcher = MetadataFetcher { raw, _ ->
                if (raw.contains("movie/recommend")) {
                    recommendCalls++
                    if (recommendCalls == 1) throw java.net.SocketTimeoutException("Read timed out")
                    HttpReply(200, Json.stringify(mapOf("items" to movieRows, "total" to 126, "count" to 30)))
                } else {
                    HttpReply(404, "{}")
                }
            },
            partialWaitMs = 0L,
            homeRetryMs = emptyList(),
        )
        val filtered = partialSource.channel(app.panda.tv.model.MediaType.MOVIE, app.panda.tv.model.ChannelQuery(genres = setOf("动作")))
        assertEquals(17, filtered.items.size)
        assertEquals("db-300", filtered.items.first().id)

        val fallbackSource = DoubanDataSource(
            fetcher = MetadataFetcher { raw, _ ->
                when {
                    raw.contains("movie/recommend") -> throw java.net.SocketTimeoutException("Read timed out")
                    raw.contains("subject_collection/movie_hot_gaia/") ->
                        HttpReply(200, Json.stringify(mapOf("subject_collection_items" to movieRows, "total" to 324, "count" to 30)))
                    else -> HttpReply(404, "{}")
                }
            },
            partialWaitMs = 0L,
            homeRetryMs = emptyList(),
        )
        val recovered = fallbackSource.channel(app.panda.tv.model.MediaType.MOVIE, app.panda.tv.model.ChannelQuery(sort = "hot"))
        assertEquals(17, recovered.items.size)
        assertEquals("db-300", recovered.items.first().id)
        assertTrue(fallbackSource.getWarnings().any { it.operation == "channel:movie:fallback" })

        val filteredErr = runCatching {
            fallbackSource.channel(app.panda.tv.model.MediaType.MOVIE, app.panda.tv.model.ChannelQuery(genres = setOf("动作")))
        }.exceptionOrNull()
        assertTrue(filteredErr is DataError && filteredErr.code == DataErrorCode.TIMEOUT)
    }

    @Test fun updateUsesTheSignedTvAssetFromPublishedStableReleases() {
        val origin = "https://github.com/7788dev/PandaTv/releases/download/v3.0.1/"
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        fun release(name: String, draft: Boolean = false, pre: Boolean = false, url: String = origin + name) = mapOf("draft" to draft,
            "prerelease" to pre, "html_url" to "https://github.com/7788dev/PandaTv/releases/tag/v3.0.1",
            "tag_name" to "v3.0.1", "assets" to listOf(mapOf("state" to "uploaded", "name" to name, "size" to 5000,
                "browser_download_url" to url, "digest" to "sha256:$digest")))
        val rows = listOf(release("Panda-3.0.1-Setup.exe"), release("Panda-TV-5.0.0.apk", draft = true),
            release("Panda-TV-3.0.0.apk", pre = true), release("Panda-TV-2.0.0-unsigned.apk"),
            release("Panda-TV-1.0.9.apk"), release("Panda-TV-1.0.15.apk"))
        val latest = requireNotNull(TvUpdates.latest { Json.stringify(rows) })
        assertEquals("1.0.15", latest.version)
        assertEquals(TvUpdateAsset("Panda-TV-1.0.15.apk", origin + "Panda-TV-1.0.15.apk", 5000, digest), latest.asset)
        assertTrue(TvUpdates.compareVersions(latest.version, "1.0.9") > 0)
        assertNull(TvUpdates.latest { Json.stringify(listOf(release("Panda-TV-1.0.15.apk", url = "https://example.org/apk"))) }?.asset)
        assertNull(TvUpdates.latest { "[]" })
        assertTrue(runCatching { TvUpdates.latest { "{}" } }.isFailure)
    }

    @Test fun updateFallsBackFromUnavailableMirrorToTheOfficialApk() = runBlocking {
        val name = "Panda-TV-1.0.15.apk"
        val origin = "https://github.com/7788dev/PandaTv/releases/download/v1.1.5/$name"
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val directory = temporaryFolder.newFolder()
        val calls = mutableListOf<String>()
        val apk = TvUpdates.download(TvUpdateAsset(name, origin, 3, digest), directory) { url ->
            calls.add(url)
            if (url != origin) throw IOException("unavailable")
            val body = if (url == origin) "abc" else "bad"
            val connection = object : HttpURLConnection(URI(url).toURL()) {
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun connect() = Unit
            }
            PublicResponse(200, url, "application/octet-stream", 3, null, null, body.byteInputStream(), connection)
        }
        assertEquals(TvUpdates.downloadPrefixes.map { it + origin }, calls)
        assertEquals(listOf(name), directory.list()?.toList())
        assertEquals("abc", apk.readText())

        // Reuses previously verified APK without hitting network again, and removes stale APK/part files.
        java.io.File(directory, "Panda-TV-1.0.9.apk").writeText("stale")
        java.io.File(directory, "panda-update-old.part").writeText("partial")
        java.io.File(directory, "keep.txt").writeText("unrelated")
        val secondCalls = mutableListOf<String>()
        val reused = TvUpdates.download(TvUpdateAsset(name, origin, 3, digest), directory) { url ->
            secondCalls.add(url)
            throw IOException("should not re-download verified APK")
        }
        assertTrue(secondCalls.isEmpty())
        assertEquals(apk.absolutePath, reused.absolutePath)
        assertEquals(listOf(name, "keep.txt").sorted(), directory.list()?.sorted())
    }
}
