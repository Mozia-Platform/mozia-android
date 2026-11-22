package io.mozia.sdk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLConnection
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

    /**
     * Uploads [file], streamed from disk: it is never read into memory as a whole.
     *
     * A file over [MAX_UPLOAD_BYTES] (50 MiB, Core's `UploadFileRequest` limit) is refused
     * before any byte is sent, with [MoziaError.PAYLOAD_TOO_LARGE] and status 0.
     *
     * @param contentType Stored by Core as the file's `mime_type` and served back on
     *   download. Defaults to a guess from the file name, else `application/octet-stream`.
     * @throws IllegalArgumentException if [file] is not a readable regular file.
     */
    suspend fun upload(
        appId: AppId,
        file: JvmFile,
        filename: String? = null,
        contentType: String? = null,
    ): FileResponse {
        require(file.isFile && file.canRead()) { "Not a readable file: ${file.path}" }
        val name = filename ?: file.name
        checkUploadSize(file.length())
        return uploadPart(appId, name, file.asRequestBody(mediaTypeFor(name, contentType)))
    }

    /** Uploads [data] as a file named [filename]. Same limit and [contentType] rule as [upload]. */
    suspend fun uploadBytes(
        appId: AppId,
        data: ByteArray,
        filename: String = "file",
        contentType: String? = null,
    ): FileResponse {
        checkUploadSize(data.size.toLong())
        return uploadPart(appId, filename, data.toRequestBody(mediaTypeFor(filename, contentType)))
    }

    private suspend fun uploadPart(appId: AppId, filename: String, part: RequestBody): FileResponse {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", filename, part)
            .build()
        return requestWithBody(config, appPath(appId, "/files"), "POST", body)
    }

    private fun checkUploadSize(size: Long) {
        if (size > MAX_UPLOAD_BYTES) {
            throw MoziaError(
                "File is $size bytes; the upload limit is $MAX_UPLOAD_BYTES bytes (50 MiB).",
                0,
                MoziaError.PAYLOAD_TOO_LARGE,
            )
        }
    }

    private fun mediaTypeFor(filename: String, contentType: String?): MediaType =
        (contentType ?: URLConnection.guessContentTypeFromName(filename))?.toMediaTypeOrNull()
            ?: "application/octet-stream".toMediaType()

    suspend fun downloadBytes(appId: AppId, fileId: Long): ByteArray = withContext(Dispatchers.IO) {
        // JSON first: Laravel renders a refusal as the JSON envelope only when the first
        // acceptable type is JSON (`expectsJson()`). With `application/octet-stream` alone a
        // missing file came back as an HTML 404 page with no code (found live against Core
        // 1.0.0). The file itself is streamed whatever the Accept header says.
        val request = authorizedRequest(config, appPath(appId, "/files/$fileId"), accept = "application/json, application/octet-stream;q=0.9")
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

    companion object {
        /** Core's upload limit: `max:51200` kilobytes in `UploadFileRequest`, i.e. 50 MiB. */
        const val MAX_UPLOAD_BYTES: Long = 52_428_800L
    }
}
