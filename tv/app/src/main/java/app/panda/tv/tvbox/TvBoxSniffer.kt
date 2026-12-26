package app.panda.tv.tvbox

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.panda.tv.net.PublicNetwork
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Captures media requests made by a TVBox web parser, including its cookies and referer. */
internal class TvBoxSniffer(private val context: Context) {
    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(page: String, headers: Map<String, String>, timeoutMs: Long = 9000): TvBoxPlayResult? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Media sniffing must run off the UI thread" }
        PublicNetwork.validatePublicUrl(page)
        if (!slots.tryAcquire(1, TimeUnit.SECONDS)) return null
        val done = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val result = AtomicReference<TvBoxPlayResult?>()
        val main = Handler(Looper.getMainLooper())
        val view = AtomicReference<WebView?>()
        val session = ParserSession(page, headers, timeoutMs) { candidate ->
            if (!closed.get() && result.compareAndSet(null, candidate)) done.countDown()
        }
        return try {
            val root = runCatching { session.read(page, "GET", emptyMap()) }.getOrNull() ?: return null
            result.get()?.let { return it }
            val initial = AtomicReference(root.response)
            main.post {
                if (!closed.get()) runCatching {
                    WebView(context.applicationContext).also { browser ->
                        view.set(browser)
                        browser.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = false
                            mediaPlaybackRequiresUserGesture = false
                            allowFileAccess = false
                            allowContentAccess = false
                            setSupportMultipleWindows(false)
                            headers.entries.firstOrNull { it.key.equals("user-agent", true) }?.let { userAgentString = it.value }
                        }
                        browser.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                                runCatching { PublicNetwork.validatePublicUrl(request.url.toString()) }.isFailure

                            @Suppress("DEPRECATION")
                            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                                runCatching { PublicNetwork.validatePublicUrl(url) }.isFailure

                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                                if (closed.get() || result.get() != null || request.method !in setOf("GET", "HEAD")) return emptyResponse()
                                val url = request.url.toString()
                                if (request.isForMainFrame && url == root.url) initial.getAndSet(null)?.let { return it }
                                return runCatching { session.read(url, request.method, request.requestHeaders).response }
                                    .getOrElse { emptyResponse() }
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                view.evaluateJavascript(PLAY_VIDEOS, null)
                            }
                        }
                        browser.loadUrl(root.url)
                    }
                }.onFailure { done.countDown() }
            }
            done.await(session.remainingMillis(), TimeUnit.MILLISECONDS)
            result.get()
        } finally {
            closed.set(true)
            session.close()
            main.post { view.getAndSet(null)?.let { it.stopLoading(); it.destroy() } }
            slots.release()
        }
    }

    private data class Page(val url: String, val response: WebResourceResponse)

    /** Chromium receives synthetic responses. The client validates the addresses on the actual connection. */
    private class ParserSession(
        private val page: String, headers: Map<String, String>, timeoutMs: Long, private val capture: (TvBoxPlayResult) -> Unit,
    ) {
        private val supplied = requestHeaders(headers)
        private val expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        private val count = AtomicInteger()
        private val calls = ConcurrentHashMap<Call, Boolean>()
        private val closed = AtomicBoolean()
        private val client = publicClient.newBuilder().cookieJar(PageCookies()).build()

        fun remainingMillis(): Long = TimeUnit.NANOSECONDS.toMillis(expires - System.nanoTime()).coerceAtLeast(0)

        fun read(url: String, method: String, incoming: Map<String, String>): Page {
            var target = url
            var headers = requestHeaders(incoming) + PublicNetwork.headersForRedirect(page, target, supplied)
            repeat(6) {
                PublicNetwork.validatePublicUrl(target)
                val remaining = remainingMillis()
                check(!closed.get() && remaining > 0 && count.incrementAndGet() <= MAX_REQUESTS) { "TVBox 网页请求已结束" }
                val request = Request.Builder().url(target).method(method, null).apply {
                    headers.forEach { (key, value) -> header(key, value) }
                }.build()
                val call = client.newCall(request)
                call.timeout().timeout(remaining, TimeUnit.MILLISECONDS)
                calls[call] = true
                try {
                    if (closed.get()) call.cancel()
                    call.execute().use { response ->
                        val location = response.header("Location")
                        if (response.code in REDIRECTS && location != null) {
                            val next = PublicNetwork.resolveUrl(target, location)
                            headers = PublicNetwork.headersForRedirect(target, next, headers)
                            target = next
                        } else return received(response)
                    }
                } finally { calls.remove(call) }
            }
            throw IOException("TVBox 网页重定向次数过多")
        }

        private fun received(response: Response): Page {
            val url = response.request.url.toString()
            val contentType = response.body?.contentType()
            val mime = contentType?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream"
            val format = if (response.isSuccessful && mime !in setOf("text/html", "application/xhtml+xml", "application/json")) {
                mediaFormat(url, mime) ?: if (mime == "application/octet-stream" || mime == "text/plain") {
                    val head = response.peekBody(512).bytes()
                    when {
                        head.toString(Charsets.UTF_8).trimStart().startsWith("#EXTM3U") -> "hls"
                        head.size >= 8 && head.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp" -> "mp4"
                        else -> null
                    }
                } else null
            } else null
            if (format != null) {
                val wire = response.networkResponse?.request ?: response.request
                val mediaHeaders = requestHeaders(wire.headers.toMultimap().mapValues { it.value.joinToString(", ") })
                    .filterKeys { it != "range" && !it.startsWith("sec-") }.toMutableMap()
                if ("referer" !in mediaHeaders) mediaHeaders["referer"] = page
                capture(TvBoxPlayResult(url, mediaHeaders, format = format))
                return Page(url, emptyResponse())
            }
            if (response.code !in 200..299 && response.code !in 400..599) return Page(url, emptyResponse())
            val body = response.body?.let { PublicNetwork.readLimited(it.byteStream(), it.contentLength(), MAX_BYTES) } ?: ByteArray(0)
            val responseHeaders = response.headers.toMultimap().mapValues { it.value.joinToString(", ") }.toMutableMap()
            responseHeaders.keys.removeAll { it.lowercase(Locale.ROOT) in setOf("content-length", "transfer-encoding", "set-cookie") }
            if (mime == "text/html" || mime == "application/xhtml+xml") {
                val name = responseHeaders.keys.firstOrNull { it.equals("content-security-policy", true) } ?: "Content-Security-Policy"
                responseHeaders[name] = listOfNotNull(responseHeaders[name], WEB_PAGE_POLICY).joinToString(", ")
            }
            return Page(url, WebResourceResponse(mime, contentType?.charset()?.name() ?: "UTF-8", response.code,
                response.message.ifBlank { "HTTP" }, responseHeaders, ByteArrayInputStream(body)))
        }

        fun close() {
            closed.set(true)
            calls.keys.forEach { it.cancel() }
        }
    }

    private class PageCookies : CookieJar {
        private val stored = LinkedHashMap<Triple<String, String, String>, Cookie>()

        @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (cookie in cookies) {
                val key = Triple(cookie.domain, cookie.path, cookie.name)
                stored[key] = cookie
                if (stored.size > 128) stored.remove(stored.keys.first())
            }
        }

        @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            stored.values.removeAll { it.expiresAt <= now }
            return stored.values.filter { it.matches(url) }
        }
    }

    companion object {
        private const val MAX_BYTES = 2 * 1024 * 1024
        private const val MAX_REQUESTS = 48
        private const val WEB_PAGE_POLICY = "connect-src http: https:; worker-src 'none'; object-src 'none'; webrtc 'block'"
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val BLOCKED_HEADERS = setOf("accept-encoding", "host", "connection", "content-length", "transfer-encoding", "upgrade", "keep-alive", "te", "trailer")
        private val slots = Semaphore(2)
        private val publicClient = PublicNetwork.publicHttpClientBuilder()
            .connectTimeout(4, TimeUnit.SECONDS).build()

        private val PLAY_VIDEOS = """
            (function(){
              function scan(){ document.querySelectorAll('video').forEach(function(v){
                v.muted=true; v.preload='auto'; var p=v.play(); if(p&&p.catch) p.catch(function(){});
              }); }
              scan(); setTimeout(scan,500); setTimeout(scan,1500);
            })();
        """.trimIndent()

        private fun requestHeaders(headers: Map<String, String>): Map<String, String> = headers.entries.associate { (key, value) ->
            key.lowercase(Locale.ROOT) to value
        }.filter { (name, value) ->
            name !in BLOCKED_HEADERS && !name.startsWith("proxy-") && !name.startsWith("x-panda-") &&
                value.length <= 16384 && value.all { it in ' '..'~' }
        }

        private fun emptyResponse() = WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

        fun mediaFormat(url: String, mime: String? = null): String? {
            val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
            val type = mime.orEmpty().substringBefore(';').trim().lowercase()
            if (path.endsWith(".m3u8") || type in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl")) return "hls"
            if (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
                path.endsWith(".flv") || path.endsWith(".ts") ||
                type in setOf("video/mp4", "video/x-matroska", "video/webm", "video/x-flv", "video/mp2t")) return "mp4"
            return null
        }

        fun normalize(url: String): String = url.removePrefix("Ksvideo-").removePrefix("webview://")
    }
}
