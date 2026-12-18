package app.imgsync.client.android

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import app.imgsync.client.core.MediaSink
import app.imgsync.client.core.RemoteFile
import app.imgsync.client.core.TargetPaths
import java.io.IOException
import java.io.InputStream

/**
 * Writes downloaded files into shared storage so the media scanner and
 * Google Photos pick them up.
 */
class MediaStoreSink(
    private val context: Context,
    private val folder: String,
) : MediaSink {

    override fun store(file: RemoteFile, input: InputStream) {
        val isVideo = file.mimeType.startsWith("video/")
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val dateTakenColumn = if (isVideo) {
            MediaStore.Video.Media.DATE_TAKEN
        } else {
            MediaStore.Images.Media.DATE_TAKEN
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.filename)
            put(MediaStore.MediaColumns.MIME_TYPE, file.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, TargetPaths.relativePathFor(folder, file.mimeType))
            put(MediaStore.MediaColumns.DATE_MODIFIED, file.mtimeSec)
            put(dateTakenColumn, file.dateTakenMs ?: file.mtimeSec * 1000L)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)
            ?: throw IOException("MediaStore refused ${file.filename}")
        try {
            val output = resolver.openOutputStream(uri)
                ?: throw IOException("cannot open ${file.filename} for writing")
            output.use { input.copyTo(it, COPY_BUFFER) }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private companion object {
        const val COPY_BUFFER = 64 * 1024
    }
}
