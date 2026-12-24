package app.imgsync.client.core

import java.io.InputStream

/** One image or video on the device that may need uploading. */
data class MediaItem(
    /** Changes whenever the file content changes, so edits are re-uploaded. */
    val key: String,
    /** Opaque handle the [MediaSource] understands (e.g. "image:42"). */
    val sourceId: String,
    val displayName: String,
    val mimeType: String,
    val size: Long,
    val mtimeSec: Long,
    val dateTakenMs: Long?,
)

data class UploadResult(val id: String, val duplicate: Boolean)

/** What the server reports about its queue and its link to Google Photos. */
data class ServerStatus(
    /** Files the server holds that Google Photos has not accepted yet. */
    val pending: Int,
    val pendingBytes: Long,
    /** Files Google Photos has confirmed. */
    val uploaded: Int,
    /** Files Google Photos refused for good. */
    val failed: Int,
    /** "configured", "missing" (no credentials on the server) or "auth_failed". */
    val googlePhotos: String,
)

interface MediaSource {
    fun list(): List<MediaItem>
    fun open(item: MediaItem): InputStream
}

interface RemoteStore {
    /**
     * Largest body one request may carry. A proxy in front of the relay caps it
     * (Cloudflare: 100 MB on Free and Pro), so bigger files go in chunks.
     */
    val chunkBytes: Long

    fun upload(item: MediaItem, input: InputStream): UploadResult
    fun status(): ServerStatus

    /**
     * Of the relay's file ids, those Google Photos has confirmed. Anything else
     * (still queued, refused by Google, unknown to the relay) is left out.
     */
    fun confirmed(ids: List<String>): Set<String>

    /** Starts a chunked upload of a file too large for one request. */
    fun beginUpload(item: MediaItem): String

    /** Bytes the relay already holds for [uploadId], or null when it forgot it. */
    fun uploadOffset(uploadId: String): Long?

    /** Sends the next [length] bytes of [input] as the chunk at [offset]; returns the offset after it. */
    fun uploadChunk(uploadId: String, offset: Long, input: InputStream, length: Long): Long

    /** Finishes a chunked upload whose every byte the relay has. */
    fun completeUpload(uploadId: String): UploadResult
}

interface SyncState {
    fun isUploaded(key: String): Boolean
    fun markUploaded(key: String, remoteId: String)

    /** The relay's id for an uploaded item, or null when it was never sent. */
    fun remoteId(key: String): String?

    /** The relay's chunked upload for a file that is still being sent, if any. */
    fun uploadSession(key: String): String?
    fun saveUploadSession(key: String, uploadId: String)
    fun clearUploadSession(key: String)
}

/** Removes media from the device. */
interface MediaDeleter {
    fun delete(item: MediaItem): DeleteResult
}

/** What happened to one delete attempt. */
enum class DeleteResult {
    /** The file is gone from the device. */
    DELETED,

    /** Nothing was there to delete any more. */
    ALREADY_GONE,

    /** Android wants the user to confirm before this one goes. */
    NEEDS_CONSENT,

    /** The file could not be deleted. */
    FAILED,
}

sealed class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Network hiccup or server-side 5xx: the run should stop and retry later. */
    class Transient(message: String, cause: Throwable? = null) : SyncException(message, cause)

    /** The server rejected this one item: skip it and carry on. */
    class Permanent(message: String, cause: Throwable? = null) : SyncException(message, cause)

    /** Credentials or URL are wrong: stop and tell the user. */
    class Auth(message: String) : SyncException(message)
}

data class UploadReport(
    val uploaded: Int,
    val duplicates: Int,
    val failed: Int,
    /** Candidates that were not looked at in this run. */
    val remaining: Int,
    val error: String? = null,
    /** The server rejected the credentials: retrying will not help. */
    val authFailed: Boolean = false,
) {
    val aborted: Boolean get() = error != null
}

const val DEFAULT_BATCH_SIZE = 100

/** Largest body one request to the relay may carry: half of Cloudflare's 100 MB cap. */
const val DEFAULT_CHUNK_BYTES = 50L * 1024 * 1024
