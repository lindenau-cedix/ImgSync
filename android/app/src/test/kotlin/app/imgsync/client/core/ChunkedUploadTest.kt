package app.imgsync.client.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Files too large for one request body are sent in chunks, so every request
 * stays under the body limit of a proxy in front of the relay. An interrupted
 * upload resumes from what the relay already holds.
 */
class ChunkedUploadTest {

    private fun item(size: Long, mtime: Long = 100) = MediaItem(
        key = "video:1:$size:$mtime",
        sourceId = "video:1",
        displayName = "clip.mp4",
        mimeType = "video/mp4",
        size = size,
        mtimeSec = mtime,
        dateTakenMs = null,
    )

    private fun sourceOf(item: MediaItem, bytes: ByteArray) =
        FakeMediaSource(listOf(item), mapOf(item.sourceId to bytes))

    @Test
    fun a_large_file_is_sent_in_chunks_and_the_relay_reassembles_it() {
        val bytes = ByteArray(10) { it.toByte() }
        val item = item(10)
        val remote = FakeRemoteStore().apply { chunkBytes = 4 }
        val state = FakeState()

        val report = Uploader(sourceOf(item, bytes), remote, state).runOnce()

        assertNull(report.error)
        assertEquals(1, report.uploaded)
        assertEquals(listOf(item), remote.beginRequests)
        val session = remote.sessions.getValue("u1")
        assertEquals(listOf(0L to 4, 4L to 4, 8L to 2), session.chunks.map { it.first to it.second.size })
        assertArrayEquals(bytes, remote.stored.getValue("r1").bytes)
        assertTrue(state.isUploaded(item.key))
        assertEquals(listOf("u1"), remote.completed)
        // Nothing left to resume: the file is done.
        assertNull(state.uploadSession(item.key))
    }

    @Test
    fun a_file_that_fits_one_request_is_still_sent_in_one() {
        val bytes = ByteArray(10) { it.toByte() }
        val item = item(10)
        val remote = FakeRemoteStore().apply { chunkBytes = 10 }
        val state = FakeState()

        val report = Uploader(sourceOf(item, bytes), remote, state).runOnce()

        assertNull(report.error)
        assertEquals(1, report.uploaded)
        assertEquals(listOf(item.key), remote.uploads)
        assertEquals(emptyList<MediaItem>(), remote.beginRequests)
        assertNull(state.uploadSession(item.key))
    }

    @Test
    fun an_interrupted_upload_resumes_where_the_relay_left_off() {
        val bytes = ByteArray(10) { it.toByte() }
        val item = item(10)
        val remote = FakeRemoteStore().apply {
            chunkBytes = 4
            chunkErrors[4L] = { throw SyncException.Transient("connection reset") }
        }
        val state = FakeState()
        val uploader = Uploader(sourceOf(item, bytes), remote, state)

        val first = uploader.runOnce()

        assertTrue(first.aborted)
        assertEquals(0, first.uploaded)
        assertFalse(state.isUploaded(item.key))
        assertEquals("u1", state.uploadSession(item.key))
        // The chunk at 4 was tried and failed; the relay kept the first one.
        assertEquals(listOf(0L, 4L), remote.chunkCalls)
        assertEquals(4L, remote.sessions.getValue("u1").received)

        remote.chunkErrors.clear()
        val second = uploader.runOnce()

        assertNull(second.error)
        assertEquals(1, second.uploaded)
        // The same session, and only the chunks that were still missing.
        assertEquals(listOf(item), remote.beginRequests)
        assertEquals(listOf("u1"), remote.offsetQueries)
        assertEquals(listOf(0L, 4L, 4L, 8L), remote.chunkCalls)
        assertArrayEquals(bytes, remote.stored.getValue("r1").bytes)
        assertNull(state.uploadSession(item.key))
    }

    @Test
    fun a_session_the_relay_no_longer_knows_is_started_over() {
        val bytes = ByteArray(10) { it.toByte() }
        val item = item(10)
        val remote = FakeRemoteStore().apply { chunkBytes = 4 }
        val state = FakeState(uploadSessions = mapOf(item.key to "gone"))

        val report = Uploader(sourceOf(item, bytes), remote, state).runOnce()

        assertNull(report.error)
        assertEquals(1, report.uploaded)
        assertEquals(listOf("gone"), remote.offsetQueries)
        assertEquals(listOf(item), remote.beginRequests)
        assertEquals(listOf(0L, 4L, 8L), remote.chunkCalls)
        assertArrayEquals(bytes, remote.stored.getValue("r1").bytes)
    }

    @Test
    fun a_file_that_shrank_since_the_session_began_is_started_over() {
        val bytes = ByteArray(6) { it.toByte() }
        val item = item(6)
        val remote = FakeRemoteStore().apply {
            chunkBytes = 4
            // What the relay holds was announced for a bigger version of the file.
            sessions["u9"] = FakeRemoteStore.Session(item(10)).apply { received = 10 }
        }
        val state = FakeState(uploadSessions = mapOf(item.key to "u9"))

        val report = Uploader(sourceOf(item, bytes), remote, state).runOnce()

        assertNull(report.error)
        assertEquals(1, report.uploaded)
        assertEquals(listOf(item), remote.beginRequests)
        assertEquals(listOf(0L, 4L), remote.chunkCalls)
        assertArrayEquals(bytes, remote.stored.getValue("r1").bytes)
    }

    @Test
    fun a_chunked_upload_of_bytes_the_relay_has_is_a_duplicate() {
        val bytes = ByteArray(10) { it.toByte() }
        val item = item(10)
        val remote = FakeRemoteStore().apply { chunkBytes = 4 }
        val state = FakeState()

        Uploader(sourceOf(item, bytes), remote, state).runOnce()
        val again = Uploader(sourceOf(item, bytes), remote, FakeState()).runOnce()

        assertNull(again.error)
        assertEquals(0, again.uploaded)
        assertEquals(1, again.duplicates)
    }

    @Test
    fun a_chunk_answered_with_another_offset_stops_the_pass_without_completing() {
        val bytes = ByteArray(10) { it.toByte() }
        val item = item(10)
        val remote = FakeRemoteStore().apply {
            chunkBytes = 4
            chunkReply = { offset, length -> offset + length - 1 }
        }
        val state = FakeState()

        val report = Uploader(sourceOf(item, bytes), remote, state).runOnce()

        // Continuing from an offset the relay does not have would write the
        // wrong bytes into the file.
        assertTrue(report.aborted)
        assertEquals(0, report.uploaded)
        assertEquals(emptyList<String>(), remote.completed)
        assertEquals("u1", state.uploadSession(item.key))
        assertFalse(state.isUploaded(item.key))
    }

    @Test
    fun a_file_that_ends_before_the_chunk_does_is_a_permanent_failure() {
        val item = item(10)
        // The stream is shorter than the item claims: the file changed under us.
        val source = FakeMediaSource(listOf(item), mapOf(item.sourceId to ByteArray(4)))
        val remote = FakeRemoteStore().apply { chunkBytes = 4 }
        val state = FakeState()

        val report = Uploader(source, remote, state).runOnce()

        assertNull(report.error)
        assertEquals(1, report.failed)
        assertEquals(0, report.uploaded)
        assertFalse(state.isUploaded(item.key))
    }
}
