package io.mozia.sdk

/**
 * Configuration for the Mozia client.
 *
 * @param serverURL Base URL of the Mozia API (e.g. https://your-mozia-server.com)
 * @param appKey App key for authentication. In a client application this must be a PUBLIC
 *   key type (javascript_key, client_key or dotnet_key). Never ship a secret key —
 *   rest_api_key, master_key, webhook_key or file_key — in an APK: it can be read out of
 *   the shipped binary and carries write access to every record in the app.
 * @param sessionToken App-user session token. REQUIRED for record writes and file
 *   uploads, which a public key alone is never authorized to perform. It also reaches
 *   collections granted to app users rather than those granted to public keys; neither
 *   is granted by default.
 */
data class MoziaConfig(
    val serverURL: String,
    val appKey: String,
    val sessionToken: String? = null
) {
    val baseUrl: String = serverURL.removeSuffix("/")
}
