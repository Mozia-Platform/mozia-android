package io.mozia.sdk

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FIX-02C — the server validates signup with `name`, `email`, `password` and
 * `confirmed`, so the exact serialised body matters: a missing `password_confirmation`
 * is a 422, not a soft warning. These assert what actually goes on the wire.
 */
class SignupContractTest {
    private val gson = Gson()

    private fun body(value: Any): JsonObject =
        gson.toJsonTree(value).asJsonObject

    @Test
    fun `signup sends exactly the fields the server validates`() {
        val json = body(
            SignupParams(
                name = "Ada Lovelace",
                email = "ada@example.test",
                password = "correct-horse",
                passwordConfirmation = "correct-horse",
            ),
        )

        assertEquals("Ada Lovelace", json.get("name").asString)
        assertEquals("ada@example.test", json.get("email").asString)
        assertEquals("correct-horse", json.get("password").asString)
        assertEquals("correct-horse", json.get("password_confirmation").asString)
        assertFalse(json.has("device_info"))
    }

    @Test
    fun `passwordConfirmation is sent under its wire name`() {
        val json = body(
            SignupParams(
                name = "Ada",
                email = "ada@example.test",
                password = "correct-horse",
                passwordConfirmation = "correct-horse",
            ),
        )

        // The whole defect was that this key never reached the server.
        assertTrue(json.has("password_confirmation"))
        assertFalse(json.has("passwordConfirmation"))
    }

    @Test
    fun `a mismatched confirmation is sent as given, for the server to reject`() {
        val json = body(
            SignupParams(
                name = "Ada",
                email = "ada@example.test",
                password = "correct-horse",
                passwordConfirmation = "something-else",
            ),
        )

        // The SDK must not paper over a mismatch by copying password across.
        assertEquals("correct-horse", json.get("password").asString)
        assertEquals("something-else", json.get("password_confirmation").asString)
    }

    @Test
    fun `no legacy username or data field is sent`() {
        val json = body(
            SignupParams(
                name = "Ada",
                email = "ada@example.test",
                password = "correct-horse",
                passwordConfirmation = "correct-horse",
            ),
        )

        // These were the fields the SDK used to send, and the server never accepted them.
        assertFalse(json.has("username"))
        assertFalse(json.has("data"))
    }

    @Test
    fun `device info is serialised as the snake_case the server accepts`() {
        val json = body(
            SignupParams(
                name = "Ada",
                email = "ada@example.test",
                password = "correct-horse",
                passwordConfirmation = "correct-horse",
                deviceInfo = DeviceInfo(deviceName = "Pixel 8", os = "Android 14"),
            ),
        )

        val device = json.getAsJsonObject("device_info")

        assertEquals("Pixel 8", device.get("device_name").asString)
        assertEquals("Android 14", device.get("os").asString)
        assertFalse(device.has("deviceName"))
    }

    @Test
    fun `login sends email and password, and no username`() {
        val json = body(LoginParams(email = "ada@example.test", password = "correct-horse"))

        assertEquals("ada@example.test", json.get("email").asString)
        assertEquals("correct-horse", json.get("password").asString)
        assertFalse(json.has("username"))
    }
}
