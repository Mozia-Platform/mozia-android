package io.mozia.sdk

import com.google.gson.annotations.SerializedName

data class PaginatedResponse<T>(
    val data: List<T>,
    val meta: PaginationMeta? = null
) {
    data class PaginationMeta(
        val total: Int? = null,
        val limit: Int? = null,
        val skip: Int? = null,
        @SerializedName("next_cursor") val nextCursor: String? = null,
        @SerializedName("prev_cursor") val prevCursor: String? = null
    )
}

/**
 * Record query options, sent as Core's query parameters (`RecordQueryParser`).
 *
 * @param where Conditions as a JSON object, e.g. `mapOf("status" to "active")`,
 *   `mapOf("n" to mapOf("\$gte" to 5))`, `mapOf("\$or" to listOf(...))`. A `null` value is
 *   sent as JSON `null`.
 * @param order One field, `-` prefixed for descending, e.g. `-created_at`.
 * @param cursor An opaque `next_cursor`/`prev_cursor` from a previous page's meta.
 * @param cursorDirection `after` (default on the server) or `before`.
 * @param includeTotal `false` omits `meta.total` (cheaper on large collections).
 */
data class QueryParams(
    val where: Map<String, Any?>? = null,
    val order: String? = null,
    val limit: Int? = null,
    val skip: Int? = null,
    val cursor: String? = null,
    @SerializedName("cursor_direction") val cursorDirection: String? = null,
    @SerializedName("include_total") val includeTotal: Boolean? = null
)

data class MoziaRecord(
    val id: Int,
    @SerializedName("collection_id") val collectionId: Int,
    val data: Map<String, Any>,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("updated_at") val updatedAt: String
)

data class File(
    val id: Int,
    @SerializedName("app_id") val appId: Int,
    val filename: String,
    val path: String? = null,
    @SerializedName("mime_type") val mimeType: String,
    val size: Int,
    @SerializedName("created_at") val createdAt: String
)

/**
 * Optional device metadata recorded against the session and used to create or update a
 * push installation. Only these three fields are accepted by the server.
 */
data class DeviceInfo(
    @SerializedName("device_name") val deviceName: String? = null,
    val os: String? = null,
    val browser: String? = null
)

/**
 * App-user signup payload.
 *
 * Everything but [deviceInfo] is required, and [passwordConfirmation] is not a
 * formality: the server validates `password` with `confirmed`, so a signup without it
 * is rejected with 422 rather than quietly accepted.
 */
data class SignupParams(
    val name: String,
    val email: String,
    val password: String,
    /** Must equal [password]. Sent as `password_confirmation`. */
    @SerializedName("password_confirmation") val passwordConfirmation: String,
    @SerializedName("device_info") val deviceInfo: DeviceInfo? = null
)

data class LoginParams(
    val email: String,
    val password: String,
    @SerializedName("device_info") val deviceInfo: DeviceInfo? = null
)

data class PushPayload(
    val title: String,
    val body: String,
    val data: Map<String, Any>? = null,
    @SerializedName("user_ids") val userIds: List<Int>? = null,
    val channels: List<String>? = null
)

data class Installation(
    val id: Int,
    @SerializedName("app_id") val appId: Int,
    val platform: String,
    val token: String,
    @SerializedName("user_id") val userId: Int? = null,
    val channels: List<String>? = null,
    @SerializedName("created_at") val createdAt: String
)
