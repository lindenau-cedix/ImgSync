package app.imgsync.client.android

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.util.Log
import app.imgsync.client.core.DeleteResult
import app.imgsync.client.core.MediaDeleter
import app.imgsync.client.core.MediaItem

/**
 * Deletes images/videos through MediaStore.
 *
 * Media this app did not create needs the user's confirmation: Android throws a
 * [RecoverableSecurityException] instead of deleting, and that confirmation is
 * asked for with [DeleteConsent].
 */
class MediaStoreDeleter(private val context: Context) : MediaDeleter {

    override fun delete(item: MediaItem): DeleteResult = try {
        if (context.contentResolver.delete(mediaUri(item), null, null) > 0) {
            DeleteResult.DELETED
        } else {
            DeleteResult.ALREADY_GONE
        }
    } catch (e: RecoverableSecurityException) {
        DeleteResult.NEEDS_CONSENT
    } catch (e: Exception) {
        Log.w(TAG, "delete failed for ${item.displayName}: ${e.message}")
        DeleteResult.FAILED
    }

    /**
     * The dialog Android 10 shows for one item, or null when the file deletes
     * without asking (or cannot be deleted at all). Android 11+ asks for a whole
     * batch instead, which [DeleteConsent] builds itself.
     */
    fun consentIntent(item: MediaItem): IntentSender? = try {
        context.contentResolver.delete(mediaUri(item), null, null)
        null
    } catch (e: RecoverableSecurityException) {
        e.userAction.actionIntent.intentSender
    } catch (e: Exception) {
        Log.w(TAG, "no consent dialog for ${item.displayName}: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "ImgSync"
    }
}
