package app.imgsync.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.imgsync.client.android.MediaStoreSource
import app.imgsync.client.android.SqliteStateStore
import app.imgsync.client.core.formatStatusLine
import app.imgsync.client.net.HttpRemoteStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Keeps the status notification current: what Google Photos has, what is still waiting. */
class StatusWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = Prefs(applicationContext)
        if (!prefs.isConfigured) return@withContext Result.success()

        val remote = try {
            HttpRemoteStore(prefs.baseUrl, prefs.cfClientId, prefs.cfClientSecret, prefs.deviceName)
        } catch (e: IllegalArgumentException) {
            Log.i(TAG, "invalid settings: ${e.message}")
            return@withContext Result.failure()
        }

        val server = try {
            remote.status()
        } catch (e: Exception) {
            Log.i(TAG, "no server status: ${e.message}")
            return@withContext Result.retry()
        }

        StatusNotifier.notify(applicationContext, formatStatusLine(server, notSentFromDevice()))
        Result.success()
    }

    /**
     * Files on this device the uploader has not sent yet, or null when they cannot
     * be counted (photo/video permission missing, MediaStore unavailable). The
     * notification then reports the server numbers alone.
     */
    private fun notSentFromDevice(): Int? = try {
        val state = SqliteStateStore(applicationContext)
        MediaStoreSource(applicationContext).list().count { !state.isUploaded(it.key) }
    } catch (e: Exception) {
        Log.i(TAG, "no device backlog: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "ImgSync"
    }
}

/**
 * The permanent status notification: it stays in the shade, is refreshed in place
 * and cannot be swiped away. Low importance, so the refreshes never make a sound.
 */
object StatusNotifier {

    private const val CHANNEL_ID = "imgsync-status"
    private const val LEGACY_CHANNEL_ID = "imgsync-daily"
    private const val NOTIFICATION_ID = 4712

    fun notify(context: Context, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Sync status", NotificationManager.IMPORTANCE_LOW),
        )
        // Earlier builds posted a once-a-day notification on this channel.
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)

        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("ImgSync status")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Android 13+ without the notification permission: nothing to show.
            Log.i("ImgSync", "no notification: ${e.message}")
        }
    }
}

/**
 * Keeps the status notification fresh: right after every sync pass, and at least
 * every few hours when no pass ran.
 */
object StatusScheduler {

    private const val PERIODIC = "imgsync-status-periodic"
    private const val REFRESH = "imgsync-status-refresh"

    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<StatusWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    /** Recomputes the status now; replaces a refresh that has not run yet. */
    fun refreshNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<StatusWorker>()
            .setConstraints(constraints())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            REFRESH,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}
