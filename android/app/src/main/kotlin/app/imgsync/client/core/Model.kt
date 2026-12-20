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

/** A file waiting on the relay server. */
data class RemoteFile(
    val id: String,
    val filename: String,
    val mimeType: String,
    val size: Long,
    val sha256: String,
    val mtimeSec: Long,
    val dateTakenMs: Long?,
    val device: String,
)

data class UploadResult(val id: String, val duplicate: Boolean)

interface MediaSource {
    fun list(): List<MediaItem>
    fun open(item: MediaItem): InputStream
}

interface MediaSink {
    fun store(file: RemoteFile, input: InputStream)
}

interface RemoteStore {
    fun upload(item: MediaItem, input: InputStream): UploadResult
    fun pending(limit: Int): List<RemoteFile>
    fun download(file: RemoteFile): InputStream
    fun ack(id: String)
}

interface SyncState {
    fun isUploaded(key: String): Boolean
    fun markUploaded(key: String, remoteId: String)
    fun isDelivered(id: String): Boolean
    fun markDelivered(id: String)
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

data class DownloadReport(
    val downloaded: Int,
    /** Files already on the device whose ack had not reached the server. */
    val reacked: Int,
    /** Pending entries skipped because the same content was just stored. */
    val duplicates: Int,
    val failed: Int,
    /** Pending files that were not looked at in this run. */
    val remaining: Int,
    val error: String? = null,
    /** The server rejected the credentials: retrying will not help. */
    val authFailed: Boolean = false,
) {
    val aborted: Boolean get() = error != null
}

const val DEFAULT_BATCH_SIZE = 100
