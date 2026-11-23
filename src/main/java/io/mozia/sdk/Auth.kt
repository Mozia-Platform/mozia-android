package io.mozia.sdk

import com.google.gson.annotations.SerializedName

data class AuthResponse(
    val success: Boolean,
    val data: AuthData,
    val message: String? = null
) {
    data class AuthData(
        val user: AuthUser,
        @SerializedName("session_token") val sessionToken: String,
        val session: SessionInfo? = null,
        val installation: InstallationInfo? = null
    ) {
        data class AuthUser(
            val id: Long,
            val name: String? = null,
            val email: String? = null
        )
        data class SessionInfo(
            val id: Long,
            @SerializedName("expires_at") val expiresAt: String? = null
        )
        data class InstallationInfo(
            val id: Long,
            @SerializedName("device_type") val deviceType: String? = null
        )
    }
}

data class MeResponse(
    val success: Boolean,
    val data: MeData
) {
    data class MeData(
        val user: AuthResponse.AuthData.AuthUser
    )
}

data class LogoutResponse(
    val success: Boolean,
    val message: String? = null
)

class AuthApi(private val config: MoziaConfig) {
    suspend fun signup(appId: AppId, params: SignupParams): AuthResponse =
        request(config, appPath(appId, "/auth/signup"), "POST", gson.toJson(params))

    suspend fun login(appId: AppId, params: LoginParams): AuthResponse =
        request(config, appPath(appId, "/auth/login"), "POST", gson.toJson(params))

    suspend fun logout(appId: AppId, deleteInstallation: Boolean = false): LogoutResponse =
        request(config, appPath(appId, "/auth/logout"), "POST", """{"delete_installation":$deleteInstallation}""")

    suspend fun me(appId: AppId): MeResponse =
        request(config, appPath(appId, "/auth/me"))
}
