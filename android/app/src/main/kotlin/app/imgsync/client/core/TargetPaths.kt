package app.imgsync.client.core

/**
 * Maps a user-chosen folder to a MediaStore RELATIVE_PATH.
 *
 * MediaStore only accepts images under DCIM/Pictures and videos under
 * DCIM/Movies, so anything else is re-rooted per media type.
 */
object TargetPaths {

    const val DEFAULT_FOLDER = "DCIM/Camera"
    private const val DEFAULT_SUBFOLDER = "ImgSync"

    private val KNOWN_FOLDERS = mapOf(
        "dcim" to "DCIM",
        "camera" to "Camera",
        "pictures" to "Pictures",
        "movies" to "Movies",
    )

    fun relativePathFor(folder: String, mimeType: String): String {
        val raw = folder.replace('\\', '/').split('/').map { it.trim() }
        if (raw.any { it == ".." }) return DEFAULT_FOLDER
        val segments = raw.filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return DEFAULT_FOLDER

        val root = if (mimeType.startsWith("video/")) "Movies" else "Pictures"
        val top = segments[0].lowercase()
        val rest = segments.drop(1)

        return when (top) {
            "dcim" -> (listOf("DCIM") + rest.map(::canonical)).joinToString("/")
            "pictures", "movies" ->
                (listOf(root) + rest.map(::canonical))
                    .joinToString("/")
                    .let { if (rest.isEmpty()) "$it/$DEFAULT_SUBFOLDER" else it }
            // Unknown top-level folder: keep the whole path under a legal root.
            else -> (listOf(root) + segments.map(::canonical)).joinToString("/")
        }
    }

    private fun canonical(segment: String): String =
        KNOWN_FOLDERS[segment.lowercase()] ?: segment
}
