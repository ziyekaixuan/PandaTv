package app.panda.tv.tvbox

import app.panda.tv.model.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

class LiveTvTest {
    @Test fun `bundled channels coexist with imports and restore the selected source after upgrades`() {
        val file = File(tempFolder.root, "live-sources.json")
        fun load() = LiveSourceStore(file, builtIn = CctvChannels.source)
        assertEquals(CctvChannels.source, load().get().activeSource())
        val channels = CctvChannels.playlist.channels
        assertEquals((1..17).map { "cctv-$it" }, channels.take(17).map { it.id })
        assertEquals((1..channels.size).toList(), channels.map { it.number })
        assertEquals(channels.size, channels.distinctBy { it.id }.size)
        assertTrue(channels.all { it.lines.isNotEmpty() && it.lines.all { line -> line.url.endsWith(".m3u8") || line.forceHls } })
        val imported = LiveSourceStore(file).upsertSource("收藏", "https://example.org/test.m3u", channelCount = 3)
        val upgraded = load()
        assertEquals(imported, upgraded.get().activeSource())
        upgraded.setActive(CctvChannels.ID)
        assertEquals(CctvChannels.source, load().get().activeSource())
        upgraded.setActive(imported.id)
        upgraded.setEnabled(imported.id, false)
        assertEquals(CctvChannels.source, load().get().activeSource())
        assertTrue(runCatching { upgraded.deleteSource(CctvChannels.ID) }.isFailure)
        upgraded.deleteSource(imported.id)
        assertEquals(listOf(CctvChannels.source), load().get().sources)
    }

    @Test fun `bundled satellite and 4K channels preserve line quality and stay out of numbered CCTV schedules`() {
        val playlist = CctvChannels.playlist
        val byName = playlist.channels.associateBy { it.name }
        assertEquals(playlist.channelCount, byName.size)
        assertEquals(17, CctvChannels.guideIds.size)
        assertTrue(playlist.channels.take(17).all { LiveGuide.station(it) == it.tvgId && it.tvgId.isNotBlank() })
        assertTrue(playlist.channels.drop(17).none { LiveGuide.available(it) })
        for (name in listOf("CCTV-4K", "CCTV-8K")) {
            assertEquals("1080p", byName.getValue(name).lines.first().label)
        }
        for (name in listOf("北京卫视", "湖南卫视", "浙江卫视", "东方卫视")) {
            assertEquals("卫视频道", byName.getValue(name).group)
        }
        for (name in listOf("江苏卫视", "贵州卫视", "河北 4K", "苏州 4K")) {
            val channel = byName.getValue(name)
            assertEquals("地方 4K", channel.group)
            assertEquals("4K", channel.lines.first().label)
        }
        assertEquals(listOf("4K", "1080p"), byName.getValue("贵州卫视").lines.map { it.label })
        val cached = LivePlaylistParser.fromCacheJson(LivePlaylistParser.toCacheJson(playlist))!!
        assertEquals(playlist, cached)
        assertTrue(cached.channels.single { it.name == "江苏卫视" }.lines.first().forceHls)
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test fun `a late refresh never replaces an edited source or resurrects a removed source`() {
        val file = File(tempFolder.root, "live.json")
        val store = LiveSourceStore(file)
        val original = store.upsertSource("直播", "https://example.org/a", cacheJson = "original")
        val edited = store.upsertSource("直播", "https://example.org/b", sourceId = original.id, cacheJson = "edited")
        assertNull(store.updateCounts(original, 7, 1, "stale"))
        assertEquals("edited", LiveSourceStore(file).readCache(original.id))
        assertNotNull(store.updateCounts(edited, 3, 1, "new"))
        assertEquals("new", LiveSourceStore(file).readCache(original.id))
        store.deleteSource(original.id)
        assertNull(store.updateCounts(edited, 8, 1, "late"))
        assertNull(store.readCache(original.id))
    }

    @Test
    fun `parses m3u attributes, vlc headers, pipe headers, and merges duplicate channels`() {
        val playlist = LivePlaylistParser.parseM3u(
            """
                #EXTM3U x-tvg-url="http://epg.example.com/e.xml"
                #EXTINF:-1 tvg-id="cctv1" tvg-name="CCTV1" tvg-logo="https://logo/cctv1.png" group-title="央视频道", CCTV1
                #EXTVLCOPT:http-user-agent=VLC-UA
                http://a.example.com/1.m3u8|Referer=http://ref.example.com/
                #EXTINF:-1 group-title="央视频道",CCTV1
                http://b.example.com/1.m3u8
                #EXTINF:-1 group-title="卫视频道",湖南卫视
                #EXTVLCOPT:http-referrer=http://hunan.example.com/
                http://c.example.com/hunan.m3u8
            """.trimIndent(),
            "https://repo.example.com/live/list.m3u",
        )
        assertEquals(2, playlist.channelCount)
        assertEquals(2, playlist.groupCount)
        val cctv = playlist.channels.first()
        assertEquals("CCTV1", cctv.name)
        assertEquals("央视频道", cctv.group)
        assertEquals(2, cctv.lines.size)
        assertEquals("VLC-UA", cctv.lines[0].userAgent)
        assertEquals("http://ref.example.com/", cctv.lines[0].referer)
        assertEquals("https://logo/cctv1.png", cctv.logo)
        val hunan = playlist.groups.first { it.name == "卫视频道" }.channels.single()
        assertEquals("http://hunan.example.com/", hunan.lines[0].referer)
    }

    @Test
    fun `consecutive urls under one EXTINF become failover lines`() {
        val playlist = LivePlaylistParser.parseM3u(
            """
                #EXTM3U
                #EXTINF:-1 group-title="央视",CCTV1
                http://a.example.com/1.m3u8
                http://a.example.com/2.m3u8
                #EXTINF:-1 group-title="央视",CCTV2
                http://b.example.com/1.m3u8
            """.trimIndent(),
        )
        assertEquals(2, playlist.channelCount)
        assertEquals(2, playlist.channels.first { it.name == "CCTV1" }.lines.size)
        assertEquals(1, playlist.channels.first { it.name == "CCTV2" }.lines.size)
    }

    @Test
    fun `parses txt genre playlists with multi-url failover and per-line labels`() {
        val playlist = LivePlaylistParser.parseTxt(
            """
                央视频道,#genre#
                CCTV1,http://a.example.com/1.m3u8#http://a.example.com/backup.m3u8${'$'}备用
                CCTV1,http://a.example.com/third.m3u8
                卫视频道,#genre#
                湖南卫视,http://b.example.com/hunan.m3u8|User-Agent=TX
            """.trimIndent(),
        )
        assertEquals(2, playlist.channelCount)
        val cctv = playlist.channels.first { it.name == "CCTV1" }
        assertEquals(3, cctv.lines.size)
        assertEquals("备用", cctv.lines[1].label)
        val hunan = playlist.channels.first { it.name == "湖南卫视" }
        assertEquals("TX", hunan.lines.single().userAgent)
    }

    @Test
    fun `parses TVBox modern and legacy lives specs and resolves proxy live urls`() {
        val payload = """
            {
              "lives": [
                {"name":"电视直播","type":"m3u","url":"./live/tv.m3u","ua":"LiveUA","header":{"Referer":"https://ref.example.com/"},"epg":"https://epg.example.com/e.xml"},
                {"group":"央视频道","channels":[{"name":"CCTV1","urls":["http://a.example.com/1.m3u8","http://a.example.com/2.m3u8"]}]}
              ]
            }
        """.trimIndent()
        val parsed = TvBoxConfigParser.parse(payload.toByteArray(Charsets.UTF_8), "https://repo.example.com/tvbox/config.json")
        assertTrue(parsed is ParsedTvBoxPayload.LiveOnly)
        val specs = (parsed as ParsedTvBoxPayload.LiveOnly).lives
        assertEquals(2, specs.size)
        assertEquals("https://repo.example.com/tvbox/live/tv.m3u", specs[0].url)
        assertEquals("LiveUA", specs[0].userAgent)
        assertEquals("https://ref.example.com/", specs[0].headers["Referer"])
        assertEquals(2, specs[1].inlineChannels.single().urls.size)

        val target = "http://iptv.example.com/live.m3u"
        val encoded = Base64.getEncoder().encodeToString(target.toByteArray(Charsets.UTF_8))
        val encodedParam = java.net.URLEncoder.encode(encoded, "UTF-8")
        assertEquals(target, LivePlaylistParser.expandProxyLiveUrl("proxy://do=live&type=m3u&ext=$encodedParam"))
        assertEquals(target, LivePlaylistParser.expandProxyLiveUrl("proxy://do=live&type=m3u&ext=$encoded"))
        assertEquals(target, LivePlaylistParser.expandProxyLiveUrl("proxy://do=live&type=m3u&ext=$encoded"))
    }

    @Test
    fun `persists live sources, channel cache, and route ownership`() {
        val index = File(tempFolder.root, "live-sources.json")
        val store = LiveSourceStore(index, File(tempFolder.root, "live-cache"))
        val playlist = LivePlaylistParser.fromChannels(
            listOf(
                LiveChannel(
                    id = "",
                    name = "CCTV1",
                    group = "央视频道",
                    lines = listOf(LiveStreamLine("http://a.example.com/1.m3u8", userAgent = "UA")),
                )
            )
        )
        val manual = store.upsertSource(
            name = "手动直播",
            url = "http://manual.example.com/list.m3u",
            channelCount = playlist.channelCount,
            groupCount = playlist.groupCount,
            cacheJson = LivePlaylistParser.toCacheJson(playlist),
        )
        val owned = store.upsertSource(
            name = "肥猫线路",
            url = "https://repo.example.com/facat.json",
            kind = "route",
            channelCount = 12,
            ownerRouteId = "route-1",
            activate = false,
        )
        assertEquals(manual.id, store.get().activeSourceId)
        assertNotNull(store.readCache(manual.id))
        val cached = LivePlaylistParser.fromCacheJson(store.readCache(manual.id)!!)
        assertNotNull(cached)
        assertEquals("CCTV1", cached!!.channels.single().name)

        val edited = store.upsertSource(name = "客厅线路", url = owned.url, sourceId = owned.id, activate = false)
        assertEquals("route-1", edited.ownerRouteId)
        val reloaded = LiveSourceStore(index, File(tempFolder.root, "live-cache"))
        assertEquals(2, reloaded.get().sources.size)
        assertEquals("客厅线路", reloaded.findOwnedByRoute("route-1")?.name)
        val synced = reloaded.upsertSource(name = owned.name, url = owned.url, kind = "route",
            ownerRouteId = "route-1", activate = false)
        assertEquals(owned.id, synced.id)
        assertEquals(2, reloaded.get().sources.size)

        reloaded.deleteAllRouteOwned()
        assertEquals(1, reloaded.get().sources.size)
        assertEquals(manual.id, reloaded.get().sources.single().id)
        assertNull(reloaded.findOwnedByRoute("route-1"))
    }

    @Test
    fun `LAN console exposes live push, activate, delete and status`() {
        val routeStore = TvBoxStore(File(tempFolder.root, "routes.json"))
        val cloudStore = CloudDriveStore(File(tempFolder.root, "cloud.json"))
        val liveStore = LiveSourceStore(File(tempFolder.root, "live.json"), File(tempFolder.root, "live-cache"))
        val livePlaylist = LivePlaylistParser.parseTxt("央视频道,#genre#\nCCTV1,http://a.example.com/1.m3u8")
        val server = TvBoxLanServer(
            tvBoxStore = routeStore,
            liveStore = liveStore,
            cloudStore = cloudStore,
            onPushRoute = { _, _, _ -> TvBoxImportResult() },
            onPushLive = { name, _, _ ->
                liveStore.upsertSource(
                    name = name,
                    url = "http://live.example.com/list.txt",
                    channelCount = livePlaylist.channelCount,
                    groupCount = livePlaylist.groupCount,
                    cacheJson = LivePlaylistParser.toCacheJson(livePlaylist),
                )
            },
            onActivateLive = { id -> liveStore.setActive(id) },
            onDeleteLive = { id -> liveStore.deleteSource(id) },
            lanAddress = { "127.0.0.1" },
        )
        val phone = TvBoxPhoneFixture(server.startPairing().url)
        try {
            val html = phone.get("/")
            assertTrue(html.contains("直播源"))

            val pushed = phone.post("/api/live/push", """{"name":"我的直播","url":"http://live.example.com/list.txt"}""")
            assertTrue(pushed.contains("\"kind\":\"live\""))
            assertEquals(1, liveStore.get().sources.size)
            val sourceId = liveStore.get().sources.single().id

            val status = phone.get("/api/status")
            assertTrue(status.contains("我的直播"))
            assertTrue(status.contains("\"channelCount\":1"))
            assertTrue(status.contains(sourceId))

            val activated = phone.post("/api/live/activate", """{"id":"$sourceId"}""")
            assertTrue(activated.contains("\"ok\":true"))
            assertEquals(sourceId, liveStore.get().activeSourceId)

            val deleted = phone.post("/api/live/delete", """{"id":"$sourceId"}""")
            assertTrue(deleted.contains("\"ok\":true"))
            assertTrue(liveStore.get().sources.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `full TVBox config keeps VOD sites and lives together`() {
        val payload = """
            {"sites":[{"key":"cms","name":"资源站","type":1,"api":"https://api.example.com/vod"}],
             "lives":[{"name":"直播","type":"txt","url":"https://live.example.com/list.txt"}]}
        """.trimIndent()
        val parsed = TvBoxConfigParser.parse(payload.toByteArray(Charsets.UTF_8), "https://repo.example.com/config.json")
        assertTrue(parsed is ParsedTvBoxPayload.SingleConfig)
        val config = (parsed as ParsedTvBoxPayload.SingleConfig).config
        assertEquals(1, config.sites.size)
        assertEquals(1, config.lives.size)
        assertEquals("https://live.example.com/list.txt", config.lives.single().url)
    }

    @Test
    fun `live defaults preserve header user agent through the channel cache`() {
        val spec = TvBoxConfigParser.parseLives(
            Json.parseObject("""{"lives":[{"name":"直播","url":"https://live.example.com/list.m3u","header":{"uSeR-aGeNt":"RequiredUA","X-Token":"token"}}]}""")["lives"],
            "",
        ).single()
        val playlist = LivePlaylistParser.parseTxt("CCTV1,https://live.example.com/1.m3u8")
        val resolved = LivePlaylistParser.applyDefaults(playlist, spec)
        val cached = LivePlaylistParser.fromCacheJson(LivePlaylistParser.toCacheJson(resolved))!!
        val line = cached.channels.single().lines.single()

        assertEquals("RequiredUA", line.userAgent)
        assertEquals(mapOf("X-Token" to "token"), line.headers)
    }

    @Test
    fun `channel user agents override source defaults without leaking duplicate headers`() {
        val spec = TvBoxLiveSpec(name = "直播", userAgent = "SourceUA", headers = mapOf("User-Agent" to "SourceHeaderUA"))
        val playlist = LivePlaylistParser.fromChannels(listOf(LiveChannel(
            id = "", name = "CCTV1", group = "央视",
            lines = listOf(
                LiveStreamLine("https://live.example.com/1.m3u8", userAgent = "ChannelUA", headers = mapOf("user-agent" to "ChannelHeaderUA")),
                LiveStreamLine("https://live.example.com/2.m3u8", headers = mapOf("user-agent" to "ChannelHeaderUA")),
                LiveStreamLine("https://live.example.com/3.m3u8"),
            ),
        )))
        val lines = LivePlaylistParser.applyDefaults(playlist, spec).channels.single().lines

        assertEquals(listOf("ChannelUA", "ChannelHeaderUA", "SourceUA"), lines.map { it.userAgent })
        assertTrue(lines.all { line -> line.headers.keys.none { it.equals("User-Agent", ignoreCase = true) } })
    }


    @Test
    fun `disabled live sources leave the picker and survive edits and restarts`() {
        val file = File(tempFolder.root, "live-switches.json")
        val store = LiveSourceStore(file)
        val a = store.upsertSource("A", "https://live.example.org/a")
        val b = store.upsertSource("B", "https://live.example.org/b")
        store.setEnabled(b.id, false)
        assertEquals(a.id, store.get().activeSource()?.id)
        assertEquals(listOf(a.id), store.get().enabledSources().map { it.id })
        store.upsertSource("B 新", "https://live.example.org/new", sourceId = b.id)
        assertEquals(2, store.get().sources.size)
        val restored = LiveSourceStore(file)
        assertEquals(a.id, restored.get().activeSource()?.id)
        assertTrue(restored.get().sources.first { it.id == b.id }.enabled == false)
        restored.setEnabled(a.id, false)
        assertNull(restored.get().activeSource())
        assertTrue(LiveSourceStore(file).get().enabledSources().isEmpty())
        restored.setEnabled(b.id, true)
        assertEquals(b.id, restored.get().activeSource()?.id)
    }
}
