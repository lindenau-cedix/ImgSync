package app.imgsync.client.core

/**
 * One line for the status notification: what Google Photos has confirmed, what the
 * relay is still waiting to push, and — when it could be counted — what this
 * device has not sent yet.
 */
fun formatStatusLine(server: ServerStatus, notSentFromDevice: Int? = null): String = buildString {
    append(server.uploaded).append(" uploaded")
    append(", ").append(server.pending).append(" pending")
    notSentFromDevice?.let { append(", ").append(it).append(" not sent from this device") }
    if (server.failed > 0) append(", ").append(server.failed).append(" failed")
    when (server.googlePhotos) {
        "missing" -> append(" — the server has no Google Photos credentials")
        "auth_failed" -> append(" — Google refused the server's refresh token")
    }
}
