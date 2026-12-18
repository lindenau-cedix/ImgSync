package app.imgsync.client.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class DownloaderTest {

    @get:Rule
    val scratch = TemporaryFolder()

    private fun remoteWith(vararg files: Pair<String, ByteArray>): FakeRemoteStore {
        val remote = FakeRemoteStore()
        files.forEachIndexed { index, (name, bytes) ->
            val id = "f${index + 1}"
            remote.stored[id] = FakeRemoteStore.Stored(
                RemoteFile(
                    id = id,
                    filename = name,
                    mimeType = if (name.endsWith(".mp4")) "video/mp4" else "image/jpeg",
                    size = bytes.size.toLong(),
                    sha256 = Hashing.sha256Hex(bytes),
                    mtimeSec = 1_700_000_000L + index,
                    dateTakenMs = 1_699_999_999_000L + index,
                    device = "nosync",
                ),
                bytes,
            )
        }
        return remote
    }

    private fun downloader(remote: FakeRemoteStore, sink: MediaSink, state: SyncState) =
        Downloader(remote, sink, state, scratch.root.toPath())

    private fun scratchFileCount(): Long = Files.list(scratch.root.toPath()).use { it.count() }

    @Test
    fun downloads_pending_files_into_the_sink_and_acks_them() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.mp4" to byteArrayOf(4, 5, 6, 7))
        val sink = RecordingSink()
        val state = FakeState()

        val report = downloader(remote, sink, state).runOnce()

        assertEquals(2, report.downloaded)
        assertEquals(0, report.reacked)
        assertEquals(0, report.duplicates)
        assertEquals(0, report.failed)
        assertEquals(0, report.remaining)
        assertNull(report.error)
        assertEquals(listOf("a.jpg", "b.mp4"), sink.storedFiles.keys.toList())
        assertArrayEquals(byteArrayOf(1, 2, 3), sink.storedFiles["a.jpg"])
        assertArrayEquals(byteArrayOf(4, 5, 6, 7), sink.storedFiles["b.mp4"])
        assertEquals(listOf("f1", "f2"), remote.acks)
        assertEquals(setOf("f1", "f2"), state.deliveredIds)
        assertTrue(remote.stored.isEmpty())
    }

    @Test
    fun re_acks_a_file_that_is_already_on_the_device_without_downloading_it() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.jpg" to byteArrayOf(4, 5, 6, 7))
        val sink = RecordingSink()
        val state = FakeState(delivered = setOf("f1"))

        val report = downloader(remote, sink, state).runOnce()

        assertEquals(1, report.downloaded)
        assertEquals(1, report.reacked)
        assertEquals(listOf("f2"), remote.downloads)
        assertEquals(listOf("f1", "f2"), remote.acks)
        assertEquals(listOf("b.jpg"), sink.storedFiles.keys.toList())
    }

    @Test
    fun refuses_a_file_whose_checksum_does_not_match() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.jpg" to byteArrayOf(4, 5, 6, 7))
        remote.corruptDownloads = setOf("f1")
        val sink = RecordingSink()
        val state = FakeState()

        val report = downloader(remote, sink, state).runOnce()

        assertEquals(1, report.downloaded)
        assertEquals(1, report.failed)
        assertNull(report.error)
        assertEquals(listOf("b.jpg"), sink.storedFiles.keys.toList())
        assertEquals(listOf("f2"), remote.acks)
        assertEquals(setOf("f2"), state.deliveredIds)
        assertTrue("corrupt file must stay pending", remote.stored.containsKey("f1"))
    }

    @Test
    fun reports_an_auth_failure() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3))
        remote.downloadErrors["f1"] = { throw SyncException.Auth("HTTP 401: unauthorized") }
        val state = FakeState()

        val report = downloader(remote, RecordingSink(), state).runOnce()

        assertTrue(report.authFailed)
        assertEquals(0, report.downloaded)
        assertTrue("the file must stay pending", remote.stored.containsKey("f1"))
        assertTrue(state.deliveredIds.isEmpty())
    }

    @Test
    fun aborts_on_a_transient_failure_and_leaves_the_file_pending() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.jpg" to byteArrayOf(4, 5, 6, 7))
        remote.downloadErrors["f2"] = { throw SyncException.Transient("read timed out") }
        val sink = RecordingSink()
        val state = FakeState()

        val report = downloader(remote, sink, state).runOnce()

        assertEquals(1, report.downloaded)
        assertNotNull(report.error)
        assertTrue(report.error!!.contains("read timed out"))
        assertEquals(listOf("f1"), remote.acks)
        assertEquals(setOf("f1"), state.deliveredIds)
        assertTrue(remote.stored.containsKey("f2"))
    }

    @Test
    fun skips_a_file_the_server_permanently_rejects() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.jpg" to byteArrayOf(4, 5, 6, 7))
        remote.downloadErrors["f1"] = { throw SyncException.Permanent("HTTP 410: gone") }
        val sink = RecordingSink()
        val state = FakeState()

        val report = downloader(remote, sink, state).runOnce()

        assertEquals(1, report.downloaded)
        assertEquals(1, report.failed)
        assertNull(report.error)
        assertEquals(listOf("f2"), remote.acks)
    }

    @Test
    fun does_not_ack_when_the_sink_fails() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.jpg" to byteArrayOf(4, 5, 6, 7))
        val sink = RecordingSink().apply { failFor = setOf("f2") }
        val state = FakeState()

        val report = downloader(remote, sink, state).runOnce()

        assertEquals(1, report.downloaded)
        assertEquals(1, report.failed)
        assertNull(report.error)
        assertEquals(listOf("f1"), remote.acks)
        assertEquals(setOf("f1"), state.deliveredIds)
    }

    @Test
    fun honours_the_batch_limit_and_reports_remaining() {
        val remote = remoteWith(
            "a.jpg" to byteArrayOf(1),
            "b.jpg" to byteArrayOf(2),
            "c.jpg" to byteArrayOf(3),
        )

        val report = downloader(remote, RecordingSink(), FakeState()).runOnce(batchSize = 2)

        assertEquals(2, report.downloaded)
        assertEquals(1, report.remaining)
        assertEquals(listOf("f1", "f2"), remote.acks)
    }

    @Test
    fun acks_a_duplicate_checksum_without_storing_it_twice() {
        val bytes = byteArrayOf(9, 9, 9)
        val remote = remoteWith("a.jpg" to bytes, "copy.jpg" to bytes)
        val sink = RecordingSink()

        val report = downloader(remote, sink, FakeState()).runOnce()

        assertEquals(1, report.downloaded)
        assertEquals(1, report.duplicates)
        assertEquals(listOf("a.jpg"), sink.storedFiles.keys.toList())
        assertEquals(listOf("f1", "f2"), remote.acks)
    }

    @Test
    fun recovers_a_missed_ack_on_the_next_run() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3))
        remote.ackError = { throw SyncException.Transient("HTTP 503") }
        val sink = RecordingSink()
        val state = FakeState()
        val downloader = downloader(remote, sink, state)

        val first = downloader.runOnce()
        assertEquals(1, first.downloaded)
        assertNotNull(first.error)
        assertEquals(setOf("f1"), state.deliveredIds)
        assertTrue(remote.stored.containsKey("f1"))

        remote.ackError = null
        val second = downloader.runOnce()

        assertEquals(0, second.downloaded)
        assertEquals(1, second.reacked)
        assertNull(second.error)
        assertEquals(listOf("f1"), remote.acks)
        assertEquals(1, sink.storedFiles.size)
    }

    @Test
    fun leaves_no_scratch_files_behind() {
        val remote = remoteWith("a.jpg" to byteArrayOf(1, 2, 3), "b.jpg" to byteArrayOf(4, 5, 6, 7))
        remote.corruptDownloads = setOf("f1")

        downloader(remote, RecordingSink(), FakeState()).runOnce()

        assertEquals(0L, scratchFileCount())
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray?) {
        org.junit.Assert.assertArrayEquals(expected, actual)
    }
}
