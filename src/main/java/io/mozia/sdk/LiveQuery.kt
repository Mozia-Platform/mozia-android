package io.mozia.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicBoolean

data class SubscribeResponse(
    val data: SubscribeData
) {
    data class SubscribeData(
        @SerializedName("subscription_id") val subscriptionId: String,
        val channel: String,
        val collection: String
    )
}

internal data class BroadcastAuthResponse(val auth: String?)

internal data class HeartbeatResponse(val data: HeartbeatData?) {
    data class HeartbeatData(val active: Boolean?)
}

/** The four record events Core broadcasts (`BroadcastRealtimeEventJob`). */
enum class LiveQueryEventType(val wireName: String) {
    /** A record was created, or an update made it match the subscription. */
    CREATED("record.created"),
    UPDATED("record.updated"),
    DELETED("record.deleted"),

    /** An update made a record stop matching (or become unreadable); only `id` is sent. */
    REMOVED("record.removed");

    companion object {
        fun fromWire(name: String): LiveQueryEventType? = entries.firstOrNull { it.wireName == name }
    }
}

/** The record snapshot in a realtime event. `record.removed` carries only [id]. */
data class LiveQueryRecord(
    val id: Long,
    val data: Map<String, Any?>? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
)

data class LiveQueryEvent(
    val type: LiveQueryEventType,
    val subscriptionId: String?,
    val collectionId: Long,
    val record: LiveQueryRecord,
    val timestamp: String?,
)

/**
 * Callbacks of a [LiveQuerySubscription]. They run on a background thread, one at a time
 * and in arrival order; switch to the main thread yourself before touching UI. An
 * exception thrown from a callback is caught and does not affect the subscription.
 */
interface LiveQueryListener {
    /** The channel is joined and events can arrive. Called again after every recovery. */
    fun onReady() {}

    fun onEvent(event: LiveQueryEvent) {}

    /**
     * A problem after [LiveQueryApi.subscribe] returned. When [LiveQuerySubscription.state]
     * is [LiveQuerySubscription.State.CLOSED] afterwards the error was permanent (refused
     * by the server: `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `REALTIME_UNAVAILABLE`,
     * ...) and the caller must subscribe again; otherwise the subscription is recovering
     * on its own (`REALTIME_TRANSPORT_UNAVAILABLE`, `REALTIME_SUBSCRIPTION_EXPIRED`) and
     * [onReady] follows once it has.
     */
    fun onError(error: MoziaError) {}
}

/**
 * Realtime record subscriptions over Mozia Core's Reverb server (Pusher protocol 7).
 *
 * Realtime is **Beta** in Mozia Core 1.0 and 1.1: delivery is best effort and at most once, and
 * events published while a connection is down are not replayed.
 *
 * Error codes, all on [MoziaError]:
 * - `REALTIME_NOT_CONFIGURED` (status 0): [MoziaConfig.realtime] is missing. No request.
 * - `REALTIME_UNAVAILABLE` (503): the deployment has no realtime transport.
 * - `FORBIDDEN` (403) / `UNAUTHENTICATED` (401) / `NOT_FOUND` (404): the subscription or
 *   channel was refused (e.g. a collection the caller may not read answers 404).
 * - `REALTIME_TRANSPORT_UNAVAILABLE` (status 0): the WebSocket could not be reached or
 *   dropped. Thrown by [subscribe] when the first connection fails; afterwards reported
 *   through [LiveQueryListener.onError] while reconnecting.
 * - `REALTIME_SUBSCRIPTION_EXPIRED` (status 0): the server let the subscription lapse
 *   (missed heartbeats, e.g. while the process was frozen); it is re-established.
 */
class LiveQueryApi(private val config: MoziaConfig) {

    /**
     * Subscribes to record changes in [collection] (by name) that match [where].
     *
     * The flow: open the WebSocket and receive the `socket_id`; register the subscription
     * with `POST /realtime/subscribe` carrying that `socket_id` as `X-Connection-Id`;
     * authorize the private channel with `POST /broadcasting/auth`; join it with
     * `pusher:subscribe`. Returns once the channel is joined, or throws [MoziaError].
     * The subscription then keeps itself alive (heartbeat every
     * [RealtimeConfig.heartbeatIntervalMillis], `pusher:ping`/`pong`) and reconnects with
     * exponential backoff, registering again on every new socket.
     *
     * Each subscription holds its own WebSocket. Call [LiveQuerySubscription.unsubscribe]
     * (or invoke the subscription) when done; [LiveQuerySubscription.cancel] is the
     * non-suspending variant for lifecycle callbacks.
     */
    suspend fun subscribe(
        appId: AppId,
        collection: String,
        where: Map<String, Any?>? = null,
        order: String? = null,
        listener: LiveQueryListener = object : LiveQueryListener {},
    ): LiveQuerySubscription {
        val realtime = config.realtime ?: throw MoziaError(
            "Realtime is not configured: pass RealtimeConfig(key, host, port, useTLS) as MoziaConfig.realtime.",
            0,
            MoziaError.REALTIME_NOT_CONFIGURED,
        )
        val subscription = LiveQuerySubscription(config, realtime, appId, collection, where, order, listener)
        subscription.start()
        return subscription
    }
}

/** A live subscription returned by [LiveQueryApi.subscribe]. */
class LiveQuerySubscription internal constructor(
    private val config: MoziaConfig,
    private val realtime: RealtimeConfig,
    private val appId: AppId,
    val collection: String,
    private val where: Map<String, Any?>?,
    private val order: String?,
    private val listener: LiveQueryListener,
    private val sockets: WebSocket.Factory = httpClient,
) {
    enum class State { CONNECTING, READY, RECONNECTING, CLOSED }

    @Volatile
    var state: State = State.CONNECTING
        private set

    /** The server's id for the current registration; changes after every reconnect. */
    @Volatile
    var subscriptionId: String? = null
        private set

    /** The Pusher `socket_id` of the current connection (also its `X-Connection-Id`). */
    @Volatile
    var socketId: String? = null
        private set

    @Volatile
    private var channel: String? = null

    @Volatile
    private var socket: Socket? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private val started = CompletableDeferred<Unit>()
    private val closing = AtomicBoolean(false)

    internal suspend fun start() {
        loop = scope.launch { run() }
        try {
            started.await()
        } catch (e: Throwable) {
            shutdown()
            throw e
        }
    }

    /**
     * Ends the subscription: leaves the channel, closes the WebSocket, stops the heartbeat
     * and unregisters it with `POST /realtime/unsubscribe`. Local cleanup always happens;
     * a failure of the final request is thrown (a `NOT_FOUND`, already expired, is not).
     */
    suspend fun unsubscribe() {
        if (!closing.compareAndSet(false, true)) return
        val sub = subscriptionId
        val connection = socketId
        channel?.let { socket?.send(pusherMessage("pusher:unsubscribe", JsonObject().apply { addProperty("channel", it) })) }
        shutdown()
        if (sub != null) {
            try {
                unregister(sub, connection)
            } catch (e: MoziaError) {
                if (e.status != 404) throw e
            }
        }
    }

    /** Same as [unsubscribe]: keeps `val stop = subscribe(...); stop()` working. */
    suspend operator fun invoke() = unsubscribe()

    /**
     * Closes the WebSocket and stops the heartbeat without the final request; the server
     * forgets the subscription once its heartbeat TTL (120 s) lapses. For places that
     * cannot suspend, such as `onDestroy`.
     */
    fun cancel() {
        closing.set(true)
        state = State.CLOSED
        socket?.close()
        scope.coroutineContext[Job]?.cancel()
    }

    private suspend fun shutdown() {
        state = State.CLOSED
        withContext(NonCancellable) {
            loop?.cancelAndJoin()
            socket?.let {
                it.close()
                it.awaitTerminated(CLOSE_GRACE_MILLIS)
            }
            scope.coroutineContext[Job]?.cancel()
        }
    }

    // --- connection loop -------------------------------------------------------------

    private class Fatal(val error: MoziaError) : Exception(error.message)

    private suspend fun run() {
        var failures = 0
        var outageReported = false
        while (!closing.get()) {
            val s = Socket()
            socket = s
            try {
                s.open()
                register(s)
                failures = 0
                outageReported = false
                state = State.READY
                started.complete(Unit)
                notify { onReady() }
                pump(s)
            } catch (e: CancellationException) {
                s.close()
                throw e
            } catch (f: Fatal) {
                s.close()
                state = State.CLOSED
                if (!started.isCompleted) started.completeExceptionally(f.error) else notify { onError(f.error) }
                return
            } catch (e: MoziaError) {
                s.close()
                if (!started.isCompleted) {
                    state = State.CLOSED
                    started.completeExceptionally(e)
                    return
                }
                if (!outageReported) {
                    outageReported = true
                    notify { onError(e) }
                }
            }
            s.close()
            if (closing.get()) break
            state = State.RECONNECTING
            delay(backoff(failures++))
        }
    }

    private fun backoff(failures: Int): Long {
        val factor = 1L shl failures.coerceAtMost(16)
        return (realtime.reconnectBaseDelayMillis * factor).coerceAtMost(realtime.reconnectMaxDelayMillis)
    }

    private inline fun notify(block: LiveQueryListener.() -> Unit) {
        try {
            listener.block()
        } catch (_: Exception) {
            // A failing callback must not take the subscription down with it.
        }
    }

    // --- REST side --------------------------------------------------------------------

    /** Registers on [s]'s socket_id, authorizes the channel and joins it. */
    private suspend fun register(s: Socket) {
        val previous = subscriptionId
        if (previous != null) {
            // The old registration is bound to the dead connection; drop it now rather
            // than leaving it to the server's TTL. Best effort.
            try {
                unregister(previous, socketId)
            } catch (_: MoziaError) {
            }
        }
        val connectionId = s.socketId
        socketId = connectionId
        val headers = mapOf("X-Connection-Id" to connectionId)
        val payload = buildMap<String, Any?> {
            put("collection", collection)
            where?.let { put("where", it) }
            order?.let { put("order", it) }
        }
        val res: SubscribeResponse = restFatalOnRefusal {
            request(config, appPath(appId, "/realtime/subscribe"), "POST", nullKeepingGson.toJson(payload), headers = headers)
        }
        subscriptionId = res.data.subscriptionId
        channel = res.data.channel
        val auth: BroadcastAuthResponse = restFatalOnRefusal {
            request(
                config,
                appPath(appId, "/broadcasting/auth"),
                "POST",
                gson.toJson(mapOf("socket_id" to connectionId, "channel_name" to res.data.channel)),
                headers = headers,
            )
        }
        val signature = auth.auth ?: throw MoziaError("Channel authorization returned no signature", 200, MoziaError.INVALID_RESPONSE)
        s.send(
            pusherMessage(
                "pusher:subscribe",
                JsonObject().apply {
                    addProperty("channel", res.data.channel)
                    addProperty("auth", signature)
                },
            ),
        )
        val joined = withTimeoutOrNull(realtime.connectTimeoutMillis) {
            while (true) {
                when (val signal = s.incoming.receive()) {
                    is Signal.Message -> {
                        val msg = signal.parsed ?: continue
                        when (msg.event) {
                            "pusher_internal:subscription_succeeded" -> if (msg.channel == res.data.channel) return@withTimeoutOrNull true
                            "pusher:subscription_error" -> throw Fatal(
                                MoziaError("Realtime channel authorization was refused.", 403, MoziaError.FORBIDDEN),
                            )
                            else -> handleControl(s, msg)
                        }
                    }
                    is Signal.Lost -> throw transportLost(signal.cause)
                    is Signal.HeartbeatEnded -> Unit
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        if (joined != true) throw transportLost(null, "Timed out joining the realtime channel")
    }

    /**
     * A refusal from Core (4xx other than 429, or 503) is permanent for this subscription:
     * retrying cannot change the answer. Transport failures, 429 and other 5xx are retried.
     */
    private suspend fun <T> restFatalOnRefusal(block: suspend () -> T): T = try {
        block()
    } catch (e: MoziaError) {
        val permanent = (e.status in 400..499 && e.status != 429) || e.status == 503
        if (permanent) throw Fatal(e) else throw e
    }

    private suspend fun unregister(sub: String, connectionId: String?) {
        request<Unit>(
            config,
            appPath(appId, "/realtime/unsubscribe"),
            "POST",
            gson.toJson(mapOf("collection" to collection, "subscription_id" to sub)),
            headers = connectionId?.let { mapOf("X-Connection-Id" to it) } ?: emptyMap(),
        )
    }

    /** `true` while the server still holds the connection; `false` once it expired it. */
    private suspend fun heartbeat(connectionId: String): Boolean {
        val res: HeartbeatResponse = request(
            config,
            appPath(appId, "/realtime/heartbeat"),
            "POST",
            "{}",
            headers = mapOf("X-Connection-Id" to connectionId),
        )
        return res.data?.active != false
    }

    // --- socket side ------------------------------------------------------------------

    /** Processes one joined connection until it is lost, expires or fails for good. */
    private suspend fun pump(s: Socket) = coroutineScope {
        val heartbeats = launch {
            while (true) {
                delay(realtime.heartbeatIntervalMillis)
                try {
                    if (!heartbeat(s.socketId)) {
                        s.incoming.trySend(Signal.HeartbeatEnded(null))
                        return@launch
                    }
                } catch (e: MoziaError) {
                    if (e.status == 401 || e.status == 403) {
                        s.incoming.trySend(Signal.HeartbeatEnded(e))
                        return@launch
                    }
                    // Anything else (network, 429, 5xx): the socket watchdog decides.
                }
            }
        }
        try {
            val idle = minOf(s.activityTimeoutMillis, realtime.activityTimeoutMillis)
            var awaitingPong = false
            while (true) {
                val signal = withTimeoutOrNull(if (awaitingPong) realtime.pongTimeoutMillis else idle) { s.incoming.receive() }
                if (signal == null) {
                    if (awaitingPong) throw transportLost(null, "No pong from the realtime server")
                    s.send(pusherMessage("pusher:ping", JsonObject()))
                    awaitingPong = true
                    continue
                }
                when (signal) {
                    is Signal.Lost -> throw transportLost(signal.cause)
                    is Signal.HeartbeatEnded -> {
                        signal.error?.let { throw Fatal(it) }
                        throw MoziaError(
                            "The server let the realtime subscription expire; re-subscribing.",
                            0,
                            REALTIME_SUBSCRIPTION_EXPIRED,
                        )
                    }
                    is Signal.Message -> {
                        awaitingPong = false
                        val msg = signal.parsed ?: continue
                        val type = LiveQueryEventType.fromWire(msg.event)
                        when {
                            type != null && msg.channel == channel -> decodeEvent(type, msg.data)?.let { ev -> notify { onEvent(ev) } }
                            msg.event == "pusher:subscription_error" -> throw Fatal(
                                MoziaError("Realtime channel authorization was refused.", 403, MoziaError.FORBIDDEN),
                            )
                            else -> handleControl(s, msg)
                        }
                    }
                }
            }
        } finally {
            heartbeats.cancel()
        }
    }

    /** Protocol messages that need an answer regardless of state. */
    private fun handleControl(s: Socket, msg: PusherMessage) {
        when (msg.event) {
            "pusher:ping" -> s.send(pusherMessage("pusher:pong", JsonObject()))
            "pusher:error" -> {
                val code = msg.errorCode()
                // Pusher protocol: 4000-4099 must not reconnect, 4100-4299 should.
                if (code != null && code in 4000..4099) {
                    throw Fatal(MoziaError("Realtime server refused the connection: ${msg.errorMessage()} ($code)", 0, REALTIME_TRANSPORT_UNAVAILABLE))
                }
                if (code != null && code in 4100..4299) throw transportLost(null, "Realtime server closed the connection ($code)")
            }
        }
    }

    private fun decodeEvent(type: LiveQueryEventType, data: JsonElement?): LiveQueryEvent? {
        // Reverb sends `data` as a JSON string; accept an object as well.
        val obj = try {
            when {
                data == null || data.isJsonNull -> null
                data.isJsonPrimitive -> JsonParser.parseString(data.asString).takeIf { it.isJsonObject }?.asJsonObject
                data.isJsonObject -> data.asJsonObject
                else -> null
            }
        } catch (_: JsonParseException) {
            null
        } ?: return null
        val record = obj.get("record")?.takeIf { it.isJsonObject } ?: return null
        return try {
            LiveQueryEvent(
                type = type,
                subscriptionId = obj.get("subscription_id")?.takeIf { it.isJsonPrimitive }?.asString,
                collectionId = obj.get("collection_id")?.takeIf { it.isJsonPrimitive }?.asLong ?: return null,
                record = gson.fromJson(record, LiveQueryRecord::class.java),
                timestamp = obj.get("timestamp")?.takeIf { it.isJsonPrimitive }?.asString,
            )
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun transportLost(cause: Throwable?, message: String = "The realtime connection was lost; reconnecting.") =
        MoziaError(message, 0, REALTIME_TRANSPORT_UNAVAILABLE, cause = cause)

    private sealed class Signal {
        class Message(val parsed: PusherMessage?) : Signal()
        class Lost(val cause: Throwable?) : Signal()
        class HeartbeatEnded(val error: MoziaError?) : Signal()
    }

    /** One WebSocket connection to Reverb, its messages delivered through [incoming]. */
    private inner class Socket {
        val incoming = Channel<Signal>(Channel.UNLIMITED)
        lateinit var socketId: String
        var activityTimeoutMillis: Long = 120_000
        private var ws: WebSocket? = null
        private val closed = AtomicBoolean(false)
        private val terminated = CompletableDeferred<Unit>()

        suspend fun open() {
            val scheme = if (realtime.useTLS) "wss" else "ws"
            val url = "$scheme://${realtime.host}:${realtime.port}/app/${encodePathSegment(realtime.key)}?protocol=7&client=mozia-android&flash=false"
            ws = sockets.newWebSocket(
                Request.Builder().url(url).build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        incoming.trySend(Signal.Message(PusherMessage.parse(text)))
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        incoming.trySend(Signal.Lost(null))
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        terminated.complete(Unit)
                        incoming.trySend(Signal.Lost(null))
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        terminated.complete(Unit)
                        incoming.trySend(Signal.Lost(t))
                    }
                },
            )
            val established = withTimeoutOrNull(realtime.connectTimeoutMillis) {
                while (true) {
                    when (val signal = incoming.receive()) {
                        is Signal.Lost -> throw transportLost(signal.cause, "Could not connect to the realtime server")
                        is Signal.HeartbeatEnded -> Unit
                        is Signal.Message -> {
                            val msg = signal.parsed ?: continue
                            if (msg.event == "pusher:connection_established") {
                                val data = msg.dataObject()
                                socketId = data?.get("socket_id")?.takeIf { it.isJsonPrimitive }?.asString
                                    ?: throw MoziaError("connection_established without socket_id", 0, MoziaError.INVALID_RESPONSE)
                                data.get("activity_timeout")?.takeIf { it.isJsonPrimitive }?.asLong?.let {
                                    if (it > 0) activityTimeoutMillis = it * 1000
                                }
                                return@withTimeoutOrNull true
                            }
                            handleControl(this@Socket, msg)
                        }
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
            if (established != true) throw transportLost(null, "Timed out connecting to the realtime server")
        }

        fun send(text: String) {
            ws?.send(text)
        }

        /** Starts the close handshake (code 1000). */
        fun close() {
            if (closed.compareAndSet(false, true)) {
                ws?.close(1000, null)
                incoming.close()
            }
        }

        /** Waits for the close handshake; a server that does not answer is cut off. */
        suspend fun awaitTerminated(graceMillis: Long) {
            if (withTimeoutOrNull(graceMillis) { terminated.await() } == null) ws?.cancel()
        }
    }

    private companion object {
        const val CLOSE_GRACE_MILLIS = 2_000L
        const val REALTIME_TRANSPORT_UNAVAILABLE = MoziaError.REALTIME_TRANSPORT_UNAVAILABLE
        const val REALTIME_SUBSCRIPTION_EXPIRED = MoziaError.REALTIME_SUBSCRIPTION_EXPIRED

        fun pusherMessage(event: String, data: JsonObject): String =
            gson.toJson(JsonObject().apply {
                addProperty("event", event)
                add("data", data)
            })
    }
}

/** A Pusher protocol frame: `{event, channel?, data?}`. */
internal class PusherMessage(val event: String, val channel: String?, val data: JsonElement?) {
    fun dataObject(): JsonObject? = try {
        when {
            data == null || data.isJsonNull -> null
            data.isJsonObject -> data.asJsonObject
            data.isJsonPrimitive -> JsonParser.parseString(data.asString).takeIf { it.isJsonObject }?.asJsonObject
            else -> null
        }
    } catch (_: JsonParseException) {
        null
    }

    fun errorCode(): Int? = dataObject()?.get("code")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt

    fun errorMessage(): String? = dataObject()?.get("message")?.takeIf { it.isJsonPrimitive }?.asString

    companion object {
        fun parse(text: String): PusherMessage? = try {
            val o = JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
            val event = o?.get("event")?.takeIf { it.isJsonPrimitive }?.asString
            if (o == null || event == null) null
            else PusherMessage(event, o.get("channel")?.takeIf { it.isJsonPrimitive }?.asString, o.get("data"))
        } catch (_: JsonParseException) {
            null
        }
    }
}
