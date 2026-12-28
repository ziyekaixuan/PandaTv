package app.panda.mobile

import android.content.Context
import app.panda.tv.net.LanHistory
import com.google.gson.JsonObject
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Only the authenticated loopback route can read and complete pending exchanges. */
internal class MobileHistorySync(context: Context, private val notifyWeb: (String) -> Unit) {
    private class Pending(val data: String?, val reply: CompletableFuture<String> = CompletableFuture())
    private val pending = ConcurrentHashMap<String, Pending>()
    private val lan = LanHistory(context) { data ->
        val id = UUID.randomUUID().toString()
        val request = Pending(data)
        pending[id] = request
        try {
            notifyWeb(id)
            request.reply.get(8, TimeUnit.SECONDS)
        } finally { pending.remove(id) }
    }

    fun stop() {
        lan.stop()
        for (request in pending.values) request.reply.cancel(false)
        pending.clear()
    }

    fun request(input: JsonObject): JsonObject = JsonObject().apply {
        when (input.get("action").asString) {
            "start" -> lan.start()
            "stop" -> stop()
            "sync" -> {
                val result = lan.sync()
                addProperty("synced", result.synced)
                addProperty("failed", result.failed)
            }
            "read" -> checkNotNull(pending[input.get("id").asString]).data?.let { addProperty("data", it) }
            "reply" -> {
                val reply = checkNotNull(pending[input.get("id").asString]).reply
                val data = input.get("data")?.asString
                if (data == null) reply.cancel(false) else reply.complete(data)
            }
            else -> error("INVALID_INPUT")
        }
    }
}
