package app.imgsync.client.core

import java.util.Locale

/** What a clean pass would delete, and what it leaves on the device. */
data class CleanPlan(
    /** Media Google Photos has confirmed: deleting these loses nothing. */
    val items: List<MediaItem>,
    val bytes: Long,
    /** Sent to the relay, but Google Photos has not confirmed them yet. */
    val awaitingGoogle: Int,
    /** Never sent from this device. */
    val notSent: Int,
)

/** What a delete pass did. */
data class CleanReport(
    val deleted: Int,
    val alreadyGone: Int,
    val failed: Int,
    /** Android refuses to delete these until the user confirms. */
    val needsConsent: List<MediaItem>,
    /**
     * Items that were left alone: the relay does not confirm them (any more),
     * or the file is no longer on the device in the version that was confirmed.
     */
    val notConfirmed: Int,
)

/**
 * Deletes device media that Google Photos has confirmed.
 *
 * The relay is the authority. An item goes only when this device sent it (the
 * local state knows its relay id) *and* the relay reports that id as a media
 * item in Google Photos. Anything else — never sent, still queued, refused by
 * Google, unknown to the relay — stays on the device.
 */
class Cleaner(
    private val source: MediaSource,
    private val remote: RemoteStore,
    private val state: SyncState,
    private val deleter: MediaDeleter,
) {

    /** What deleting would remove right now; asks the relay, deletes nothing. */
    fun plan(): CleanPlan {
        val onDevice = source.list()
        val sent = sent(onDevice)
        val deletable = confirmedByGoogle(sent)
        return CleanPlan(
            items = deletable,
            bytes = deletable.sumOf { it.size },
            awaitingGoogle = sent.size - deletable.size,
            notSent = onDevice.size - sent.size,
        )
    }

    /**
     * Deletes the given items, each one only after the relay has confirmed it
     * again, so a stale plan cannot take a file Google Photos never got. A file
     * that changed since it was planned is a different upload and stays too.
     */
    fun delete(items: List<MediaItem>): CleanReport {
        // The plan can be minutes old by the time the user confirms it. The key
        // (id, size, mtime) says whether the file on the device is still the
        // version that was confirmed; a row that is gone altogether was deleted
        // in the meantime (by Android's own confirmation dialog, for instance).
        val onDevice = source.list()
        val keys = onDevice.map { it.key }.toSet()
        val sourceIds = onDevice.map { it.sourceId }.toSet()
        val current = mutableListOf<MediaItem>()
        var goneBefore = 0
        for (item in items) {
            when {
                item.key in keys -> current += item
                item.sourceId in sourceIds -> Unit
                else -> goneBefore++
            }
        }

        val deletable = confirmedByGoogle(sent(current))
        var deleted = 0
        var alreadyGone = goneBefore
        var failed = 0
        val needsConsent = mutableListOf<MediaItem>()
        for (item in deletable) {
            when (deleter.delete(item)) {
                DeleteResult.DELETED -> deleted++
                DeleteResult.ALREADY_GONE -> alreadyGone++
                DeleteResult.NEEDS_CONSENT -> needsConsent += item
                DeleteResult.FAILED -> failed++
            }
        }
        return CleanReport(
            deleted = deleted,
            alreadyGone = alreadyGone,
            failed = failed,
            needsConsent = needsConsent,
            notConfirmed = items.size - deletable.size - goneBefore,
        )
    }

    /** The items this device sent, paired with the relay's id for each. */
    private fun sent(items: List<MediaItem>): List<Pair<MediaItem, String>> =
        items.mapNotNull { item -> state.remoteId(item.key)?.let { item to it } }

    private fun confirmedByGoogle(sent: List<Pair<MediaItem, String>>): List<MediaItem> {
        if (sent.isEmpty()) return emptyList()
        val confirmedIds = remote.confirmed(sent.map { it.second })
        return sent.filter { it.second in confirmedIds }.map { it.first }
    }
}

private val BYTE_UNITS = listOf("kB", "MB", "GB", "TB", "PB")

/** A size for the confirmation dialog: "1.2 GB". */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < BYTE_UNITS.lastIndex) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, BYTE_UNITS[unit])
}
