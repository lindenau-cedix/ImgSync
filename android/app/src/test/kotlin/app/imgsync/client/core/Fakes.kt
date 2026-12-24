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

    /** A chunked upload the relay is holding. */
    class Session(val item: MediaItem) {
        var received: Long = 0
        val chunks = mutableListOf<Pair<Long, ByteArray>>()
    }

    val stored = LinkedHashMap<String, Stored>()
    val uploads = mutableListOf<String>()

    var uploadErrors = mutableMapOf<String, () -> Nothing>()
    var statusError: (() -> Nothing)? = null
    var status = ServerStatus(pending = 0, pendingBytes = 0, uploaded = 0, failed = 0, googlePhotos = "configured")

    /** Ids the relay reports as confirmed in Google Photos. */
    val confirmedIds = mutableSetOf<String>()
    val confirmedRequests = mutableListOf<List<String>>()
    var confirmedError: (() -> Nothing)? = null

    override var chunkBytes: Long = DEFAULT_CHUNK_BYTES
    val sessions = LinkedHashMap<String, Session>()
    val beginRequests = mutableListOf<MediaItem>()
    val offsetQueries = mutableListOf<String>()
    val chunkCalls = mutableListOf<Long>()
    val completed = mutableListOf<String>()

    /** Offset to fail on, like a connection that drops in the middle of a chunk. */
    var chunkErrors = mutableMapOf<Long, () -> Nothing>()

    /** Answers a chunk with another offset than the relay really has. */
    var chunkReply: ((offset: Long, length: Long) -> Long)? = null

    private var nextId = 1
    private var nextSession = 1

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

    override fun beginUpload(item: MediaItem): String {
        beginRequests += item
        val id = "u${nextSession++}"
        sessions[id] = Session(item)
        return id
    }

    override fun uploadOffset(uploadId: String): Long? {
        offsetQueries += uploadId
        return sessions[uploadId]?.received
    }

    override fun uploadChunk(uploadId: String, offset: Long, input: InputStream, length: Long): Long {
        chunkCalls += offset
        chunkErrors[offset]?.invoke()
        val session = sessions.getValue(uploadId)
        check(offset == session.received) { "chunk at $offset, the relay has ${session.received}" }
        val bytes = input.readNBytes(length.toInt())
        if (bytes.size.toLong() != length) throw SyncException.Permanent("the file ended early")
        session.chunks += offset to bytes
        session.received += bytes.size
        return chunkReply?.invoke(offset, length) ?: session.received
    }

    override fun completeUpload(uploadId: String): UploadResult {
        val session = sessions.getValue(uploadId)
        check(session.received == session.item.size) { "incomplete: ${session.received} of ${session.item.size}" }
        val bytes = session.chunks.sortedBy { it.first }.flatMap { it.second.toList() }.toByteArray()
        val sha = Hashing.sha256Hex(bytes)
        val existing = stored.values.firstOrNull { Hashing.sha256Hex(it.bytes) == sha }
        if (existing != null) return UploadResult(existing.id, true)
        val id = "r${nextId++}"
        stored[id] = Stored(id, bytes)
        completed += uploadId
        return UploadResult(id, false)
    }
}

/** In-memory [SyncState]. */
class FakeState(
    uploaded: Set<String> = emptySet(),
    remoteIds: Map<String, String> = emptyMap(),
    uploadSessions: Map<String, String> = emptyMap(),
) : SyncState {

    val uploadedKeys = LinkedHashSet(uploaded + remoteIds.keys)
    private val remoteIds = LinkedHashMap(remoteIds)
    private val uploadSessions = LinkedHashMap(uploadSessions)

    override fun isUploaded(key: String): Boolean = key in uploadedKeys

    override fun markUploaded(key: String, remoteId: String) {
        uploadedKeys += key
        remoteIds[key] = remoteId
    }

    override fun remoteId(key: String): String? = remoteIds[key]

    override fun uploadSession(key: String): String? = uploadSessions[key]

    override fun saveUploadSession(key: String, uploadId: String) {
        uploadSessions[key] = uploadId
    }

    override fun clearUploadSession(key: String) {
        uploadSessions.remove(key)
    }
}
