package io.mozia.sdk

import com.google.gson.JsonElement

data class FunctionResponse(
    val data: FunctionResult
) {
    data class FunctionResult(
        val result: JsonElement?
    )
}

class FunctionsApi(private val config: MoziaConfig) {
    suspend fun invoke(appId: AppId, name: String, params: Map<String, Any> = emptyMap()): FunctionResponse =
        request(config, appPath(appId, "/functions/$name"), "POST", gson.toJson(mapOf("params" to params)))
}
