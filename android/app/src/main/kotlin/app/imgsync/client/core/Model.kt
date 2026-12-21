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
    fun upload(item: MediaItem, input: InputStream): UploadResult
    fun status(): ServerStatus
}

interface SyncState {
    fun isUploaded(key: String): Boolean
    fun markUploaded(key: String, remoteId: String)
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
