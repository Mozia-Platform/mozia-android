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
 * Contract tests for the Core 1.3.0 self-install endpoints exposed by [InstallationsApi].
 *
 * Everything runs against MockWebServer: these assert exactly what the SDK puts on the wire
 * (method, path, headers, body) and how it decodes the masked response — no live Core needed.
 */
class InstallationsApiTest {

    private lateinit var server: MockWebServer

    @Before fun start() { server = MockWebServer(); server.start() }
    @After fun stop() { server.shutdown() }

    private fun api(session: String? = "session"): InstallationsApi =
        InstallationsApi(MoziaConfig(server.url("/").toString(), "client-key", session))

    private fun enqueueInstallation(code: Int = 200, suffix: String = "abc123") {
        server.enqueue(
            MockResponse().setResponseCode(code).setBody(
                """{"success":true,"data":{"id":10,"app_id":1,"device_token_suffix":"$suffix",
                   "device_type":"android","app_user_id":5,"push_type":"fcm","app_version":"1.2.3",
                   "locale":"en","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-02T00:00:00Z"}}""",
            ),
        )
    }

    @Test
    fun `register posts to the self-install endpoint with client credentials and no server key`() = runBlocking {
        enqueueInstallation(code = 201)
        val installation = api().register(1, "fcm-token-RAW-value")

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/apps/1/me/installation", req.path)
        assertEquals("client-key", req.headers["X-Mozia-App-Key"])
        assertEquals("session", req.headers["X-Mozia-Session-Token"])
        assertNull(req.headers["X-Mozia-Api-Key"])

        // Only the masked suffix is decoded; there is no raw-token field on the model.
        assertEquals(10L, installation.id)
        assertEquals(1L, installation.appId)
        assertEquals("abc123", installation.deviceTokenSuffix)
        assertEquals(5L, installation.appUserId)
        assertEquals("fcm", installation.pushType)
    }

    @Test
    fun `register sends device_token and device_type, never app_user_id`() = runBlocking {
        enqueueInstallation(code = 201)
        api().register(1, "fcm-token", deviceType = "android", pushType = "fcm", appVersion = "9.9", locale = "fr")

        val body = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertEquals("fcm-token", body.get("device_token").asString)
        assertEquals("android", body.get("device_type").asString)
        assertEquals("fcm", body.get("push_type").asString)
        assertEquals("9.9", body.get("app_version").asString)
        assertEquals("fr", body.get("locale").asString)
        assertFalse("owner comes from the session, never the body", body.has("app_user_id"))
    }

    @Test
    fun `register omits optional fields that were not supplied`() = runBlocking {
        enqueueInstallation(code = 201)
        api().register(1, "fcm-token")

        val body = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertTrue(body.has("device_token"))
        assertTrue(body.has("device_type"))
        assertFalse(body.has("push_type"))
        assertFalse(body.has("app_version"))
        assertFalse(body.has("locale"))
        assertFalse(body.has("app_user_id"))
    }

    @Test
    fun `updateToken patches with only the device_token`() = runBlocking {
        enqueueInstallation()
        api().updateToken(1, "rotated-token")

        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        assertEquals("/api/apps/1/me/installation", req.path)
        val body = JsonParser.parseString(req.body.readUtf8()).asJsonObject
        assertEquals("rotated-token", body.get("device_token").asString)
        assertEquals("a rotation sends only the token", 1, body.size())
    }

    @Test
    fun `updateMetadata patches only the supplied fields and never the token`() = runBlocking {
        enqueueInstallation()
        api().updateMetadata(1, appVersion = "2.0.0", locale = "de")

        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        val body = JsonParser.parseString(req.body.readUtf8()).asJsonObject
        assertEquals("2.0.0", body.get("app_version").asString)
        assertEquals("de", body.get("locale").asString)
        assertFalse(body.has("device_token"))
        assertFalse(body.has("device_type"))
    }

    @Test
    fun `remove issues a DELETE and decodes the message`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"message":"Installation removed."}"""))
        val response = api().remove(1)

        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/api/apps/1/me/installation", req.path)
        assertEquals(0, req.body.size())
        assertTrue(response.success)
        assertEquals("Installation removed.", response.message)
    }

    @Test
    fun `without a session every self-install call fails locally with UNAUTHENTICATED and sends nothing`() = runBlocking {
        val noSession = api(session = null)
        val calls: List<Pair<String, suspend () -> Unit>> = listOf(
            "register" to { noSession.register(1, "t") },
            "updateToken" to { noSession.updateToken(1, "t") },
            "updateMetadata" to { noSession.updateMetadata(1, locale = "en") },
            "remove" to { noSession.remove(1) },
        )
        for ((name, call) in calls) {
            try { call(); fail("$name: expected MoziaError") } catch (e: MoziaError) {
                assertEquals(0, e.status)
                assertEquals(MoziaError.UNAUTHENTICATED, e.code)
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an empty device token is rejected locally and sends nothing`() = runBlocking {
        try { api().register(1, "   "); fail("expected MoziaError") } catch (e: MoziaError) {
            assertEquals(0, e.status)
            assertEquals(MoziaError.INVALID_ARGUMENT, e.code)
        }
        try { api().updateToken(1, ""); fail("expected MoziaError") } catch (e: MoziaError) {
            assertEquals(MoziaError.INVALID_ARGUMENT, e.code)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an empty metadata update is rejected locally and sends nothing`() = runBlocking {
        try { api().updateMetadata(1); fail("expected MoziaError") } catch (e: MoziaError) {
            assertEquals(0, e.status)
            assertEquals(MoziaError.INVALID_ARGUMENT, e.code)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an ownership conflict on register surfaces the server code`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"success":false,"message":"That device belongs to another user.","code":"INSTALLATION_OWNERSHIP_CONFLICT"}""",
            ),
        )
        try { api().register(1, "taken-token"); fail("expected MoziaError") } catch (e: MoziaError) {
            assertEquals(409, e.status)
            assertEquals(MoziaError.INSTALLATION_OWNERSHIP_CONFLICT, e.code)
        }
    }

    @Test
    fun `a token conflict on rotation surfaces the server code`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"success":false,"message":"That token names another device.","code":"INSTALLATION_TOKEN_CONFLICT"}""",
            ),
        )
        try { api().updateToken(1, "someone-elses-token"); fail("expected MoziaError") } catch (e: MoziaError) {
            assertEquals(409, e.status)
            assertEquals(MoziaError.INSTALLATION_TOKEN_CONFLICT, e.code)
        }
    }

    @Test
    fun `a code-less 403 and a 401 are reported with their status`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"success":false,"message":"Not an app user."}"""))
        try { api().register(1, "t"); fail("expected 403") } catch (e: MoziaError) {
            assertEquals(403, e.status)
            assertNull(e.code)
        }
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"success":false,"message":"Session expired.","code":"UNAUTHENTICATED"}"""))
        try { api().register(1, "t"); fail("expected 401") } catch (e: MoziaError) {
            assertEquals(401, e.status)
            assertEquals(MoziaError.UNAUTHENTICATED, e.code)
        }
    }

    @Test
    fun `the decoded installation never exposes a raw token in any representation`() = runBlocking {
        enqueueInstallation(code = 201, suffix = "ff99aa")
        val installation = api().register(1, "super-secret-raw-fcm-token")

        // The model carries only the masked suffix; its string form cannot leak the raw token.
        assertEquals("ff99aa", installation.deviceTokenSuffix)
        assertFalse(installation.toString().contains("super-secret-raw-fcm-token"))
        assertTrue(installation.toString().contains("ff99aa"))
    }

    @Test
    fun `the legacy privileged push API still refuses locally and coexists with the new API`() = runBlocking {
        val mozia = Mozia(MoziaConfig(server.url("/").toString(), "client-key", "session"))
        @Suppress("DEPRECATION")
        try { mozia.push.register(1, "t"); fail("expected CLIENT_UNSUPPORTED") } catch (e: MoziaError) {
            assertEquals(MoziaError.CLIENT_UNSUPPORTED, e.code)
        }
        // The new self-install API is reachable alongside the deprecated one.
        enqueueInstallation(code = 201)
        mozia.installations.register(1, "t")
        assertEquals(1, server.requestCount)
    }
}
