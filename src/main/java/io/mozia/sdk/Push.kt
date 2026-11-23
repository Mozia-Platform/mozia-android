package io.mozia.sdk

data class PushSendResponse(
    val data: PushSendData
) {
    data class PushSendData(
        val queued: Int,
        val message: String
    )
}

data class InstallationResponse(val data: Installation)

/**
 * Push notifications are not available to a client SDK.
 *
 * In Mozia Core 1.0 `push/send` and `installations` are served only behind a server key
 * (`X-Mozia-Api-Key`) or a dashboard session, and push itself answers 501
 * PUSH_UNAVAILABLE even then. A server key must never ship in an app, so these methods are
 * kept for source compatibility only: they fail locally with
 * [MoziaError.CLIENT_UNSUPPORTED] (status 0) and send no request.
 */
class PushApi(private val config: MoziaConfig) {
    @Deprecated("push.send requires a server key and is not available to client SDKs in Mozia Core 1.0. Always throws MoziaError(CLIENT_UNSUPPORTED).")
    @Suppress("UNUSED_PARAMETER")
    suspend fun send(appId: AppId, payload: PushPayload): PushSendResponse =
        throw clientUnsupported("push.send")

    @Deprecated("push.register requires a server key and is not available to client SDKs in Mozia Core 1.0. Always throws MoziaError(CLIENT_UNSUPPORTED).")
    @Suppress("UNUSED_PARAMETER")
    suspend fun register(
        appId: AppId,
        deviceToken: String,
        deviceType: String = "android",
        appUserId: Long? = null,
        appVersion: String? = null,
        locale: String? = null,
        pushType: String? = null
    ): InstallationResponse =
        throw clientUnsupported("push.register")
}

/** D1: the local refusal of a feature that needs a server key. No request is made. */
internal fun clientUnsupported(feature: String): MoziaError = MoziaError(
    "$feature requires a server key and is not available to client SDKs in Mozia Core 1.0.",
    0,
    MoziaError.CLIENT_UNSUPPORTED,
)
