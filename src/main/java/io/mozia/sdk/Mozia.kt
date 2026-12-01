package io.mozia.sdk

/**
 * Main Mozia SDK client.
 */
class Mozia(config: MoziaConfig) {
    val config: MoziaConfig = config
    val auth: AuthApi = AuthApi(config)
    val records: RecordsApi = RecordsApi(config)
    val files: FilesApi = FilesApi(config)
    val push: PushApi = PushApi(config)

    /**
     * Self-management of this device's push installation (Core 1.3.0+): register, rotate the
     * token, update metadata and remove, all scoped to the current app-user session. Unlike
     * [push], this needs no server key.
     */
    val installations: InstallationsApi = InstallationsApi(config)
    val functions: FunctionsApi = FunctionsApi(config)
    val livequery: LiveQueryApi = LiveQueryApi(config)

    /**
     * Create a new client with the given session token.
     */
    fun withSession(sessionToken: String): Mozia =
        Mozia(config.copy(sessionToken = sessionToken))
}
