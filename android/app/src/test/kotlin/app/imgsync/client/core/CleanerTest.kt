package app.imgsync.client.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class CleanerTest {

    private fun item(key: String, sourceId: String, size: Long = 4) = MediaItem(
        key = key,
        sourceId = sourceId,
        displayName = "$key.jpg",
        mimeType = "image/jpeg",
        size = size,
        mtimeSec = 100,
        dateTakenMs = null,
    )

    private fun sourceOf(vararg items: MediaItem) = FakeMediaSource(
        items.toList(),
        items.associate { it.sourceId to ByteArray(it.size.toInt()) },
    )

    private fun cleaner(
        source: FakeMediaSource,
        remote: FakeRemoteStore,
        state: FakeState,
        deleter: FakeMediaDeleter = FakeMediaDeleter(),
    ) = Cleaner(source, remote, state, deleter)

    @Test
    fun plan_holds_only_what_google_photos_has_confirmed() {
        val inGoogle = item("image:1:4:100", "image:1", size = 40)
        val waiting = item("image:2:4:100", "image:2")
        val neverSent = item("image:3:4:100", "image:3")
        val state = FakeState(remoteIds = mapOf(inGoogle.key to "r1", waiting.key to "r2"))
        val remote = FakeRemoteStore().apply { confirmedIds += "r1" }

        val plan = cleaner(sourceOf(inGoogle, waiting, neverSent), remote, state).plan()

        assertEquals(listOf(inGoogle), plan.items)
        assertEquals(40L, plan.bytes)
        assertEquals(1, plan.awaitingGoogle)
        assertEquals(1, plan.notSent)
    }

    @Test
    fun plan_asks_the_relay_about_everything_this_device_sent() {
        val a = item("image:1:4:100", "image:1")
        val b = item("image:2:4:100", "image:2")
        val state = FakeState(remoteIds = mapOf(a.key to "r1", b.key to "r2"))
        val remote = FakeRemoteStore()

        cleaner(sourceOf(a, b), remote, state).plan()

        assertEquals(listOf(listOf("r1", "r2")), remote.confirmedRequests)
    }

    @Test
    fun plan_does_not_call_the_relay_when_nothing_was_sent() {
        val remote = FakeRemoteStore()

        val plan = cleaner(sourceOf(item("image:1:4:100", "image:1")), remote, FakeState()).plan()

        assertEquals(emptyList<MediaItem>(), plan.items)
        assertEquals(1, plan.notSent)
        assertEquals(emptyList<List<String>>(), remote.confirmedRequests)
    }

    @Test
    fun delete_removes_what_the_relay_confirms() {
        val a = item("image:1:4:100", "image:1")
        val b = item("image:2:4:100", "image:2")
        val state = FakeState(remoteIds = mapOf(a.key to "r1", b.key to "r2"))
        val remote = FakeRemoteStore().apply { confirmedIds += setOf("r1", "r2") }
        val deleter = FakeMediaDeleter()

        val report = cleaner(sourceOf(a, b), remote, state, deleter).delete(listOf(a, b))

        assertEquals(listOf(a.key, b.key), deleter.attempted)
        assertEquals(2, report.deleted)
        assertEquals(0, report.alreadyGone)
        assertEquals(0, report.failed)
        assertEquals(0, report.notConfirmed)
        assertEquals(emptyList<MediaItem>(), report.needsConsent)
    }

    @Test
    fun delete_leaves_alone_what_the_relay_does_not_confirm() {
        val confirmed = item("image:1:4:100", "image:1")
        val revoked = item("image:2:4:100", "image:2")
        val unknown = item("image:3:4:100", "image:3")
        val state = FakeState(remoteIds = mapOf(confirmed.key to "r1", revoked.key to "r2"))
        val remote = FakeRemoteStore().apply { confirmedIds += "r1" }
        val deleter = FakeMediaDeleter()

        val report = cleaner(sourceOf(confirmed, revoked, unknown), remote, state, deleter)
            .delete(listOf(confirmed, revoked, unknown))

        assertEquals(listOf(confirmed.key), deleter.attempted)
        assertEquals(1, report.deleted)
        assertEquals(2, report.notConfirmed)
    }

    @Test
    fun delete_does_not_ask_again_for_an_item_the_relay_never_heard_of() {
        val a = item("image:1:4:100", "image:1")
        val remote = FakeRemoteStore().apply { confirmedIds += "r1" }
        val deleter = FakeMediaDeleter()

        // No local state for a: it was never sent from this device.
        val report = cleaner(sourceOf(a), remote, FakeState(), deleter).delete(listOf(a))

        assertEquals(emptyList<String>(), deleter.attempted)
        assertEquals(1, report.notConfirmed)
        assertEquals(emptyList<List<String>>(), remote.confirmedRequests)
    }

    @Test
    fun delete_leaves_alone_a_file_that_changed_since_it_was_planned() {
        // The plan was made for the 4-byte version; the device now holds an
        // 8-byte edit of the same row, which is a different upload.
        val planned = item("image:7:4:100", "image:7")
        val edited = item("image:7:8:500", "image:7", size = 8)
        val state = FakeState(remoteIds = mapOf(planned.key to "r1"))
        val remote = FakeRemoteStore().apply { confirmedIds += "r1" }
        val deleter = FakeMediaDeleter()

        val report = cleaner(sourceOf(edited), remote, state, deleter).delete(listOf(planned))

        assertEquals(emptyList<String>(), deleter.attempted)
        assertEquals(1, report.notConfirmed)
        assertEquals(emptyList<List<String>>(), remote.confirmedRequests)
    }

    @Test
    fun delete_counts_a_file_that_is_no_longer_on_the_device_as_gone() {
        // Android's own confirmation dialog deletes the files it was allowed to;
        // the second pass then finds nothing left to remove.
        val a = item("image:1:4:100", "image:1")
        val state = FakeState(remoteIds = mapOf(a.key to "r1"))
        val remote = FakeRemoteStore().apply { confirmedIds += "r1" }
        val deleter = FakeMediaDeleter()

        val report = cleaner(sourceOf(), remote, state, deleter).delete(listOf(a))

        assertEquals(emptyList<String>(), deleter.attempted)
        assertEquals(1, report.alreadyGone)
        assertEquals(0, report.notConfirmed)
        assertEquals(emptyList<List<String>>(), remote.confirmedRequests)
    }

    @Test
    fun delete_reports_the_items_android_wants_the_user_to_confirm() {
        val a = item("image:1:4:100", "image:1")
        val b = item("image:2:4:100", "image:2")
        val state = FakeState(remoteIds = mapOf(a.key to "r1", b.key to "r2"))
        val remote = FakeRemoteStore().apply { confirmedIds += setOf("r1", "r2") }
        val deleter = FakeMediaDeleter(mapOf(b.key to DeleteResult.NEEDS_CONSENT))

        val report = cleaner(sourceOf(a, b), remote, state, deleter).delete(listOf(a, b))

        assertEquals(1, report.deleted)
        assertEquals(listOf(b), report.needsConsent)
    }

    @Test
    fun delete_counts_files_that_are_already_gone_and_files_that_fail() {
        val gone = item("image:1:4:100", "image:1")
        val broken = item("image:2:4:100", "image:2")
        val state = FakeState(remoteIds = mapOf(gone.key to "r1", broken.key to "r2"))
        val remote = FakeRemoteStore().apply { confirmedIds += setOf("r1", "r2") }
        val deleter = FakeMediaDeleter(
            mapOf(gone.key to DeleteResult.ALREADY_GONE, broken.key to DeleteResult.FAILED),
        )

        val report = cleaner(sourceOf(gone, broken), remote, state, deleter).delete(listOf(gone, broken))

        assertEquals(0, report.deleted)
        assertEquals(1, report.alreadyGone)
        assertEquals(1, report.failed)
        assertEquals(0, report.notConfirmed)
    }

    @Test
    fun nothing_is_deleted_when_the_relay_cannot_be_reached() {
        val a = item("image:1:4:100", "image:1")
        val state = FakeState(remoteIds = mapOf(a.key to "r1"))
        val remote = FakeRemoteStore().apply {
            confirmedError = { throw SyncException.Transient("connection reset") }
        }
        val deleter = FakeMediaDeleter()

        assertThrows(SyncException.Transient::class.java) {
            cleaner(sourceOf(a), remote, state, deleter).delete(listOf(a))
        }
        assertEquals(emptyList<String>(), deleter.attempted)
    }

    @Test
    fun sizes_are_readable_for_the_confirmation_dialog() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("1023 B", formatBytes(1023))
        assertEquals("1.0 kB", formatBytes(1024))
        assertEquals("1.5 kB", formatBytes(1536))
        assertEquals("1.0 MB", formatBytes(1024L * 1024))
        assertEquals("5.0 GB", formatBytes(5L * 1024 * 1024 * 1024))
        assertEquals("1.0 TB", formatBytes(1024L * 1024 * 1024 * 1024))
        // The largest a 200 MB photo / 20 GB video can add up to stays in range.
        assertTrue(formatBytes(Long.MAX_VALUE).endsWith(" PB"))
    }
}
