package io.mozia.sdk

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * The 17 Core 1.0.0 contract probes of the SDK-RELEASE-CLOSURE-BASELINE-01 audit
 * (`evidence/sdk-release-closure-baseline-01/mozia-android.md` §5/§7), reconstructed as
 * committed tests. Each probe states the Core behaviour it pins (Core 3fd73f4 file refs).
 *
 * At baseline (main 0f10acd + PR #4) p03, p06, p10, p11, p12, p13 and p17 fail and the
 * other ten pass; the evidence report keeps that run. Since then no assertion changed; the
 * harness gained the realtime settings in [probeConfig] (they did not exist at baseline) and
 * a close-handshake answer in the fake Reverb below.
 *
 * p12 changed meaning on purpose. The audit probe asserted that push/functions/
 * installations carried a server key; shared decision D1 says a client SDK must never send
 * one, so the probe now asserts the calls fail locally with CLIENT_UNSUPPORTED and that no
 * request leaves the device. It fails at baseline either way (the request was sent).
 */
class CoreContractProbeTest {

    private lateinit var server: MockWebServer
    private val socketId = "4821.9173"

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun client(session: String? = "probe-session") = Mozia(probeConfig(server, session))

    /** What PHP's `parse_str` (Laravel `$request->query()`) makes of the raw query string. */
    private fun phpQuery(request: RecordedRequest): Map<String, String> {
        val raw = request.path!!.substringAfter('?', "")
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').associate { pair ->
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }
    }

    private val record = """
        {"id": 7, "app_id": 1, "collection_id": 2, "data": {"title": "x"},
         "created_at": "2026-01-01T00:00:00.000000Z", "updated_at": "2026-01-01T00:00:00.000000Z"}
    """.trimIndent()

    // p01 -- Records delete answers 200 {success, message} (ApiResponse::deletedResponse).
    @Test
    fun p01_recordDeleteWith200JsonBodyCompletes() = runBlocking {
        server.enqueue(json("""{"success":true,"message":"Record deleted successfully."}"""))
        client().records.delete(1, 2, 7)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/api/apps/1/collections/2/records/7", req.path)
    }

    // p02 -- Files delete answers 200 {success, message} as well.
    @Test
    fun p02_fileDeleteWith200JsonBodyCompletes() = runBlocking {
        server.enqueue(json("""{"success":true,"message":"File deleted successfully."}"""))
        client().files.delete(1, 9)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/api/apps/1/files/9", req.path)
    }

    // p03 -- Core cursors are standard base64 (RecordQueryBuilder.php:356) and decoded
    // strictly; PHP turns a raw '+' into a space, which is a 422 invalid cursor.
    @Test
    fun p03_cursorSurvivesPhpQueryDecoding() = runBlocking {
        server.enqueue(json("""{"success":true,"data":[],"meta":{"limit":20,"skip":0}}"""))
        val cursor = "eyJ+a/b=="
        client().records.query(1, 2, QueryParams(cursor = cursor, cursorDirection = "before"))
        val q = phpQuery(server.takeRequest())
        assertEquals(cursor, q["cursor"])
        assertEquals("before", q["cursorDirection"])
    }

    // p04 -- RecordQueryParser.php:56-115 reads where (JSON), order, limit, skip,
    // cursorDirection and includeTotal under these exact names.
    @Test
    fun p04_queryParameterNamesAndWhereJson() = runBlocking {
        server.enqueue(json("""{"success":true,"data":[],"meta":{"limit":5,"skip":10}}"""))
        client().records.query(
            1, 2,
            QueryParams(where = mapOf("status" to "active"), order = "-created_at", limit = 5, skip = 10, includeTotal = false),
        )
        val q = phpQuery(server.takeRequest())
        assertEquals(JsonParser.parseString("""{"status":"active"}"""), JsonParser.parseString(q["where"]))
        assertEquals("-created_at", q["order"])
        assertEquals("5", q["limit"])
        assertEquals("10", q["skip"])
        assertEquals("false", q["includeTotal"])
    }

    // p05 -- every field hidden from the caller: PHP encodes the empty array as `[]`.
    @Test
    fun p05_emptyDataArrayDecodesToEmptyMap() = runBlocking {
        server.enqueue(json("""{"success":true,"data":{"id":7,"collection_id":2,"data":[],"created_at":"t","updated_at":"t"}}"""))
        val res = client().records.get(1, 2, 7)
        assertTrue(res.data.data.isEmpty())
    }

    // p06 -- RecordResource.php returns `acl` to the owner and `is_owner` to app users; a
    // client needs both to know whether it may change the ACL (RecordController.php:271).
    @Test
    fun p06_recordKeepsAclAndIsOwner() = runBlocking {
        server.enqueue(
            json(
                """{"success":true,"data":{"id":7,"app_id":1,"collection_id":2,"data":{"t":1},
                "acl":{"read":{"app_users":[3]},"write":{"app_users":[3]}},"is_owner":true,"created_by":3,
                "created_at":"t","updated_at":"t"}}""",
            ),
        )
        val res = client().records.get(1, 2, 7)
        val tree = gson.toJsonTree(res.data).asJsonObject
        assertTrue("acl dropped", tree.has("acl"))
        assertEquals(3, tree.getAsJsonObject("acl").getAsJsonObject("read").getAsJsonArray("app_users")[0].asInt)
        assertTrue("is_owner dropped", tree.has("is_owner") || tree.has("isOwner"))
    }

    // p07 -- ValidationException => 422 {message, code VALIDATION_ERROR, errors}.
    @Test
    fun p07_validationErrorEnvelope() = runBlocking {
        server.enqueue(
            json(
                """{"success":false,"message":"Validation failed.","code":"VALIDATION_ERROR","errors":{"data.title":["The title field is required."]}}""",
                422,
            ),
        )
        try {
            client().records.create(1, 2, mapOf("x" to 1))
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(422, e.status)
            assertEquals("VALIDATION_ERROR", e.code)
            assertEquals("Validation failed.", e.message)
            assertEquals(listOf("The title field is required."), e.errors?.get("data.title"))
        }
    }

    // p08 -- PostTooLargeException => 413 PAYLOAD_TOO_LARGE (bootstrap/app.php).
    @Test
    fun p08_payloadTooLargeJson() = runBlocking {
        server.enqueue(json("""{"success":false,"message":"Request body too large. Maximum upload: 50 MB.","code":"PAYLOAD_TOO_LARGE"}""", 413))
        try {
            client().files.uploadBytes(1, ByteArray(4), "a.bin")
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(413, e.status)
            assertEquals("PAYLOAD_TOO_LARGE", e.code)
        }
    }

    // p09 -- a proxy in front of Core can answer 413 with HTML; that must not crash.
    @Test
    fun p09_payloadTooLargeHtml() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(413).setHeader("Content-Type", "text/html")
                .setBody("<html><body><h1>413 Request Entity Too Large</h1></body></html>"),
        )
        try {
            client().files.uploadBytes(1, ByteArray(4), "a.bin")
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(413, e.status)
            assertNotNull(e.message)
        }
    }

    // p10 -- D3: a null message must never crash the error path.
    @Test
    fun p10_nullMessageIsStillAMoziaError() = runBlocking {
        server.enqueue(json("""{"success":false,"message":null,"code":"SERVER_ERROR"}""", 500))
        try {
            client().records.get(1, 2, 7)
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(500, e.status)
            assertEquals("SERVER_ERROR", e.code)
            assertNotNull(e.message)
        }
    }

    // p11 -- a refused download carries Core's envelope code (404 NOT_FOUND / 403 FORBIDDEN).
    @Test
    fun p11_downloadErrorKeepsEnvelopeCode() = runBlocking {
        server.enqueue(json("""{"success":false,"message":"File not found.","code":"NOT_FOUND"}""", 404))
        try {
            client().files.downloadBytes(1, 9)
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(404, e.status)
            assertEquals("NOT_FOUND", e.code)
            assertEquals("File not found.", e.message)
        }
    }

    // p12 -- D1: push/send, functions/{name} and installations sit behind
    // AuthenticateWithMoziaKey (server key only). A client SDK refuses them locally.
    @Suppress("DEPRECATION")
    @Test
    fun p12_serverKeySurfacesAreRefusedLocally() = runBlocking {
        repeat(3) { server.enqueue(json("""{"success":false,"message":"Unauthenticated.","code":"UNAUTHENTICATED"}""", 401)) }
        val calls: List<suspend () -> Unit> = listOf(
            { client().push.send(1, PushPayload(title = "t", body = "b")) },
            { client().push.register(1, deviceToken = "probe-token") },
            { client().functions.invoke(1, "probe") },
        )
        for (call in calls) {
            try {
                call()
                fail("expected MoziaError")
            } catch (e: MoziaError) {
                assertEquals("CLIENT_UNSUPPORTED", e.code)
                assertEquals(0, e.status)
            }
        }
        assertEquals("no request may leave the client", 0, server.requestCount)
    }

    /** A Reverb stand-in: the WebSocket at /app/{key} plus the three realtime routes. */
    private fun realtimeServer(subscribe: MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path.startsWith("/app/") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(
                                """{"event":"pusher:connection_established","data":"{\"socket_id\":\"$socketId\",\"activity_timeout\":30}"}""",
                            )
                        }

                        // Reverb answers the close handshake; MockWebServer only does if told to.
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = JsonParser.parseString(text).asJsonObject
                            if (msg.get("event").asString == "pusher:subscribe") {
                                val channel = msg.getAsJsonObject("data").get("channel").asString
                                webSocket.send("""{"event":"pusher_internal:subscription_succeeded","channel":"$channel","data":"{}"}""")
                            }
                        }
                    })
                    path.endsWith("/realtime/subscribe") -> subscribe
                    path.endsWith("/broadcasting/auth") -> json("""{"auth":"probe-key:abc"}""")
                    path.endsWith("/realtime/unsubscribe") -> json("""{"success":true,"data":{"message":"Unsubscribed successfully."}}""")
                    path.endsWith("/realtime/heartbeat") -> json("""{"success":true,"data":{"active":true}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private fun takeUntil(pathSuffix: String): RecordedRequest {
        while (true) {
            val r = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request ending in $pathSuffix")
            if (r.path?.substringBefore('?')?.endsWith(pathSuffix) == true) return r
        }
    }

    // p13 -- RealtimeController.php:93 and BroadcastAuthController: the subscription is
    // bound to X-Connection-Id, which the socket that will receive the events must carry.
    @Test
    fun p13_subscribeCarriesTheSocketConnectionId() = runBlocking {
        realtimeServer(json("""{"success":true,"data":{"subscription_id":"s1","channel":"private-realtime.tok","collection":"posts"}}""", 201))
        val subscription = client().livequery.subscribe(1, "posts")
        val req = takeUntil("/realtime/subscribe")
        assertEquals(socketId, req.getHeader("X-Connection-Id"))
        subscription()
    }

    // p14 -- no broadcast transport: 503 REALTIME_UNAVAILABLE before a channel exists.
    @Test
    fun p14_realtimeUnavailableIsSurfaced() = runBlocking {
        realtimeServer(json("""{"success":false,"message":"Realtime is not available on this deployment.","code":"REALTIME_UNAVAILABLE"}""", 503))
        try {
            client().livequery.subscribe(1, "posts")
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(503, e.status)
            assertEquals("REALTIME_UNAVAILABLE", e.code)
        }
    }

    // p15 -- UploadFileRequest.php:41 validates the multipart field `file`; the upload
    // route needs the app-user session.
    @Test
    fun p15_uploadUsesFieldFileAndSendsTheSession() = runBlocking {
        server.enqueue(
            json(
                """{"success":true,"data":{"id":9,"app_id":1,"app_user_id":3,"filename":"a.bin","mime_type":"application/octet-stream","size":3,"created_at":"t","updated_at":"t"}}""",
                201,
            ),
        )
        val res = client("probe-session").files.uploadBytes(1, byteArrayOf(1, 2, 3), "a.bin")
        assertEquals("a.bin", res.data.filename)
        val req = server.takeRequest()
        assertEquals("probe-session", req.getHeader("X-Mozia-Session-Token"))
        val body = req.body.readUtf8()
        assertTrue(body.contains("""name="file"; filename="a.bin""""))
    }

    // p16 -- keyset pages carry next/prev cursors; includeTotal=false omits total
    // (ApiResponse::paginatedResponse, RecordController.php:179-185).
    @Test
    fun p16_cursorMetaWithoutTotal() = runBlocking {
        server.enqueue(json("""{"success":true,"data":[$record],"meta":{"limit":1,"skip":0,"next_cursor":"eyJhIjoxfQ==","prev_cursor":null}}"""))
        val res = client().records.query(1, 2, QueryParams(limit = 1, includeTotal = false))
        assertEquals("eyJhIjoxfQ==", res.meta?.nextCursor)
        assertNull(res.meta?.prevCursor)
        assertNull(res.meta?.total)
        assertFalse(res.data.isEmpty())
    }

    // p17 -- Core ids are bigint (`$table->id()`); one above 2^31 must decode.
    @Test
    fun p17_bigintIdsDecode() = runBlocking {
        server.enqueue(json("""{"success":true,"data":{"id":3000000000,"app_id":1,"collection_id":2,"data":{},"created_at":"t","updated_at":"t"}}"""))
        val res = client().records.get(1, 2, 7)
        assertEquals(3_000_000_000L, res.data.id)
    }
}
