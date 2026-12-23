package app.imgsync.client.android

import android.app.Activity
import android.content.IntentSender
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import app.imgsync.client.core.MediaItem

/**
 * The system dialog Android insists on before media this app did not create is
 * deleted.
 *
 * Android 11+ asks once for a batch of URIs ([MediaStore.createDeleteRequest]);
 * Android 10 has one dialog per item, so those are shown one after another. The
 * activity has to hand every result to [onActivityResult], which returns true
 * while a flow is running and says how many items the user allowed or refused.
 */
class DeleteConsent(
    private val activity: Activity,
    private val requestCode: Int,
) {

    private class Dialog(val sender: IntentSender, val count: Int)

    private val waiting = ArrayDeque<Dialog>()
    private var current: Dialog? = null
    private var onFinished: ((granted: Int, denied: Int) -> Unit)? = null
    private var granted = 0
    private var denied = 0

    val isRunning: Boolean get() = onFinished != null

    fun start(items: List<MediaItem>, onFinished: (granted: Int, denied: Int) -> Unit) {
        if (isRunning || items.isEmpty()) return
        this.onFinished = onFinished
        granted = 0
        denied = 0
        waiting.clear()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                for (batch in items.map { mediaUri(it) }.chunked(MAX_BATCH)) {
                    val request = MediaStore.createDeleteRequest(activity.contentResolver, batch)
                    waiting.addLast(Dialog(request.intentSender, batch.size))
                }
            } else {
                val deleter = MediaStoreDeleter(activity)
                for (item in items) {
                    val sender = deleter.consentIntent(item)
                    if (sender == null) denied++ else waiting.addLast(Dialog(sender, 1))
                }
            }
        } catch (e: Exception) {
            // The system refused to build the dialogs; nothing was deleted.
            Log.w(TAG, "no delete confirmation: ${e.message}")
            waiting.clear()
            denied = items.size
        }
        showNext()
    }

    /** Returns true when the result belonged to a running flow and was used. */
    fun onActivityResult(resultCode: Int): Boolean {
        val dialog = current ?: return false
        if (resultCode == Activity.RESULT_OK) granted += dialog.count else denied += dialog.count
        current = null
        showNext()
        return true
    }

    private fun showNext() {
        val dialog = waiting.removeFirstOrNull()
        if (dialog == null) {
            val finished = onFinished ?: return
            onFinished = null
            finished(granted, denied)
            return
        }
        current = dialog
        try {
            activity.startIntentSenderForResult(dialog.sender, requestCode, null, 0, 0, 0)
        } catch (e: IntentSender.SendIntentException) {
            Log.w(TAG, "delete confirmation could not be shown: ${e.message}")
            denied += dialog.count
            current = null
            showNext()
        }
    }

    private companion object {
        const val TAG = "ImgSync"

        /** URIs per system dialog; MediaProvider refuses very large batches. */
        const val MAX_BATCH = 1000
    }
}
