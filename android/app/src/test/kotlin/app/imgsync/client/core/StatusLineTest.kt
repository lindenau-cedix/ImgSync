package app.imgsync.client.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StatusLineTest {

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
    fun the_status_line_reports_uploaded_and_pending() {
        assertEquals("40 uploaded, 2 pending", formatStatusLine(status(pending = 2, uploaded = 40)))
    }

    @Test
    fun the_status_line_adds_the_device_backlog_when_it_is_known() {
        val line = formatStatusLine(status(pending = 0, uploaded = 40), notSentFromDevice = 12)

        assertEquals("40 uploaded, 0 pending, 12 not sent from this device", line)
    }

    @Test
    fun the_status_line_mentions_failures_and_a_broken_google_link() {
        assertEquals(
            "0 uploaded, 1 pending, 3 failed — the server has no Google Photos credentials",
            formatStatusLine(status(pending = 1, failed = 3, googlePhotos = "missing")),
        )
        assertEquals(
            "0 uploaded, 1 pending — Google refused the server's refresh token",
            formatStatusLine(status(pending = 1, googlePhotos = "auth_failed")),
        )
    }
}
