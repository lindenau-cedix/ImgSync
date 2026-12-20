package app.imgsync.client.core

/**
 * Decides which MediaStore rows are the user's own photos and videos.
 *
 * Everything the media store indexes counts, including media that other apps
 * share under `Android/media` (WhatsApp, Telegram, ...). Only the app-private
 * `Android/data` and `Android/obb` trees are left out: the system refuses to
 * open them for other apps, so they could never be uploaded anyway.
 */
object SourcePaths {

    private val APP_PRIVATE = setOf("android/data", "android/obb")

    fun isUserMedia(relativePath: String): Boolean {
        val top = relativePath.replace('\\', '/')
            .split('/')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .take(2)
            .joinToString("/")
        return top !in APP_PRIVATE
    }
}
