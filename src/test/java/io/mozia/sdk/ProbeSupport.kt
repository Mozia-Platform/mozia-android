package io.mozia.sdk

import okhttp3.mockwebserver.MockWebServer

/**
 * Client configuration for the contract probes, pointed at [server]. The realtime settings
 * did not exist at baseline (the SDK had no socket). With the fake Reverb answering the
 * close handshake (CoreContractProbeTest), they are the only changes to the probe harness
 * between the baseline run and now; no assertion changed.
 */
fun probeConfig(server: MockWebServer, sessionToken: String?): MoziaConfig = MoziaConfig(
    serverURL = server.url("/").toString().trimEnd('/'),
    appKey = "probe-app-key",
    sessionToken = sessionToken,
    realtime = RealtimeConfig(
        key = "probe-key",
        host = server.hostName,
        port = server.port,
        useTLS = false,
        connectTimeoutMillis = 5_000,
    ),
)
