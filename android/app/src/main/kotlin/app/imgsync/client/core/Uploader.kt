package app.imgsync.client.core

import java.io.InputStream

/** Pushes new or changed device media to the relay server, oldest first. */
class Uploader(
    private val source: MediaSource,
    private val remote: RemoteStore,
    private val state: SyncState,
) {

    fun runOnce(batchSize: Int = DEFAULT_BATCH_SIZE): UploadReport {
        val candidates = source.list()
            .filterNot { state.isUploaded(it.key) }
            .sortedWith(compareBy({ it.mtimeSec }, { it.key }))

        var uploaded = 0
        var duplicates = 0
        var failed = 0
        var examined = 0
        var error: String? = null
        var authFailed = false

        for (item in candidates) {
            if (examined >= batchSize) break
            examined++
            try {
                val result = source.open(item).use { input -> transfer(item, input) }
                state.markUploaded(item.key, result.id)
                if (result.duplicate) duplicates++ else uploaded++
            } catch (e: SyncException.Auth) {
                error = e.message ?: "authentication failed"
                authFailed = true
                break
            } catch (e: SyncException.Transient) {
                error = e.message ?: "temporary failure"
                break
            } catch (e: SyncException.Permanent) {
                failed++
            } catch (e: Exception) {
                // Local problem with this one item (deleted, unreadable, ...).
                failed++
            }
        }
        return UploadReport(uploaded, duplicates, failed, candidates.size - examined, error, authFailed)
    }

    private fun transfer(item: MediaItem, input: InputStream): UploadResult =
        if (item.size <= remote.chunkBytes) {
            remote.upload(item, input)
        } else {
            transferInChunks(item, input)
        }

    /**
     * Sends a file too large for one request in pieces. The relay keeps what it
     * has, so a pass that was cut off goes on in the next one.
     */
    private fun transferInChunks(item: MediaItem, input: InputStream): UploadResult {
        val (uploadId, start) = resumeOrBegin(item)
        input.skipTo(start)
        var offset = start
        while (offset < item.size) {
            val length = minOf(remote.chunkBytes, item.size - offset)
            val received = remote.uploadChunk(uploadId, offset, input, length)
            if (received != offset + length) {
                // Anything else means the stream and the relay no longer agree
                // on where the file is; the next pass asks the relay again.
                throw SyncException.Transient(
                    "the relay reported $received bytes after the chunk at $offset",
                )
            }
            offset = received
        }
        val result = remote.completeUpload(uploadId)
        state.clearUploadSession(item.key)
        return result
    }

    private fun resumeOrBegin(item: MediaItem): Pair<String, Long> {
        val saved = state.uploadSession(item.key)
        val received = saved?.let { remote.uploadOffset(it) }
        if (saved != null && received != null && received <= item.size) return saved to received
        val uploadId = remote.beginUpload(item)
        state.saveUploadSession(item.key, uploadId)
        return uploadId to 0L
    }
}

/** Moves the stream to [offset]; one that ends before it belongs to a file that changed. */
private fun InputStream.skipTo(offset: Long) {
    var left = offset
    while (left > 0) {
        val skipped = skip(left)
        if (skipped > 0) {
            left -= skipped
        } else if (read() < 0) {
            throw SyncException.Permanent("the file is shorter than the bytes already sent")
        } else {
            left--
        }
    }
}
