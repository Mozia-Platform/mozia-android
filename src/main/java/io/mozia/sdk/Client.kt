package io.mozia.sdk

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.lang.reflect.Type
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

internal val gson = Gson()
internal val httpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

private val JSON = "application/json".toMediaType()

/**
 * App identifier — use Int or String.
 */
typealias AppId = Any

fun appPath(appId: AppId, path: String): String =
    "/api/apps/${appId}$path"

/**
 * Thin HTTP wrapper for Mozia API requests.
 */
internal suspend inline fun <reified T> request(
    config: MoziaConfig,
    path: String,
    method: String = "GET",
    body: String? = null
): T {
    val requestBody = when (method) {
        "GET", "DELETE" -> null
        else -> (body ?: "{}").toRequestBody(JSON)
    }
    // TypeToken, not T::class.java: the class literal erases the generic argument, so a
    // PaginatedResponse<MoziaRecord> parsed as a raw type and Gson filled `data` with its
    // own LinkedTreeMap. That survived parsing and threw ClassCastException later, at the
    // caller's first element access. T is reified here, so the TypeToken captures the
    // full generic type.
    @Suppress("UNCHECKED_CAST")
    return send(config, path, method, requestBody, object : TypeToken<T>() {}.type) as T
}

internal suspend inline fun <reified T> requestWithBody(
    config: MoziaConfig,
    path: String,
    method: String,
    requestBody: RequestBody
): T {
    @Suppress("UNCHECKED_CAST")
    return send(config, path, method, requestBody, object : TypeToken<T>() {}.type) as T
}

/** Request builder carrying the client credentials: app key, and the session when set. */
internal fun authorizedRequest(config: MoziaConfig, path: String, accept: String = "application/json"): Request.Builder {
    val builder = Request.Builder()
        .url(config.baseUrl + path)
        .header("Accept", accept)
        .header("X-Mozia-App-Key", config.appKey)
    config.sessionToken?.let { builder.header("X-Mozia-Session-Token", it) }
    return builder
}

/**
 * Runs [request]. A transport failure (no route, refused connection, timeout, TLS) becomes
 * a [MoziaError] with status 0 and [MoziaError.NETWORK_ERROR], so callers handle one type.
 */
internal fun execute(request: Request): Response =
    try {
        httpClient.newCall(request).execute()
    } catch (e: IOException) {
        throw MoziaError("Network request failed: ${e.message ?: e.javaClass.simpleName}", 0, MoziaError.NETWORK_ERROR, cause = e)
    }

internal suspend fun send(
    config: MoziaConfig,
    path: String,
    method: String,
    requestBody: RequestBody?,
    type: Type,
): Any = withContext(Dispatchers.IO) {
    val request = authorizedRequest(config, path).method(method, requestBody).build()
    // `use`: the body is closed on every path, including a 204 and a throw.
    execute(request).use { response ->
        if (!response.isSuccessful) throw errorFrom(response)
        if (type == Unit::class.java) return@use Unit
        val text = try {
            response.body?.string()
        } catch (e: IOException) {
            throw MoziaError("Network request failed while reading the response", 0, MoziaError.NETWORK_ERROR, cause = e)
        }
        if (text.isNullOrBlank()) {
            throw MoziaError("Empty response body (HTTP ${response.code})", response.code, MoziaError.INVALID_RESPONSE)
        }
        try {
            gson.fromJson<Any>(text, type)
                ?: throw MoziaError("Empty response body (HTTP ${response.code})", response.code, MoziaError.INVALID_RESPONSE)
        } catch (e: JsonParseException) {
            throw MoziaError("Unreadable response body (HTTP ${response.code})", response.code, MoziaError.INVALID_RESPONSE, cause = e)
        }
    }
}

/**
 * Core's error envelope `{success:false, message, code, errors?}` as a [MoziaError].
 *
 * Null-safe throughout (D3). `"message": null` used to reach `JsonElement.asString` on a
 * JsonNull, which throws UnsupportedOperationException: the client crashed from inside the
 * error path instead of reporting the failure it had been handed. Any field may be absent,
 * null or of an unexpected JSON type, and the body may not be JSON at all (an HTML 413 from
 * a proxy); each falls back instead of throwing.
 */
internal fun errorFrom(response: Response): MoziaError {
    val status = response.code
    val text = try { response.body?.string() } catch (_: IOException) { null }
    val envelope = try {
        text?.let { JsonParser.parseString(it) }?.takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: JsonParseException) {
        null
    }
    val message = envelope?.stringOrNull("message") ?: "Request failed: $status"
    val code = envelope?.stringOrNull("code")
    // Tolerant on purpose. A server with nothing to say for a field answers `"errors": []`,
    // and a field may carry one string instead of a list.
    val errors = (envelope?.get("errors") as? JsonObject)?.entrySet()?.associate { (field, value) ->
        field to when {
            value.isJsonArray -> value.asJsonArray.mapNotNull { it.primitiveStringOrNull() }
            else -> listOfNotNull(value.primitiveStringOrNull())
        }
    }
    return MoziaError(message, status, code, errors, parseRetryAfter(response.header("Retry-After")))
}

private fun JsonObject.stringOrNull(key: String): String? = get(key)?.primitiveStringOrNull()

private fun JsonElement.primitiveStringOrNull(): String? =
    if (isJsonPrimitive) asString else null

/** `Retry-After` is either delta-seconds or an HTTP-date (RFC 9110 §10.2.3). */
internal fun parseRetryAfter(value: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    v.toLongOrNull()?.let { return if (it >= 0) it else null }
    val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("GMT")
        isLenient = false
    }
    return try {
        val at = format.parse(v)?.time ?: return null
        maxOf(0L, (at - nowMillis + 999) / 1000)
    } catch (_: ParseException) {
        null
    }
}
