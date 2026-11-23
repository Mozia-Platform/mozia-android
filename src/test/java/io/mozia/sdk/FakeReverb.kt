package io.mozia.sdk

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stand-in for Core's realtime routes and its Reverb server on one MockWebServer:
 * `GET /app/{key}` upgrades to a Pusher-protocol WebSocket, and the REST routes answer like
 * RealtimeController / BroadcastAuthController. Every behaviour a test needs to vary is a
 * mutable property.
 */
class FakeReverb : AutoCloseable {
    val server = MockWebServer()

    /** One per WebSocket the client opened, in order. */
    val sockets = CopyOnWriteArrayList<ServerSocket>()
    val rest = LinkedBlockingQueue<RecordedRequest>()
    private val socketCounter = AtomicInteger()
    private val subscriptionCounter = AtomicInteger()

    var subscribeResponse: ((RecordedRequest) -> MockResponse)? = null
    var authResponse: ((RecordedRequest) -> MockResponse)? = null
    var heartbeatActive = true
    var heartbeatStatus = 200
    var answerPings = true
    var activityTimeoutSeconds = 30
    var refuseUpgrade: MockResponse? = null
    var onConnectFrame: String? = null
    var joinWith: (String) -> String = { ch -> """{"event":"pusher_internal:subscription_succeeded","channel":"$ch","data":"{}"}""" }

    inner class ServerSocket(val socketId: String) : WebSocketListener() {
        lateinit var ws: WebSocket
        val frames = LinkedBlockingQueue<JsonObject>()
        val closing = java.util.concurrent.CountDownLatch(1)
        @Volatile var joinedChannel: String? = null

        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket
            webSocket.send(
                onConnectFrame ?: """{"event":"pusher:connection_established","data":"{\"socket_id\":\"$socketId\",\"activity_timeout\":$activityTimeoutSeconds}"}""",
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = JsonParser.parseString(text).asJsonObject
            frames.add(msg)
            when (msg.get("event").asString) {
                "pusher:subscribe" -> {
                    val ch = msg.getAsJsonObject("data").get("channel").asString
                    joinedChannel = ch
                    webSocket.send(joinWith(ch))
                }
                "pusher:ping" -> if (answerPings) webSocket.send("""{"event":"pusher:pong","data":"{}"}""")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            closing.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            closing.countDown()
        }

        /** Next frame the client sent with [event], skipping others. */
        fun nextFrame(event: String, seconds: Long = 5): JsonObject {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (true) {
                val left = end - System.nanoTime()
                val f = frames.poll(left.coerceAtLeast(0), TimeUnit.NANOSECONDS) ?: error("no $event frame")
                if (f.get("event").asString == event) return f
            }
        }

        /** Sends a record event on the joined channel; `data` is a JSON string, as Reverb sends it. */
        fun emit(event: String, payload: String, asString: Boolean = true, channel: String? = joinedChannel) {
            val data = if (asString) com.google.gson.JsonPrimitive(payload).toString() else payload
            ws.send("""{"event":"$event","channel":"$channel","data":$data}""")
        }
    }

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path?.substringBefore('?') ?: ""
                if (path.startsWith("/app/")) {
                    refuseUpgrade?.let { return it }
                    val s = ServerSocket("${socketCounter.incrementAndGet()}00.${4200 + socketCounter.get()}")
                    sockets.add(s)
                    return MockResponse().withWebSocketUpgrade(s)
                }
                rest.add(request)
                return when {
                    path.endsWith("/realtime/subscribe") -> subscribeResponse?.invoke(request) ?: json(
                        201,
                        """{"success":true,"data":{"subscription_id":"sub-${subscriptionCounter.incrementAndGet()}",
                           "channel":"private-realtime.tok${subscriptionCounter.get()}","collection":"posts"}}""",
                    )
                    path.endsWith("/broadcasting/auth") -> authResponse?.invoke(request) ?: json(200, """{"auth":"rk:deadbeef"}""")
                    path.endsWith("/realtime/heartbeat") -> if (heartbeatStatus == 200) {
                        json(200, """{"success":true,"data":{"message":"Heartbeat received.","active":$heartbeatActive}}""")
                    } else {
                        json(heartbeatStatus, """{"success":false,"message":"Unauthenticated.","code":"UNAUTHENTICATED"}""")
                    }
                    path.endsWith("/realtime/unsubscribe") -> json(200, """{"success":true,"data":{"message":"Unsubscribed successfully."}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    fun json(code: Int, body: String) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json").setBody(body)

    fun config(
        heartbeatMillis: Long = 60_000,
        activityMillis: Long = 120_000,
        pongMillis: Long = 30_000,
        session: String? = "session-token",
    ) = MoziaConfig(
        serverURL = server.url("/").toString(),
        appKey = "client-key",
        sessionToken = session,
        realtime = RealtimeConfig(
            key = "rk",
            host = server.hostName,
            port = server.port,
            useTLS = false,
            heartbeatIntervalMillis = heartbeatMillis,
            connectTimeoutMillis = 3_000,
            activityTimeoutMillis = activityMillis,
            pongTimeoutMillis = pongMillis,
            reconnectBaseDelayMillis = 50,
            reconnectMaxDelayMillis = 200,
        ),
    )

    /** Next REST request whose path ends with [suffix], skipping others. */
    fun nextRest(suffix: String, seconds: Long = 5): RecordedRequest {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val left = end - System.nanoTime()
            val r = rest.poll(left.coerceAtLeast(0), TimeUnit.NANOSECONDS) ?: error("no request ending in $suffix")
            if (r.path!!.substringBefore('?').endsWith(suffix)) return r
        }
    }

    fun awaitSockets(n: Int, seconds: Long = 5): ServerSocket {
        val end = System.currentTimeMillis() + seconds * 1000
        while (sockets.size < n) {
            check(System.currentTimeMillis() < end) { "expected $n sockets, have ${sockets.size}" }
            Thread.sleep(10)
        }
        return sockets[n - 1]
    }

    override fun close() {
        server.shutdown()
    }
}
