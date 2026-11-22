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
 * @param realtime Where the deployment's realtime (Reverb) WebSocket server listens.
 *   Required for [LiveQueryApi.subscribe]; there is no default.
 */
data class MoziaConfig @JvmOverloads constructor(
    val serverURL: String,
    val appKey: String,
    val sessionToken: String? = null,
    val realtime: RealtimeConfig? = null,
) {
    val baseUrl: String = serverURL.removeSuffix("/")
}

/**
 * The realtime WebSocket server of a Mozia Core deployment: Laravel Reverb, speaking the
 * Pusher protocol 7. The values are the deployment's `REVERB_APP_KEY` and the host, port
 * and scheme clients reach Reverb on. None of them is defaulted: a guessed key or port
 * connects to the wrong server or to none.
 *
 * @param key The Reverb app key (public; it is part of the WebSocket URL).
 * @param host Host name or address of the WebSocket server.
 * @param port Port of the WebSocket server.
 * @param useTLS `true` for `wss://`, `false` for `ws://`.
 * @param heartbeatIntervalMillis How often the subscription is refreshed with
 *   `POST /realtime/heartbeat`. Core drops a connection after 120 s without one.
 * @param connectTimeoutMillis How long the socket handshake, and separately the channel
 *   join, may take.
 * @param activityTimeoutMillis Upper bound for the idle time before a `pusher:ping`; the
 *   server's `activity_timeout` is used when it is shorter.
 * @param pongTimeoutMillis How long to wait for any message after a ping before the
 *   connection is considered lost.
 * @param reconnectBaseDelayMillis First reconnect delay; doubled per failed attempt.
 * @param reconnectMaxDelayMillis Upper bound of the reconnect delay.
 */
data class RealtimeConfig @JvmOverloads constructor(
    val key: String,
    val host: String,
    val port: Int,
    val useTLS: Boolean,
    val heartbeatIntervalMillis: Long = 60_000,
    val connectTimeoutMillis: Long = 15_000,
    val activityTimeoutMillis: Long = 120_000,
    val pongTimeoutMillis: Long = 30_000,
    val reconnectBaseDelayMillis: Long = 1_000,
    val reconnectMaxDelayMillis: Long = 30_000,
) {
    init {
        require(key.isNotBlank()) { "RealtimeConfig.key is required" }
        require(host.isNotBlank()) { "RealtimeConfig.host is required" }
        require(port in 1..65535) { "RealtimeConfig.port must be 1..65535" }
    }
}
