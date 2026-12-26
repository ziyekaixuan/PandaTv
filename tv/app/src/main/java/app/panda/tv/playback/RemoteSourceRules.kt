package app.panda.tv.playback

import app.panda.tv.model.Copy
import app.panda.tv.net.PublicNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class DefaultSourcesUnavailable : IOException(Copy.Extra.DEFAULT_SOURCES_UNAVAILABLE)

class RemoteSourceRules(
    scope: CoroutineScope,
    cache: File,
    report: (String) -> Unit = {},
    fetch: ((String) -> String)? = null,
    bundled: (() -> String)? = null,
    overrideFile: File? = null,
    updated: () -> Unit = {},
) {
    private val rules = RemoteManifest(scope, cache, "play-sources.json", 512 * 1024,
        SourceRulesLoader::validate, SourceRules::version, report, fetch, bundled, overrideFile, updated)

    suspend fun load(): SourceRules = rules.load()

    suspend fun loadForSuggestions(): SourceRules = withContext(Dispatchers.IO) {
        // Seed the current manifest so load() can return it while refreshing in the background.
        rules.local()
        rules.load()
    }
}

internal class RemoteManifest<Manifest : Any>(
    private val scope: CoroutineScope,
    private val cache: File,
    path: String,
    private val maxBytes: Int,
    private val validate: (String) -> Manifest,
    private val version: (Manifest) -> Int,
    private val report: (String) -> Unit = {},
    private val fetch: ((String) -> String)? = null,
    private val bundled: (() -> String)? = null,
    private val overrideFile: File? = null,
    private val updated: () -> Unit = {},
) {
    private val lock = Any()
    private val network = Semaphore(1)
    private val url = "https://cdn.jsdelivr.net/gh/7788dev/PandaTv@master/resources/$path"
    private var flight: Deferred<Manifest>? = null
    private var retryAt: Long? = null
    private var current: Manifest? = null

    fun local(): Manifest? = synchronized(lock) {
        current ?: localRules()?.also { current = it }
    }

    suspend fun load(): Manifest {
        val pending = synchronized(lock) {
            if (flight == null && retryAt?.let { System.nanoTime() < it } != true) {
                flight = scope.async(Dispatchers.IO) {
                    try {
                        refresh()
                    } finally {
                        synchronized(lock) { flight = null }
                    }
                }
            }
            current?.let { return it }
            flight ?: throw DefaultSourcesUnavailable()
        }
        return pending.await()
    }

    private fun parse(text: String): Manifest {
        require(text.toByteArray(Charsets.UTF_8).size <= maxBytes) { "片源清单过大" }
        return validate(text)
    }

    private fun readLocal(read: () -> String): Manifest? = try {
        parse(read())
    } catch (error: Exception) {
        report(error.message.orEmpty())
        null
    }

    private fun readFile(file: File): Manifest? = if (!file.isFile) null else readLocal {
        file.inputStream().use { PublicNetwork.readLimited(it, file.length(), maxBytes) }.toString(Charsets.UTF_8)
    }

    private fun localRules(): Manifest? {
        val shipped = bundled?.let(::readLocal)
        val override = overrideFile?.let(::readFile)
        if (override != null) {
            if (shipped == null || version(override) >= version(shipped)) {
                retryAt = Long.MAX_VALUE
                return override
            }
            report("rules override is older than the bundled manifest; ignored")
        }
        return listOfNotNull(readFile(cache), shipped).maxByOrNull(version)
    }

    private suspend fun refresh(): Manifest {
        val previous = synchronized(lock) { current }
        val local = previous ?: synchronized(lock) {
            val rules = localRules()
            if (rules != null && retryAt == Long.MAX_VALUE) return rules.also { current = it }
            rules
        }
        val remote = try {
            val text = download()
            parse(text) to text
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            report(error.message.orEmpty())
            null
        }
        val best = listOfNotNull(remote?.first, local).maxByOrNull(version)
        if (remote != null && best === remote.first) persist(remote.second)
        synchronized(lock) {
            current = best
            val interval = if (remote == null) TimeUnit.SECONDS.toNanos(5) else TimeUnit.MINUTES.toNanos(15)
            retryAt = System.nanoTime() + interval
        }
        if (previous != null && previous != best) updated()
        return best ?: throw DefaultSourcesUnavailable()
    }

    private fun persist(text: String) {
        try {
            val temporary = File.createTempFile("default-sources-", ".tmp", cache.parentFile)
            try {
                FileOutputStream(temporary).use { output ->
                    output.write(text.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                if (!temporary.renameTo(cache)) throw IOException("无法保存默认片源缓存")
            } finally {
                temporary.delete()
            }
        } catch (error: IOException) {
            report(error.message.orEmpty())
        }
    }

    private suspend fun download(): String {
        val cancellation = MediaRequestCancellation()
        val request = scope.async(Dispatchers.IO) {
            network.withPermit {
                val transport = fetch
                if (transport != null) return@withPermit transport(url)
                val response = PublicNetwork.openPublic(
                    url, headers = mapOf("Accept" to "application/json"),
                    connectTimeoutMs = TIMEOUT_MS, readTimeoutMs = TIMEOUT_MS,
                    followRedirects = false, onConnection = cancellation::trackConnection,
                )
                try {
                    cancellation.trackResponse(response)
                    if (response.statusCode != 200) throw IOException("Default sources HTTP ${response.statusCode}")
                    PublicNetwork.readLimited(response.stream, response.contentLength, maxBytes).toString(Charsets.UTF_8)
                } finally {
                    response.close()
                }
            }
        }
        try {
            return withTimeoutOrNull(TIMEOUT_MS.toLong()) { request.await() } ?: throw IOException("默认片源下载超时")
        } finally {
            if (!request.isCompleted) {
                request.cancel()
                scope.launch(Dispatchers.IO) { cancellation.cancel() }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 4_500
    }
}
