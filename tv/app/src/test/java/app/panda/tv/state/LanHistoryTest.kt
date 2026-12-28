package app.panda.tv.state

import app.panda.tv.model.HistoryEntry
import app.panda.tv.data.DoubanDataSource
import app.panda.tv.data.CatalogueCredit
import app.panda.tv.data.CatalogueSeries
import app.panda.tv.data.HttpReply
import app.panda.tv.data.MetadataFetcher
import app.panda.tv.model.CatalogueIdentity
import app.panda.tv.playback.PlaybackMatchers
import kotlinx.coroutines.runBlocking
import app.panda.tv.model.StateAction
import app.panda.tv.net.HistoryChannel
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LanHistoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun clockRollbackDefersOnlyFutureRowsAndPreservesThemOnDisk() {
        val file = temp.root.resolve("clock.json")
        val valid = HistoryEntry("db-1", 1, 2.0, 30.0, System.currentTimeMillis())
        val future = valid.copy(id = "db-2", at = valid.at + 7_200_000L)
        file.writeText(UserStore.serialize(UserStore.initialUserState().copy(history = listOf(future, valid))))
        val sender = UserStore(file)
        val receiver = UserStore(temp.root.resolve("receiver.json"))
        sender.dispatch(StateAction.UpdateSettings(lanHistory = true))
        receiver.dispatch(StateAction.UpdateSettings(lanHistory = true))
        receiver.exchangeHistory(sender.exchangeHistory(null))
        assertEquals(listOf(valid), receiver.get().history)
        assertEquals(sender.exchangeHistory(null), sender.exchangeHistory("[]"))
        assertEquals(listOf(future, valid), UserStore(file).get().history)
        val next = valid.copy(id = future.id, episode = 2, at = valid.at + 1)
        sender.dispatch(StateAction.RecordHistory(next))
        assertEquals(listOf(next, valid), UserStore(file).get().history)
    }

    @Test fun syncedSeriesRequireNewEvidenceForTheSameId() = runBlocking {
        val series = CatalogueSeries("在途", 2026, listOf("剧情", "同性"), listOf("甲甲"), 2)
        val id = "db-42"
        val sender = UserStore(temp.root.resolve("send.json"))
        val file = temp.root.resolve("receive.json")
        val receiver = UserStore(file)
        for (device in listOf(sender, receiver)) device.dispatch(StateAction.UpdateSettings(lanHistory = true))
        val hint = CatalogueIdentity(series.title, series.year, catalogueFallback = true, hideFromRecommendations = true)
        sender.dispatch(StateAction.RecordHistory(HistoryEntry(id, 1, 7.0, 30.0, 100, catalogue = hint)))
        receiver.exchangeHistory(sender.exchangeHistory(null))
        val saved = UserStore(file).get()
        assertEquals(hint, saved.savedListing(id))
        fun cold(foundId: String) = DoubanDataSource(
            fetcher = MetadataFetcher { _, _ -> HttpReply(403, "{}") },
            historyListing = saved::savedListing,
            historyCredits = { listOf(CatalogueCredit(foundId, "甲甲", series)) },
        )
        val data = cold(id)
        assertEquals(series.title, data.byIds(listOf(id)).single().title)
        assertEquals(hint, PlaybackMatchers.catalogueIdentity(data.detail(id)))
        assertTrue(runCatching { cold("db-43").subject(id) }.isFailure)
    }

    @Test fun favoriteListingsSurviveCacheLossAndStayLocal() = runBlocking {
        val file = temp.root.resolve("favorites.json")
        val listing = CatalogueIdentity("请记住我的名字", 2026)
        val id = PlaybackMatchers.catalogueId(listing.title, listing.year)
        val store = UserStore(file)
        store.dispatch(StateAction.ToggleFavorite(id, listing))
        store.dispatch(StateAction.ClearHistory)
        val reopened = UserStore(file) { listing }
        val data = DoubanDataSource(historyListing = { reopened.get().savedListing(it) })
        assertEquals(listing.title, data.byIds(reopened.get().favorites).single().title)
        reopened.dispatch(StateAction.UpdateSettings(lanHistory = true))
        assertEquals("[]", reopened.exchangeHistory(null))
        reopened.dispatch(StateAction.RemoveFavorite(id))
        assertTrue(UserStore(file).get().favoriteListings.isEmpty())
        reopened.dispatch(StateAction.ToggleFavorite(id))
        reopened.restoreFavoriteListings()
        assertEquals(listing, UserStore(file).get().favoriteListings[id])
        reopened.dispatch(StateAction.ToggleFavorite(id))
        assertTrue(UserStore(file).get().favoriteListings.isEmpty())
    }

    @Test fun restoreMissingCatalogueTitleWithoutRegressingProgress() = runBlocking {
        val listing = CatalogueIdentity("请记住我的名字", 2026)
        val id = PlaybackMatchers.catalogueId(listing.title, listing.year)
        val old = HistoryEntry(id, 1, 2.0, 30.0, 100)
        val sender = UserStore(temp.root.resolve("legacy.json")) { listing }
        sender.dispatch(StateAction.UpdateSettings(lanHistory = true))
        sender.dispatch(StateAction.RecordHistory(old))
        val file = temp.root.resolve("cold.json")
        val receiver = UserStore(file)
        receiver.dispatch(StateAction.UpdateSettings(lanHistory = true))
        receiver.dispatch(StateAction.ToggleFavorite(id))
        val current = old.copy(at = 200, position = 17.0)
        receiver.dispatch(StateAction.RecordHistory(current))
        val raw = sender.exchangeHistory(null)
        receiver.exchangeHistory(raw.replace("2026", "2025"))
        assertEquals(current, receiver.get().history.single())
        receiver.exchangeHistory(raw)
        val reopened = UserStore(file)
        assertEquals(current.copy(catalogue = listing), reopened.get().history.single())
        val data = DoubanDataSource(historyListing = { reopened.get().history.single().catalogue })
        assertEquals(listing.title, data.byIds(listOf(id)).single().title)
        assertEquals(listing.year, data.detail(id).year)
        receiver.dispatch(StateAction.ClearHistory)
        assertEquals(listing, UserStore(file).get().favoriteListings[id])
    }

    @Test fun favoriteSuppliesMissingHistoryTitleWithoutSendingOtherFavorites() {
        val listing = CatalogueIdentity("请记住我的名字", 2026, hideFromRecommendations = true)
        val id = PlaybackMatchers.catalogueId(listing.title, listing.year)
        val entry = HistoryEntry(id, 1, 2.0, 30.0, 100)
        val file = temp.root.resolve("favorites-only.json")
        val sender = UserStore(file)
        sender.dispatch(StateAction.UpdateSettings(lanHistory = true))
        sender.dispatch(StateAction.ToggleFavorite(id, listing))
        sender.dispatch(StateAction.ToggleFavorite("db-77", CatalogueIdentity("仅收藏", 2026, catalogueFallback = true)))
        sender.dispatch(StateAction.RecordHistory(entry))
        val reopened = UserStore(file) { error("The favorite already has a title") }
        val receiver = UserStore(temp.root.resolve("favorite-receive.json"))
        receiver.dispatch(StateAction.UpdateSettings(lanHistory = true))
        receiver.exchangeHistory(reopened.exchangeHistory(null))
        assertEquals(listOf(entry.copy(catalogue = listing)), receiver.get().history)
        assertTrue(receiver.get().favorites.isEmpty())
        assertEquals(listOf(entry), reopened.get().history)
    }

    @Test fun mergedHistoryFitsOneUtf8FrameWithoutDroppingProgress() {
        fun rows(start: Int) = List(2000) { index ->
            val n = start - index
            val title = "中文剧名".repeat(55) + "\"" + n
            val id = PlaybackMatchers.catalogueId(PlaybackMatchers.normalizedTitle(title), 2026)
            HistoryEntry(id, 1, 2.5, 30.0, n.toLong(), "b".repeat(64), CatalogueIdentity(title, 2026))
        }
        fun device(name: String, history: List<HistoryEntry>) = UserStore(temp.root.resolve(name)).apply {
            dispatch(StateAction.UpdateSettings(lanHistory = true))
            dispatch(StateAction.MergeHistory(history))
        }
        val newer = rows(4000)
        val older = rows(2000)
        val client = device("client.json", newer)
        val server = device("server.json", older)
        val reply = server.exchangeHistory(client.exchangeHistory(null))
        assertTrue(reply.toByteArray().size <= 3 * 1024 * 1024)
        client.exchangeHistory(reply)
        assertEquals(newer + older, client.get().history)
        val packet = server.exchangeHistory(null)
        assertTrue(packet.toByteArray().size <= 3 * 1024 * 1024)
        val cold = device("cold.json", emptyList())
        cold.exchangeHistory(packet)
        assertEquals(4000, cold.get().history.size)
        assertEquals(newer.first(), cold.get().history.first())
        assertEquals(older.last().copy(catalogue = null), cold.get().history.last())
        assertEquals(older.last(), server.get().history.last())
    }

    @Test fun delayedLocalSaveCannotReplaceANewerSyncedEpisode() {
        val tv = UserStore(temp.root.resolve("tv.json"))
        tv.dispatch(StateAction.UpdateSettings(lanHistory = true))
        val old = HistoryEntry("db-1", 1, 0.0, 30.0, 100)
        val synced = old.copy(position = 17.0, at = 200)
        tv.dispatch(StateAction.MergeHistory(listOf(synced)))
        assertEquals(synced, tv.dispatch(StateAction.RecordHistory(old)).history.single())
        assertEquals(synced, tv.dispatch(StateAction.RecordHistory(old.copy(at = synced.at))).history.single())
        val rewind = old.copy(at = 300)
        assertEquals(rewind, tv.dispatch(StateAction.RecordHistory(rewind)).history.single())
    }

    @Test fun twoStoresExchangeOnlyProgressAndPersistTheNewerRewatch() {
        val file = temp.root.resolve("tv.json")
        val tv = UserStore(file)
        val other = UserStore(temp.root.resolve("other.json"))
        val old = HistoryEntry("db-1", 12, 30.0, 60.0, 100)
        val rewatch = old.copy(episode = 1, position = 2.5, at = 300, episodeKey = "b".repeat(64))
        val another = old.copy(id = "db-2", at = 200)
        assertTrue(runCatching { tv.exchangeHistory(null) }.isFailure)
        assertTrue(runCatching { tv.exchangeHistory("[]") }.isFailure)
        tv.dispatch(StateAction.UpdateSettings(lanHistory = true, muted = true))
        other.dispatch(StateAction.UpdateSettings(lanHistory = true, muted = false))
        tv.dispatch(StateAction.RecordHistory(old))
        tv.dispatch(StateAction.RecordHistory(another))
        other.dispatch(StateAction.RecordHistory(rewatch))
        other.dispatch(StateAction.AddSearch("private query"))
        val address = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, address).use { server ->
            server.soTimeout = 5000
            val incoming = FutureTask {
                server.accept().use {
                    it.soTimeout = 5000
                    HistoryChannel.exchange(it, false, tv::exchangeHistory)
                }
            }
            Thread(incoming).start()
            Socket(address, server.localPort).use {
                it.soTimeout = 5000
                HistoryChannel.exchange(it, true, other::exchangeHistory)
            }
            incoming.get(6, TimeUnit.SECONDS)
        }
        assertEquals(listOf(rewatch, another), UserStore(file).get().history)
        assertEquals(tv.get().history, other.get().history)
        assertTrue(tv.get().searches.isEmpty())
        assertFalse(other.get().settings.muted)
        assertFalse(other.exchangeHistory(null).contains("private query"))
        assertFalse(other.exchangeHistory(null).contains("settings"))
        var changes = 0
        tv.subscribe { changes++ }
        tv.exchangeHistory(other.exchangeHistory(null))
        assertEquals(0, changes)
    }

    @Test fun rejectInvalidBatchWithoutImportingItsFirstItem() {
        val tv = UserStore(temp.root.resolve("local.json"))
        tv.dispatch(StateAction.UpdateSettings(lanHistory = true))
        val row = """{"id":"db-3","episode":2,"position":0,"duration":30,"at":10}"""
        for (bad in listOf(row.replace(":2,", ":2.5,"), row.replace("db-3", "invalid"), "null")) {
            assertTrue(runCatching { tv.exchangeHistory("[$row,$bad]") }.isFailure)
            assertTrue(tv.get().history.isEmpty())
        }
        tv.dispatch(StateAction.UpdateSettings(lanHistory = false))
        assertTrue(runCatching { tv.exchangeHistory("[$row]") }.isFailure)
    }
}
