package app.panda.tv.playback

import app.panda.tv.model.Copy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class RemoteSourceRulesTest {
    @get:Rule
    val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun cancelPending() = scope.cancel()

    private val manifest = """
        {"version":1,"verifiedAt":"2026-12-02","maxDropRatio":0.15,"foreignBlockMaxSeconds":60,
         "sources":[{"key":"a","name":"Fixture","api":"https://catalog.example.org/api","enabled":true,
         "priority":1,"adPaths":[],"fingerprints":[]}]}
    """.trimIndent()

    @Test
    fun `concurrent requests share the download and a new launch can use the cache`() = runBlocking {
        val cache = File(temp.root, "default-sources-v1.json")
        val calls = AtomicInteger()
        val online = RemoteSourceRules(scope, cache, fetch = {
            assertEquals("cdn.jsdelivr.net", URI(it).host)
            assertEquals("/gh/7788dev/PandaTv@master/resources/play-sources.json", URI(it).path)
            calls.incrementAndGet()
            manifest
        })
        val first = async { online.load() }
        val second = async { online.load() }
        val expected = SourceRulesLoader.validate(manifest)
        assertEquals(expected, first.await())
        assertEquals(expected, second.await())
        assertEquals(1, calls.get())

        val offline = RemoteSourceRules(scope, cache, fetch = { error("CDN unavailable") })
        assertEquals(expected, offline.load())
        val malformed = RemoteSourceRules(scope, cache, fetch = { manifest.replace("catalog.example.org", "127.0.0.1") })
        assertEquals(expected, malformed.load())
        assertEquals(manifest, cache.readText())
    }

    @Test
    fun `suggestions use local sources during the first refresh and pick up new rules`() = runBlocking {
        val cache = File(temp.root, "default-sources-v1.json")
        val release = CountDownLatch(1)
        val refreshed = CompletableDeferred<Unit>()
        val rules = RemoteSourceRules(scope, cache, bundled = { manifest }, fetch = {
            release.await()
            manifest.replace("\"version\":1", "\"version\":2")
        }, updated = { refreshed.complete(Unit) })
        try {
            assertEquals(1, withTimeout(2000L) { rules.loadForSuggestions() }.version)
        } finally {
            release.countDown()
        }
        withTimeout(2000L) { refreshed.await() }
        assertEquals(2, rules.loadForSuggestions().version)
    }

    @Test
    fun `failed first download leaves the cache absent`() = runBlocking {
        val cache = File(temp.root, "default-sources-v1.json")
        val rules = RemoteSourceRules(scope, cache, fetch = { error("CDN unavailable") })
        assertEquals(Copy.Extra.DEFAULT_SOURCES_UNAVAILABLE, runCatching { rules.load() }.exceptionOrNull()?.message)
        assertFalse(cache.exists())
    }

    @Test
    fun `offline fallback chooses the newer version between cache and bundled manifest`() = runBlocking {
        val cache = File(temp.root, "default-sources-v1.json")
        val v7 = manifest.replace("\"version\":1", "\"version\":7").replace("Fixture", "CachedV7")
        val v8 = manifest.replace("\"version\":1", "\"version\":8").replace("Fixture", "BundledV8")
        val v9 = manifest.replace("\"version\":1", "\"version\":9").replace("Fixture", "CachedV9")

        cache.writeText(v7)
        val upgraded = RemoteSourceRules(scope, cache, fetch = { error("CDN unavailable") }, bundled = { v8 })
        assertEquals(SourceRulesLoader.validate(v8), upgraded.load())

        cache.writeText(v9)
        val newerCache = RemoteSourceRules(scope, cache, fetch = { error("CDN unavailable") }, bundled = { v8 })
        assertEquals(SourceRulesLoader.validate(v9), newerCache.load())
    }

    @Test
    fun `a successful but stale CDN response cannot replace newer local rules`() = runBlocking {
        val cache = File(temp.root, "default-sources-v1.json")
        val shipped = manifest.replace("\"version\":1", "\"version\":8")
        val newest = manifest.replace("\"version\":1", "\"version\":9")
        cache.writeText(newest)
        fun loader() = RemoteSourceRules(scope, cache, fetch = { manifest }, bundled = { shipped })
        assertEquals(9, loader().load().version)
        assertEquals(newest, cache.readText())
        cache.delete()
        assertEquals(8, loader().load().version)
        assertFalse(cache.exists())
    }

    @Test
    fun `legacy user rules take precedence starting at the bundled version`() = runBlocking {
        val cache = File(temp.root, "default-sources-v1.json")
        val legacy = File(temp.root, "play-sources.json")
        val shipped = manifest.replace("\"version\":1", "\"version\":2")
        val calls = AtomicInteger()
        fun loader() = RemoteSourceRules(scope, cache, fetch = { calls.incrementAndGet(); shipped },
            bundled = { shipped }, overrideFile = legacy)
        legacy.writeText(shipped.replace("Fixture", "Legacy"))
        assertEquals("Legacy", loader().load().sources.single().name)
        assertEquals(0, calls.get())
        legacy.writeText(manifest)
        assertEquals("Fixture", loader().load().sources.single().name)
        assertEquals(1, calls.get())
    }
}
