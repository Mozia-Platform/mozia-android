package io.mozia.sdk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File as JvmFile

data class FileListResponse(
    val data: List<File>,
    val meta: FileListMeta? = null
) {
    data class FileListMeta(
        val total: Int? = null,
        val limit: Int? = null,
        val skip: Int? = null
    )
}

data class FileResponse(val data: File)

class FilesApi(private val config: MoziaConfig) {
    suspend fun list(appId: AppId, limit: Int = 20, offset: Int = 0): FileListResponse =
        request(config, appPath(appId, "/files"), query = listOf("limit" to "$limit", "skip" to "$offset"))

    suspend fun upload(appId: AppId, file: JvmFile, filename: String? = null): FileResponse =
        uploadBytes(appId, file.readBytes(), filename ?: file.name)

    suspend fun uploadBytes(appId: AppId, data: ByteArray, filename: String = "file"): FileResponse {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", filename, data.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        return requestWithBody(config, appPath(appId, "/files"), "POST", body)
    }

    suspend fun downloadBytes(appId: AppId, fileId: Long): ByteArray = withContext(Dispatchers.IO) {
        val request = authorizedRequest(config, appPath(appId, "/files/$fileId"), accept = "application/octet-stream")
            .get()
            .build()
        execute(request).use { response ->
            // A refusal is Core's JSON envelope like any other route's. This used to throw
            // a bare "File download failed" and drop the envelope's code and message, so a
            // caller could not tell NOT_FOUND from FORBIDDEN from RATE_LIMIT.
            if (!response.isSuccessful) throw errorFrom(response)
            try {
                response.body?.bytes() ?: ByteArray(0)
            } catch (e: java.io.IOException) {
                throw MoziaError("Network request failed while downloading", 0, MoziaError.NETWORK_ERROR, cause = e)
            }
        }
    }

    @Deprecated("A bare URL is not authenticated. Use downloadBytes instead.")
    fun getUrl(appId: AppId, fileId: Long): String =
        config.baseUrl + appPath(appId, "/files/$fileId")

    suspend fun delete(appId: AppId, fileId: Long) {
        request<Unit>(config, appPath(appId, "/files/$fileId"), "DELETE")
    }
}
