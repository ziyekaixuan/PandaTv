package app.panda.tv.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Shared by TV and the Android WebView shell. Use Android's system mDNS responder. */
class LanHistory(context: Context, private val exchange: (String?) -> String) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val name = "Panda-" + ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val type = "_panda-watch._tcp."
    private val busy = AtomicBoolean()
    @Volatile private var session: Session? = null

    data class Result(val synced: Int, val failed: Int)

    @Synchronized fun start() {
        if (session != null) return
        val next = Session()
        session = next
        try { next.start() } catch (error: Exception) {
            stop()
            throw error
        }
    }

    @Synchronized fun stop() {
        val old = session ?: return
        session = null
        old.close()
    }

    fun sync(): Result {
        check(busy.compareAndSet(false, true))
        try {
            val current = checkNotNull(session)
            val peers = current.discover()
            val first = current.sync(peers)
            // Fan the merged state back out when several responders have contributed.
            val done = if (first.size > 1) current.sync(first) else first
            check(session === current)
            return Result(done.size, peers.size - done.size)
        } finally { busy.set(false) }
    }

    private fun onLink(ip: Inet4Address): Boolean {
        if (!ip.isSiteLocalAddress) return false
        return NetworkInterface.getNetworkInterfaces().toList().any { network ->
            network.isUp && !network.isLoopback && !network.isPointToPoint && network.interfaceAddresses.any { link ->
                val address = link.address
                val bits = link.networkPrefixLength.toInt()
                address is Inet4Address && address.isSiteLocalAddress && bits in 1..32 &&
                    (0..3).all { i ->
                        val shift = (8 * (i + 1) - bits).coerceIn(0, 8)
                        ((address.address[i].toInt() xor ip.address[i].toInt()) and 255) shr shift == 0
                    }
            }
        }
    }

    private inner class Session {
        private val server = ServerSocket(0, 8)
        private val sockets = ConcurrentHashMap<Socket, Boolean>()
        private val workers = Executors.newCachedThreadPool()
        private val timers = Executors.newSingleThreadScheduledExecutor()
        private val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                if (session !== this@Session) runCatching { nsd.unregisterService(this) }
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                synchronized(this@LanHistory) { if (session === this@Session) stop() }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }

        fun start() {
            nsd.registerService(NsdServiceInfo().apply {
                serviceName = name
                serviceType = type
                port = server.localPort
            }, NsdManager.PROTOCOL_DNS_SD, registration)
            workers.execute {
                while (session === this) {
                    val socket = try { server.accept() } catch (_: Exception) { break }
                    try {
                        val remote = socket.inetAddress as? Inet4Address
                        if (sockets.size >= 8 || remote == null || !onLink(remote)) socket.close()
                        else {
                            sockets[socket] = true
                            workers.execute { transfer(socket, null) }
                        }
                    } catch (_: Exception) {
                        sockets.remove(socket)
                        runCatching { socket.close() }
                    }
                }
            }
        }

        fun close() {
            runCatching { nsd.unregisterService(registration) }
            runCatching { server.close() }
            for (socket in sockets.keys) runCatching { socket.close() }
            workers.shutdownNow()
            timers.shutdownNow()
        }

        private fun transfer(socket: Socket, peer: InetSocketAddress?): Boolean {
            sockets[socket] = true
            try {
                check(session === this)
                val timeout = timers.schedule({ runCatching { socket.close() } }, 12, TimeUnit.SECONDS)
                try {
                    socket.soTimeout = 12000
                    if (peer != null) socket.connect(peer, 2500)
                    HistoryChannel.exchange(socket, peer != null) { raw ->
                        check(session === this && !socket.isClosed)
                        exchange(raw)
                    }
                    return true
                } finally { timeout.cancel(false) }
            } catch (_: Exception) { return false }
            finally {
                sockets.remove(socket)
                runCatching { socket.close() }
            }
        }

        fun sync(peers: List<InetSocketAddress>): List<InetSocketAddress> {
            val results = workers.invokeAll(peers.map { peer -> Callable { transfer(Socket(), peer) } }, 13, TimeUnit.SECONDS)
            return peers.filterIndexed { i, _ -> runCatching { results[i].get() }.getOrDefault(false) }
        }

        // Pre-34 Android supports a single concurrent resolve per NSD client.
        @Suppress("DEPRECATION")
        private fun resolve(info: NsdServiceInfo, millis: Long): InetSocketAddress? {
            val done = CountDownLatch(1)
            val result = AtomicReference<InetSocketAddress>()
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, code: Int) = done.countDown()
                override fun onServiceResolved(service: NsdServiceInfo) {
                    val ip = service.host as? Inet4Address
                    if (ip != null && service.port in 1024..65535) result.set(InetSocketAddress(ip, service.port))
                    done.countDown()
                }
            })
            done.await(millis, TimeUnit.MILLISECONDS)
            return result.get()?.takeIf { onLink(it.address as Inet4Address) }
        }

        fun discover(): List<InetSocketAddress> {
            val queue = ArrayBlockingQueue<NsdServiceInfo>(24)
            val failed = AtomicBoolean()
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) = Unit
                override fun onDiscoveryStopped(type: String) = Unit
                override fun onStartDiscoveryFailed(type: String, code: Int) = failed.set(true)
                override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
                override fun onServiceLost(info: NsdServiceInfo) = Unit
                override fun onServiceFound(info: NsdServiceInfo) {
                    if (info.serviceName != name && info.serviceName.matches(Regex("Panda-[0-9a-f]{16}"))) queue.offer(info)
                }
            }
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            try {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3800)
                val found = linkedMapOf<String, InetSocketAddress>()
                while (session === this && !failed.get() && found.size < 12) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) break
                    val info = queue.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                    if (info.serviceName !in found) resolve(info, 1500)?.let { found[info.serviceName] = it }
                }
                check(!failed.get())
                return found.values.distinct()
            } finally { runCatching { nsd.stopServiceDiscovery(listener) } }
        }
    }
}
