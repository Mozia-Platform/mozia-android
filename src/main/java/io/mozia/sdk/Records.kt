package io.mozia.sdk

data class RecordResponse(val data: MoziaRecord)

class RecordsApi(private val config: MoziaConfig) {
    suspend fun query(
        appId: AppId,
        collectionId: Long,
        params: QueryParams = QueryParams()
    ): PaginatedResponse<MoziaRecord> {
        // Built as pairs and encoded by the URL builder. The cursor used to be appended
        // raw: Core cursors are standard base64, and PHP decodes a literal `+` in a query
        // string as a space, so a cursor containing `+` came back as a 422 invalid cursor.
        val query = buildList {
            params.where?.let { add("where" to nullKeepingGson.toJson(it)) }
            params.order?.let { add("order" to it) }
            params.limit?.let { add("limit" to it.toString()) }
            params.skip?.let { add("skip" to it.toString()) }
            params.cursor?.let { add("cursor" to it) }
            params.cursorDirection?.let { add("cursorDirection" to it) }
            if (params.includeTotal == false) add("includeTotal" to "false")
        }
        return request(config, appPath(appId, "/collections/$collectionId/records"), query = query)
    }

    /**
     * Full-text search across the caller's readable records (`GET /search`). Returns a page
     * in the same shape as [query]; hidden fields never contribute a match.
     */
    suspend fun search(
        appId: AppId,
        q: String,
        limit: Int? = null,
        skip: Int? = null,
        collectionId: Long? = null
    ): PaginatedResponse<MoziaRecord> {
        val query = buildList {
            add("q" to q)
            limit?.let { add("limit" to it.toString()) }
            skip?.let { add("skip" to it.toString()) }
            collectionId?.let { add("collection_id" to it.toString()) }
        }
        return request(config, appPath(appId, "/search"), query = query)
    }

    suspend fun get(appId: AppId, collectionId: Long, recordId: Long): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"))

    /**
     * Creates a record.
     *
     * Requires an app-user session token — a public app key alone is not authorized to
     * write. Without [acl] the record is owner-scoped: readable and writable by its
     * creator only.
     */
    @JvmOverloads
    suspend fun create(appId: AppId, collectionId: Long, data: Map<String, Any?>, acl: Map<String, Any?>? = null): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records"), "POST", nullKeepingGson.toJson(writeBody(data, acl)))

    /** Updates a record. Only the record's creator may pass [acl]. */
    @JvmOverloads
    suspend fun update(appId: AppId, collectionId: Long, recordId: Long, data: Map<String, Any?>, acl: Map<String, Any?>? = null): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "PUT", nullKeepingGson.toJson(writeBody(data, acl)))

    private fun writeBody(data: Map<String, Any?>, acl: Map<String, Any?>?): Map<String, Any> =
        if (acl != null) mapOf("data" to data, "acl" to acl) else mapOf("data" to data)

    /**
     * Partial update. Resolves to the same server-side handler as [update], so only the
     * record's creator may pass [acl].
     */
    @JvmOverloads
    suspend fun patch(appId: AppId, collectionId: Long, recordId: Long, data: Map<String, Any?>, acl: Map<String, Any?>? = null): RecordResponse =
        request(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "PATCH", nullKeepingGson.toJson(writeBody(data, acl)))

    suspend fun delete(appId: AppId, collectionId: Long, recordId: Long) {
        request<Unit>(config, appPath(appId, "/collections/$collectionId/records/$recordId"), "DELETE")
    }
}
