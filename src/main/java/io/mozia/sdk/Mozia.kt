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
    val functions: FunctionsApi = FunctionsApi(config)
    val livequery: LiveQueryApi = LiveQueryApi(config)

    /**
     * Create a new client with the given session token.
     */
    fun withSession(sessionToken: String): Mozia =
        Mozia(config.copy(sessionToken = sessionToken))
}
