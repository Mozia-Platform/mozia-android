package io.mozia.sdk

/**
 * Every failure the SDK reports, from the server or from the client itself.
 *
 * A server refusal carries Core's envelope `{success:false, message, code, errors?}`:
 * [status] is the HTTP status, [code] the envelope code (`VALIDATION_ERROR`, `FORBIDDEN`,
 * `NOT_FOUND`, `RATE_LIMIT`, `PAYLOAD_TOO_LARGE`, `REALTIME_UNAVAILABLE`, ...), [errors]
 * the per-field validation messages and [retryAfter] the `Retry-After` header of a 429 in
 * seconds. A 409 without a body code reports [CONFLICT]; every other code-less refusal
 * leaves [code] null. A body that is not JSON, or a `null` message, still produces a
 * MoziaError with a generic message rather than an exception from the parser.
 *
 * A failure raised on the device has [status] 0: [NETWORK_ERROR] (the request did not
 * complete; see [cause]), [CLIENT_UNSUPPORTED] (a server-key feature, refused without a
 * request), [PAYLOAD_TOO_LARGE] (a file over the 50 MiB upload limit, refused before
 * upload), and the realtime codes documented on [LiveQueryApi].
 */
class MoziaError @JvmOverloads constructor(
    message: String,
    val status: Int,
    val code: String? = null,
    val errors: Map<String, List<String>>? = null,
    /** Seconds to wait before retrying, from a `Retry-After` header (429 responses). */
    val retryAfter: Long? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {

    override fun toString(): String =
        "MoziaError(status=$status, code=$code, message=$message)"

    companion object {
        // Raised by the client, never sent by Core.
        const val CLIENT_UNSUPPORTED = "CLIENT_UNSUPPORTED"
        const val NETWORK_ERROR = "NETWORK_ERROR"
        const val INVALID_RESPONSE = "INVALID_RESPONSE"

        /** A device-side argument check failed (e.g. an empty `deviceToken`); no request was sent. */
        const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
        const val REALTIME_NOT_CONFIGURED = "REALTIME_NOT_CONFIGURED"
        const val REALTIME_TRANSPORT_UNAVAILABLE = "REALTIME_TRANSPORT_UNAVAILABLE"
        const val REALTIME_SUBSCRIPTION_EXPIRED = "REALTIME_SUBSCRIPTION_EXPIRED"

        // Core envelope codes the SDK itself refers to.
        const val UNAUTHENTICATED = "UNAUTHENTICATED"
        const val FORBIDDEN = "FORBIDDEN"
        const val NOT_FOUND = "NOT_FOUND"
        const val VALIDATION_ERROR = "VALIDATION_ERROR"
        const val RATE_LIMIT = "RATE_LIMIT"
        const val PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
        const val REALTIME_UNAVAILABLE = "REALTIME_UNAVAILABLE"

        /** A 409 whose body has no code (a proxy, or an older Core). */
        const val CONFLICT = "CONFLICT"

        /** 409 on delete: another record still points at this one through a `restrict` relation. */
        const val RELATION_DELETE_RESTRICTED = "RELATION_DELETE_RESTRICTED"

        /** 409 on register: the device token is already owned by another logged-in app user. */
        const val INSTALLATION_OWNERSHIP_CONFLICT = "INSTALLATION_OWNERSHIP_CONFLICT"

        /** 409 on token rotation: the new token already names another device. */
        const val INSTALLATION_TOKEN_CONFLICT = "INSTALLATION_TOKEN_CONFLICT"
    }
}
