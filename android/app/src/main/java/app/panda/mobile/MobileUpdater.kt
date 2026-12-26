package app.panda.mobile

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class UpdateAsset(
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String,
)

data class UpdateStateSnapshot(
    val status: String,
    val name: String? = null,
    val transferred: Long = 0L,
    val total: Long = 0L,
    val error: String? = null,
)

class UpdateStreamResponse(
    val statusCode: Int,
    val finalUrl: String,
    val contentLength: Long,
    val stream: InputStream,
    private val closer: () -> Unit,
) : Closeable {
    override fun close() {
        closer()
    }
}

class MobileUpdater(
    private val updatesDir: File,
    private val appVersion: String = "1.2.3",
    private val downloadPrefixes: List<String> = DEFAULT_PREFIXES,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val streamOpener: ((String) -> UpdateStreamResponse)? = null,
) {
    private val lock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            try {
                runnable.run()
            } catch (_: Throwable) {
                // A failed update download must never kill the player through Android's
                // default uncaught-exception handler.
                synchronized(lock) {
                    if (state.status == STATUS_DOWNLOADING) {
                        state = UpdateStateSnapshot(
                            status = STATUS_ERROR,
                            name = currentAsset?.name,
                            transferred = 0L,
                            total = 0L,
                            error = "安装包下载或校验失败",
                        )
                    }
                }
            }
        }, "panda-mobile-updater").apply { isDaemon = true }
    }

    private var generation = 0L
    private var currentAsset: UpdateAsset? = null
    private var state = UpdateStateSnapshot(status = STATUS_IDLE)
    private var activeCall: Call? = null

    fun status(): UpdateStateSnapshot = synchronized(lock) { state }

    fun startDownload(asset: UpdateAsset): UpdateStateSnapshot {
        if (!validateAsset(asset)) {
            return UpdateStateSnapshot(
                status = STATUS_ERROR,
                name = asset.name,
                transferred = 0L,
                total = asset.size.coerceAtLeast(0L),
                error = "无效的安装包参数",
            )
        }

        val myGen: Long
        synchronized(lock) {
            if (currentAsset == asset && state.status == STATUS_DOWNLOADING) {
                return state
            }
            val cached = File(updatesDir, asset.name)
            if (verifyFile(cached, asset)) {
                currentAsset = asset
                state = UpdateStateSnapshot(
                    status = STATUS_READY,
                    name = asset.name,
                    transferred = asset.size,
                    total = asset.size,
                )
                return state
            }
            generation += 1L
            myGen = generation
            activeCall?.cancel()
            activeCall = null
            currentAsset = asset
            state = UpdateStateSnapshot(
                status = STATUS_DOWNLOADING,
                name = asset.name,
                transferred = 0L,
                total = asset.size,
            )
        }

        try {
            executor.execute { runDownload(asset, myGen) }
        } catch (_: Exception) {
            synchronized(lock) {
                if (generation == myGen) {
                    state = UpdateStateSnapshot(
                        status = STATUS_ERROR,
                        name = asset.name,
                        transferred = 0L,
                        total = asset.size,
                        error = "更新服务已停止",
                    )
                }
            }
        }
        return status()
    }

    fun verifiedReadyFile(): File? {
        val asset = synchronized(lock) {
            if (state.status != STATUS_READY) return null
            currentAsset
        } ?: return null

        val target = File(updatesDir, asset.name)
        if (verifyFile(target, asset)) return target

        synchronized(lock) {
            if (currentAsset == asset) {
                state = UpdateStateSnapshot(status = STATUS_IDLE)
                currentAsset = null
            }
        }
        return null
    }

    fun cancel() {
        synchronized(lock) {
            generation += 1L
            activeCall?.cancel()
            activeCall = null
            if (state.status == STATUS_DOWNLOADING) {
                state = UpdateStateSnapshot(status = STATUS_IDLE)
            }
        }
    }

    fun shutdown() {
        cancel()
        executor.shutdownNow()
    }

    private fun isActive(myGen: Long): Boolean = synchronized(lock) { generation == myGen }

    private fun runDownload(asset: UpdateAsset, myGen: Long) {
        if (!isActive(myGen)) return
        updatesDir.mkdirs()
        cleanupCache(updatesDir, keepName = asset.name)
        val destination = File(updatesDir, asset.name)

        if (verifyFile(destination, asset)) {
            synchronized(lock) {
                if (generation == myGen) {
                    state = UpdateStateSnapshot(
                        status = STATUS_READY,
                        name = asset.name,
                        transferred = asset.size,
                        total = asset.size,
                    )
                }
            }
            return
        }

        for (prefix in downloadPrefixes) {
            if (!isActive(myGen)) return
            var tempFile: File? = null
            try {
                tempFile = File.createTempFile("panda-update-", ".part", updatesDir)
                val targetUrl = prefix + asset.url
                if (downloadSingleAttempt(targetUrl, asset, tempFile, myGen)) {
                    if (!replaceFile(tempFile, destination)) {
                        throw IOException("Failed to move verified APK into place")
                    }
                    tempFile = null
                    synchronized(lock) {
                        if (generation == myGen) {
                            state = UpdateStateSnapshot(
                                status = STATUS_READY,
                                name = asset.name,
                                transferred = asset.size,
                                total = asset.size,
                            )
                        }
                    }
                    return
                }
            } catch (_: Exception) {
                // Fall through to next download mirror
            } finally {
                synchronized(lock) { activeCall = null }
                tempFile?.delete()
            }

            if (!isActive(myGen)) return
            synchronized(lock) {
                if (generation == myGen) {
                    state = state.copy(transferred = 0L)
                }
            }
        }

        synchronized(lock) {
            if (generation == myGen) {
                state = UpdateStateSnapshot(
                    status = STATUS_ERROR,
                    name = asset.name,
                    transferred = 0L,
                    total = asset.size,
                    error = "安装包下载或校验失败",
                )
            }
        }
    }

    private fun downloadSingleAttempt(
        url: String,
        asset: UpdateAsset,
        tempFile: File,
        myGen: Long,
    ): Boolean {
        val response = openStream(url, myGen) ?: return false
        response.use { resp ->
            if (resp.statusCode !in 200..299) return false
            if (!resp.finalUrl.startsWith("https://")) return false
            if (resp.contentLength >= 0L && resp.contentLength != asset.size) return false

            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var written = 0L
            var lastReported = 0L

            FileOutputStream(tempFile).use { out ->
                while (true) {
                    if (!isActive(myGen)) return false
                    val n = resp.stream.read(buffer)
                    if (n == -1) break
                    written += n
                    if (written > asset.size) return false
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    if (written - lastReported >= PROGRESS_STEP_BYTES || written == asset.size) {
                        lastReported = written
                        synchronized(lock) {
                            if (generation == myGen) {
                                state = state.copy(transferred = written)
                            }
                        }
                    }
                }
            }

            if (!isActive(myGen)) return false
            if (written != asset.size) return false
            return hexDigest(digest.digest()) == asset.sha256
        }
    }

    private fun openStream(url: String, myGen: Long): UpdateStreamResponse? {
        val custom = streamOpener
        if (custom != null) return custom(url)

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "PandaMobile/$appVersion")
            .get()
            .build()
        val call = httpClient.newCall(request)
        synchronized(lock) {
            if (generation != myGen) return null
            activeCall = call
        }
        val resp = call.execute()
        val body = resp.body
        if (body == null) {
            resp.close()
            return null
        }
        return UpdateStreamResponse(
            statusCode = resp.code,
            finalUrl = resp.request.url.toString(),
            contentLength = body.contentLength(),
            stream = body.byteStream(),
            closer = { resp.close() },
        )
    }

    companion object {
        const val STATUS_IDLE = "idle"
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_READY = "ready"
        const val STATUS_ERROR = "error"

        private const val MAX_APK_BYTES = 256L * 1024L * 1024L
        private const val PROGRESS_STEP_BYTES = 64L * 1024L

        val DEFAULT_PREFIXES = listOf(
            "https://gh-proxy.org/",
            "https://hk.gh-proxy.com/",
            "https://edgeone.gh-proxy.com/",
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "",
        )

        private val APK_NAME_REGEX = Regex("^Panda-Android-(\\d{1,6}\\.\\d{1,6}\\.\\d{1,6})\\.apk$")
        private val ASSET_URL_REGEX = Regex(
            "^https://github\\.com/ziyekaixuan/PandaTv/releases/download/[A-Za-z0-9][A-Za-z0-9._-]{0,127}/Panda-Android-\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}\\.apk$",
        )
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        fun validateAsset(asset: UpdateAsset): Boolean {
            if (!APK_NAME_REGEX.matches(asset.name)) return false
            if (!ASSET_URL_REGEX.matches(asset.url)) return false
            if (!asset.url.endsWith("/${asset.name}")) return false
            if (asset.size !in 1L..MAX_APK_BYTES) return false
            if (!SHA256_REGEX.matches(asset.sha256)) return false
            return true
        }

        fun verifyFile(file: File, asset: UpdateAsset): Boolean {
            if (!file.isFile || file.length() != asset.size) return false
            return try {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                FileInputStream(file).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        digest.update(buffer, 0, n)
                    }
                }
                hexDigest(digest.digest()) == asset.sha256
            } catch (_: Exception) {
                false
            }
        }

        fun cleanupCache(dir: File, keepName: String? = null) {
            dir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                val name = file.name
                val stale = name.endsWith(".part") ||
                    name.endsWith(".tmp") ||
                    (name.endsWith(".apk") && name != keepName)
                if (stale) {
                    file.delete()
                }
            }
        }

        private fun replaceFile(source: File, destination: File): Boolean {
            if (destination.exists() && !destination.delete()) return false
            if (source.renameTo(destination)) return true
            return try {
                source.copyTo(destination, overwrite = true)
                source.delete()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun sha256Hex(bytes: ByteArray): String =
            hexDigest(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun hexDigest(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) sb.append(String.format(Locale.US, "%02x", b))
            return sb.toString()
        }
    }
}
