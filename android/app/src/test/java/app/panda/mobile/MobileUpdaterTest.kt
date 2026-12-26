package app.panda.mobile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class MobileUpdaterTest {
    private lateinit var tempDir: File
    private lateinit var updatesDir: File

    @Before
    fun setUp() {
        tempDir = File(System.getProperty("java.io.tmpdir"), "panda-updater-test-${System.nanoTime()}").apply {
            mkdirs()
        }
        updatesDir = File(tempDir, "updates").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun validatesOfficialAndroidAssetParameters() {
        val payload = "PK-android-apk-fixture".toByteArray(StandardCharsets.UTF_8)
        val sha = MobileUpdater.sha256Hex(payload)
        val valid = UpdateAsset(
            name = "Panda-Android-1.2.2.apk",
            url = "https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk",
            size = payload.size.toLong(),
            sha256 = sha,
        )
        assertTrue(MobileUpdater.validateAsset(valid))
        assertFalse(MobileUpdater.validateAsset(valid.copy(name = "Panda-TV-1.2.2.apk")))
        assertFalse(MobileUpdater.validateAsset(valid.copy(url = "https://evil.example.com/Panda-Android-1.2.2.apk")))
        assertFalse(MobileUpdater.validateAsset(valid.copy(size = 0L)))
        assertFalse(MobileUpdater.validateAsset(valid.copy(sha256 = "not-a-sha256")))
        assertTrue(MobileUpdater.DEFAULT_PREFIXES.size >= 4)
        assertEquals("", MobileUpdater.DEFAULT_PREFIXES.last())
        assertTrue(MobileUpdater.DEFAULT_PREFIXES.dropLast(1).all { it.startsWith("https://") && it.endsWith("/") })
    }

    @Test
    fun fallsBackFromMirrorVerifiesSha256AndCleansStaleCache() {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val sha = MobileUpdater.sha256Hex(payload)
        val asset = UpdateAsset(
            name = "Panda-Android-1.2.2.apk",
            url = "https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk",
            size = payload.size.toLong(),
            sha256 = sha,
        )
        val staleApk = File(updatesDir, "Panda-Android-1.2.0.apk").apply { writeText("old") }
        val stalePart = File(updatesDir, "panda-update-1.part").apply { writeText("part") }

        val attemptedUrls = mutableListOf<String>()
        val updater = MobileUpdater(
            updatesDir = updatesDir,
            downloadPrefixes = listOf("https://gh-proxy.com/", ""),
            streamOpener = { url ->
                attemptedUrls.add(url)
                when {
                    url.startsWith("https://gh-proxy.com/") -> {
                        val tampered = payload.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
                        UpdateStreamResponse(
                            statusCode = 200,
                            finalUrl = url,
                            contentLength = tampered.size.toLong(),
                            stream = ByteArrayInputStream(tampered),
                            closer = {},
                        )
                    }
                    else -> UpdateStreamResponse(
                        statusCode = 200,
                        finalUrl = "https://objects.githubusercontent.com/release/Panda-Android-1.2.2.apk",
                        contentLength = payload.size.toLong(),
                        stream = ByteArrayInputStream(payload),
                        closer = {},
                    )
                }
            },
        )
        try {
            updater.startDownload(asset)
            val finalState = awaitTerminal(updater)
            assertEquals(MobileUpdater.STATUS_READY, finalState.status)
            assertEquals(payload.size.toLong(), finalState.transferred)
            assertEquals(2, attemptedUrls.size)
            assertFalse(staleApk.exists())
            assertFalse(stalePart.exists())

            val readyFile = updater.verifiedReadyFile()
            assertNotNull(readyFile)
            assertEquals(asset.name, readyFile!!.name)

            // Tampering with cached file invalidates ready state before install
            readyFile.writeText("tampered")
            assertNull(updater.verifiedReadyFile())
            assertEquals(MobileUpdater.STATUS_IDLE, updater.status().status)
        } finally {
            updater.shutdown()
        }
    }

    @Test
    fun reusesVerifiedCachedApkWithoutNetworkDownload() {
        val payload = "verified-cached-apk-bytes".toByteArray(StandardCharsets.UTF_8)
        val sha = MobileUpdater.sha256Hex(payload)
        val asset = UpdateAsset(
            name = "Panda-Android-1.2.2.apk",
            url = "https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk",
            size = payload.size.toLong(),
            sha256 = sha,
        )
        File(updatesDir, asset.name).writeBytes(payload)

        var networkCalls = 0
        val updater = MobileUpdater(
            updatesDir = updatesDir,
            streamOpener = {
                networkCalls += 1
                throw IllegalStateException("Should not hit network")
            },
        )
        try {
            val snapshot = updater.startDownload(asset)
            assertEquals(MobileUpdater.STATUS_READY, snapshot.status)
            assertEquals(payload.size.toLong(), snapshot.transferred)
            assertEquals(0, networkCalls)
            assertNotNull(updater.verifiedReadyFile())
        } finally {
            updater.shutdown()
        }
    }

    @Test
    fun localProxyServerExposesAuthenticatedUpdateDownloadStatusAndInstall() {
        val payload = "proxy-update-apk-payload".toByteArray(StandardCharsets.UTF_8)
        val sha = MobileUpdater.sha256Hex(payload)
        val updater = MobileUpdater(
            updatesDir = updatesDir,
            downloadPrefixes = listOf(""),
            streamOpener = { url ->
                UpdateStreamResponse(
                    statusCode = 200,
                    finalUrl = url,
                    contentLength = payload.size.toLong(),
                    stream = ByteArrayInputStream(payload),
                    closer = {},
                )
            },
        )
        var installedApk: File? = null
        val server = LocalProxyServer(
            staticAssetProvider = { null },
            storageRoot = File(tempDir, "storage"),
            appVersion = "1.2.1",
            sessionKey = "test-update-token",
            updater = updater,
            onInstallApk = { apk ->
                installedApk = apk
                "launched"
            },
        )
        server.start()
        try {
            // Unauthenticated calls rejected
            assertEquals(401, request(server.origin, "GET", "/__panda/update/status").first)

            // Install before download returns 409 Conflict
            assertEquals(409, request(server.origin, "POST", "/__panda/update/install", "test-update-token").first)

            val body = """{"name":"Panda-Android-1.2.2.apk","url":"https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk","size":${payload.size},"sha256":"$sha"}"""
            val (dlCode, _) = request(server.origin, "POST", "/__panda/update/download", "test-update-token", body)
            assertEquals(200, dlCode)

            val finalState = awaitTerminal(updater)
            assertEquals(MobileUpdater.STATUS_READY, finalState.status)

            val (statusCode, statusBody) = request(server.origin, "GET", "/__panda/update/status", "test-update-token")
            assertEquals(200, statusCode)
            assertTrue(statusBody.contains("\"status\":\"ready\""))

            val (installCode, installBody) = request(server.origin, "POST", "/__panda/update/install", "test-update-token")
            assertEquals(200, installCode)
            assertTrue(installBody.contains("\"status\":\"launched\""))
            assertNotNull(installedApk)
            assertEquals("Panda-Android-1.2.2.apk", installedApk!!.name)
        } finally {
            server.stop()
        }
    }

    private fun awaitTerminal(updater: MobileUpdater): UpdateStateSnapshot {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val snap = updater.status()
            if (snap.status == MobileUpdater.STATUS_READY || snap.status == MobileUpdater.STATUS_ERROR) {
                return snap
            }
            Thread.sleep(15)
        }
        return updater.status()
    }

    private fun request(
        origin: String,
        method: String,
        path: String,
        token: String? = null,
        body: String? = null,
    ): Pair<Int, String> {
        val conn = URL("$origin$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        if (token != null) conn.setRequestProperty("X-Panda-Token", token)
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.readText() ?: ""
        conn.disconnect()
        return code to text
    }
}
