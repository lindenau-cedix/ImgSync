package app.imgsync.client.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DailyStatusTest {

    private val zone = ZoneId.of("Europe/Berlin")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun status(
        pending: Int = 0,
        uploaded: Int = 0,
        failed: Int = 0,
        googlePhotos: String = "configured",
    ) = ServerStatus(
        pending = pending,
        pendingBytes = 0,
        uploaded = uploaded,
        failed = failed,
        googlePhotos = googlePhotos,
    )

    @Test
    fun before_the_hour_the_notification_is_due_today() {
        val now = at(2026, 12, 21, 7, 30)

        assertEquals(90 * 60_000L, DailySchedule.millisUntilNext(now, hour = 9, zone = zone))
    }

    @Test
    fun after_the_hour_the_notification_is_due_tomorrow() {
        val now = at(2026, 12, 21, 21, 15)

        // 21:15 -> 09:00 the next day is 11 h 45 min.
        assertEquals((11 * 60 + 45) * 60_000L, DailySchedule.millisUntilNext(now, hour = 9, zone = zone))
    }

    @Test
    fun exactly_at_the_hour_schedules_the_next_day() {
        val now = at(2026, 12, 21, 9, 0)

        assertEquals(24 * 60 * 60_000L, DailySchedule.millisUntilNext(now, hour = 9, zone = zone))
    }

    @Test
    fun the_status_line_reports_uploaded_and_pending() {
        assertEquals("40 uploaded, 2 pending", formatDailyStatus(status(pending = 2, uploaded = 40)))
    }

    @Test
    fun the_status_line_adds_the_device_backlog_when_it_is_known() {
        val line = formatDailyStatus(status(pending = 0, uploaded = 40), notSentFromDevice = 12)

        assertEquals("40 uploaded, 0 pending, 12 not sent from this device", line)
    }

    @Test
    fun the_status_line_mentions_failures_and_a_broken_google_link() {
        assertEquals(
            "0 uploaded, 1 pending, 3 failed — the server has no Google Photos credentials",
            formatDailyStatus(status(pending = 1, failed = 3, googlePhotos = "missing")),
        )
        assertEquals(
            "0 uploaded, 1 pending — Google refused the server's refresh token",
            formatDailyStatus(status(pending = 1, googlePhotos = "auth_failed")),
        )
    }
}
