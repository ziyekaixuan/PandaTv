package app.panda.tv.data

import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import app.panda.tv.net.PublicResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

data class TvUpdateAsset(val name: String, val url: String, val size: Long, val sha256: String)
data class TvRelease(val version: String, val page: String, val asset: TvUpdateAsset? = null)

object TvUpdates {
    private const val REPOSITORY = "https://github.com/7788dev/PandaTv"
    private const val RELEASES = "https://api.github.com/repos/7788dev/PandaTv/releases"
    internal val downloadPrefixes = listOf(
        "https://gh-proxy.org/",
        "https://hk.gh-proxy.com/",
        "https://edgeone.gh-proxy.com/",
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "",
    )
    private const val PAGE_SIZE = 30
    private val apk = Regex("""^Panda-TV-(\d{1,6}\.\d{1,6}\.\d{1,6})\.apk$""")
    private val releaseTag = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
    private val assetDigest = Regex("sha256:([0-9a-f]{64})")

    fun compareVersions(left: String, right: String): Int {
        val a = left.split('.').map(String::toInt)
        val b = right.split('.').map(String::toInt)
        for (i in 0..2) if (a[i] != b[i]) return a[i].compareTo(b[i])
        return 0
    }

    fun latest(readPage: (Int) -> String = { page ->
        var lastErr: Exception? = null
        var result: String? = null
        for (attempt in 0..1) {
            try {
                val (text, finalUrl) = PublicNetwork.getText("$RELEASES?per_page=$PAGE_SIZE&page=$page",
                    headers = mapOf("Accept" to "application/vnd.github+json"),
                    connectTimeoutMs = 8000, readTimeoutMs = 10000, limitBytes = 2 * 1024 * 1024)
                check(PublicNetwork.originOf(URI(finalUrl)) == "https://api.github.com")
                result = text
                break
            } catch (e: Exception) {
                lastErr = e
                if (attempt == 0) Thread.sleep(300)
            }
        }
        result ?: throw (lastErr ?: IOException("检查更新失败"))
    }): TvRelease? {
        var page = 1
        var latest: TvRelease? = null
        do {
            val releases = Json.parse(readPage(page)) as? List<*> ?: error("更新数据格式无效")
            for (value in releases) {
                val release = Json.row(value)
                if (release["draft"] != false || release["prerelease"] != false) continue
                val url = (release["html_url"] as? String)?.takeIf { it.startsWith("$REPOSITORY/releases/tag/") } ?: continue
                for (asset in Json.list(release["assets"]).map(Json::row)) {
                    if (asset["state"] != "uploaded") continue
                    val size = (asset["size"] as? Number)?.toLong()?.takeIf { it > 0L } ?: continue
                    val name = asset["name"] as? String ?: continue
                    val version = apk.matchEntire(name)?.groupValues?.get(1) ?: continue
                    if (latest != null && compareVersions(version, latest.version) <= 0) continue
                    val tag = (release["tag_name"] as? String)?.takeIf(releaseTag::matches)
                    val sha256 = (asset["digest"] as? String)?.let { assetDigest.matchEntire(it)?.groupValues?.get(1) }
                    val downloadUrl = tag?.let { "$REPOSITORY/releases/download/$it/$name" }
                    val download = if (downloadUrl != null && sha256 != null && downloadUrl == asset["browser_download_url"]) {
                        TvUpdateAsset(name, downloadUrl, size, sha256)
                    } else null
                    latest = TvRelease(version, url, download)
                }
            }
            page++
        } while (releases.size == PAGE_SIZE)
        return latest
    }

    fun verifyFile(file: File, asset: TvUpdateAsset): Boolean {
        if (!file.isFile || file.length() != asset.size) return false
        return try {
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    hash.update(buffer, 0, read)
                }
            }
            hash.digest().joinToString("") { "%02x".format(it) } == asset.sha256
        } catch (_: Exception) {
            false
        }
    }

    fun cleanupCache(directory: File, keepName: String? = null) {
        val entries = directory.listFiles() ?: return
        for (entry in entries) {
            val name = entry.name
            if (name == keepName) continue
            if (apk.matches(name) || name.startsWith("panda-update-")) {
                entry.delete()
            }
        }
    }

    suspend fun download(
        asset: TvUpdateAsset,
        directory: File,
        open: (String) -> PublicResponse = { PublicNetwork.openPublic(it, connectTimeoutMs = 8000, readTimeoutMs = 15000) },
    ): File {
        val cancellation = currentCoroutineContext()
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建更新缓存")
        cleanupCache(directory, keepName = asset.name)
        val destination = File(directory, asset.name)
        if (verifyFile(destination, asset)) return destination
        val temporary = File.createTempFile("panda-update-", ".part", directory)
        try {
            for (prefix in downloadPrefixes) {
                cancellation.ensureActive()
                try {
                    writeVerified(open(prefix + asset.url), asset, temporary) { cancellation.ensureActive() }
                } catch (_: IOException) {
                    continue
                }
                cancellation.ensureActive()
                if (destination.exists()) destination.delete()
                if (!temporary.renameTo(destination)) throw IOException("无法保存更新安装包")
                return destination
            }
            throw IOException("安装包下载或校验失败")
        } finally {
            temporary.delete()
        }
    }

    private fun writeVerified(response: PublicResponse, asset: TvUpdateAsset, file: File, ensureActive: () -> Unit) {
        try {
            if (!response.finalUrl.startsWith("https://") || response.statusCode != 200 ||
                (response.contentLength >= 0L && response.contentLength != asset.size)) {
                throw IOException("更新响应无效")
            }
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            file.outputStream().use { output ->
                while (true) {
                    ensureActive()
                    val read = response.stream.read(buffer)
                    if (read < 0) break
                    size += read
                    if (size > asset.size) throw IOException("更新安装包长度无效")
                    hash.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
            val sha256 = hash.digest().joinToString("") { "%02x".format(it) }
            if (size != asset.size || sha256 != asset.sha256) throw IOException("更新 SHA-256 校验失败")
        } finally {
            response.close()
        }
    }
}
