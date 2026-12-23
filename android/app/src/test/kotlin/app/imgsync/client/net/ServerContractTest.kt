package app.imgsync.client.net

import app.imgsync.client.core.Cleaner
import app.imgsync.client.core.FakeMediaDeleter
import app.imgsync.client.core.FakeMediaSource
import app.imgsync.client.core.FakeState
import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.Uploader
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * End-to-end check of the real client against a real imgsyncd.
 *
 * Skipped unless IMGSYNC_E2E_URL, IMGSYNC_E2E_CLIENT_ID and
 * IMGSYNC_E2E_CLIENT_SECRET are set, e.g.
 *   ./gradlew :app:testDebugUnitTest \
 *     -PimgsyncE2eUrl=http://127.0.0.1:8730 \
 *     -PimgsyncE2eClientId=abc123.access -PimgsyncE2eClientSecret=secret
 *
 * The credentials are the Cloudflare Access service token the app sends; a
 * relay reached directly simply ignores them. The relay is expected to run
 * without Google Photos credentials, so what arrives waits there as pending.
 *
 * File names and contents are unique per run, so the relay may already hold
 * files (including earlier copies of this test's own uploads) without
 * affecting the result.
 */
class ServerContractTest {

    private val baseUrl: String? = System.getenv("IMGSYNC_E2E_URL")
    private val clientId: String? = System.getenv("IMGSYNC_E2E_CLIENT_ID")
    private val clientSecret: String? = System.getenv("IMGSYNC_E2E_CLIENT_SECRET")

    @Test
    fun media_reaches_the_relay_and_is_not_sent_twice() {
        assumeTrue(
            "IMGSYNC_E2E_URL / IMGSYNC_E2E_CLIENT_ID / IMGSYNC_E2E_CLIENT_SECRET not set",
            baseUrl != null && clientId != null && clientSecret != null,
        )

        val runId = UUID.randomUUID().toString().substring(0, 8)
        val photoName = "IMG_$runId.jpg"
        val clipName = "VID_$runId.mp4"
        val photo = ByteArray(4096) { (it * 7).toByte() } + runId.toByteArray()
        val clip = ByteArray(9000) { (it % 251).toByte() } + runId.toByteArray()
        val items = listOf(
            MediaItem("image:1:${photo.size}:100", "image:1", photoName, "image/jpeg", photo.size.toLong(), 100, 1_699_999_999_000L),
            MediaItem("video:2:${clip.size}:200", "video:2", clipName, "video/mp4", clip.size.toLong(), 200, null),
        )
        val source = FakeMediaSource(items, mapOf("image:1" to photo, "video:2" to clip))
        val state = FakeState()
        val remote = HttpRemoteStore(baseUrl!!, clientId!!, clientSecret!!, "nosync-phone")

        val upload = Uploader(source, remote, state).runOnce()

        assertNull(upload.error)
        assertEquals(2, upload.uploaded)

        val pending = pendingOnServer().filter { it.getString("filename") in setOf(photoName, clipName) }
        assertEquals(setOf(photoName, clipName), pending.map { it.getString("filename") }.toSet())
        val storedPhoto = pending.first { it.getString("filename") == photoName }
        assertEquals(photo.size.toLong(), storedPhoto.getLong("size"))
        assertEquals("image/jpeg", storedPhoto.getString("mime_type"))
        assertEquals("nosync-phone", storedPhoto.getString("device"))
        assertEquals(1_699_999_999_000L, storedPhoto.getLong("date_taken_ms"))
        assertEquals("pending", storedPhoto.getString("state"))

        // The client remembers what it sent: a second pass uploads nothing.
        val second = Uploader(source, remote, state).runOnce()

        assertNull(second.error)
        assertEquals(0, second.uploaded)
        assertEquals(0, second.remaining)
    }

    @Test
    fun only_what_the_relay_confirms_is_planned_for_deletion() {
        assumeTrue(
            "IMGSYNC_E2E_URL / IMGSYNC_E2E_CLIENT_ID / IMGSYNC_E2E_CLIENT_SECRET not set",
            baseUrl != null && clientId != null && clientSecret != null,
        )

        val runId = UUID.randomUUID().toString().substring(0, 8)
        val name = "IMG_$runId.jpg"
        val photo = ByteArray(4096) { (it * 3).toByte() } + runId.toByteArray()
        val item = MediaItem("image:1:${photo.size}:100", "image:1", name, "image/jpeg", photo.size.toLong(), 100, null)
        val source = FakeMediaSource(listOf(item), mapOf("image:1" to photo))
        val state = FakeState()
        val remote = HttpRemoteStore(baseUrl!!, clientId!!, clientSecret!!, "nosync-phone")

        assertNull(Uploader(source, remote, state).runOnce().error)
        val relayId = state.remoteId(item.key)!!

        // Without Google Photos credentials the relay holds the file back; with
        // them it may already be through. Either way the cleaner plans exactly
        // what the relay confirms and nothing else.
        val confirmed = remote.confirmed(listOf(relayId, "not-a-relay-id"))
        assertFalse("not-a-relay-id" in confirmed)

        val plan = Cleaner(source, remote, state, FakeMediaDeleter()).plan()

        if (relayId in confirmed) {
            assertEquals(listOf(item), plan.items)
            assertEquals(0, plan.awaitingGoogle)
        } else {
            assertEquals(emptyList<MediaItem>(), plan.items)
            assertEquals(1, plan.awaitingGoogle)
        }
    }

    /** Reads the relay's pending listing directly; the app itself never lists. */
    private fun pendingOnServer(): List<JSONObject> {
        val connection = URL("$baseUrl/api/files?state=pending&limit=5000").openConnection() as HttpURLConnection
        connection.setRequestProperty("CF-Access-Client-Id", clientId)
        connection.setRequestProperty("CF-Access-Client-Secret", clientSecret)
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        try {
            assertEquals(HttpURLConnection.HTTP_OK, connection.responseCode)
            val files = JSONObject(connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                .getJSONArray("files")
            return (0 until files.length()).map { files.getJSONObject(it) }
        } finally {
            connection.disconnect()
        }
    }
}
