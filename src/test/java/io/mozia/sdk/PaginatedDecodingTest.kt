package io.mozia.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A paginated response must decode its elements into their declared type.
 *
 * `gson.fromJson(body, T::class.java)` erases the generic parameter, so a
 * `PaginatedResponse<MoziaRecord>` came back with `data` full of Gson's internal
 * LinkedTreeMap. Nothing failed at parse time — the ClassCastException arrived later, at
 * the caller's first element access, which is why a test that only checked `data.size`
 * passed while real use crashed.
 */
class PaginatedDecodingTest {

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

    private fun config() = MoziaConfig(
        serverURL = server.url("/").toString().trimEnd('/'),
        appKey = "mz_test_key",
    )

    private val page = """
        {
          "success": true,
          "data": [
            {"id": 1, "collection_id": 2, "data": {"title": "alpha", "flag": true},
             "created_at": "2026-01-01T00:00:00Z", "updated_at": "2026-01-01T00:00:00Z"},
            {"id": 2, "collection_id": 2, "data": {"title": "beta", "flag": false},
             "created_at": "2026-01-01T00:00:00Z", "updated_at": "2026-01-01T00:00:00Z"}
          ],
          "meta": {"total": 2, "limit": 20, "skip": 0}
        }
    """.trimIndent()

    @Test
    fun queryDecodesElementsAsMoziaRecordNotLinkedTreeMap() = runBlocking {
        server.enqueue(MockResponse().setBody(page).setHeader("Content-Type", "application/json"))

        val result = RecordsApi(config()).query(1, 2)

        assertEquals(2, result.data.size)

        // Inspect the ERASED element type. Statically these are MoziaRecord, so an
        // `is` check here would be a tautology the compiler folds away; what went wrong
        // was the runtime class, and only a raw view can see it.
        @Suppress("UNCHECKED_CAST")
        val erased = result.data as List<Any>
        for (element in erased) {
            assertEquals(
                "decoded element has the wrong runtime type",
                MoziaRecord::class.java,
                element.javaClass,
            )
        }

        // And the typed access a caller actually writes, which is where the
        // ClassCastException used to land.
        assertEquals(1L, result.data[0].id)
        assertEquals("alpha", result.data[0].data["title"])
        assertEquals(2L, result.data[1].id)
    }

    @Test
    fun paginationMetadataStillDecodes() = runBlocking {
        server.enqueue(MockResponse().setBody(page).setHeader("Content-Type", "application/json"))
        val result = RecordsApi(config()).query(1, 2)
        assertEquals(2, result.meta?.total)
    }
}
