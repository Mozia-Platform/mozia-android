package io.mozia.sdk

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Responses decode into the shapes Core 1.0 sends (RecordResource, FileResource,
 * AppAuthController).
 *
 * Root causes of the baseline defects: every id was declared `Int` while Core ids are
 * `bigint`, so an id past 2^31 threw JsonSyntaxException (probe p17); and MoziaRecord
 * declared only id/collection_id/data/timestamps, so Gson silently dropped `acl`,
 * `is_owner`, `created_by` and `app_id` (probe p06) -- a client could not tell whether it
 * was allowed to change a record's ACL.
 */
class ModelDecodingTest {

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

    private fun config() = MoziaConfig(server.url("/").toString(), "k", "s")
    private fun ok(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun `owner view keeps acl, is_owner, created_by and app_id`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":{"id":4294967297,"app_id":2147483648,"collection_id":3000000001,
                "data":{"title":"t"},"acl":{"read":{"app_users":[3000000002]},"write":{"app_users":[3000000002]}},
                "is_owner":true,"created_by":3000000002,"created_at":"c","updated_at":"u"}}""",
            ),
        )
        val r = RecordsApi(config()).get(1, 3_000_000_001L, 4_294_967_297L).data
        assertEquals(4_294_967_297L, r.id)
        assertEquals(3_000_000_001L, r.collectionId)
        assertEquals(2_147_483_648L, r.appId)
        assertEquals(true, r.isOwner)
        assertEquals(3_000_000_002L, r.createdBy)
        @Suppress("UNCHECKED_CAST")
        val read = r.acl!!["read"] as Map<String, Any?>
        assertEquals(listOf(3_000_000_002L), read["app_users"])
        assertEquals("/api/apps/1/collections/3000000001/records/4294967297", server.takeRequest().path)
    }

    @Test
    fun `a non-owner sees is_owner false and no acl`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"app_id":1,"collection_id":2,"data":{},"is_owner":false,"created_at":"c","updated_at":"u"}}"""))
        val r = RecordsApi(config()).get(1, 2, 1).data
        assertEquals(false, r.isOwner)
        assertNull(r.acl)
        assertNull(r.createdBy)
    }

    @Test
    fun `record data keeps integral numbers integral, decimals, null, nested and arrays`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":{"id":1,"collection_id":2,"created_at":"c","updated_at":"u",
                "data":{"n":1,"big":9007199254740993,"ratio":0.5,"none":null,"ok":true,"tags":["a","ب"],"obj":{"k":2}}}}""",
            ),
        )
        val d = RecordsApi(config()).get(1, 2, 1).data.data
        assertEquals(1L, d["n"])
        assertEquals(9_007_199_254_740_993L, d["big"])
        assertEquals(0.5, d["ratio"])
        assertTrue(d.containsKey("none"))
        assertNull(d["none"])
        assertEquals(true, d["ok"])
        assertEquals(listOf("a", "ب"), d["tags"])
        assertEquals(mapOf("k" to 2L), d["obj"])
    }

    @Test
    fun `record writes send null fields and the acl`() = runBlocking {
        server.enqueue(ok("""{"success":true,"data":{"id":1,"collection_id":2,"data":{},"created_at":"c","updated_at":"u"}}""", 201))
        RecordsApi(config()).create(
            1, 2,
            mapOf("title" to "x", "cleared" to null, "n" to 3_000_000_000L),
            acl = mapOf("read" to mapOf("public" to true)),
        )
        val body = JsonParser.parseString(server.takeRequest().body.readUtf8())
        assertEquals(
            JsonParser.parseString("""{"data":{"title":"x","cleared":null,"n":3000000000},"acl":{"read":{"public":true}}}"""),
            body,
        )
    }

    @Test
    fun `signup ids are bigint`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":{"user":{"id":3000000000,"name":"A","email":"a@example.test"},"session_token":"t",
                "session":{"id":3000000001,"expires_at":"e"},"installation":{"id":3000000002,"device_type":"android"}}}""",
                201,
            ),
        )
        val res = AuthApi(config()).signup(1, SignupParams("A", "a@example.test", "p", "p"))
        assertEquals(3_000_000_000L, res.data.user.id)
        assertEquals(3_000_000_001L, res.data.session?.id)
        assertEquals(3_000_000_002L, res.data.installation?.id)
    }

    @Test
    fun `file metadata matches FileResource, without a storage path`() = runBlocking {
        server.enqueue(
            ok(
                """{"success":true,"data":[{"id":3000000000,"app_id":1,"app_user_id":3000000001,"filename":"a.bin",
                "mime_type":"application/octet-stream","size":52428800,"created_at":"c","updated_at":"u"}],
                "meta":{"limit":20,"skip":0,"total":1}}""",
            ),
        )
        val f = FilesApi(config()).list(1).data.single()
        assertEquals(3_000_000_000L, f.id)
        assertEquals(3_000_000_001L, f.appUserId)
        assertEquals(52_428_800L, f.size)
        assertEquals("u", f.updatedAt)
        @Suppress("DEPRECATION")
        assertNull(f.path)
    }
}
