package io.mozia.sdk

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

internal val gson = Gson()
internal val httpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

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
): T = withContext(Dispatchers.IO) {
    val url = config.baseUrl + path
    val builder = Request.Builder()
        .url(url)
        .addHeader("Accept", "application/json")
        .addHeader("X-Mozia-App-Key", config.appKey)

    config.sessionToken?.let { builder.addHeader("X-Mozia-Session-Token", it) }

    when (method) {
        "GET" -> builder.get()
        "POST" -> builder.post((body ?: "{}").toRequestBody("application/json".toMediaType()))
        "PUT" -> builder.put((body ?: "{}").toRequestBody("application/json".toMediaType()))
        "PATCH" -> builder.patch((body ?: "{}").toRequestBody("application/json".toMediaType()))
        "DELETE" -> builder.delete()
        else -> builder.get()
    }

    val response = httpClient.newCall(builder.build()).execute()

    if (!response.isSuccessful) {
        val errBody = response.body?.string() ?: "{}"
        val json = try { gson.fromJson(errBody, JsonObject::class.java) } catch (_: Exception) { JsonObject() }
        val message = json.get("message")?.asString ?: "Request failed: ${response.code}"
        val code = json.get("code")?.asString
        // Tolerant on purpose. A server with nothing to say for a field answers
        // `"errors": []`, and getAsJsonObject on an array throws IllegalStateException --
        // the client crashed from inside the error path instead of reporting the failure
        // it had been handed.
        val errors = (json.get("errors") as? JsonObject)?.entrySet()?.associate { e ->
            e.key to ((e.value as? JsonArray)?.map { it.asString } ?: emptyList())
        }
        throw MoziaError(message, response.code, code, errors)
    }

    if (response.code == 204) {
        @Suppress("UNCHECKED_CAST")
        Unit as T
    } else {
        val respBody = response.body?.string() ?: "{}"
        // TypeToken, not T::class.java: the class literal erases the generic argument,
        // so a PaginatedResponse<MoziaRecord> parsed as a raw type and Gson filled
        // `data` with its own LinkedTreeMap. That survived parsing and threw
        // ClassCastException later, at the caller's first element access. T is reified
        // here, so the TypeToken captures the full generic type.
        gson.fromJson(respBody, object : TypeToken<T>() {}.type)
    }
}

internal suspend inline fun <reified T> requestWithBody(
    config: MoziaConfig,
    path: String,
    method: String,
    requestBody: RequestBody
): T = withContext(Dispatchers.IO) {
    val url = config.baseUrl + path
    val builder = Request.Builder()
        .url(url)
        .addHeader("Accept", "application/json")
        .addHeader("X-Mozia-App-Key", config.appKey)
    config.sessionToken?.let { builder.addHeader("X-Mozia-Session-Token", it) }
    val response = httpClient.newCall(builder.method(method, requestBody).build()).execute()
    if (!response.isSuccessful) {
        val errBody = response.body?.string() ?: "{}"
        val json = try { gson.fromJson(errBody, JsonObject::class.java) } catch (_: Exception) { JsonObject() }
        val message = json.get("message")?.asString ?: "Request failed: ${response.code}"
        val code = json.get("code")?.asString
        // Tolerant on purpose. A server with nothing to say for a field answers
        // `"errors": []`, and getAsJsonObject on an array throws IllegalStateException --
        // the client crashed from inside the error path instead of reporting the failure
        // it had been handed.
        val errors = (json.get("errors") as? JsonObject)?.entrySet()?.associate { e ->
            e.key to ((e.value as? JsonArray)?.map { it.asString } ?: emptyList())
        }
        throw MoziaError(message, response.code, code, errors)
    }
    if (response.code == 204) {
        @Suppress("UNCHECKED_CAST")
        Unit as T
    } else {
        // Same reason as the branch above: the class literal would erase any generic
        // argument. This path returns non-generic types today, so it does not fail
        // yet -- which is exactly why it is worth not leaving behind.
        gson.fromJson(response.body?.string() ?: "{}", object : TypeToken<T>() {}.type)
    }
}
