package io.mozia.sdk

data class RecordResponse(val data: MoziaRecord)

class RecordsApi(private val config: MoziaConfig) {
    suspend fun query(
        appId: AppId,
        collectionId: Int,
        params: QueryParams = QueryParams()
    ): PaginatedResponse<MoziaRecord> {
        val qs = mutableListOf<String>()
        params.where?.let { qs.add("where=${java.net.URLEncoder.encode(gson.toJson(it), "UTF-8")}") }
        params.order?.let { qs.add("order=$it") }
        params.limit?.let { qs.add("limit=$it") }
        params.skip?.let { qs.add("skip=$it") }
        params.cursor?.let { qs.add("cursor=$it") }
        params.cursorDirection?.let { qs.add("cursor_direction=$it") }
        if (params.includeTotal == false) qs.add("include_total=false")
        val query = if (qs.isEmpty()) "" else "?" + qs.joinToString("&")
        return request(config, appPath(appId, "/collections/$collectionId/records$query"))
    }

    suspend fun get(appId: AppId, collectionId: Int, recordId: Int): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"))

    suspend fun create(appId: AppId, collectionId: Int, data: Map<String, Any>): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records"), "POST", gson.toJson(mapOf("data" to data)))

    suspend fun update(appId: AppId, collectionId: Int, recordId: Int, data: Map<String, Any>): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "PUT", gson.toJson(mapOf("data" to data)))

    suspend fun patch(appId: AppId, collectionId: Int, recordId: Int, data: Map<String, Any>): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "PATCH", gson.toJson(mapOf("data" to data)))

    suspend fun delete(appId: AppId, collectionId: Int, recordId: Int) {
        request<Unit>(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "DELETE")
    }
}
