package io.github.fredjunior54.localbell.network

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONObject

/** Owns a single authenticated session. It never dials or carries events across connections. */
internal class SessionDelivery(
    private val peer: SessionPeer,
    private val connection: Closeable,
    private val idleMs: Long = 1_000L,
    private val pongTimeoutMs: Long = 3_000L,
    private val onHeartbeat: (Heartbeat) -> Unit = {},
    private val onOutcome: (Kind, Boolean) -> Unit,
) : Closeable {
    enum class Kind {
        AUTOMATIC,
        TEST,
        DISMISS,
    }

    private data class Event(val kind: Kind, val key: String, val payload: JSONObject?)

    data class Heartbeat(val count: Long, val rttMs: Long)

    private class Pending(val deliveryId: Long? = null) {
        val reply = CompletableDeferred<Boolean>()
        var pongAtNanos = 0L
            private set

        fun complete(frame: JSONObject): Boolean =
            if (deliveryId == null) {
                if (frame.optString("type") != "pong" || reply.isCompleted) false
                else {
                    pongAtNanos = System.nanoTime()
                    reply.complete(true)
                }
            } else {
                frame.optString("type") == "ack" &&
                    frame.getLong("id") == deliveryId &&
                    reply.complete(frame.getBoolean("accepted"))
            }
    }

    private val queue = Channel<Event>(CAPACITY)
    private val pending = AtomicReference<Pending?>()

    fun offer(kind: Kind, key: String, payload: JSONObject? = null): Boolean {
        if (
            payload != null &&
                payload.toString().encodeToByteArray().size >
                    SessionFrame.MAX_PAYLOAD - FRAME_OVERHEAD
        )
            return false
        return queue.trySend(Event(kind, key, payload)).isSuccess
    }

    suspend fun run(): Unit = coroutineScope {
        val writer =
            launch(Dispatchers.IO) {
                try {
                    sendEvents()
                } finally {
                    close()
                }
            }
        try {
            while (true) {
                val frame = peer.read() ?: break
                if (pending.get()?.complete(frame) != true) {
                    throw IOException("Unexpected session response")
                }
            }
        } finally {
            close()
            writer.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun sendEvents() {
        var next = 0L
        val delivered = mutableSetOf<String>()
        var latest: Heartbeat? = null
        while (true) {
            val queued = select {
                queue.onReceiveCatching { it }
                onTimeout(idleMs) { null }
            }
            if (queued == null) {
                latest = probe(latest)
            } else {
                val event = queued.getOrNull() ?: break
                if (event.kind != Kind.DISMISS || event.key in delivered) {
                    sendEvent(event, ++next, delivered)
                }
            }
        }
    }

    private suspend fun sendEvent(event: Event, id: Long, delivered: MutableSet<String>) {
        val accepted =
            exchange(Pending(id), ACK_TIMEOUT_MS) {
                if (event.kind == Kind.DISMISS) {
                    peer.send("dismiss", "id" to id, "key" to event.key)
                } else {
                    peer.send("notification", "id" to id, "payload" to checkNotNull(event.payload))
                }
            }
        if (accepted && event.kind == Kind.AUTOMATIC) {
            if (delivered.size >= MAX_TRACKED && event.key !in delivered) delivered.clear()
            delivered.add(event.key)
        }
        if (accepted && event.kind == Kind.DISMISS) delivered.remove(event.key)
        onOutcome(event.kind, accepted)
    }

    private suspend fun probe(previous: Heartbeat?): Heartbeat {
        var started = 0L
        val response = Pending()
        exchange(response, pongTimeoutMs) {
            started = System.nanoTime()
            if (previous == null) {
                peer.send("ping")
            } else {
                val sample = JSONObject().put("count", previous.count).put("rtt_ms", previous.rttMs)
                peer.send("ping", "last_check" to sample)
            }
        }
        val elapsedMs = (response.pongAtNanos - started) / 1_000_000L
        previous?.let(onHeartbeat)
        return Heartbeat((previous?.count ?: 0) + 1, elapsedMs)
    }

    private suspend fun exchange(
        response: Pending,
        timeoutMs: Long,
        send: () -> Unit,
    ): Boolean = coroutineScope {
        pending.set(response)
        val timeout =
            launch(Dispatchers.Default) {
                delay(timeoutMs)
                close()
                response.reply.cancel()
            }
        try {
            send()
            response.reply.await()
        } finally {
            pending.set(null)
            timeout.cancel()
        }
    }

    override fun close() {
        queue.cancel()
        runCatching { connection.close() }
    }

    companion object {
        internal const val CAPACITY = 16
        private const val FRAME_OVERHEAD = 80
        private const val MAX_TRACKED = 4096
        private const val ACK_TIMEOUT_MS = 8_000L
    }
}
