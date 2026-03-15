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
        request(config, appPath(appId, "/files?limit=$limit&offset=$offset"))

    suspend fun upload(appId: AppId, file: JvmFile, filename: String? = null): FileResponse =
        uploadBytes(appId, file.readBytes(), filename ?: file.name)

    suspend fun uploadBytes(appId: AppId, data: ByteArray, filename: String = "file"): FileResponse {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", filename, data.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        return requestWithBody(config, appPath(appId, "/files"), "POST", body)
    }

    fun getUrl(appId: AppId, fileId: Int): String =
        config.baseUrl + appPath(appId, "/files/$fileId")

    suspend fun delete(appId: AppId, fileId: Int) {
        request<Unit>(config, appPath(appId, "/files/$fileId"), "DELETE")
    }
}
