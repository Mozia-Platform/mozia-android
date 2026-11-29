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

/**
 * A record as Core's `RecordResource` returns it.
 *
 * Ids are [Long]: Core ids are `bigint`, and an `Int` failed to decode past 2^31.
 *
 * @property data The fields visible to the caller (hidden fields are left out). Integral
 *   JSON numbers decode as [Long], others as [Double].
 * @property acl The record's ACL. Core returns it only to principals that may change it —
 *   for an app user, the record's creator — and leaves it out otherwise (`null` here).
 * @property isOwner Whether the signed-in app user created the record. Only the creator may
 *   pass an `acl` on update. Sent for app-user sessions only.
 * @property createdBy The creating app user's id, sent alongside [acl].
 * @property included Related records requested with `include`.
 * @property createdAt ISO-8601, or `""` when Core sent `null` (rows imported without
 *   timestamps; records written through the API always have one).
 * @property readable `false` when Core withheld the record's content: a create, update or
 *   patch by a caller that may write the record but not read it returns only the record's
 *   identity and timestamps (Core 1.1.2). [data] is then empty and [acl], [isOwner],
 *   [createdBy] and [included] are null; that does not mean the record is empty. Keep what
 *   you sent, or read the record with a principal that may. `true` for every other response.
 */
data class MoziaRecord(
    val id: Long,
    @SerializedName("collection_id") val collectionId: Long,
    val data: Map<String, Any?>,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("updated_at") val updatedAt: String,
    @SerializedName("app_id") val appId: Long? = null,
    val acl: Map<String, Any?>? = null,
    @SerializedName("is_owner") val isOwner: Boolean? = null,
    @SerializedName("created_by") val createdBy: Long? = null,
    val included: Map<String, Any?>? = null,
    val readable: Boolean = true,
) {
    /**
     * The 1.0.x primary constructor, kept for binary compatibility only.
     *
     * Same parameters and defaults as before [readable] existed, so code compiled against
     * 1.0.x still links: Java and Kotlin calls with every argument use this signature, and
     * Kotlin calls that left arguments out use the default-argument constructor generated
     * for it. Hidden from source, where the primary constructor (with `readable = true`)
     * covers every such call; this is why it is not a visible overload, which would make
     * calls that rely on defaults ambiguous.
     */
    @Deprecated("Binary compatibility with mozia-android 1.0.x", level = DeprecationLevel.HIDDEN)
    constructor(
        id: Long,
        collectionId: Long,
        data: Map<String, Any?>,
        createdAt: String,
        updatedAt: String,
        appId: Long? = null,
        acl: Map<String, Any?>? = null,
        isOwner: Boolean? = null,
        createdBy: Long? = null,
        included: Map<String, Any?>? = null,
    ) : this(id, collectionId, data, createdAt, updatedAt, appId, acl, isOwner, createdBy, included, true)
}

/** File metadata as Core's `FileResource` returns it. Core never returns a storage path. */
data class File(
    val id: Long,
    @SerializedName("app_id") val appId: Long,
    val filename: String,
    @Deprecated("Core does not return storage paths; always null.")
    val path: String? = null,
    @SerializedName("mime_type") val mimeType: String,
    val size: Long,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("app_user_id") val appUserId: Long? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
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
    @SerializedName("user_ids") val userIds: List<Long>? = null,
    val channels: List<String>? = null
)

data class Installation(
    val id: Long,
    @SerializedName("app_id") val appId: Long,
    val platform: String,
    val token: String,
    @SerializedName("user_id") val userId: Long? = null,
    val channels: List<String>? = null,
    @SerializedName("created_at") val createdAt: String
)
