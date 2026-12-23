package app.imgsync.client.core

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.InputStream

/** In-memory [MediaSource] backed by byte arrays. */
class FakeMediaSource(
    private val items: List<MediaItem>,
    private val content: Map<String, ByteArray>,
) : MediaSource {

    var unreadable: Set<String> = emptySet()
    val opened = mutableListOf<String>()

    override fun list(): List<MediaItem> = items

    override fun open(item: MediaItem): InputStream {
        opened += item.sourceId
        if (item.sourceId in unreadable) {
            throw FileNotFoundException("gone: ${item.sourceId}")
        }
        return ByteArrayInputStream(content.getValue(item.sourceId))
    }
}

/** In-memory [MediaDeleter]: remembers what it was asked to delete. */
class FakeMediaDeleter(
    private val results: Map<String, DeleteResult> = emptyMap(),
) : MediaDeleter {

    val attempted = mutableListOf<String>()

    override fun delete(item: MediaItem): DeleteResult {
        attempted += item.key
        return results[item.key] ?: DeleteResult.DELETED
    }
}

/** Remote store that keeps everything in memory and dedupes by checksum. */
class FakeRemoteStore : RemoteStore {

    class Stored(val id: String, val bytes: ByteArray)

    val stored = LinkedHashMap<String, Stored>()
    val uploads = mutableListOf<String>()

    var uploadErrors = mutableMapOf<String, () -> Nothing>()
    var statusError: (() -> Nothing)? = null
    var status = ServerStatus(pending = 0, pendingBytes = 0, uploaded = 0, failed = 0, googlePhotos = "configured")

    /** Ids the relay reports as confirmed in Google Photos. */
    val confirmedIds = mutableSetOf<String>()
    val confirmedRequests = mutableListOf<List<String>>()
    var confirmedError: (() -> Nothing)? = null

    private var nextId = 1

    override fun upload(item: MediaItem, input: InputStream): UploadResult {
        uploads += item.key
        uploadErrors[item.key]?.invoke()
        val bytes = input.readBytes()
        val sha = Hashing.sha256Hex(bytes)
        val existing = stored.values.firstOrNull { Hashing.sha256Hex(it.bytes) == sha }
        if (existing != null) return UploadResult(existing.id, true)
        val id = "r${nextId++}"
        stored[id] = Stored(id, bytes)
        return UploadResult(id, false)
    }

    override fun status(): ServerStatus {
        statusError?.invoke()
        return status
    }

    override fun confirmed(ids: List<String>): Set<String> {
        confirmedRequests += ids
        confirmedError?.invoke()
        return ids.filter { it in confirmedIds }.toSet()
    }
}

/** In-memory [SyncState]. */
class FakeState(
    uploaded: Set<String> = emptySet(),
    remoteIds: Map<String, String> = emptyMap(),
) : SyncState {

    val uploadedKeys = LinkedHashSet(uploaded + remoteIds.keys)
    private val remoteIds = LinkedHashMap(remoteIds)

    override fun isUploaded(key: String): Boolean = key in uploadedKeys

    override fun markUploaded(key: String, remoteId: String) {
        uploadedKeys += key
        remoteIds[key] = remoteId
    }

    override fun remoteId(key: String): String? = remoteIds[key]
}
