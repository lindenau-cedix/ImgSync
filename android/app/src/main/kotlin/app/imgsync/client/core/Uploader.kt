package app.imgsync.client.core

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
                val result = source.open(item).use { input -> remote.upload(item, input) }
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
}
