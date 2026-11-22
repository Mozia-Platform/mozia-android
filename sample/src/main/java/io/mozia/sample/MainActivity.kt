package io.mozia.sample

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import io.mozia.sdk.DeviceInfo
import io.mozia.sdk.LiveQueryEvent
import io.mozia.sdk.LiveQueryEventType
import io.mozia.sdk.LiveQueryListener
import io.mozia.sdk.LoginParams
import io.mozia.sdk.Mozia
import io.mozia.sdk.MoziaConfig
import io.mozia.sdk.MoziaError
import io.mozia.sdk.MoziaRecord
import io.mozia.sdk.PushPayload
import io.mozia.sdk.QueryParams
import io.mozia.sdk.RealtimeConfig
import io.mozia.sdk.SignupParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Runs a scripted pass over the SDK against a live Mozia Core, in this (minified) app, and
 * logs one `MOZIA_SAMPLE` line per check plus a final `MOZIA_SAMPLE RESULT pass=N fail=M`.
 *
 * Every value comes from intent extras, nothing is built in (see sample/README.md):
 * `url`, `appKey`, `appId`, `collectionId`, `collection` (name, readable by app users),
 * `typedCollectionId` (a collection whose `n` field is a number), and `reverbKey`,
 * `reverbHost`, `reverbPort` for realtime.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(Dispatchers.Default)
    private lateinit var out: TextView
    private var pass = 0
    private var fail = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        out = TextView(this).apply { setTextIsSelectable(true) }
        setContentView(ScrollView(this).apply { addView(out) })
        val extras = intent.extras
        if (extras?.getString("url") == null) {
            log("no configuration: start with -e url ... (see sample/README.md)")
            return
        }
        scope.launch {
            try {
                run(extras)
            } catch (t: Throwable) {
                check("script", false, "aborted: $t")
            }
            log("RESULT pass=$pass fail=$fail")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun run(x: Bundle) {
        val appId = x.getString("appId")!!.toLong()
        val collectionId = x.getString("collectionId")!!.toLong()
        val collection = x.getString("collection")!!
        val typedCollectionId = x.getString("typedCollectionId")?.toLong()
        val realtime = RealtimeConfig(
            key = x.getString("reverbKey")!!,
            host = x.getString("reverbHost")!!,
            port = x.getString("reverbPort")!!.toInt(),
            useTLS = false,
        )
        val anon = Mozia(MoziaConfig(x.getString("url")!!, x.getString("appKey")!!, realtime = realtime))
        val email = "sample${System.currentTimeMillis()}@example.com"

        // Auth: AuthResponse with nested classes and Long ids.
        val signup = anon.auth.signup(
            appId,
            SignupParams("Sample User", email, "Password123!", "Password123!", DeviceInfo("emulator", "Android")),
        )
        check("auth.signup", signup.data.sessionToken.isNotEmpty() && signup.data.user.id > 0, "user ${signup.data.user.id}")
        val user = anon.withSession(signup.data.sessionToken)
        val me = user.auth.me(appId)
        check("auth.me", me.data.user.email == email, "email ${me.data.user.email}")

        // Records: RecordResponse and PaginatedResponse<MoziaRecord> (the generic TypeToken).
        val created = user.records.create(appId, collectionId, mapOf("title" to "مرحبا R8", "n" to 3))
        check("records.create", created.data.data["title"] == "مرحبا R8" && created.data.data["n"] == 3L, "id ${created.data.id}")
        val page = user.records.query(
            appId,
            collectionId,
            QueryParams(where = mapOf("title" to "مرحبا R8"), order = "-created_at", limit = 5, includeTotal = false),
        )
        val first: Any? = (page.data as List<*>).firstOrNull()
        check(
            "records.query generic decode",
            first is MoziaRecord && page.data.any { it.id == created.data.id } && page.meta?.total == null,
            "element ${first?.javaClass?.name}, ${page.data.size} rows",
        )
        val got = user.records.get(appId, collectionId, created.data.id)
        check("records.get acl/isOwner", got.data.isOwner == true && got.data.acl != null, "isOwner ${got.data.isOwner}")
        val patched = user.records.patch(appId, collectionId, created.data.id, mapOf("n" to 4))
        check("records.patch", patched.data.data["n"] == 4L, "n ${patched.data.data["n"]}")

        // Error envelope.
        if (typedCollectionId != null) {
            val e = runCatching { user.records.create(appId, typedCollectionId, mapOf("n" to "not a number")) }.exceptionOrNull()
            check("error 422", e is MoziaError && e.status == 422 && e.code == MoziaError.VALIDATION_ERROR, "$e ${(e as? MoziaError)?.errors}")
        }
        val missing = runCatching { user.records.get(appId, collectionId, 9_000_000_000L) }.exceptionOrNull()
        check("error 404", missing is MoziaError && missing.status == 404, "$missing")

        // Files: FileResponse, FileListResponse, bytes back.
        val bytes = ByteArray(1500) { (it % 251).toByte() }
        val up = user.files.uploadBytes(appId, bytes, "sample.bin")
        val listed = user.files.list(appId)
        val down = user.files.downloadBytes(appId, up.data.id)
        check("files upload/list/download", listed.data.any { it.id == up.data.id } && down.contentEquals(bytes), "size ${up.data.size}")
        user.files.delete(appId, up.data.id)

        // Realtime: socket, auth, join, an event decoded into LiveQueryEvent.
        val events = LinkedBlockingQueue<LiveQueryEvent>()
        val sub = user.livequery.subscribe(appId, collection, listener = object : LiveQueryListener {
            override fun onEvent(event: LiveQueryEvent) {
                events.add(event)
            }
        })
        val live = user.records.create(appId, collectionId, mapOf("title" to "live"))
        val event = withContext(Dispatchers.IO) { events.poll(20, TimeUnit.SECONDS) }
        check(
            "realtime event",
            event?.type == LiveQueryEventType.CREATED && event.record.id == live.data.id && event.record.data?.get("title") == "live",
            "event $event",
        )
        withTimeout(10_000) { sub.unsubscribe() }

        // D1: refused locally.
        @Suppress("DEPRECATION")
        val push = runCatching { user.push.send(appId, PushPayload("t", "b")) }.exceptionOrNull()
        check("push refused locally", push is MoziaError && push.code == MoziaError.CLIENT_UNSUPPORTED, "$push")

        user.records.delete(appId, collectionId, created.data.id)
        user.records.delete(appId, collectionId, live.data.id)
        check("records.delete", true, "")

        // Login, logout, and the session is gone.
        val again = anon.auth.login(appId, LoginParams(email, "Password123!"))
        val second = anon.withSession(again.data.sessionToken)
        second.auth.logout(appId)
        val after = runCatching { second.auth.me(appId) }.exceptionOrNull()
        check("logout", after is MoziaError && after.status == 401, "$after")
    }

    private fun check(name: String, ok: Boolean, detail: String) {
        if (ok) pass++ else fail++
        log("${if (ok) "PASS" else "FAIL"} $name $detail")
    }

    private fun log(line: String) {
        Log.i("MOZIA_SAMPLE", line)
        runOnUiThread { out.append("$line\n") }
    }
}
