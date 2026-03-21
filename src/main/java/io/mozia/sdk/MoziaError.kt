package io.mozia.sdk

/**
 * API error with status code and optional validation errors.
 */
class MoziaError(
    message: String,
    val status: Int,
    val code: String? = null,
    val errors: Map<String, List<String>>? = null
) : Exception(message)
