package io.mozia.sdk

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Record shapes Core 1.1.2 sends that the 1.0.0 decoder did not survive.
 *
 * Root causes: Gson allocates [MoziaRecord] without its constructor, so the A3 write receipt
 * (no `data`) left the non-null `data` null and the first `record.data[...]` threw a
 * NullPointerException; and Gson's map adapter throws on a non-empty JSON list, which PHP
 * sends for a `data` whose keys are exactly `0..n-1` (R6), so one such row failed the call or
 * the whole query page with INVALID_RESPONSE, and a realtime event was dropped.
 * [RecordJsonAdapterFactory] normalises both before binding, and fills [MoziaRecord.readable]
 * (sent only on a receipt) for the same reason: Gson would leave an absent Boolean `false`.
 */
class RecordShapeDecodingTest {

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
    private fun ok(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val receipt = """{"success":true,"data":{"id":9,"app_id":1,"collection_id":2,"readable":false,
        "created_at":"2026-11-29T10:00:00.000000Z","updated_at":"2026-11-29T10:00:00.000000Z"}}"""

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
    fun `a write receipt without data decodes to an empty, usable data map`() = runBlocking {
        server.enqueue(ok(receipt))
        val r = RecordsApi(config()).create(1, 2, mapOf("title" to "t")).data
        assertEquals(9L, r.id)
        assertEquals(1L, r.appId)
        assertEquals(2L, r.collectionId)
        assertEquals("2026-11-29T10:00:00.000000Z", r.createdAt)
        // Each of these threw a NullPointerException before the adapter.
        assertTrue(r.data.isEmpty())
        assertNull(r.data["title"])
        assertEquals(0, r.data.entries.count())
        assertNull(r.acl)
        assertNull(r.isOwner)
        assertNull(r.createdBy)
        assertNull(r.included)
        assertFalse(r.readable)
    }

    @Test
    fun `a readable record is readable when Core sends no flag`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{},"created_at":"c","updated_at":"u"}}"""))
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{},"readable":null,"created_at":"c","updated_at":"u"}}"""))
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.readable)
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.readable)
    }

    @Test
    fun `query rows are readable and a constructed record defaults to readable`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":[{"id":1,"collection_id":2,"data":[],"created_at":"c","updated_at":"u"}]}"""))
        assertTrue(RecordsApi(config()).query(1, 2).data.single().readable)
        assertTrue(MoziaRecord(id = 1, collectionId = 2, data = emptyMap(), createdAt = "c", updatedAt = "u").readable)
    }

    @Test
    fun `update and patch receipts decode the same way`() = runBlocking {
        server.enqueue(ok(receipt))
        server.enqueue(ok(receipt))
        val updated = RecordsApi(config()).update(1, 2, 9, mapOf("t" to 1)).data
        val patched = RecordsApi(config()).patch(1, 2, 9, mapOf("t" to 1)).data
        assertTrue(updated.data.isEmpty())
        assertFalse(updated.readable)
        assertTrue(patched.data.isEmpty())
        assertFalse(patched.readable)
        assertEquals(listOf("PUT", "PATCH"), listOf(server.takeRequest().method, server.takeRequest().method))
    }

    @Test
    fun `an empty included list is an empty map`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{},"included":[],"created_at":"c","updated_at":"u"}}"""))
        assertEquals(emptyMap<String, Any?>(), RecordsApi(config()).get(1, 2, 1).data.included)
    }

    @Test
    fun `an included entry with absent or null data gets an empty data map`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":{"id":1,"collection_id":2,"data":{},"created_at":"c","updated_at":"u",
                "included":{"author":{"id":7,"app_id":1},"editor":{"id":8,"app_id":1,"data":null},
                "refs":[{"id":9,"app_id":1,"collection_id":3}]}}}""",
            ),
        )
        val included = RecordsApi(config()).get(1, 2, 1).data.included!!
        @Suppress("UNCHECKED_CAST")
        fun entry(value: Any?) = value as Map<String, Any?>
        assertEquals(emptyMap<String, Any?>(), entry(included["author"])["data"])
        assertEquals(emptyMap<String, Any?>(), entry(included["editor"])["data"])
        assertEquals(emptyMap<String, Any?>(), entry((included["refs"] as List<*>).single())["data"])
        assertEquals(7L, entry(included["author"])["id"])
    }

    @Test
    fun `explicit null data decodes to an empty map`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":null,"created_at":"c","updated_at":"u"}}"""))
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.data.isEmpty())
    }

    @Test
    fun `a non-empty list data becomes an index-keyed map without losing values`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":["a",{"k":2},null],"created_at":"c","updated_at":"u"}}"""))
        val data = RecordsApi(config()).get(1, 2, 1).data.data
        assertEquals(setOf("0", "1", "2"), data.keys)
        assertEquals("a", data["0"])
        assertEquals(mapOf("k" to 2L), data["1"])
        assertTrue(data.containsKey("2"))
        assertNull(data["2"])
    }

    @Test
    fun `an empty list data is an empty map`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":[],"created_at":"c","updated_at":"u"}}"""))
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.data.isEmpty())
    }

    @Test
    fun `numeric string keys stay string keys`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{"10":"a","2":"b"},"created_at":"c","updated_at":"u"}}"""))
        assertEquals(mapOf("10" to "a", "2" to "b"), RecordsApi(config()).get(1, 2, 1).data.data)
    }

    @Test
    fun `nested lists inside data are values and stay lists`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{"tags":["x","y"],"empty":[]},"created_at":"c","updated_at":"u"}}"""))
        val data = RecordsApi(config()).get(1, 2, 1).data.data
        assertEquals(listOf("x", "y"), data["tags"])
        assertEquals(emptyList<Any?>(), data["empty"])
    }

    @Test
    fun `list-shaped acl and included become maps`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":{"id":1,"collection_id":2,"data":{"t":1},"acl":[],
                "included":[{"id":5}],"created_at":"c","updated_at":"u"}}""",
            ),
        )
        val r = RecordsApi(config()).get(1, 2, 1).data
        assertEquals(emptyMap<String, Any?>(), r.acl)
        // The entry had no `data`; included entries always get one (contract 5.2).
        assertEquals(mapOf("0" to mapOf("id" to 5L, "data" to emptyMap<String, Any?>())), r.included)
    }

    @Test
    fun `one list-shaped row does not fail the query page`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":[
                {"id":1,"collection_id":2,"data":{"title":"alpha"},"created_at":"c","updated_at":"u"},
                {"id":2,"collection_id":2,"data":["zero","one"],"created_at":"c","updated_at":"u"},
                {"id":3,"collection_id":2,"data":[],"created_at":"c","updated_at":"u"}
                ],"meta":{"total":3,"limit":20,"skip":0}}""",
            ),
        )
        val page = RecordsApi(config()).query(1, 2)
        assertEquals(3, page.data.size)
        assertEquals("alpha", page.data[0].data["title"])
        assertEquals(mapOf("0" to "zero", "1" to "one"), page.data[1].data)
        assertTrue(page.data[2].data.isEmpty())
        assertEquals(3, page.meta?.total)
    }

    @Test
    fun `a scalar data, which Core never sends, is an empty map rather than an error`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":"oops","created_at":"c","updated_at":"u"}}"""))
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.data.isEmpty())
    }

    @Test
    fun `only the boolean false is a receipt`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{"t":1},"readable":true,"created_at":"c","updated_at":"u"}}"""))
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{"t":1},"readable":"false","created_at":"c","updated_at":"u"}}"""))
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.readable)
        assertTrue(RecordsApi(config()).get(1, 2, 1).data.readable)
    }

    @Test
    fun `acl null stays null and nested acl members stay as sent`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":[
                {"id":1,"collection_id":2,"data":{},"acl":null,"created_at":"c","updated_at":"u"},
                {"id":2,"collection_id":2,"data":{},"acl":{"read":{"app_users":[3]},"field_access":[]},"created_at":"c","updated_at":"u"}
                ]}""",
            ),
        )
        val rows = RecordsApi(config()).query(1, 2).data
        assertNull(rows[0].acl)
        @Suppress("UNCHECKED_CAST")
        val read = rows[1].acl!!["read"] as Map<String, Any?>
        assertEquals(listOf(3L), read["app_users"])
        assertEquals(emptyList<Any?>(), rows[1].acl!!["field_access"])
    }

    @Test
    fun `included entries get their data normalised and many-mode lists stay lists`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":{"id":1,"collection_id":2,"data":{"author":7},"created_at":"c","updated_at":"u",
                "included":{"author":{"id":7,"app_id":1,"data":{},"created_at":null,"updated_at":null},
                "editor":null,"tags":[],"refs":[{"id":8,"app_id":1,"collection_id":3,"data":["x"],"created_at":"c","updated_at":"u"}]}}}""",
            ),
        )
        val included = RecordsApi(config()).get(1, 2, 1).data.included!!
        @Suppress("UNCHECKED_CAST")
        val author = included["author"] as Map<String, Any?>
        assertEquals(emptyMap<String, Any?>(), author["data"])
        assertNull(author["created_at"])
        assertTrue(included.containsKey("editor"))
        assertNull(included["editor"])
        assertEquals(emptyList<Any?>(), included["tags"])
        @Suppress("UNCHECKED_CAST")
        val ref = (included["refs"] as List<Map<String, Any?>>).single()
        assertEquals(mapOf("0" to "x"), ref["data"])
    }

    @Test
    fun `null timestamps decode as empty strings on show, in a page and on realtime`() = runBlocking {
        val nullStamps = """{"id":1,"collection_id":2,"data":{"t":1},"created_at":null,"updated_at":null}"""
        server.enqueue(ok("""{"success":true,"data":$nullStamps}"""))
        server.enqueue(ok("""{"success":true,"data":[$nullStamps,{"id":2,"collection_id":2,"data":{},"created_at":"c","updated_at":"u"}]}"""))
        val shown = RecordsApi(config()).get(1, 2, 1).data
        assertEquals("", shown.createdAt)
        assertEquals("", shown.updatedAt)
        assertEquals(listOf(1L, 2L), RecordsApi(config()).query(1, 2).data.map { it.id })
        val live = gson.fromJson(JsonParser.parseString(nullStamps), LiveQueryRecord::class.java)
        assertNull(live.createdAt)
    }

    @Test
    fun `the 1_0_x constructor signatures still link for compiled callers`() {
        val oldParameters = arrayOf<Class<*>?>(
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, Map::class.java,
            String::class.java, String::class.java, Long::class.javaObjectType, Map::class.java,
            Boolean::class.javaObjectType, Long::class.javaObjectType, Map::class.java,
        )
        // What Java callers, and Kotlin callers passing every argument, compiled to.
        val full = MoziaRecord::class.java.getDeclaredConstructor(*oldParameters)
            .newInstance(1L, 2L, mapOf("t" to 1L), "c", "u", 3L, null, true, 4L, null)
        assertTrue(full.readable)
        assertEquals(3L, full.appId)
        assertEquals(4L, full.createdBy)

        // What Kotlin callers that left out appId..included compiled to: the default-argument
        // constructor, with mask bits 5..9 set.
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val defaulted = MoziaRecord::class.java
            .getDeclaredConstructor(*oldParameters, Int::class.javaPrimitiveType, marker)
            .newInstance(1L, 2L, emptyMap<String, Any?>(), "c", "u", null, null, null, null, null, 0x3E0, null)
        assertTrue(defaulted.readable)
        assertNull(defaulted.appId)
        assertNull(defaulted.acl)
    }

    @Test
    fun `copy keeps a receipt unreadable`() = runBlocking {
        server.enqueue(ok(receipt))
        val record = RecordsApi(config()).create(1, 2, mapOf("t" to 1)).data
        assertFalse(record.copy(appId = 5).readable)
    }

    @Test
    fun `encoding a record is unchanged`() {
        val r = MoziaRecord(id = 1, collectionId = 2, data = mapOf("t" to 1L), createdAt = "c", updatedAt = "u")
        val tree = gson.toJsonTree(r).asJsonObject
        assertEquals(JsonParser.parseString("""{"t":1}"""), tree.get("data"))
        assertEquals(r, gson.fromJson(tree, MoziaRecord::class.java))
    }

    @Test
    fun `realtime record with list data becomes an index-keyed map, and the event tree is not mutated`() {
        val tree = JsonParser.parseString("""{"id":4,"data":["a","b"],"created_at":"c","updated_at":"u"}""").asJsonObject
        val record = gson.fromJson(tree, LiveQueryRecord::class.java)
        assertEquals(mapOf("0" to "a", "1" to "b"), record.data)
        assertTrue(tree.get("data").isJsonArray)
    }

    @Test
    fun `realtime record with empty list or scalar data is an empty map`() {
        assertEquals(emptyMap<String, Any?>(), gson.fromJson(JsonParser.parseString("""{"id":4,"data":[]}"""), LiveQueryRecord::class.java).data)
        assertEquals(emptyMap<String, Any?>(), gson.fromJson(JsonParser.parseString("""{"id":4,"data":5}"""), LiveQueryRecord::class.java).data)
    }

    @Test
    fun `realtime record without data keeps data null`() {
        val record = gson.fromJson(JsonParser.parseString("""{"id":4}"""), LiveQueryRecord::class.java)
        assertEquals(4L, record.id)
        assertNull(record.data)
    }

    @Test
    fun `409 RELATION_DELETE_RESTRICTED keeps its code`() {
        server.enqueue(
            ok("""{"success":false,"message":"Record is still referenced.","code":"RELATION_DELETE_RESTRICTED"}""", 409),
        )
        val e = failure { RecordsApi(config()).delete(1, 2, 3) }
        assertEquals(409, e.status)
        assertEquals(MoziaError.RELATION_DELETE_RESTRICTED, e.code)
        assertEquals("Record is still referenced.", e.message)
    }

    @Test
    fun `a 409 with an empty code falls back to CONFLICT`() {
        server.enqueue(ok("""{"success":false,"message":"Conflict.","code":""}""", 409))
        val e = failure { RecordsApi(config()).delete(1, 2, 3) }
        assertEquals(MoziaError.CONFLICT, e.code)
        assertEquals("Conflict.", e.message)
    }

    @Test
    fun `a code-less 409 falls back to CONFLICT`() {
        server.enqueue(MockResponse().setResponseCode(409))
        val e = failure { RecordsApi(config()).delete(1, 2, 3) }
        assertEquals(409, e.status)
        assertEquals(MoziaError.CONFLICT, e.code)
    }
}
