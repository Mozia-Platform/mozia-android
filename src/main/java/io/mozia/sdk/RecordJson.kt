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
 * `data`, `acl` and `included` pass through `asObject` (SDK response contract §4.2, §5): an
 * object is kept, a list becomes an index-keyed object (`["a","b"]` -> `{"0":"a","1":"b"}`)
 * so no value is lost, and a scalar, which Core never sends, becomes `{}`. An absent or null
 * `data` on a [MoziaRecord] becomes `{}`; on a [LiveQueryRecord] it stays null
 * (`record.removed` carries only the id). Absent or null `acl` and `included` stay null. Each
 * included entry's `data` gets the same treatment, absent or null included; a many-mode list
 * of entries stays a list.
 *
 * An absent or null `created_at`/`updated_at` on a [MoziaRecord] becomes `""`: Core sends
 * `null` for rows imported without timestamps (contract §2.1), and the non-null String would
 * otherwise hold `null` and throw at first use, as `data` did.
 *
 * `readable` is `false` only for the JSON boolean `false`. Core sends the flag only on a
 * receipt, so an absent flag is `true`; Gson would otherwise leave the field `false`, and would
 * read a string `"false"` as a receipt.
 *
 * Nested values are untouched: inside `data` a list is a legitimate value, and an empty
 * object stored at any depth comes back from Core as `[]`. The ACL is kept untyped, so only
 * its top level is normalised.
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
     * A copy with the map members fixed. A copy, because reading from a tree (as the realtime
     * decoder does) hands over the caller's own JsonObject.
     */
    private fun normalised(record: JsonObject, isRecord: Boolean): JsonObject {
        val out = copyOf(record)
        out.presentOrNull("acl")?.let { out.add("acl", asObject(it)) }
        out.presentOrNull("included")?.let { out.add("included", withEntryData(asObject(it))) }
        val data = out.presentOrNull("data")
        if (data != null) out.add("data", asObject(data)) else if (isRecord) out.add("data", JsonObject())
        if (isRecord) {
            out.addProperty("readable", !out.get("readable").isBooleanFalse())
            for (key in TIMESTAMPS) if (out.presentOrNull(key) == null) out.addProperty(key, "")
        }
        return out
    }

    private fun asObject(value: JsonElement): JsonObject = when {
        value.isJsonObject -> value.asJsonObject
        value.isJsonArray -> JsonObject().also { obj -> value.asJsonArray.forEachIndexed { i, e -> obj.add(i.toString(), e) } }
        else -> JsonObject()
    }

    /** `included` is keyed by relation field: an entry, null, or a many-mode list of entries. */
    private fun withEntryData(included: JsonObject): JsonObject {
        val out = JsonObject()
        included.entrySet().forEach { (field, value) ->
            out.add(
                field,
                when {
                    value.isJsonObject -> entryWithData(value.asJsonObject)
                    value.isJsonArray -> JsonArray().also { list -> value.asJsonArray.forEach { list.add(entryWithData(it)) } }
                    else -> value
                },
            )
        }
        return out
    }

    /** An entry's `data` as an object; absent or null becomes `{}` (contract 5.2). */
    private fun entryWithData(entry: JsonElement): JsonElement {
        val obj = entry as? JsonObject ?: return entry
        val data = obj.presentOrNull("data")
        if (data?.isJsonObject == true) return entry
        return copyOf(obj).apply { add("data", data?.let(::asObject) ?: JsonObject()) }
    }

    private val TIMESTAMPS = listOf("created_at", "updated_at")

    private fun copyOf(obj: JsonObject): JsonObject =
        JsonObject().also { copy -> obj.entrySet().forEach { (key, value) -> copy.add(key, value) } }

    private fun JsonObject.presentOrNull(key: String): JsonElement? = get(key)?.takeUnless { it.isJsonNull }

    private fun JsonElement?.isBooleanFalse(): Boolean =
        this != null && isJsonPrimitive && asJsonPrimitive.isBoolean && !asBoolean
}
