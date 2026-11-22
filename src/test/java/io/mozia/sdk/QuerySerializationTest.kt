package io.mozia.sdk

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder

/**
 * What reaches Core is what the caller asked for, after PHP's query-string decoding
 * (`parse_str`: `+` is a space, `%XX` is a byte, `&` separates pairs).
 *
 * Root cause of the baseline defect (probe p03): `cursor`, `order` and `cursorDirection`
 * were concatenated into the URL unencoded, so a base64 cursor containing `+` reached the
 * server with a space and failed strict decoding (422). Every value now goes through
 * OkHttp's `HttpUrl.Builder.addQueryParameter`.
 */
class QuerySerializationTest {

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

    private fun records() = RecordsApi(MoziaConfig(server.url("/").toString().trimEnd('/'), "k"))

    private fun page() = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"success":true,"data":[],"meta":{"limit":20,"skip":0}}""")

    /** PHP `parse_str` semantics over the raw request target. */
    private fun php(request: RecordedRequest): Map<String, String> {
        val raw = request.path!!.substringAfter('?', "")
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
    }

    private fun sentWhere(where: Map<String, Any?>): Pair<RecordedRequest, String> = runBlocking {
        server.enqueue(page())
        records().query(1, 2, QueryParams(where = where))
        val req = server.takeRequest()
        req to php(req).getValue("where")
    }

    private fun assertJson(expected: String, actual: String) =
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(actual))

    @Test
    fun `spaces, plus, ampersand, equals, hash, percent and slash survive`() {
        val value = "a b+c&d=e#f%20g/h?i"
        val (req, where) = sentWhere(mapOf("title" to value))
        assertJson("""{"title":"a b+c&d=e#f%20g/h?i"}""", where)
        // Exactly one `where` pair reached the server: nothing in the value split the query.
        assertEquals(1, php(req).size)
    }

    @Test
    fun `Arabic and other non-ASCII text is UTF-8 percent-encoded`() {
        val (req, where) = sentWhere(mapOf("name" to "مرحبا بالعالم", "emoji" to "✓ 😀", "accent" to "Ünïcödé"))
        assertJson("""{"name":"مرحبا بالعالم","emoji":"✓ 😀","accent":"Ünïcödé"}""", where)
        // On the wire it is plain ASCII.
        assertFalse(req.requestLine.any { it.code > 127 })
    }

    @Test
    fun `HTML-sensitive characters are sent as themselves`() {
        val (_, where) = sentWhere(mapOf("t" to "<b>'x'</b>"))
        // Not the < escapes Gson writes by default.
        assertEquals("""{"t":"<b>'x'</b>"}""", where)
    }

    @Test
    fun `arrays, nested operators, null, numbers and booleans keep their JSON types`() {
        val (_, where) = sentWhere(
            mapOf(
                "tags" to mapOf("\$in" to listOf("a", "b c", "ج")),
                "n" to mapOf("\$gte" to 5, "\$lt" to 3_000_000_000L),
                "ratio" to 0.25,
                "done" to false,
                "deleted_at" to null,
                "\$or" to listOf(mapOf("a" to 1), mapOf("b" to mapOf("\$exists" to true))),
            ),
        )
        assertJson(
            """{"tags":{"${'$'}in":["a","b c","ج"]},"n":{"${'$'}gte":5,"${'$'}lt":3000000000},"ratio":0.25,
               "done":false,"deleted_at":null,"${'$'}or":[{"a":1},{"b":{"${'$'}exists":true}}]}""",
            where,
        )
        // Integers are not widened to 5.0 on the way out.
        assertFalse(where.contains("5.0"))
    }

    @Test
    fun `cursor, order and direction are encoded too`() = runBlocking {
        server.enqueue(page())
        records().query(1, 2, QueryParams(order = "-created_at", cursor = "a+b/c==&x=1", cursorDirection = "before", limit = 10))
        val q = php(server.takeRequest())
        assertEquals("a+b/c==&x=1", q["cursor"])
        assertEquals("-created_at", q["order"])
        assertEquals("before", q["cursorDirection"])
        assertEquals("10", q["limit"])
        assertEquals(setOf("cursor", "order", "cursorDirection", "limit"), q.keys)
    }

    @Test
    fun `includeTotal is sent only when false, and no empty query for defaults`() = runBlocking {
        server.enqueue(page())
        records().query(1, 2, QueryParams(includeTotal = true))
        assertEquals("/api/apps/1/collections/2/records", server.takeRequest().path)
    }

    @Test
    fun `a string app id is one encoded path segment`() = runBlocking {
        server.enqueue(page())
        records().query("my app/../x?y", 2)
        assertEquals("/api/apps/my%20app%2F..%2Fx%3Fy/collections/2/records", server.takeRequest().path)
    }

    @Test
    fun `files list sends limit and skip`() = runBlocking {
        server.enqueue(page())
        FilesApi(MoziaConfig(server.url("/").toString(), "k")).list(1, limit = 5, offset = 15)
        val q = php(server.takeRequest())
        assertEquals(mapOf("limit" to "5", "skip" to "15"), q)
    }
}
