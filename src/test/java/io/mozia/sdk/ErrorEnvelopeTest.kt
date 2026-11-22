package io.mozia.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket

/**
 * D3: Core's error envelope `{success:false, message, code, errors?}` (+ `Retry-After` on
 * 429) becomes a [MoziaError] exposing status, code, message, errors and retryAfter, and a
 * malformed or missing part never crashes the error path.
 *
 * Root cause of the baseline defect (probe p10): the parser read `json.get("message")
 * ?.asString`. `get` returns JsonNull -- not null -- for `"message": null`, and
 * `JsonNull.asString` throws UnsupportedOperationException, so the SDK crashed while
 * reporting a failure. Root cause of p11: `downloadBytes` had its own error branch that
 * threw `MoziaError("File download failed", status)` without reading the body.
 */
class ErrorEnvelopeTest {

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
    }

    private fun config() = MoziaConfig(server.url("/").toString().trimEnd('/'), "mz_test_key", "session")

    private fun envelope(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun failure(block: suspend () -> Unit): MoziaError = runBlocking {
        try {
            block()
        } catch (e: MoziaError) {
            return@runBlocking e
        }
        fail("expected MoziaError")
        throw AssertionError()
    }

    @Test
    fun `null message falls back to a generic message and keeps the code`() {
        server.enqueue(envelope(500, """{"success":false,"message":null,"code":"SERVER_ERROR"}"""))
        val e = failure { RecordsApi(config()).get(1, 2, 3) }
        assertEquals(500, e.status)
        assertEquals("SERVER_ERROR", e.code)
        assertEquals("Request failed: 500", e.message)
    }

    @Test
    fun `null code, non-string message and non-object errors do not crash`() {
        server.enqueue(envelope(400, """{"success":false,"message":{"nested":true},"code":null,"errors":[]}"""))
        val e = failure { RecordsApi(config()).get(1, 2, 3) }
        assertEquals(400, e.status)
        assertNull(e.code)
        assertNull(e.errors)
        assertEquals("Request failed: 400", e.message)
    }

    @Test
    fun `validation errors keep every field, tolerating a single string and nulls`() {
        server.enqueue(
            envelope(
                422,
                """{"success":false,"message":"Validation failed.","code":"VALIDATION_ERROR",
                   "errors":{"email":["The email has already been taken."],"name":"Required.","age":[null,"Must be a number."]}}""",
            ),
        )
        val e = failure { AuthApi(config()).signup(1, SignupParams("A", "a@example.test", "p", "p")) }
        assertEquals(422, e.status)
        assertEquals(MoziaError.VALIDATION_ERROR, e.code)
        assertEquals(listOf("The email has already been taken."), e.errors?.get("email"))
        assertEquals(listOf("Required."), e.errors?.get("name"))
        assertEquals(listOf("Must be a number."), e.errors?.get("age"))
    }

    @Test
    fun `401, 403 and 404 carry their envelope codes`() {
        for ((status, code) in listOf(401 to "UNAUTHENTICATED", 403 to "FORBIDDEN", 404 to "NOT_FOUND")) {
            server.enqueue(envelope(status, """{"success":false,"message":"m$status","code":"$code"}"""))
            val e = failure { AuthApi(config()).me(1) }
            assertEquals(status, e.status)
            assertEquals(code, e.code)
            assertEquals("m$status", e.message)
        }
    }

    @Test
    fun `429 exposes Retry-After in seconds`() {
        server.enqueue(envelope(429, """{"success":false,"message":"Rate limit exceeded","code":"RATE_LIMIT"}""").setHeader("Retry-After", "17"))
        val e = failure { AuthApi(config()).me(1) }
        assertEquals(429, e.status)
        assertEquals(MoziaError.RATE_LIMIT, e.code)
        assertEquals(17L, e.retryAfter)
    }

    @Test
    fun `Retry-After as an HTTP date, or garbage`() {
        val now = 1_795_000_000_000L
        assertEquals(30L, parseRetryAfter(httpDate(now + 30_000), now))
        assertEquals(0L, parseRetryAfter(httpDate(now - 30_000), now))
        assertNull(parseRetryAfter("soon", now))
        assertNull(parseRetryAfter("-5", now))
        assertNull(parseRetryAfter(null, now))
    }

    private fun httpDate(millis: Long): String =
        java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
            .format(java.util.Date(millis))

    @Test
    fun `503 without a body, and an HTML error page, are still MoziaErrors`() {
        server.enqueue(MockResponse().setResponseCode(503))
        val empty = failure { AuthApi(config()).me(1) }
        assertEquals(503, empty.status)
        assertNull(empty.code)

        server.enqueue(MockResponse().setResponseCode(502).setHeader("Content-Type", "text/html").setBody("<html>Bad gateway</html>"))
        val html = failure { AuthApi(config()).me(1) }
        assertEquals(502, html.status)
        assertEquals("Request failed: 502", html.message)
    }

    @Test
    fun `a success body that is not JSON is INVALID_RESPONSE, not a parser exception`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>captive portal</html>"))
        val e = failure { AuthApi(config()).me(1) }
        assertEquals(200, e.status)
        assertEquals(MoziaError.INVALID_RESPONSE, e.code)
    }

    @Test
    fun `a refused connection is NETWORK_ERROR with status 0 and the cause`() {
        val port = ServerSocket(0).use { it.localPort } // closed again: nothing listens there
        val e = failure { AuthApi(MoziaConfig("http://127.0.0.1:$port", "k")).me(1) }
        assertEquals(0, e.status)
        assertEquals(MoziaError.NETWORK_ERROR, e.code)
        assertTrue(e.cause is IOException)
    }

    @Test
    fun `download refusal carries the envelope code and message`() {
        server.enqueue(envelope(403, """{"success":false,"message":"You may not read this file.","code":"FORBIDDEN"}"""))
        val e = failure { FilesApi(config()).downloadBytes(1, 9) }
        assertEquals(403, e.status)
        assertEquals("FORBIDDEN", e.code)
        assertEquals("You may not read this file.", e.message)
        val req = server.takeRequest()
        // Core (Laravel expectsJson) answers with the envelope only if JSON is the first
        // acceptable type; with octet-stream alone a 404 was an HTML page without a code.
        assertTrue(req.getHeader("Accept")!!.startsWith("application/json"))
        assertEquals("mz_test_key", req.getHeader("X-Mozia-App-Key"))
        assertEquals("session", req.getHeader("X-Mozia-Session-Token"))
    }

    @Test
    fun `download returns the bytes`() = runBlocking {
        server.enqueue(MockResponse().setBody(okio.Buffer().write(byteArrayOf(1, 2, 3))))
        assertTrue(byteArrayOf(1, 2, 3).contentEquals(FilesApi(config()).downloadBytes(1, 9)))
    }

    @Test
    fun `a 204 for a call without a result completes`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        RecordsApi(config()).delete(1, 2, 3)
        assertEquals("DELETE", server.takeRequest().method)
    }
}
