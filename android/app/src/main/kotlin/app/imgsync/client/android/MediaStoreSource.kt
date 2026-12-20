package app.imgsync.client.android

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.MediaSource
import app.imgsync.client.core.SourcePaths
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * Lists and opens images/videos through MediaStore.
 *
 * The collections are the synthetic "external" volume, which merges every
 * attached external storage volume (internal shared storage, SD card, USB), so
 * no folder or volume is left out.
 */
class MediaStoreSource(private val context: Context) : MediaSource {

    override fun list(): List<MediaItem> {
        val images = query(
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            type = "image",
            dateTakenColumn = MediaStore.Images.Media.DATE_TAKEN,
        )
        val videos = query(
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            type = "video",
            dateTakenColumn = MediaStore.Video.Media.DATE_TAKEN,
        )
        return images + videos
    }

    private fun query(collection: Uri, type: String, dateTakenColumn: String): List<MediaItem> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH,
            dateTakenColumn,
        )
        val items = mutableListOf<MediaItem>()
        context.contentResolver.query(collection, projection, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val mtimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val takenColumn = cursor.getColumnIndexOrThrow(dateTakenColumn)

            while (cursor.moveToNext()) {
                val name = cursor.getString(nameColumn) ?: continue
                val size = cursor.getLong(sizeColumn)
                if (size <= 0L) continue
                // Everything the media store indexed is uploaded, wherever it
                // lives; only the app-private Android/data and Android/obb
                // trees (which Android refuses to open for other apps) are left.
                val path = cursor.getString(pathColumn).orEmpty()
                if (!SourcePaths.isUserMedia(path)) continue

                val id = cursor.getLong(idColumn)
                val mtime = cursor.getLong(mtimeColumn)
                val taken = if (cursor.isNull(takenColumn)) 0L else cursor.getLong(takenColumn)
                items += MediaItem(
                    key = "$type:$id:$size:$mtime",
                    sourceId = "$type:$id",
                    displayName = name,
                    mimeType = cursor.getString(mimeColumn) ?: "application/octet-stream",
                    size = size,
                    mtimeSec = mtime,
                    dateTakenMs = taken.takeIf { it > 0L },
                )
            }
        }
        return items
    }

    override fun open(item: MediaItem): InputStream {
        val type = item.sourceId.substringBefore(':')
        val id = item.sourceId.substringAfter(':').toLong()
        val collection = if (type == "video") {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val uri = ContentUris.withAppendedId(collection, id)
        return context.contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException(item.displayName)
    }
}
