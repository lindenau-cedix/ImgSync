package app.imgsync.client.net

import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.ServerStatus
import app.imgsync.client.core.SyncException
import app.imgsync.client.core.UploadResult
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

class HttpRemoteStoreTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun store(
        url: String = baseUrl,
        clientId: String = "abc123.access",
        clientSecret: String = "s3cret",
    ) = HttpRemoteStore(url, clientId, clientSecret, "phone-a")

    private fun item(
        name: String = "IMG_1.jpg",
        size: Long = 5,
        dateTakenMs: Long? = 1_699_999_999_000L,
    ) = MediaItem(
        key = "image:1:$size:1700000123",
        sourceId = "image:1",
        displayName = name,
        mimeType = "image/jpeg",
        size = size,
        mtimeSec = 1_700_000_123L,
        dateTakenMs = dateTakenMs,
    )

    private fun only(): RecordedRequest = server.takeRequest()

    /** A body whose length matches the default [item] size. */
    private fun payload(size: Int = 5): ByteArrayInputStream = ByteArrayInputStream(ByteArray(size))

    private fun enqueue(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    private fun idsIn(body: String): List<String> {
        val array = JSONObject(body).getJSONArray("ids")
        return (0 until array.length()).map { array.getString(it) }
    }

    @Test
    fun upload_sends_metadata_headers_and_the_body() {
        enqueue(201, """{"id":"abc","duplicate":false}""")

        val result = store().upload(item(name = "IMG ä (1).jpg"), ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)))

        assertEquals(UploadResult("abc", false), result)
        val request = only()
        assertEquals("POST", request.method)
        assertEquals("/api/files", request.path)
        assertEquals("abc123.access", request.getHeader("CF-Access-Client-Id"))
        assertEquals("s3cret", request.getHeader("CF-Access-Client-Secret"))
        assertNull(request.getHeader("Authorization"))
        assertEquals("IMG%20%C3%A4%20%281%29.jpg", request.getHeader("X-Filename"))
        assertEquals("image/jpeg", request.getHeader("X-Mime-Type"))
        assertEquals("1700000123", request.getHeader("X-Mtime-Sec"))
        assertEquals("1699999999000", request.getHeader("X-Date-Taken-Ms"))
        assertEquals("phone-a", request.getHeader("X-Device"))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), request.body.readByteArray())
    }

    @Test
    fun upload_omits_the_date_taken_header_when_it_is_unknown() {
        enqueue(201, """{"id":"abc","duplicate":false}""")

        store().upload(item(dateTakenMs = null), ByteArrayInputStream(payload().readBytes()))

        assertNull(only().getHeader("X-Date-Taken-Ms"))
    }

    @Test
    fun upload_reports_a_server_side_duplicate() {
        enqueue(200, """{"id":"existing","duplicate":true}""")

        val result = store().upload(item(), ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)))

        assertEquals(UploadResult("existing", true), result)
    }

    @Test
    fun upload_maps_401_to_an_auth_error() {
        enqueue(401, """{"error":"unauthorized"}""")

        val error = assertThrows(SyncException.Auth::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
        assertTrue(error.message, error.message!!.contains("401"))
    }

    @Test
    fun upload_maps_403_to_an_auth_error_and_keeps_the_server_message() {
        enqueue(403, """{"error":"forbidden"}""")

        val error = assertThrows(SyncException.Auth::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
        assertTrue(error.message, error.message!!.contains("forbidden"))
    }

    @Test
    fun a_cloudflare_html_403_maps_to_an_auth_error_naming_the_credentials() {
        enqueue(403, "<html><body>Access denied</body></html>")

        val error = assertThrows(SyncException.Auth::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
        assertTrue(error.message, error.message!!.contains("Client ID"))
    }

    @Test
    fun a_redirect_to_the_access_login_page_maps_to_an_auth_error() {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "https://team.cloudflareaccess.com/cdn-cgi/access/login/app"),
        )

        val error = assertThrows(SyncException.Auth::class.java) { store().status() }

        assertTrue(error.message, error.message!!.contains("302"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun upload_maps_500_to_a_transient_error() {
        enqueue(500, """{"error":"boom"}""")

        assertThrows(SyncException.Transient::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
    }

    @Test
    fun upload_maps_413_to_a_permanent_error() {
        enqueue(413, """{"error":"too large"}""")

        assertThrows(SyncException.Permanent::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
    }

    @Test
    fun a_cloudflare_html_413_explains_the_size_limit() {
        enqueue(413, "<html><body>Request entity too large</body></html>")

        val error = assertThrows(SyncException.Permanent::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
        assertTrue(error.message, error.message!!.contains("too large"))
    }

    @Test
    fun a_network_failure_maps_to_a_transient_error() {
        // Nothing listens on port 1.
        assertThrows(SyncException.Transient::class.java) {
            store(url = "http://127.0.0.1:1").upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
    }

    @Test
    fun status_parses_the_server_stats() {
        enqueue(
            200,
            """{"pending":2,"pending_bytes":1234,"uploaded":40,"failed":1,"google_photos":"configured"}""",
        )

        val status = store().status()

        assertEquals(ServerStatus(2, 1234, 40, 1, "configured"), status)
        val request = only()
        assertEquals("GET", request.method)
        assertEquals("/api/stats", request.path)
        assertEquals("abc123.access", request.getHeader("CF-Access-Client-Id"))
        assertEquals("s3cret", request.getHeader("CF-Access-Client-Secret"))
    }

    @Test
    fun status_reports_a_server_without_google_photos_credentials() {
        enqueue(
            200,
            """{"pending":1,"pending_bytes":5,"uploaded":0,"failed":0,"google_photos":"missing"}""",
        )

        assertEquals("missing", store().status().googlePhotos)
    }

    @Test
    fun status_maps_401_to_an_auth_error() {
        enqueue(401, """{"error":"unauthorized"}""")

        assertThrows(SyncException.Auth::class.java) { store().status() }
    }

    @Test
    fun status_maps_500_to_a_transient_error() {
        enqueue(500, """{"error":"boom"}""")

        assertThrows(SyncException.Transient::class.java) { store().status() }
    }

    @Test
    fun confirmed_posts_the_ids_and_returns_what_the_server_confirms() {
        enqueue(200, """{"confirmed":["b","a"],"count":2}""")

        val result = store().confirmed(listOf("a", "b", "c"))

        assertEquals(setOf("a", "b"), result)
        val request = only()
        assertEquals("POST", request.method)
        assertEquals("/api/confirmed", request.path)
        assertEquals("application/json", request.getHeader("Content-Type"))
        assertEquals("abc123.access", request.getHeader("CF-Access-Client-Id"))
        assertEquals("s3cret", request.getHeader("CF-Access-Client-Secret"))
        assertEquals(listOf("a", "b", "c"), idsIn(request.body.readUtf8()))
    }

    @Test
    fun confirmed_without_ids_asks_nothing() {
        assertEquals(emptySet<String>(), store().confirmed(emptyList()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun confirmed_splits_long_lists_into_batches() {
        val ids = (1..1200).map { "id-$it" }
        enqueue(200, """{"confirmed":["id-1"],"count":1}""")
        enqueue(200, """{"confirmed":["id-600"],"count":1}""")
        enqueue(200, """{"confirmed":[],"count":0}""")

        val result = store().confirmed(ids)

        assertEquals(setOf("id-1", "id-600"), result)
        assertEquals(3, server.requestCount)
        assertEquals(ids.subList(0, 500), idsIn(server.takeRequest().body.readUtf8()))
        assertEquals(ids.subList(500, 1000), idsIn(server.takeRequest().body.readUtf8()))
        assertEquals(ids.subList(1000, 1200), idsIn(server.takeRequest().body.readUtf8()))
    }

    @Test
    fun a_relay_without_the_route_is_reported_as_too_old() {
        enqueue(404, """{"error":"not found"}""")

        val error = assertThrows(SyncException.Permanent::class.java) { store().confirmed(listOf("a")) }

        assertTrue(error.message, error.message!!.contains("imgsyncd"))
    }

    @Test
    fun confirmed_maps_401_to_an_auth_error() {
        enqueue(401, """{"error":"unauthorized"}""")

        assertThrows(SyncException.Auth::class.java) { store().confirmed(listOf("a")) }
    }

    @Test
    fun confirmed_maps_500_to_a_transient_error() {
        enqueue(500, """{"error":"boom"}""")

        assertThrows(SyncException.Transient::class.java) { store().confirmed(listOf("a")) }
    }

    @Test
    fun a_malformed_confirmed_body_maps_to_a_permanent_error() {
        enqueue(200, """{"confirmed":"everything"}""")

        assertThrows(SyncException.Permanent::class.java) { store().confirmed(listOf("a")) }
    }

    // -- chunked uploads ---------------------------------------------------

    private fun clip(size: Long = 9000) = MediaItem(
        key = "video:1:$size:1700000123",
        sourceId = "video:1",
        displayName = "clip.mp4",
        mimeType = "video/mp4",
        size = size,
        mtimeSec = 1_700_000_123L,
        dateTakenMs = 1_699_999_999_000L,
    )

    @Test
    fun beginUpload_posts_the_metadata_and_returns_the_upload_id() {
        enqueue(201, """{"upload_id":"abc","received":0}""")

        val uploadId = store().beginUpload(clip())

        assertEquals("abc", uploadId)
        val request = only()
        assertEquals("POST", request.method)
        assertEquals("/api/uploads", request.path)
        assertEquals("application/json", request.getHeader("Content-Type"))
        val json = JSONObject(request.body.readUtf8())
        assertEquals("clip.mp4", json.getString("filename"))
        assertEquals("video/mp4", json.getString("mime_type"))
        assertEquals(9000L, json.getLong("size"))
        assertEquals(1_700_000_123L, json.getLong("mtime_sec"))
        assertEquals(1_699_999_999_000L, json.getLong("date_taken_ms"))
        assertEquals("phone-a", json.getString("device"))
    }

    @Test
    fun a_relay_without_chunked_uploads_is_reported_as_too_old() {
        enqueue(404, """{"error":"not found"}""")

        val error = assertThrows(SyncException.Permanent::class.java) { store().beginUpload(clip()) }

        assertTrue(error.message, error.message!!.contains("imgsyncd"))
    }

    @Test
    fun uploadOffset_reads_what_the_relay_already_holds() {
        enqueue(200, """{"upload_id":"abc","received":1234,"size":9000}""")

        assertEquals(1234L, store().uploadOffset("abc"))
        val request = only()
        assertEquals("GET", request.method)
        assertEquals("/api/uploads/abc", request.path)
    }

    @Test
    fun uploadOffset_of_an_upload_the_relay_forgot_is_null() {
        enqueue(404, """{"error":"unknown upload"}""")

        assertNull(store().uploadOffset("abc"))
    }

    @Test
    fun uploadChunk_sends_exactly_the_next_bytes_of_the_stream() {
        enqueue(200, """{"received":10}""")
        val input = ByteArrayInputStream(ByteArray(20) { it.toByte() })

        val received = store().uploadChunk("abc", 4, input, 6)

        assertEquals(10L, received)
        val request = only()
        assertEquals("PUT", request.method)
        assertEquals("/api/uploads/abc", request.path)
        assertEquals("4", request.getHeader("X-Chunk-Offset"))
        assertEquals("6", request.getHeader("Content-Length"))
        assertArrayEquals(ByteArray(6) { it.toByte() }, request.body.readByteArray())
        // The rest of the file is still to be read from the stream.
        assertEquals(14, input.available())
    }

    @Test
    fun uploadChunk_for_an_upload_the_relay_forgot_is_a_permanent_error() {
        enqueue(404, """{"error":"unknown upload"}""")

        assertThrows(SyncException.Permanent::class.java) {
            store().uploadChunk("abc", 0, payload(5), 5)
        }
    }

    @Test
    fun uploadChunk_at_an_offset_the_relay_does_not_have_is_a_transient_error() {
        enqueue(409, """{"error":"offset is 4, the relay has 0","received":0}""")

        assertThrows(SyncException.Transient::class.java) {
            store().uploadChunk("abc", 4, payload(5), 5)
        }
    }

    @Test
    fun a_file_that_ends_before_the_chunk_does_is_a_permanent_error() {
        assertThrows(SyncException.Permanent::class.java) {
            store().uploadChunk("abc", 0, payload(4), 10)
        }
    }

    @Test
    fun completeUpload_returns_the_file_the_relay_queued() {
        enqueue(201, """{"id":"f1","duplicate":false}""")

        val result = store().completeUpload("abc")

        assertEquals("f1", result.id)
        assertEquals(false, result.duplicate)
        val request = only()
        assertEquals("POST", request.method)
        assertEquals("/api/uploads/abc/complete", request.path)
    }

    @Test
    fun completeUpload_for_an_upload_the_relay_forgot_is_a_permanent_error() {
        enqueue(404, """{"error":"unknown upload"}""")

        assertThrows(SyncException.Permanent::class.java) { store().completeUpload("abc") }
    }

    @Test
    fun trailing_slashes_in_the_base_url_are_ignored() {
        enqueue(201, """{"id":"abc","duplicate":false}""")

        store(url = "$baseUrl///").upload(item(), ByteArrayInputStream(payload().readBytes()))

        assertEquals("/api/files", only().path)
    }

    @Test
    fun a_malformed_success_body_maps_to_a_permanent_error() {
        enqueue(201, "not json at all")

        assertThrows(SyncException.Permanent::class.java) {
            store().upload(item(), ByteArrayInputStream(payload().readBytes()))
        }
    }

    @Test
    fun a_base_url_without_a_scheme_is_rejected() {
        assertThrows(IllegalArgumentException::class.java) {
            HttpRemoteStore("vps.example.com", "id", "secret", "d")
        }
    }

    @Test
    fun a_blank_client_id_is_rejected() {
        assertThrows(IllegalArgumentException::class.java) {
            HttpRemoteStore(baseUrl, "  ", "secret", "d")
        }
    }

    @Test
    fun a_blank_client_secret_is_rejected() {
        assertThrows(IllegalArgumentException::class.java) {
            HttpRemoteStore(baseUrl, "id.access", "  ", "d")
        }
    }
}
