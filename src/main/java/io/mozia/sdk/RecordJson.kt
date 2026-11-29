package io.mozia.sdk

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter

/**
 * Brings a record's free-form maps into the shape [MoziaRecord] and [LiveQueryRecord] declare
 * before Gson's reflective adapter binds them.
 *
 * Core does not always send `data` as a JSON object:
 * - A write by a principal that may write but not read the record answers with a receipt,
 *   `{id, app_id, collection_id, readable:false, created_at, updated_at}`, without `data`
 *   (Core 1.1.2, A3). Gson allocates the data class without running its constructor, so the
 *   non-null `data` was left `null` and the app crashed with a NullPointerException at its
 *   first `record.data[...]`, often in UI code far from the call.
 * - PHP encodes an array whose keys are exactly `0..n-1` as a JSON list: a record whose
 *   fields are all hidden from the caller (`[]`), or one whose visible keys are `"0"`,
 *   `"1"`, ... (R6). Gson's map adapter accepts `[]` but throws on a non-empty list, which
 *   became `INVALID_RESPONSE` for the whole call, failed a whole query page for one such
 *   row, and silently dropped the realtime event.
 *
 * A list becomes an index-keyed object (`["a","b"]` -> `{"0":"a","1":"b"}`), so no value is
 * lost. An absent or null `data` on a [MoziaRecord] becomes `{}`; on a [LiveQueryRecord] it
 * stays null (`record.removed` carries only the id). An absent or null `readable` becomes
 * `true`: Core sends the flag only on a receipt, and Gson would otherwise leave the field
 * `false`. Any other shape (a string `data`, say) is left alone, so Gson still rejects it and
 * the caller gets `MoziaError(INVALID_RESPONSE)`.
 *
 * Nested values are untouched: inside `data` a list is a legitimate value, and an empty
 * object stored at any depth comes back from Core as `[]`.
 */
internal object RecordJsonAdapterFactory : TypeAdapterFactory {

    override fun <T> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
        val raw = type.rawType
        if (raw != MoziaRecord::class.java && raw != LiveQueryRecord::class.java) return null
        val isRecord = raw == MoziaRecord::class.java
        val delegate = gson.getDelegateAdapter(this, type)
        val elements = gson.getAdapter(JsonElement::class.java)
        return object : TypeAdapter<T>() {
            override fun write(out: JsonWriter, value: T) = delegate.write(out, value)

            override fun read(reader: JsonReader): T {
                val tree = elements.read(reader)
                return delegate.fromJsonTree(if (tree.isJsonObject) normalised(tree.asJsonObject, isRecord) else tree)
            }
        }
    }

    /**
     * A shallow copy with the map members fixed. A copy, because reading from a tree (as the
     * realtime decoder does) hands over the caller's own JsonObject.
     */
    private fun normalised(record: JsonObject, isRecord: Boolean): JsonObject {
        val out = JsonObject()
        record.entrySet().forEach { (key, value) ->
            out.add(key, if (key in MAP_MEMBERS && value.isJsonArray) indexKeyed(value.asJsonArray) else value)
        }
        if (isRecord) {
            if (out.get("data")?.isJsonNull != false) out.add("data", JsonObject())
            if (out.get("readable")?.isJsonNull != false) out.addProperty("readable", true)
        }
        return out
    }

    private fun indexKeyed(list: JsonArray): JsonObject =
        JsonObject().also { obj -> list.forEachIndexed { i, element -> obj.add(i.toString(), element) } }

    private val MAP_MEMBERS = setOf("data", "acl", "included")
}
