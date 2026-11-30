package io.mozia.sdk.live

import com.google.gson.JsonParser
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
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * LIVE: the SDK against a running Mozia Core 1.0 or 1.1 (PostgreSQL + Reverb) over real HTTP and
 * a real WebSocket. Nothing is mocked.
 *
 * Runs only with `-Pmozia.live=true` (excluded from the normal unit run, never reported as
 * skipped), and then FAILS if its environment is missing:
 * - MOZIA_LIVE_URL                  Core base URL
 * - MOZIA_LIVE_PROVISION            JSON from live-env/provision.mjs for app A with the
 *                                   collections notes, dropbox, board and typed (see below)
 * - MOZIA_LIVE_PROVISION_OTHER      the same for app B with a notes collection
 * - MOZIA_LIVE_REVERB_KEY / _PORT   Reverb app key and port (host: MOZIA_LIVE_REVERB_HOST
 *                                   or the URL's host)
 * - MOZIA_LIVE_REVERB_STOP / _START shell commands that stop and start Reverb, for the
 *                                   reconnect test
 *
 * Use a DISPOSABLE server: the suite signs up four app users (Core allows ten app signups
 * per minute per IP) and writes records and files.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LiveCoreTest {

    companion object {
        private fun env(name: String): String =
            System.getenv(name)?.takeIf { it.isNotBlank() } ?: throw AssertionError("live suite: $name is not set")

        private lateinit var base: String
        private lateinit var realtime: RealtimeConfig
        private lateinit var a: Provisioned
        private lateinit var b: Provisioned

        private lateinit var anon: Mozia
        private lateinit var owner: Mozia
        private lateinit var bea: Mozia
        private lateinit var cal: Mozia
        private lateinit var dee: Mozia // app B
        private var ownerId = 0L
        private var beaId = 0L
        private lateinit var ownerEmail: String

        class Provisioned(val appId: Long, val clientKey: String, val restKey: String, val collections: Map<String, Long>)

        private fun provisioned(path: String): Provisioned {
            val o = JsonParser.parseString(File(path).readText()).asJsonObject
            return Provisioned(
                o.get("appId").asLong,
                o.get("clientKey").asString,
                o.get("restKey").asString,
                o.getAsJsonObject("collections").entrySet().associate { it.key to it.value.asLong },
            )
        }

        private fun signUp(app: Provisioned, name: String): Pair<Mozia, Long> = runBlocking {
            val client = Mozia(MoziaConfig(base, app.clientKey, realtime = realtime))
            val email = "${name.lowercase()}${System.nanoTime()}@example.com"
            val res = client.auth.signup(
                app.appId,
                SignupParams(name, email, "Password123!", "Password123!", DeviceInfo("live-jvm", "Android 14")),
            )
            if (name == "Owner") ownerEmail = email
            client.withSession(res.data.sessionToken) to res.data.user.id
        }

        @BeforeClass
        @JvmStatic
        fun setUp() {
            base = env("MOZIA_LIVE_URL")
            a = provisioned(env("MOZIA_LIVE_PROVISION"))
            b = provisioned(env("MOZIA_LIVE_PROVISION_OTHER"))
            realtime = RealtimeConfig(
                key = env("MOZIA_LIVE_REVERB_KEY"),
                host = System.getenv("MOZIA_LIVE_REVERB_HOST") ?: base.toHttpUrl().host,
                port = env("MOZIA_LIVE_REVERB_PORT").toInt(),
                useTLS = false,
                heartbeatIntervalMillis = 5_000,
                reconnectBaseDelayMillis = 500,
                reconnectMaxDelayMillis = 2_000,
            )
            anon = Mozia(MoziaConfig(base, a.clientKey, realtime = realtime))
            signUp(a, "Owner").let { owner = it.first; ownerId = it.second }
            signUp(a, "Bea").let { bea = it.first; beaId = it.second }
            cal = signUp(a, "Cal").first
            dee = signUp(b, "Dee").first
        }

        @AfterClass
        @JvmStatic
        fun tearDown() = Unit
    }

    private fun failure(block: suspend () -> Unit): MoziaError = runBlocking {
        try {
            block()
        } catch (e: MoziaError) {
            return@runBlocking e
        }
        fail("expected MoziaError")
        throw AssertionError()
    }

    private val notes get() = a.collections.getValue("notes")

    @Test
    fun t01_auth_session_and_keys() = runBlocking {
        assertTrue(ownerId > 0 && beaId > 0 && ownerId != beaId)
        val me = owner.auth.me(a.appId)
        assertEquals(ownerEmail, me.data.user.email)

        val mismatch = failure {
            anon.auth.signup(a.appId, SignupParams("X", "x${System.nanoTime()}@example.com", "Password123!", "Different123!"))
        }
        assertEquals(422, mismatch.status)
        assertEquals(MoziaError.VALIDATION_ERROR, mismatch.code)
        assertNotNull(mismatch.errors?.get("password"))

        val wrongPassword = failure { anon.auth.login(a.appId, LoginParams(ownerEmail, "Wrong-password-1")) }
        assertEquals(422, wrongPassword.status)
        assertNotNull(wrongPassword.code)

        val badKey = failure { Mozia(MoziaConfig(base, "mz_not_a_key")).records.query(a.appId, notes) }
        assertEquals(401, badKey.status)
        assertEquals(MoziaError.UNAUTHENTICATED, badKey.code)

        val badSession = failure { anon.withSession("not-a-session").auth.me(a.appId) }
        assertEquals(401, badSession.status)
    }

    @Test
    fun t02_records_crud_and_validation() = runBlocking {
        val created = owner.records.create(a.appId, notes, mapOf("title" to "first", "n" to 1, "cleared" to "x"))
        val id = created.data.id
        assertEquals("first", created.data.data["title"])
        assertEquals(1L, created.data.data["n"])
        assertEquals(true, created.data.isOwner)

        val got = owner.records.get(a.appId, notes, id).data
        assertEquals(ownerId, got.createdBy)
        assertEquals(a.appId, got.appId)
        assertEquals(mapOf("read" to mapOf("app_users" to listOf(ownerId)), "write" to mapOf("app_users" to listOf(ownerId))), got.acl)

        owner.records.update(a.appId, notes, id, mapOf("title" to "second", "cleared" to null))
        val patched = owner.records.patch(a.appId, notes, id, mapOf("n" to 2.5)).data
        assertEquals("second", patched.data["title"])
        assertEquals(2.5, patched.data["n"])
        assertTrue(patched.data.containsKey("cleared"))
        assertNull(patched.data["cleared"])

        owner.records.delete(a.appId, notes, id)
        val gone = failure { owner.records.get(a.appId, notes, id) }
        assertEquals(404, gone.status)
        assertEquals(MoziaError.NOT_FOUND, gone.code)

        val invalid = failure { owner.records.create(a.appId, a.collections.getValue("typed"), mapOf("n" to "not a number")) }
        assertEquals(422, invalid.status)
        assertEquals(MoziaError.VALIDATION_ERROR, invalid.code)
        assertNotNull(invalid.errors)

        val missingData = failure { owner.records.create(a.appId, 9_000_000_000L, mapOf("t" to 1)) }
        assertEquals(404, missingData.status)
    }

    @Test
    fun t03_query_encoding_and_pagination() = runBlocking {
        val col = notes
        val titles = listOf("plain words", "مرحبا بالعالم", "a+b&c=d#e/f?g%20h", "<tag> 'q' \"dq\"", "emoji ✓ 😀")
        val ids = titles.mapIndexed { i, t -> owner.records.create(a.appId, col, mapOf("title" to t, "n" to i, "even" to (i % 2 == 0), "tags" to listOf("t$i", "all"))).data.id }

        for ((i, t) in titles.withIndex()) {
            val res = owner.records.query(a.appId, col, QueryParams(where = mapOf("title" to t)))
            assertEquals("exact match for $t", listOf(ids[i]), res.data.map { it.id })
        }
        val nested = owner.records.query(
            a.appId, col,
            QueryParams(where = mapOf("n" to mapOf("\$gte" to 1, "\$lt" to 4), "even" to true), order = "n"),
        )
        assertEquals(listOf(ids[2]), nested.data.map { it.id })
        val inList = owner.records.query(a.appId, col, QueryParams(where = mapOf("title" to mapOf("\$in" to listOf(titles[1], titles[3])))))
        assertEquals(setOf(ids[1], ids[3]), inList.data.map { it.id }.toSet())

        // Keyset pagination: walk forward and back with the opaque cursors.
        val first = owner.records.query(a.appId, col, QueryParams(where = mapOf("tags" to mapOf("\$exists" to true)), order = "n", limit = 2))
        assertEquals(listOf(0L, 1L), first.data.map { it.data["n"] })
        assertNotNull(first.meta?.nextCursor)
        val second = owner.records.query(
            a.appId, col,
            QueryParams(where = mapOf("tags" to mapOf("\$exists" to true)), order = "n", limit = 2, cursor = first.meta!!.nextCursor, cursorDirection = "after"),
        )
        assertEquals(listOf(2L, 3L), second.data.map { it.data["n"] })
        val back = owner.records.query(
            a.appId, col,
            QueryParams(where = mapOf("tags" to mapOf("\$exists" to true)), order = "n", limit = 2, cursor = second.meta!!.prevCursor, cursorDirection = "before"),
        )
        assertEquals(listOf(0L, 1L), back.data.map { it.data["n"] })
        // Elements are MoziaRecord at runtime (the TypeToken fix), on real data.
        assertEquals(MoziaRecord::class.java, (back.data as List<*>).first()!!.javaClass)

        val noTotal = owner.records.query(a.appId, col, QueryParams(limit = 1, includeTotal = false))
        assertNull(noTotal.meta?.total)
        assertNotNull(owner.records.query(a.appId, col, QueryParams(limit = 1)).meta?.total)

        val badDirection = failure { owner.records.query(a.appId, col, QueryParams(cursor = "abc", cursorDirection = "sideways")) }
        assertEquals(422, badDirection.status)
        assertNotNull(badDirection.errors?.get("cursorDirection"))

        ids.forEach { owner.records.delete(a.appId, col, it) }
    }

    @Test
    fun t04_acl_denials() = runBlocking {
        val mine = owner.records.create(a.appId, notes, mapOf("title" to "mine")).data
        assertEquals(404, failure { bea.records.get(a.appId, notes, mine.id) }.status)
        assertEquals(404, failure { bea.records.patch(a.appId, notes, mine.id, mapOf("title" to "taken")) }.status)
        assertEquals(404, failure { bea.records.delete(a.appId, notes, mine.id) }.status)
        assertFalse(bea.records.query(a.appId, notes).data.any { it.id == mine.id })

        val shared = owner.records.create(
            a.appId, notes, mapOf("title" to "shared"),
            acl = mapOf("read" to mapOf("app_users" to listOf(ownerId, beaId)), "write" to mapOf("app_users" to listOf(ownerId, beaId))),
        ).data
        val seen = bea.records.get(a.appId, notes, shared.id).data
        assertEquals(false, seen.isOwner)
        assertNull("the ACL goes to its owner only", seen.acl)
        assertNull(seen.createdBy)
        bea.records.patch(a.appId, notes, shared.id, mapOf("title" to "edited by bea"))
        val aclChange = failure { bea.records.patch(a.appId, notes, shared.id, mapOf("title" to "x"), acl = mapOf("read" to mapOf("public" to true))) }
        assertEquals(403, aclChange.status)
        assertEquals(404, failure { cal.records.get(a.appId, notes, shared.id) }.status)

        // The collection gate: app users may create in dropbox but never read it.
        val dropbox = a.collections.getValue("dropbox")
        val boxed = owner.records.create(a.appId, dropbox, mapOf("title" to "in the box")).data
        // A protected write (the caller may create but not read here) comes back as Core
        // 1.1.2's receipt: readable=false, the new id, and no fields.
        assertEquals(false, boxed.readable)
        assertTrue(boxed.id > 0)
        assertTrue(boxed.data.isEmpty())
        assertEquals(404, failure { owner.records.get(a.appId, dropbox, boxed.id) }.status)
        assertEquals(404, failure { bea.records.query(a.appId, dropbox) }.status)

        // A public key cannot write anywhere, and reads only collections opened to it.
        assertEquals(403, failure { anon.records.create(a.appId, a.collections.getValue("board"), mapOf("t" to 1)) }.status)
        assertEquals(404, failure { anon.records.query(a.appId, notes) }.status)
        owner.records.delete(a.appId, notes, mine.id)
        owner.records.delete(a.appId, notes, shared.id)
    }

    @Test
    fun t05_cross_app_isolation() = runBlocking {
        val r = owner.records.create(a.appId, notes, mapOf("title" to "app one"), acl = mapOf("read" to mapOf("public" to true))).data
        // App B's session is not accepted by app A at all.
        assertEquals(401, failure { dee.records.get(a.appId, notes, r.id) }.status)
        assertEquals(401, failure { dee.records.patch(a.appId, notes, r.id, mapOf("title" to "D")) }.status)
        // App A's record id under app B's path does not exist there.
        assertEquals(404, failure { dee.records.get(b.appId, notes, r.id) }.status)
        // App A's public key is refused by app B.
        assertEquals(403, failure { anon.records.query(b.appId, b.collections.getValue("notes")) }.status)
        assertEquals("app one", owner.records.get(a.appId, notes, r.id).data.data["title"])
        owner.records.delete(a.appId, notes, r.id)
    }

    @Test
    fun t06_error_mapping_on_odd_answers() {
        // Core answers a non-numeric app id with a code-less 500 {"message":"Server Error"}.
        val e = failure { owner.records.query("not-a-number", notes) }
        assertTrue("status ${e.status}", e.status >= 400)
        assertNotNull(e.message)
        // An unreachable server is a NETWORK_ERROR, not an exception from OkHttp.
        val port = java.net.ServerSocket(0).use { it.localPort }
        val down = failure { Mozia(MoziaConfig("http://127.0.0.1:$port", a.clientKey)).auth.me(a.appId) }
        assertEquals(0, down.status)
        assertEquals(MoziaError.NETWORK_ERROR, down.code)
    }

    @Test
    fun t07_files() = runBlocking {
        assertEquals(403, failure { anon.files.uploadBytes(a.appId, byteArrayOf(1), "a.txt") }.status)
        assertEquals(403, failure { anon.files.list(a.appId) }.status)

        // 1.5 MiB streamed from disk (this host's PHP upload_max_filesize is 2M; see the report).
        val tmp = File.createTempFile("mozia-live", ".bin").apply { deleteOnExit() }
        val bytes = ByteArray(1_572_864) { (it * 31 % 256).toByte() }
        tmp.writeBytes(bytes)
        val up = owner.files.upload(a.appId, tmp, "upload.bin").data
        assertEquals("upload.bin", up.filename)
        assertEquals(bytes.size.toLong(), up.size)
        assertEquals(ownerId, up.appUserId)
        assertNotNull(up.updatedAt)
        val png = owner.files.uploadBytes(a.appId, byteArrayOf(1, 2, 3), "pixel.png").data
        assertEquals("image/png", png.mimeType)

        assertTrue(owner.files.list(a.appId).data.any { it.id == up.id })
        assertTrue(bytes.contentEquals(owner.files.downloadBytes(a.appId, up.id)))

        owner.files.delete(a.appId, up.id)
        owner.files.delete(a.appId, png.id)
        val gone = failure { owner.files.downloadBytes(a.appId, up.id) }
        assertEquals(404, gone.status)
        assertEquals(MoziaError.NOT_FOUND, gone.code)

        // Over 50 MiB is refused before a request (sparse file: no 50 MiB is written).
        val big = File.createTempFile("mozia-live-big", ".bin").apply { deleteOnExit() }
        RandomAccessFile(big, "rw").use { it.setLength(52_428_801) }
        val tooBig = failure { owner.files.upload(a.appId, big) }
        assertEquals(0, tooBig.status)
        assertEquals(MoziaError.PAYLOAD_TOO_LARGE, tooBig.code)
        big.delete()
        tmp.delete()
        Unit
    }

    private class Recorder : LiveQueryListener {
        val ready = LinkedBlockingQueue<Unit>()
        val events = LinkedBlockingQueue<LiveQueryEvent>()
        val errors = LinkedBlockingQueue<MoziaError>()
        override fun onReady() { ready.add(Unit) }
        override fun onEvent(event: LiveQueryEvent) { events.add(event) }
        override fun onError(error: MoziaError) { errors.add(error) }

        fun next(type: LiveQueryEventType, id: Long, seconds: Long = 20): LiveQueryEvent {
            val end = System.currentTimeMillis() + seconds * 1000
            while (true) {
                val e = events.poll((end - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                    ?: throw AssertionError("no $type for record $id")
                if (e.type == type && e.record.id == id) return e
            }
        }
    }

    @Test
    fun t08_realtime_subscribe_receive_unsubscribe() = runBlocking {
        val mine = Recorder()
        val theirs = Recorder()
        val subOwner = owner.livequery.subscribe(a.appId, "notes", listener = mine)
        val subBea = bea.livequery.subscribe(a.appId, "notes", where = mapOf("kind" to "shared"), listener = theirs)
        assertNotNull(subOwner.socketId)
        assertTrue(subOwner.socketId != subBea.socketId)

        val shared = owner.records.create(
            a.appId, notes, mapOf("title" to "live", "kind" to "shared"),
            acl = mapOf("read" to mapOf("app_users" to listOf(ownerId, beaId)), "write" to mapOf("app_users" to listOf(ownerId))),
        ).data
        val created = mine.next(LiveQueryEventType.CREATED, shared.id)
        assertEquals(notes, created.collectionId)
        assertEquals("live", created.record.data?.get("title"))
        // Two-client delivery: Bea, named in the read ACL and matching her query, receives it.
        assertEquals("live", theirs.next(LiveQueryEventType.CREATED, shared.id).record.data?.get("title"))

        owner.records.patch(a.appId, notes, shared.id, mapOf("title" to "live 2"))
        assertEquals("live 2", mine.next(LiveQueryEventType.UPDATED, shared.id).record.data?.get("title"))
        theirs.next(LiveQueryEventType.UPDATED, shared.id)
        // Leaving Bea's query: she gets record.removed with the id only.
        owner.records.patch(a.appId, notes, shared.id, mapOf("kind" to "private"))
        assertNull(theirs.next(LiveQueryEventType.REMOVED, shared.id).record.data)

        owner.records.delete(a.appId, notes, shared.id)
        mine.next(LiveQueryEventType.DELETED, shared.id)

        subBea.unsubscribe()
        subOwner.unsubscribe()
        assertTrue(mine.errors.isEmpty() && theirs.errors.isEmpty())
        val after = owner.records.create(a.appId, notes, mapOf("title" to "after")).data
        assertNull("no event after unsubscribe", mine.events.poll(3, TimeUnit.SECONDS))
        owner.records.delete(a.appId, notes, after.id)

        // A collection the user may not read is refused like a missing one.
        val refused = failure { owner.livequery.subscribe(a.appId, "dropbox") }
        assertEquals(404, refused.status)
    }

    private fun shell(command: String) {
        // `kill 0` signals the whole process group: the test JVM and the Gradle daemon. That is
        // what an empty Reverb pid file turned REVERB_STOP into while instance.env was
        // double-quoted (sourcing expanded `$(cat ...pid)` and `$!` too early).
        check(!Regex("""\bkill\s+(0\b|;|$)""").containsMatchIn(command)) { "refusing to run `$command`" }
        val p = ProcessBuilder("bash", "-c", command).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        assertTrue("`$command` did not finish", p.waitFor(30, TimeUnit.SECONDS))
    }

    @Test
    fun t09_realtime_reconnect_after_reverb_restart() = runBlocking {
        val rec = Recorder()
        val sub = owner.livequery.subscribe(a.appId, "notes", listener = rec)
        rec.ready.poll(5, TimeUnit.SECONDS)
        val firstSocket = sub.socketId
        val firstSubscription = sub.subscriptionId

        shell(env("MOZIA_LIVE_REVERB_STOP"))
        val lost = rec.errors.poll(60, TimeUnit.SECONDS) ?: throw AssertionError("no error after Reverb stopped")
        assertEquals(MoziaError.REALTIME_TRANSPORT_UNAVAILABLE, lost.code)
        shell(env("MOZIA_LIVE_REVERB_START"))

        assertNotNull("ready again after Reverb restarted", rec.ready.poll(60, TimeUnit.SECONDS))
        assertTrue(sub.socketId != firstSocket)
        assertTrue(sub.subscriptionId != firstSubscription)
        val r = owner.records.create(a.appId, notes, mapOf("title" to "after restart")).data
        assertEquals("after restart", rec.next(LiveQueryEventType.CREATED, r.id).record.data?.get("title"))
        sub.unsubscribe()
        owner.records.delete(a.appId, notes, r.id)
    }

    @Test
    fun t10_push_and_functions_refused() = runBlocking {
        for (call in listOf<suspend () -> Unit>(
            { @Suppress("DEPRECATION") owner.push.send(a.appId, PushPayload("t", "b")) },
            { @Suppress("DEPRECATION") owner.push.register(a.appId, "token") },
            { @Suppress("DEPRECATION") owner.functions.invoke(a.appId, "fn") },
        )) {
            val e = failure(call)
            assertEquals(MoziaError.CLIENT_UNSUPPORTED, e.code)
            assertEquals(0, e.status)
        }
        // And why: Core itself refuses an app key on these routes (D1), checked over raw HTTP.
        val http = OkHttpClient()
        for (path in listOf("/push/send", "/functions/fn", "/installations")) {
            val req = Request.Builder().url("$base/api/apps/${a.appId}$path")
                .header("Accept", "application/json").header("X-Mozia-App-Key", a.clientKey)
                .post("{}".toRequestBody("application/json".toMediaType())).build()
            http.newCall(req).execute().use { assertEquals("$path", 401, it.code) }
        }
    }

    @Test
    fun t11_logout_revokes_the_session() = runBlocking {
        val again = anon.auth.login(a.appId, LoginParams(ownerEmail, "Password123!"))
        val session = anon.withSession(again.data.sessionToken)
        assertEquals(ownerEmail, session.auth.me(a.appId).data.user.email)
        session.auth.logout(a.appId)
        assertEquals(401, failure { session.auth.me(a.appId) }.status)
        // The other session of the same user is untouched.
        assertEquals(ownerEmail, owner.auth.me(a.appId).data.user.email)
    }
}
