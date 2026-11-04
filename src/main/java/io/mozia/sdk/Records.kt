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
        params.cursorDirection?.let { qs.add("cursorDirection=$it") }
        if (params.includeTotal == false) qs.add("includeTotal=false")
        val query = if (qs.isEmpty()) "" else "?" + qs.joinToString("&")
        return request(config, appPath(appId, "/collections/$collectionId/records$query"))
    }

    suspend fun get(appId: AppId, collectionId: Int, recordId: Int): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"))

    /**
     * Creates a record.
     *
     * Requires an app-user session token — a public app key alone is not authorized to
     * write. Without [acl] the record is owner-scoped: readable and writable by its
     * creator only.
     */
    @JvmOverloads
    suspend fun create(appId: AppId, collectionId: Int, data: Map<String, Any>, acl: Map<String, Any>? = null): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records"), "POST", gson.toJson(writeBody(data, acl)))

    /** Updates a record. Only the record's creator may pass [acl]. */
    @JvmOverloads
    suspend fun update(appId: AppId, collectionId: Int, recordId: Int, data: Map<String, Any>, acl: Map<String, Any>? = null): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "PUT", gson.toJson(writeBody(data, acl)))

    private fun writeBody(data: Map<String, Any>, acl: Map<String, Any>?): Map<String, Any> =
        if (acl != null) mapOf("data" to data, "acl" to acl) else mapOf("data" to data)

    /**
     * Partial update. Resolves to the same server-side handler as [update], so only the
     * record's creator may pass [acl].
     */
    @JvmOverloads
    suspend fun patch(appId: AppId, collectionId: Int, recordId: Int, data: Map<String, Any>, acl: Map<String, Any>? = null): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "PATCH", gson.toJson(writeBody(data, acl)))

    suspend fun delete(appId: AppId, collectionId: Int, recordId: Int) {
        request<Unit>(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "DELETE")
    }
}
