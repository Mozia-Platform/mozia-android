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

class PushApi(private val config: MoziaConfig) {
    suspend fun send(appId: AppId, payload: PushPayload): PushSendResponse =
        request(config, appPath(appId, "/push/send"), "POST", gson.toJson(payload))

    suspend fun register(
        appId: AppId,
        deviceToken: String,
        deviceType: String = "android",
        appUserId: Long? = null,
        appVersion: String? = null,
        locale: String? = null,
        pushType: String? = null
    ): InstallationResponse {
        val params = mutableMapOf<String, Any>(
            "device_token" to deviceToken,
            "device_type" to deviceType
        )
        appUserId?.let { params["app_user_id"] = it }
        appVersion?.let { params["app_version"] = it }
        locale?.let { params["locale"] = it }
        pushType?.let { params["push_type"] = it }
        return request(config, appPath(appId, "/installations"), "POST", gson.toJson(params))
    }
}
