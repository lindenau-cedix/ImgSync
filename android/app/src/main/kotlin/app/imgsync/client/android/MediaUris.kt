package app.imgsync.client.android

import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import app.imgsync.client.core.MediaItem

/**
 * The MediaStore URI behind an item's sourceId ("image:42", "video:7").
 *
 * The collections are the synthetic "external" volume, which merges every
 * attached external storage volume, so the id resolves the same row wherever
 * the file lives.
 */
internal fun mediaUri(item: MediaItem): Uri {
    val type = item.sourceId.substringBefore(':')
    val id = item.sourceId.substringAfter(':').toLong()
    val collection = if (type == "video") {
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    } else {
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }
    return ContentUris.withAppendedId(collection, id)
}
