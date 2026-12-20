package app.imgsync.client.net

import app.imgsync.client.core.Downloader
import app.imgsync.client.core.FakeMediaSource
import app.imgsync.client.core.FakeState
import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.RecordingSink
import app.imgsync.client.core.Uploader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
 * relay reached directly simply ignores them.
 *
 * File names and contents are unique per run, so the relay may already hold
 * files (including earlier copies of this test's own uploads) without
 * affecting the result.
 */
class ServerContractTest {

    @get:Rule
    val scratch = TemporaryFolder()

    private val baseUrl: String? = System.getenv("IMGSYNC_E2E_URL")
    private val clientId: String? = System.getenv("IMGSYNC_E2E_CLIENT_ID")
    private val clientSecret: String? = System.getenv("IMGSYNC_E2E_CLIENT_SECRET")

    @Test
    fun media_travels_from_the_uploader_to_the_downloader() {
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
        val uploaderState = FakeState()
        val uploaderRemote = HttpRemoteStore(baseUrl!!, clientId!!, clientSecret!!, "nosync-phone")

        val upload = Uploader(source, uploaderRemote, uploaderState).runOnce()

        assertNull(upload.error)
        assertEquals(2, upload.uploaded)
        val uploaded = uploaderRemote.pending(5000).filter { it.filename == photoName || it.filename == clipName }
        assertEquals(setOf(photoName, clipName), uploaded.map { it.filename }.toSet())

        val sink = RecordingSink()
        val downloaderState = FakeState()
        val downloaderRemote = HttpRemoteStore(baseUrl, clientId, clientSecret, "google-phone")
        val downloader = Downloader(downloaderRemote, sink, downloaderState, scratch.root.toPath())

        val download = downloader.runOnce(batchSize = 5000)

        assertNull(download.error)
        assertEquals(0, download.failed)
        assertArrayEquals(photo, sink.storedFiles[photoName])
        assertArrayEquals(clip, sink.storedFiles[clipName])
        assertTrue(downloaderState.deliveredIds.containsAll(uploaded.map { it.id }))

        // Acked files are gone from the relay and are not fetched again.
        assertFalse(downloaderRemote.pending(5000).any { it.filename == photoName || it.filename == clipName })
        val second = downloader.runOnce(batchSize = 5000)
        assertNull(second.error)
        assertArrayEquals(photo, sink.storedFiles[photoName])
        assertArrayEquals(clip, sink.storedFiles[clipName])
    }
}
