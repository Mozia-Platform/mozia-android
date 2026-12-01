package io.mozia.sdk

import com.google.gson.annotations.SerializedName

/**
 * A push installation as Core 1.3.0's self-install endpoints return it (`InstallationResource`).
 *
 * This is a NEW model, distinct from the legacy [Installation] used by the privileged
 * [PushApi]. It never carries a raw device token: Core returns only [deviceTokenSuffix], the
 * MASKED last characters of the token, so a response — and this object's `toString()` — can be
 * logged without leaking the credential. The raw token is known only to the caller that sent it.
 *
 * Every field but the ids may be absent or `null`; ids are [Long] because Core ids are `bigint`.
 *
 * @property id The installation's id.
 * @property appId The app the installation belongs to.
 * @property deviceTokenSuffix The last few characters of the device token (masked); the raw
 *   token is NEVER returned by Core.
 * @property deviceType One of `ios`, `android`, `web`, `desktop`.
 * @property appUserId The owning app user's id, taken from the session — never sent by the client.
 * @property appVersion The app version recorded at register/update time.
 * @property locale The locale recorded at register/update time.
 * @property pushType The push transport, e.g. `fcm` or `apns`.
 * @property createdAt ISO-8601, or `null`.
 * @property updatedAt ISO-8601, or `null`.
 */
data class MoziaInstallation(
    val id: Long,
    @SerializedName("app_id") val appId: Long,
    @SerializedName("device_token_suffix") val deviceTokenSuffix: String? = null,
    @SerializedName("device_type") val deviceType: String? = null,
    @SerializedName("app_user_id") val appUserId: Long? = null,
    @SerializedName("app_version") val appVersion: String? = null,
    val locale: String? = null,
    @SerializedName("push_type") val pushType: String? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
)

/** Envelope for the self-install endpoints: `{"success":true,"data":{InstallationResource}}`. */
data class InstallationEnvelope(
    val success: Boolean = true,
    val data: MoziaInstallation,
)

/** Response of `DELETE /me/installation`: `{"success":true,"message":"..."}`. */
data class InstallationRemovedResponse(
    val success: Boolean = true,
    val message: String? = null,
)

/**
 * Self-management of the CALLER'S OWN device installation (Core 1.3.0 and later).
 *
 * Unlike [PushApi], which needs a server key and is unavailable to a client SDK, these calls
 * authenticate with the ordinary client credentials already on the [MoziaConfig]: the public
 * app key (`X-Mozia-App-Key`) plus the app-user session (`X-Mozia-Session-Token`). NO server
 * key is ever sent. The owner of the installation is taken from the session — there is no
 * `app_user_id` field and the SDK never sends one.
 *
 * A push token is NOT an ownership credential. You can only ever act on "my current device",
 * addressed by the session; arbitrary installation ids cannot authorize self-management.
 * Reclaiming a token that another logged-in user owns requires that user to [remove] first,
 * so a register/rotate that collides surfaces as a 409 ([MoziaError.INSTALLATION_OWNERSHIP_CONFLICT]
 * on register, [MoziaError.INSTALLATION_TOKEN_CONFLICT] on rotation).
 *
 * Endpoints (`{appId}` is a positive integer):
 *  - [register]       → `POST   /api/apps/{appId}/me/installation`  (201)
 *  - [updateToken] / [updateMetadata] → `PATCH /api/apps/{appId}/me/installation` (200)
 *  - [remove]         → `DELETE /api/apps/{appId}/me/installation`  (200)
 *
 * Local refusals (status 0, no request sent):
 *  - [MoziaError.UNAUTHENTICATED] when no session is configured,
 *  - [MoziaError.INVALID_ARGUMENT] for an empty `deviceToken` or an empty metadata update.
 *
 * NOTE: this requires Core 1.3.0. It is UNRELEASED against the published 1.1.0 server.
 */
class InstallationsApi(private val config: MoziaConfig) {

    /**
     * Register (or re-register) the caller's own device.
     *
     * @param deviceToken The provider token (e.g. the FCM token), required, at most 255 chars.
     * @param deviceType One of `ios`, `android`, `web`, `desktop`; defaults to `android`.
     * @param pushType Optional transport, e.g. `fcm`.
     * @param appVersion Optional, at most 50 chars.
     * @param locale Optional, at most 10 chars.
     */
    suspend fun register(
        appId: AppId,
        deviceToken: String,
        deviceType: String = "android",
        pushType: String? = null,
        appVersion: String? = null,
        locale: String? = null,
    ): MoziaInstallation {
        requireSession()
        requireDeviceToken(deviceToken)
        if (deviceType.isBlank()) throw invalidArgument("deviceType must not be empty.")
        val body = installationBody(
            "device_token" to deviceToken,
            "device_type" to deviceType,
            "push_type" to pushType,
            "app_version" to appVersion,
            "locale" to locale,
        )
        val env: InstallationEnvelope = request(config, appPath(appId, "/me/installation"), "POST", body)
        return env.data
    }

    /**
     * Rotate the device token of the caller's own installation. Sends ONLY `device_token`.
     */
    suspend fun updateToken(appId: AppId, deviceToken: String): MoziaInstallation {
        requireSession()
        requireDeviceToken(deviceToken)
        val body = installationBody("device_token" to deviceToken)
        val env: InstallationEnvelope = request(config, appPath(appId, "/me/installation"), "PATCH", body)
        return env.data
    }

    /**
     * Update metadata of the caller's own installation. At least one field must be supplied;
     * only the non-null fields are sent. The device token is not changed here (use [updateToken]).
     */
    suspend fun updateMetadata(
        appId: AppId,
        deviceType: String? = null,
        pushType: String? = null,
        appVersion: String? = null,
        locale: String? = null,
    ): MoziaInstallation {
        requireSession()
        val body = installationBody(
            "device_type" to deviceType,
            "push_type" to pushType,
            "app_version" to appVersion,
            "locale" to locale,
        )
        if (body == "{}") throw invalidArgument("updateMetadata requires at least one field to change.")
        val env: InstallationEnvelope = request(config, appPath(appId, "/me/installation"), "PATCH", body)
        return env.data
    }

    /** Remove the caller's own installation. */
    suspend fun remove(appId: AppId): InstallationRemovedResponse {
        requireSession()
        return request(config, appPath(appId, "/me/installation"), "DELETE")
    }

    private fun requireSession() {
        if (config.sessionToken.isNullOrBlank()) {
            throw MoziaError(
                "An app-user session is required to manage this device's installation.",
                0,
                MoziaError.UNAUTHENTICATED,
            )
        }
    }

    private fun requireDeviceToken(deviceToken: String) {
        if (deviceToken.isBlank()) throw invalidArgument("deviceToken must not be empty.")
    }

    private fun invalidArgument(message: String): MoziaError =
        MoziaError(message, 0, MoziaError.INVALID_ARGUMENT)

    /**
     * Serialise only the non-null pairs as a JSON object. `null` means "field not supplied"
     * (never send `null` to clear), and `app_user_id` is intentionally never a key here.
     */
    private fun installationBody(vararg pairs: Pair<String, String?>): String {
        val map = LinkedHashMap<String, String>()
        for ((key, value) in pairs) if (value != null) map[key] = value
        return gson.toJson(map)
    }
}
