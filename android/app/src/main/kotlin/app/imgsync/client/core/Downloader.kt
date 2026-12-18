package app.imgsync.client.core

import java.nio.file.Files
import java.nio.file.Path

/**
 * Pulls pending files from the relay server into the device media store so
 * Google Photos can back them up.
 */
class Downloader(
    private val remote: RemoteStore,
    private val sink: MediaSink,
    private val state: SyncState,
    private val scratchDir: Path,
) {

    fun runOnce(batchSize: Int = DEFAULT_BATCH_SIZE): DownloadReport {
        // Ask for one more than we handle, so we know whether work is left.
        val listing = remote.pending(batchSize + 1)
        val batch = listing.take(batchSize)
        val remaining = listing.size - batch.size

        var downloaded = 0
        var reacked = 0
        var duplicates = 0
        var failed = 0
        var error: String? = null
        var authFailed = false
        val storedChecksums = mutableSetOf<String>()

        for (file in batch) {
            try {
                if (state.isDelivered(file.id)) {
                    remote.ack(file.id)
                    reacked++
                    continue
                }
                if (file.sha256 in storedChecksums) {
                    remote.ack(file.id)
                    duplicates++
                    continue
                }

                val temp = Files.createTempFile(scratchDir, "imgsync-", ".part")
                try {
                    remote.download(file).use { input ->
                        Files.newOutputStream(temp).use { output ->
                            input.copyTo(output, DEFAULT_BUFFER_SIZE)
                        }
                    }
                    if (Hashing.sha256Hex(Files.newInputStream(temp)) != file.sha256) {
                        // Corrupt transfer: leave it pending and try again later.
                        failed++
                        continue
                    }
                    Files.newInputStream(temp).use { input -> sink.store(file, input) }
                    state.markDelivered(file.id)
                    storedChecksums += file.sha256
                    downloaded++
                    // The file is on the device now; a failed ack only means the
                    // server still lists it and the next run re-acks it.
                    remote.ack(file.id)
                } finally {
                    Files.deleteIfExists(temp)
                }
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
                failed++
            }
        }
        return DownloadReport(downloaded, reacked, duplicates, failed, remaining, error, authFailed)
    }
}
