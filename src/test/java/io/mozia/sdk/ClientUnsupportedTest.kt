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
import java.io.File

/**
 * D1: push/send, installations and functions/{name} are served by Core 1.0 only behind
 * `AuthenticateWithMoziaKey` -- a server key (`X-Mozia-Api-Key`) or a dashboard session.
 *
 * Root cause of the baseline defect (probe p12): the SDK exposed them as ordinary client
 * calls carrying the public app key, so every call was a guaranteed 401 from the device;
 * the only way to "fix" that would be shipping a server key in an APK. The methods stay
 * for source compatibility, deprecated, and refuse locally.
 */
class ClientUnsupportedTest {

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

    @Suppress("DEPRECATION")
    @Test
    fun `push and functions fail locally with CLIENT_UNSUPPORTED and send nothing`() = runBlocking {
        val mozia = Mozia(MoziaConfig(server.url("/").toString(), "client-key", "session"))
        val cases: List<Pair<String, suspend () -> Unit>> = listOf(
            "push.send" to { mozia.push.send(1, PushPayload("t", "b")) },
            "push.register" to { mozia.push.register(1, "device-token", appUserId = 3_000_000_000L) },
            "functions.invoke" to { mozia.functions.invoke(1, "fn", mapOf("a" to 1)) },
        )
        for ((feature, call) in cases) {
            try {
                call()
                fail("$feature: expected MoziaError")
            } catch (e: MoziaError) {
                assertEquals(0, e.status)
                assertEquals(MoziaError.CLIENT_UNSUPPORTED, e.code)
                assertEquals("$feature requires a server key and is not available to client SDKs in Mozia Core 1.0.", e.message)
                assertNull(e.errors)
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an ordinary request carries the app key and session, and no server key`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"user":{"id":1}}}"""))
        AuthApi(MoziaConfig(server.url("/").toString(), "client-key", "session")).me(1)
        val headers = server.takeRequest().headers
        assertEquals("client-key", headers["X-Mozia-App-Key"])
        assertEquals("session", headers["X-Mozia-Session-Token"])
        assertNull(headers["X-Mozia-Api-Key"])
    }

    @Test
    fun `no server-key header is constructed anywhere in the SDK`() {
        // Sources: no string literal naming the header (KDoc may mention it in backticks).
        val sources = File("src/main").walkTopDown().filter { it.isFile }.toList()
        assertTrue("src/main not found from ${File(".").absolutePath}", sources.any { it.name == "Client.kt" })
        val literal = Regex("\"x-mozia-api-key\"", RegexOption.IGNORE_CASE)
        assertEquals(emptyList<File>(), sources.filter { literal.containsMatchIn(it.readText()) })

        // Compiled classes: the constant pool would hold the header name if any code used it.
        val classes = File("build/tmp/kotlin-classes/debug").walkTopDown().filter { it.extension == "class" }.toList()
        assertTrue("no compiled classes found", classes.isNotEmpty())
        val needle = "x-mozia-api-key"
        assertEquals(
            emptyList<File>(),
            classes.filter { String(it.readBytes(), Charsets.ISO_8859_1).lowercase().contains(needle) },
        )
    }
}
