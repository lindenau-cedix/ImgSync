package app.imgsync.client.net

import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.RemoteFile
import app.imgsync.client.core.SyncException
import app.imgsync.client.core.UploadResult
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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

    private fun enqueueBytes(status: Int, bytes: ByteArray) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(Buffer().write(bytes)))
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

        val error = assertThrows(SyncException.Auth::class.java) { store().pending(10) }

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
    fun pending_parses_the_listing() {
        enqueue(
            200,
            """{"files":[
                {"id":"f1","filename":"a.jpg","mime_type":"image/jpeg","size":12,"sha256":"aaa",
                 "mtime_sec":100,"date_taken_ms":null,"device":"d"},
                {"id":"f2","filename":"b.mp4","mime_type":"video/mp4","size":99,"sha256":"bbb",
                 "mtime_sec":200,"date_taken_ms":1700000000000,"device":"d"}
            ],"count":2}""",
        )

        val files = store().pending(50)

        assertEquals(
            listOf(
                RemoteFile("f1", "a.jpg", "image/jpeg", 12, "aaa", 100, null, "d"),
                RemoteFile("f2", "b.mp4", "video/mp4", 99, "bbb", 200, 1_700_000_000_000L, "d"),
            ),
            files,
        )
        val request = only()
        assertEquals("/api/files?state=pending&limit=50", request.path)
        assertEquals("abc123.access", request.getHeader("CF-Access-Client-Id"))
        assertEquals("s3cret", request.getHeader("CF-Access-Client-Secret"))
    }

    @Test
    fun download_returns_the_body() {
        enqueueBytes(200, byteArrayOf(7, 8, 9))

        val bytes = store().download(RemoteFile("f1", "a.jpg", "image/jpeg", 3, "aaa", 1, null, "d"))
            .use { it.readBytes() }

        assertArrayEquals(byteArrayOf(7, 8, 9), bytes)
        val request = only()
        assertEquals("/api/files/f1/content", request.path)
        assertEquals("abc123.access", request.getHeader("CF-Access-Client-Id"))
        assertEquals("s3cret", request.getHeader("CF-Access-Client-Secret"))
    }

    @Test
    fun download_maps_404_to_a_permanent_error() {
        enqueue(404, """{"error":"not found"}""")

        assertThrows(SyncException.Permanent::class.java) {
            store().download(RemoteFile("f1", "a.jpg", "image/jpeg", 3, "aaa", 1, null, "d"))
        }
    }

    @Test
    fun ack_posts_to_the_ack_endpoint() {
        enqueue(200, """{"id":"f1","state":"delivered","deleted":true}""")

        store().ack("f1")

        val request = only()
        assertEquals("POST", request.method)
        assertEquals("/api/files/f1/ack", request.path)
        assertEquals("abc123.access", request.getHeader("CF-Access-Client-Id"))
        assertEquals("s3cret", request.getHeader("CF-Access-Client-Secret"))
        assertNull(request.getHeader("Authorization"))
        assertEquals(0, request.body.size)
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
