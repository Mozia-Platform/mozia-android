package io.mozia.sdk

/**
 * Configuration for the Mozia client.
 *
 * @param serverURL Base URL of the Mozia API (e.g. https://api.mozia.io)
 * @param appKey App Key (REST API Key) for authentication
 * @param sessionToken Optional session token for app user authentication
 */
data class MoziaConfig(
    val serverURL: String,
    val appKey: String,
    val sessionToken: String? = null
) {
    val baseUrl: String = serverURL.removeSuffix("/")
}
