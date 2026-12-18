package app.imgsync.client.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class UploaderTest {

    private fun item(
        key: String,
        sourceId: String,
        mtimeSec: Long,
        size: Long = 4,
        name: String = "$key.jpg",
    ) = MediaItem(
        key = key,
        sourceId = sourceId,
        displayName = name,
        mimeType = "image/jpeg",
        size = size,
        mtimeSec = mtimeSec,
        dateTakenMs = null,
    )

    private fun sourceOf(vararg items: MediaItem): FakeMediaSource {
        // Content differs per item so the remote's checksum dedupe does not kick in.
        val content = items.associate { item ->
            item.sourceId to ByteArray(item.size.toInt()) { i -> (item.sourceId.hashCode() + i).toByte() }
        }
        return FakeMediaSource(items.toList(), content)
    }

    @Test
    fun uploads_new_items_oldest_first_and_records_them() {
        val a = item("a:1:4:300", "image:1", 300)
        val b = item("b:2:4:100", "image:2", 100)
        val c = item("c:3:4:200", "image:3", 200)
        val remote = FakeRemoteStore()
        val state = FakeState()

        val report = Uploader(sourceOf(a, b, c), remote, state).runOnce()

        assertEquals(3, report.uploaded)
        assertEquals(0, report.duplicates)
        assertEquals(0, report.failed)
        assertEquals(0, report.remaining)
        assertNull(report.error)
        assertEquals(listOf(b.key, c.key, a.key), remote.uploads)
        assertEquals(setOf(a.key, b.key, c.key), state.uploadedKeys)
    }

    @Test
    fun skips_items_that_are_already_marked_as_uploaded() {
        val a = item("a:1:4:100", "image:1", 100)
        val b = item("b:2:4:200", "image:2", 200)
        val remote = FakeRemoteStore()
        val state = FakeState(uploaded = setOf(a.key))

        val report = Uploader(sourceOf(a, b), remote, state).runOnce()

        assertEquals(1, report.uploaded)
        assertEquals(listOf(b.key), remote.uploads)
        assertEquals(setOf(a.key, b.key), state.uploadedKeys)
    }

    @Test
    fun re_uploads_an_item_whose_key_changed() {
        val old = item("image:7:4:100", "image:7", 100)
        val edited = item("image:7:8:500", "image:7", 500, size = 8)
        val remote = FakeRemoteStore()
        val state = FakeState(uploaded = setOf(old.key))

        val report = Uploader(sourceOf(edited), remote, state).runOnce()

        assertEquals(1, report.uploaded)
        assertEquals(listOf(edited.key), remote.uploads)
    }

    @Test
    fun counts_a_server_side_duplicate_as_done_without_a_second_copy() {
        val a = item("a:1:4:100", "image:1", 100)
        val b = item("b:2:4:200", "image:2", 200)
        val source = sourceOf(a, b)
        // Make both files byte-identical so the remote dedupes the second one.
        val identical = FakeMediaSource(source.list(), mapOf("image:1" to byteArrayOf(1, 2, 3, 4), "image:2" to byteArrayOf(1, 2, 3, 4)))
        val remote = FakeRemoteStore()
        val state = FakeState()

        val report = Uploader(identical, remote, state).runOnce()

        assertEquals(1, report.uploaded)
        assertEquals(1, report.duplicates)
        assertEquals(0, report.failed)
        assertEquals(1, remote.stored.size)
        assertEquals(setOf(a.key, b.key), state.uploadedKeys)
    }

    @Test
    fun stops_at_the_batch_limit_and_reports_what_is_left() {
        val items = (1..5).map { item("k$it:$it:4:$it", "image:$it", it.toLong()) }
        val remote = FakeRemoteStore()

        val report = Uploader(sourceOf(*items.toTypedArray()), remote, FakeState()).runOnce(batchSize = 2)

        assertEquals(2, report.uploaded)
        assertEquals(3, report.remaining)
        assertEquals(2, remote.uploads.size)
    }

    @Test
    fun aborts_on_a_transient_failure_without_marking_the_item() {
        val a = item("a:1:4:100", "image:1", 100)
        val b = item("b:2:4:200", "image:2", 200)
        val c = item("c:3:4:300", "image:3", 300)
        val remote = FakeRemoteStore().apply {
            uploadErrors[b.key] = { throw SyncException.Transient("connection reset") }
        }
        val state = FakeState()

        val report = Uploader(sourceOf(a, b, c), remote, state).runOnce()

        assertEquals(1, report.uploaded)
        assertEquals(0, report.failed)
        assertEquals(1, report.remaining)
        assertNotNull(report.error)
        assertTrue(report.error!!.contains("connection reset"))
        assertEquals(setOf(a.key), state.uploadedKeys)
        assertEquals(listOf(a.key, b.key), remote.uploads)
    }

    @Test
    fun aborts_on_an_auth_failure() {
        val a = item("a:1:4:100", "image:1", 100)
        val remote = FakeRemoteStore().apply {
            uploadErrors[a.key] = { throw SyncException.Auth("HTTP 401: unauthorized") }
        }
        val state = FakeState()

        val report = Uploader(sourceOf(a), remote, state).runOnce()

        assertEquals(0, report.uploaded)
        assertNotNull(report.error)
        assertTrue(report.authFailed)
        assertTrue(state.uploadedKeys.isEmpty())
    }

    @Test
    fun a_transient_failure_is_not_an_auth_failure() {
        val a = item("a:1:4:100", "image:1", 100)
        val remote = FakeRemoteStore().apply {
            uploadErrors[a.key] = { throw SyncException.Transient("connection reset") }
        }

        val report = Uploader(sourceOf(a), remote, FakeState()).runOnce()

        assertFalse(report.authFailed)
    }

    @Test
    fun continues_after_a_permanent_failure() {
        val a = item("a:1:4:100", "image:1", 100)
        val b = item("b:2:4:200", "image:2", 200)
        val c = item("c:3:4:300", "image:3", 300)
        val remote = FakeRemoteStore().apply {
            uploadErrors[b.key] = { throw SyncException.Permanent("HTTP 413: too large") }
        }
        val state = FakeState()

        val report = Uploader(sourceOf(a, b, c), remote, state).runOnce()

        assertEquals(2, report.uploaded)
        assertEquals(1, report.failed)
        assertEquals(0, report.remaining)
        assertNull(report.error)
        assertEquals(setOf(a.key, c.key), state.uploadedKeys)
    }

    @Test
    fun continues_when_a_local_file_has_disappeared() {
        val a = item("a:1:4:100", "image:1", 100)
        val b = item("b:2:4:200", "image:2", 200)
        val source = sourceOf(a, b).apply { unreadable = setOf("image:2") }
        val remote = FakeRemoteStore()
        val state = FakeState()

        val report = Uploader(source, remote, state).runOnce()

        assertEquals(1, report.uploaded)
        assertEquals(1, report.failed)
        assertNull(report.error)
        assertEquals(setOf(a.key), state.uploadedKeys)
        assertFalse(b.key in state.uploadedKeys)
    }

    @Test
    fun a_file_not_found_exception_from_the_source_is_not_fatal() {
        val a = item("a:1:4:100", "image:1", 100)
        val source = object : MediaSource {
            override fun list() = listOf(a)
            override fun open(item: MediaItem) = throw FileNotFoundException("nope")
        }
        val report = Uploader(source, FakeRemoteStore(), FakeState()).runOnce()

        assertEquals(0, report.uploaded)
        assertEquals(1, report.failed)
        assertNull(report.error)
    }
}
