package io.mozia.sdk

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The Pusher-protocol-7 client against a fake Reverb (D2). Each step is checked against
 * what Core expects: RealtimeController (subscribe/heartbeat/unsubscribe, X-Connection-Id),
 * BroadcastAuthController (socket_id + channel_name, same connection id) and the event
 * payloads of BroadcastRealtimeEventJob.
 *
 * Baseline defect (probe p13): realtime was REST registration only -- no socket, no
 * `X-Connection-Id`, no channel authorization -- so a subscription could never receive an
 * event.
 */
class RealtimeTest {

    private lateinit var reverb: FakeReverb

    @Before
    fun start() {
        reverb = FakeReverb()
    }

    @After
    fun stop() {
        reverb.close()
    }

    private class Recorder : LiveQueryListener {
        val ready = LinkedBlockingQueue<Unit>()
        val events = LinkedBlockingQueue<LiveQueryEvent>()
        val errors = LinkedBlockingQueue<MoziaError>()
        override fun onReady() { ready.add(Unit) }
        override fun onEvent(event: LiveQueryEvent) { events.add(event) }
        override fun onError(error: MoziaError) { errors.add(error) }

        fun event(): LiveQueryEvent = events.poll(5, TimeUnit.SECONDS) ?: error("no event")
        fun error(): MoziaError = errors.poll(5, TimeUnit.SECONDS) ?: error("no error reported")
        fun awaitReady() = ready.poll(5, TimeUnit.SECONDS) ?: error("not ready")
    }

    private fun api(config: MoziaConfig = reverb.config()) = LiveQueryApi(config)

    private fun failure(block: suspend () -> Unit): MoziaError = runBlocking {
        try {
            block()
        } catch (e: MoziaError) {
            return@runBlocking e
        }
        fail("expected MoziaError")
        throw AssertionError()
    }

    private fun waitFor(what: String, seconds: Long = 5, predicate: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!predicate()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `the whole handshake follows the Core contract`() = runBlocking {
        val rec = Recorder()
        val sub = api().subscribe(7, "posts", where = mapOf("status" to "published"), order = "-created_at", listener = rec)
        rec.awaitReady()
        val socket = reverb.sockets.single()

        // 1. the socket: /app/{key}?protocol=7
        val upgrade = reverb.server.takeRequest()
        assertTrue(upgrade.path, upgrade.path!!.startsWith("/app/rk?protocol=7"))

        // 2. REST subscribe carries the socket_id as X-Connection-Id
        val subscribe = reverb.nextRest("/realtime/subscribe")
        assertEquals("/api/apps/7/realtime/subscribe", subscribe.path)
        assertEquals(socket.socketId, subscribe.getHeader("X-Connection-Id"))
        assertEquals("client-key", subscribe.getHeader("X-Mozia-App-Key"))
        assertEquals("session-token", subscribe.getHeader("X-Mozia-Session-Token"))
        assertEquals(
            JsonParser.parseString("""{"collection":"posts","where":{"status":"published"},"order":"-created_at"}"""),
            JsonParser.parseString(subscribe.body.readUtf8()),
        )

        // 3. channel authorization with the same connection id
        val auth = reverb.nextRest("/broadcasting/auth")
        assertEquals(socket.socketId, auth.getHeader("X-Connection-Id"))
        assertEquals("session-token", auth.getHeader("X-Mozia-Session-Token"))
        assertEquals(
            JsonParser.parseString("""{"socket_id":"${socket.socketId}","channel_name":"private-realtime.tok1"}"""),
            JsonParser.parseString(auth.body.readUtf8()),
        )

        // 4. pusher:subscribe with the signature
        val join = socket.nextFrame("pusher:subscribe").getAsJsonObject("data")
        assertEquals("private-realtime.tok1", join.get("channel").asString)
        assertEquals("rk:deadbeef", join.get("auth").asString)

        assertEquals(LiveQuerySubscription.State.READY, sub.state)
        assertEquals("sub-1", sub.subscriptionId)
        assertEquals(socket.socketId, sub.socketId)
        sub.unsubscribe()
    }

    @Test
    fun `record events decode, as a JSON string or an object, other channels and junk are ignored`() = runBlocking {
        val rec = Recorder()
        val sub = api().subscribe(1, "posts", listener = rec)
        val s = reverb.awaitSockets(1)
        waitFor("join") { s.joinedChannel != null }

        s.emit(
            "record.created",
            """{"subscription_id":"sub-1","type":"record.created","collection_id":3000000001,
               "record":{"id":3000000002,"data":{"title":"مرحبا","n":2},"created_at":"c","updated_at":"u"},"timestamp":"t"}""",
        )
        val created = rec.event()
        assertEquals(LiveQueryEventType.CREATED, created.type)
        assertEquals("sub-1", created.subscriptionId)
        assertEquals(3_000_000_001L, created.collectionId)
        assertEquals(3_000_000_002L, created.record.id)
        assertEquals("مرحبا", created.record.data?.get("title"))
        assertEquals(2L, created.record.data?.get("n"))
        assertEquals("t", created.timestamp)

        s.emit("record.updated", """{"type":"record.updated","collection_id":3,"record":{"id":5,"data":{}}}""", asString = false)
        assertEquals(LiveQueryEventType.UPDATED, rec.event().type)

        s.emit("record.created", """{"collection_id":3,"record":{"id":99}}""", channel = "private-realtime.someone-else")
        s.emit("record.created", "not json")
        s.emit("record.created", """{"collection_id":3}""")

        s.emit("record.deleted", """{"type":"record.deleted","collection_id":3,"record":{"id":6,"data":{"a":1}}}""")
        assertEquals(LiveQueryEventType.DELETED, rec.event().type)

        s.emit("record.removed", """{"type":"record.removed","collection_id":3,"record":{"id":7},"timestamp":"t"}""")
        val removed = rec.event()
        assertEquals(LiveQueryEventType.REMOVED, removed.type)
        assertEquals(7L, removed.record.id)
        assertNull(removed.record.data)

        assertNull("ignored frames produced events", rec.events.poll(200, TimeUnit.MILLISECONDS))
        assertTrue(rec.errors.isEmpty())
        sub.unsubscribe()
    }

    @Test
    fun `a throwing listener does not end the subscription`() = runBlocking {
        val seen = LinkedBlockingQueue<Long>()
        val sub = api().subscribe(1, "posts", listener = object : LiveQueryListener {
            override fun onEvent(event: LiveQueryEvent) {
                seen.add(event.record.id)
                throw IllegalStateException("caller bug")
            }
        })
        val s = reverb.awaitSockets(1)
        waitFor("join") { s.joinedChannel != null }
        s.emit("record.created", """{"collection_id":1,"record":{"id":1}}""")
        s.emit("record.created", """{"collection_id":1,"record":{"id":2}}""")
        assertEquals(1L, seen.poll(5, TimeUnit.SECONDS))
        assertEquals(2L, seen.poll(5, TimeUnit.SECONDS))
        assertEquals(LiveQuerySubscription.State.READY, sub.state)
        sub.unsubscribe()
    }

    @Test
    fun `heartbeats carry the connection id`() = runBlocking {
        val sub = api(reverb.config(heartbeatMillis = 100)).subscribe(1, "posts")
        val hb1 = reverb.nextRest("/realtime/heartbeat")
        val hb2 = reverb.nextRest("/realtime/heartbeat")
        assertEquals(sub.socketId, hb1.getHeader("X-Connection-Id"))
        assertEquals(sub.socketId, hb2.getHeader("X-Connection-Id"))
        assertEquals("session-token", hb1.getHeader("X-Mozia-Session-Token"))
        sub.unsubscribe()
    }

    @Test
    fun `server pings are answered, and an idle client pings and accepts the pong`() = runBlocking {
        reverb.activityTimeoutSeconds = 120
        val sub = api(reverb.config(activityMillis = 150, pongMillis = 2_000)).subscribe(1, "posts")
        val s = reverb.sockets.single()
        s.ws.send("""{"event":"pusher:ping","data":"{}"}""")
        s.nextFrame("pusher:pong")
        s.nextFrame("pusher:ping")
        s.nextFrame("pusher:ping") // answered, so the connection stays and pings again
        assertEquals(1, reverb.sockets.size)
        assertEquals(LiveQuerySubscription.State.READY, sub.state)
        sub.unsubscribe()
    }

    @Test
    fun `a missing pong means a lost connection, and a reconnect`() = runBlocking {
        reverb.answerPings = false
        val rec = Recorder()
        val sub = api(reverb.config(activityMillis = 100, pongMillis = 150)).subscribe(1, "posts", listener = rec)
        rec.awaitReady()
        assertEquals(MoziaError.REALTIME_TRANSPORT_UNAVAILABLE, rec.error().code)
        reverb.awaitSockets(2)
        rec.awaitReady()
        sub.unsubscribe()
    }

    @Test
    fun `a dropped socket reconnects with backoff and re-subscribes under the new socket id`() = runBlocking {
        val rec = Recorder()
        val sub = api().subscribe(1, "posts", listener = rec)
        rec.awaitReady()
        val first = reverb.sockets.single()
        reverb.nextRest("/realtime/subscribe")
        reverb.nextRest("/broadcasting/auth")

        first.ws.close(4200, "going away") // the server ends the connection; Pusher 4200 = reconnect

        val lost = rec.error()
        assertEquals(MoziaError.REALTIME_TRANSPORT_UNAVAILABLE, lost.code)
        assertEquals(0, lost.status)
        val second = reverb.awaitSockets(2)
        rec.awaitReady()
        assertTrue(first.socketId != second.socketId)

        // The stale registration is dropped, then the new one is bound to the new socket.
        val dropOld = reverb.nextRest("/realtime/unsubscribe")
        assertEquals(JsonParser.parseString("""{"collection":"posts","subscription_id":"sub-1"}"""), JsonParser.parseString(dropOld.body.readUtf8()))
        val again = reverb.nextRest("/realtime/subscribe")
        assertEquals(second.socketId, again.getHeader("X-Connection-Id"))
        assertEquals(second.socketId, reverb.nextRest("/broadcasting/auth").getHeader("X-Connection-Id"))
        assertEquals("sub-2", sub.subscriptionId)
        assertEquals(second.socketId, sub.socketId)

        waitFor("join") { second.joinedChannel != null }
        second.emit("record.created", """{"collection_id":1,"record":{"id":11}}""")
        assertEquals(11L, rec.event().record.id)
        assertEquals("one outage, one error", 0, rec.errors.size)
        sub.unsubscribe()
    }

    @Test
    fun `heartbeat active false re-subscribes, heartbeat 401 ends the subscription`() = runBlocking {
        val rec = Recorder()
        val sub = api(reverb.config(heartbeatMillis = 100)).subscribe(1, "posts", listener = rec)
        rec.awaitReady()
        reverb.heartbeatActive = false
        assertEquals(MoziaError.REALTIME_SUBSCRIPTION_EXPIRED, rec.error().code)
        reverb.heartbeatActive = true
        reverb.awaitSockets(2)
        rec.awaitReady()
        assertEquals(LiveQuerySubscription.State.READY, sub.state)

        reverb.heartbeatStatus = 401
        val fatal = rec.error()
        assertEquals(401, fatal.status)
        assertEquals(MoziaError.UNAUTHENTICATED, fatal.code)
        waitFor("closed") { sub.state == LiveQuerySubscription.State.CLOSED }
        sub.unsubscribe()
    }

    @Test
    fun `403 from broadcasting auth is a typed FORBIDDEN, and nothing is left open`() {
        reverb.authResponse = { reverb.json(403, """{"success":false,"message":"Realtime channel access denied.","code":"FORBIDDEN"}""") }
        val e = failure { api().subscribe(1, "posts") }
        assertEquals(403, e.status)
        assertEquals(MoziaError.FORBIDDEN, e.code)
        assertEquals("Realtime channel access denied.", e.message)
        assertTrue("socket closed", reverb.sockets.single().closing.await(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals("no reconnect after a refusal", 1, reverb.sockets.size)
    }

    @Test
    fun `503 REALTIME_UNAVAILABLE is typed and closes the socket`() {
        reverb.subscribeResponse = {
            reverb.json(503, """{"success":false,"message":"Realtime is not available on this deployment.","code":"REALTIME_UNAVAILABLE"}""")
        }
        val e = failure { api().subscribe(1, "posts") }
        assertEquals(503, e.status)
        assertEquals(MoziaError.REALTIME_UNAVAILABLE, e.code)
        assertTrue(reverb.sockets.single().closing.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a collection the caller may not read is NOT_FOUND`() {
        reverb.subscribeResponse = { reverb.json(404, """{"success":false,"message":"Collection 'secret' not found.","code":"NOT_FOUND"}""") }
        val e = failure { api().subscribe(1, "secret") }
        assertEquals(404, e.status)
        assertEquals(MoziaError.NOT_FOUND, e.code)
    }

    @Test
    fun `pusher subscription_error is FORBIDDEN`() {
        reverb.joinWith = { ch -> """{"event":"pusher:subscription_error","channel":"$ch","data":"{\"type\":\"AuthError\",\"status\":403}"}""" }
        val e = failure { api().subscribe(1, "posts") }
        assertEquals(MoziaError.FORBIDDEN, e.code)
    }

    @Test
    fun `a refused app key at connect time is not retried`() {
        reverb.onConnectFrame = """{"event":"pusher:error","data":"{\"code\":4001,\"message\":\"Application does not exist\"}"}"""
        val e = failure { api().subscribe(1, "posts") }
        assertEquals(MoziaError.REALTIME_TRANSPORT_UNAVAILABLE, e.code)
        assertTrue(e.message, e.message!!.contains("4001"))
        assertEquals(0, reverb.rest.size)
    }

    @Test
    fun `nothing listening on the socket port is REALTIME_TRANSPORT_UNAVAILABLE`() {
        val port = ServerSocket(0).use { it.localPort }
        val cfg = reverb.config().let { it.copy(realtime = it.realtime!!.copy(port = port)) }
        val e = failure { api(cfg).subscribe(1, "posts") }
        assertEquals(0, e.status)
        assertEquals(MoziaError.REALTIME_TRANSPORT_UNAVAILABLE, e.code)
        assertEquals(0, reverb.rest.size)
    }

    @Test
    fun `without RealtimeConfig nothing is sent`() {
        val e = failure { LiveQueryApi(MoziaConfig(reverb.server.url("/").toString(), "k")).subscribe(1, "posts") }
        assertEquals(MoziaError.REALTIME_NOT_CONFIGURED, e.code)
        assertEquals(0, reverb.server.requestCount)
    }

    @Test
    fun `unsubscribe leaves the channel, closes the socket, unregisters, and leaks no thread`() = runBlocking {
        val sub = api(reverb.config(heartbeatMillis = 100)).subscribe(1, "posts")
        val s = reverb.sockets.single()
        // OkHttp names the thread running a WebSocket's reader loop after the socket's URL.
        val prefix = "OkHttp http://${reverb.server.hostName}:${reverb.server.port}"
        val socketThreads = { Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith(prefix) } }
        assertEquals("the reader thread is visible while connected", 1, socketThreads())
        sub()
        val leave = s.nextFrame("pusher:unsubscribe")
        assertEquals("private-realtime.tok1", leave.getAsJsonObject("data").get("channel").asString)
        assertTrue("close handshake", s.closing.await(5, TimeUnit.SECONDS))
        val unsub = reverb.nextRest("/realtime/unsubscribe")
        assertEquals(JsonParser.parseString("""{"collection":"posts","subscription_id":"sub-1"}"""), JsonParser.parseString(unsub.body.readUtf8()))
        assertEquals(LiveQuerySubscription.State.CLOSED, sub.state)

        // No more heartbeats once closed.
        Thread.sleep(300)
        assertFalse(reverb.rest.any { it.path!!.endsWith("/realtime/heartbeat") })
        waitFor("reader thread to finish") { socketThreads() == 0 }

        sub.unsubscribe() // idempotent
        assertNull(reverb.rest.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `cancel closes the socket without a request`() = runBlocking {
        val sub = api().subscribe(1, "posts")
        val s = reverb.sockets.single()
        reverb.rest.clear()
        sub.cancel()
        assertTrue(s.closing.await(5, TimeUnit.SECONDS))
        assertEquals(LiveQuerySubscription.State.CLOSED, sub.state)
        assertNull(reverb.rest.poll(300, TimeUnit.MILLISECONDS))
    }
}
