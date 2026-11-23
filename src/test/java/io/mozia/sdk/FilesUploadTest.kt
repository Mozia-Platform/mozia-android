package io.mozia.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

/**
 * Uploads against Core's `UploadFileRequest` (`file` required, `max:51200` KB = 50 MiB).
 *
 * Root cause of the baseline defects: `upload(File)` was `uploadBytes(file.readBytes())`,
 * so the whole file was loaded into the heap before a byte was sent, and nothing checked
 * the size, so a 200 MB file was read into memory only for the server to refuse it. Every
 * part was also labelled `application/octet-stream`, which Core stores as the file's
 * mime_type (`getClientMimeType()`) and serves back on download.
 */
class FilesUploadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        // Keep only the start of each recorded body: the 50 MiB case must not be buffered.
        server.bodyLimit = 4096
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
    }

    private fun files() = FilesApi(MoziaConfig(server.url("/").toString(), "k", "session"))

    private fun created(size: Long, mime: String = "application/octet-stream") = MockResponse().setResponseCode(201)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"success":true,"data":{"id":1,"app_id":1,"app_user_id":2,"filename":"f","mime_type":"$mime","size":$size,"created_at":"c","updated_at":"u"}}""")

    private fun sparse(name: String, size: Long) = tmp.newFile(name).also { f ->
        RandomAccessFile(f, "rw").use { it.setLength(size) }
    }

    @Test
    fun `one byte over 50 MiB is refused locally, before any request`() = runBlocking {
        val big = sparse("big.bin", FilesApi.MAX_UPLOAD_BYTES + 1)
        try {
            files().upload(1, big)
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(0, e.status)
            assertEquals(MoziaError.PAYLOAD_TOO_LARGE, e.code)
        }
        try {
            files().uploadBytes(1, ByteArray((FilesApi.MAX_UPLOAD_BYTES + 1).toInt()))
            fail("expected MoziaError")
        } catch (e: MoziaError) {
            assertEquals(MoziaError.PAYLOAD_TOO_LARGE, e.code)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `exactly 50 MiB is sent, streamed from the file under the field name file`() = runBlocking {
        val limit = sparse("limit.bin", FilesApi.MAX_UPLOAD_BYTES)
        server.enqueue(created(FilesApi.MAX_UPLOAD_BYTES))
        val res = files().upload(1, limit)
        assertEquals(FilesApi.MAX_UPLOAD_BYTES, res.data.size)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/apps/1/files", req.path)
        assertEquals("session", req.getHeader("X-Mozia-Session-Token"))
        // The whole multipart body arrived: the file plus the part framing.
        assertTrue(req.bodySize > FilesApi.MAX_UPLOAD_BYTES)
        val head = req.body.readUtf8()
        assertTrue(head, head.contains("""Content-Disposition: form-data; name="file"; filename="limit.bin""""))
        assertTrue(head, head.contains("Content-Length: ${FilesApi.MAX_UPLOAD_BYTES}"))
    }

    @Test
    fun `the part type is guessed from the name, overridable, and octet-stream otherwise`() = runBlocking {
        val png = tmp.newFile("photo.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        server.enqueue(created(3, "image/png"))
        files().upload(1, png)
        assertTrue(server.takeRequest().body.readUtf8().contains("Content-Type: image/png"))

        server.enqueue(created(3))
        files().uploadBytes(1, byteArrayOf(1, 2, 3), "notes.txt", contentType = "text/markdown; charset=utf-8")
        assertTrue(server.takeRequest().body.readUtf8().contains("Content-Type: text/markdown; charset=utf-8"))

        server.enqueue(created(3))
        files().uploadBytes(1, byteArrayOf(1, 2, 3), "blob")
        assertTrue(server.takeRequest().body.readUtf8().contains("Content-Type: application/octet-stream"))
    }

    @Test
    fun `the uploaded bytes are the file's bytes`() = runBlocking {
        server.bodyLimit = Long.MAX_VALUE
        val f = tmp.newFile("a.bin").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        server.enqueue(created(4))
        files().upload(1, f, filename = "renamed.bin")
        val body = server.takeRequest().body.readByteArray()
        val text = String(body, Charsets.ISO_8859_1)
        assertTrue(text.contains("""filename="renamed.bin""""))
        assertTrue(text.contains(String(byteArrayOf(9, 8, 7, 6), Charsets.ISO_8859_1)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a missing file is a caller error, not a network error`(): Unit = runBlocking {
        files().upload(1, java.io.File(tmp.root, "missing.bin"))
    }
}
