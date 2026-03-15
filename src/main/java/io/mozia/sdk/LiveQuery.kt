package io.mozia.sdk

import com.google.gson.annotations.SerializedName

data class SubscribeResponse(
    val data: SubscribeData
) {
    data class SubscribeData(
        @SerializedName("subscription_id") val subscriptionId: String,
        val channel: String,
        val collection: String
    )
}

class LiveQueryApi(private val config: MoziaConfig) {
    suspend fun subscribe(
        appId: AppId,
        collection: String,
        where: Map<String, Any>? = null,
        order: String? = null
    ): suspend () -> Unit {
        val payload = mutableMapOf<String, Any>("collection" to collection)
        where?.let { payload["where"] = it }
        order?.let { payload["order"] = it }
        val res: SubscribeResponse = request(config, appPath(appId, "/realtime/subscribe"), "POST", gson.toJson(payload))
        val subId = res.data.subscriptionId
        return suspend {
            request<Unit>(
                config,
                appPath(appId, "/realtime/unsubscribe"),
                "POST",
                gson.toJson(mapOf("collection" to collection, "subscription_id" to subId))
            )
        }
    }
}
