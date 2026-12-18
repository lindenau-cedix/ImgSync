package app.imgsync.client.core

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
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

/** Remote store that keeps everything in memory and dedupes by checksum. */
class FakeRemoteStore : RemoteStore {

    class Stored(val file: RemoteFile, val bytes: ByteArray)

    val stored = LinkedHashMap<String, Stored>()
    val uploads = mutableListOf<String>()
    val downloads = mutableListOf<String>()
    val acks = mutableListOf<String>()

    var uploadErrors = mutableMapOf<String, () -> Nothing>()
    var downloadErrors = mutableMapOf<String, () -> Nothing>()
    var ackError: (() -> Nothing)? = null
    var corruptDownloads: Set<String> = emptySet()
    var device = "test-device"

    private var nextId = 1

    override fun upload(item: MediaItem, input: InputStream): UploadResult {
        uploads += item.key
        uploadErrors[item.key]?.invoke()
        val bytes = input.readBytes()
        val sha = Hashing.sha256Hex(bytes)
        val existing = stored.values.firstOrNull { it.file.sha256 == sha }
        if (existing != null) return UploadResult(existing.file.id, true)
        val id = "r${nextId++}"
        stored[id] = Stored(
            RemoteFile(
                id = id,
                filename = item.displayName,
                mimeType = item.mimeType,
                size = bytes.size.toLong(),
                sha256 = sha,
                mtimeSec = item.mtimeSec,
                dateTakenMs = item.dateTakenMs,
                device = device,
            ),
            bytes,
        )
        return UploadResult(id, false)
    }

    override fun pending(limit: Int): List<RemoteFile> = stored.values.take(limit).map { it.file }

    override fun download(file: RemoteFile): InputStream {
        downloads += file.id
        downloadErrors[file.id]?.invoke()
        val bytes = stored.getValue(file.id).bytes
        val payload = if (file.id in corruptDownloads) {
            bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        } else {
            bytes
        }
        return ByteArrayInputStream(payload)
    }

    override fun ack(id: String) {
        ackError?.invoke()
        acks += id
        stored.remove(id)
    }
}

/** In-memory [SyncState]. */
class FakeState(
    uploaded: Set<String> = emptySet(),
    delivered: Set<String> = emptySet(),
) : SyncState {

    val uploadedKeys = LinkedHashSet(uploaded)
    val deliveredIds = LinkedHashSet(delivered)

    override fun isUploaded(key: String): Boolean = key in uploadedKeys

    override fun markUploaded(key: String, remoteId: String) {
        uploadedKeys += key
    }

    override fun isDelivered(id: String): Boolean = id in deliveredIds

    override fun markDelivered(id: String) {
        deliveredIds += id
    }
}

/** Sink that records what would have been written to the media store. */
class RecordingSink : MediaSink {

    val storedFiles = LinkedHashMap<String, ByteArray>()
    var failFor: Set<String> = emptySet()

    override fun store(file: RemoteFile, input: InputStream) {
        if (file.id in failFor) throw IOException("no space left on device")
        storedFiles[file.filename] = input.readBytes()
    }
}
