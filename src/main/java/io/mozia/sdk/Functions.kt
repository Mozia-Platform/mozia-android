package io.mozia.sdk

import com.google.gson.JsonElement

data class FunctionResponse(
    val data: FunctionResult
) {
    data class FunctionResult(
        val result: JsonElement?
    )
}

/**
 * Cloud Functions are not available to a client SDK.
 *
 * In Mozia Core 1.0 `functions/{name}` is served only behind a server key
 * (`X-Mozia-Api-Key`) or a dashboard session, and cloud code answers 503
 * CLOUD_CODE_DISABLED even then. A server key must never ship in an app, so [invoke] is
 * kept for source compatibility only: it fails locally with
 * [MoziaError.CLIENT_UNSUPPORTED] (status 0) and sends no request.
 */
class FunctionsApi(private val config: MoziaConfig) {
    @Deprecated("functions.invoke requires a server key and is not available to client SDKs in Mozia Core 1.0. Always throws MoziaError(CLIENT_UNSUPPORTED).")
    @Suppress("UNUSED_PARAMETER")
    suspend fun invoke(appId: AppId, name: String, params: Map<String, Any> = emptyMap()): FunctionResponse =
        throw clientUnsupported("functions.invoke")
}
