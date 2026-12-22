package app.imgsync.client.core

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** When the daily status notification fires. */
object DailySchedule {

    /** Local hour of the daily notification. */
    const val HOUR = 9

    /**
     * Milliseconds from [nowMillis] to the next [hour]:00 local time. A time that
     * already passed today — or is exactly now — schedules the next day, so the
     * notification never fires twice in a row.
     */
    fun millisUntilNext(
        nowMillis: Long,
        hour: Int = HOUR,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        require(hour in 0..23) { "hour must be 0..23" }
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone)
        var next = now.toLocalDate().atTime(hour, 0).atZone(zone)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return Duration.between(now, next).toMillis()
    }
}

/**
 * One line for the daily notification: what Google Photos has confirmed, what the
 * relay is still waiting to push, and — when it could be counted — what this
 * device has not sent yet.
 */
fun formatDailyStatus(server: ServerStatus, notSentFromDevice: Int? = null): String = buildString {
    append(server.uploaded).append(" uploaded")
    append(", ").append(server.pending).append(" pending")
    notSentFromDevice?.let { append(", ").append(it).append(" not sent from this device") }
    if (server.failed > 0) append(", ").append(server.failed).append(" failed")
    when (server.googlePhotos) {
        "missing" -> append(" — the server has no Google Photos credentials")
        "auth_failed" -> append(" — Google refused the server's refresh token")
    }
}
