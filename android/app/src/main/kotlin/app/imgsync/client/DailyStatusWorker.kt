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
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.imgsync.client.android.MediaStoreSource
import app.imgsync.client.android.SqliteStateStore
import app.imgsync.client.core.DailySchedule
import app.imgsync.client.core.formatDailyStatus
import app.imgsync.client.net.HttpRemoteStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Once a day: how much has reached Google Photos and how much is still waiting. */
class DailyStatusWorker(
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

        StatusNotifier.notify(applicationContext, formatDailyStatus(server, notSentFromDevice()))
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

/** Posts the daily status notification. */
object StatusNotifier {

    private const val CHANNEL_ID = "imgsync-daily"
    private const val NOTIFICATION_ID = 4712

    fun notify(context: Context, text: String) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Daily status", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("ImgSync daily status")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setAutoCancel(true)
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

/** Schedules the daily status notification for the next [DailySchedule.HOUR]:00 local time. */
object DailyStatusScheduler {

    private const val WORK = "imgsync-daily-status"

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<DailyStatusWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(
                DailySchedule.millisUntilNext(System.currentTimeMillis()),
                TimeUnit.MILLISECONDS,
            )
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }
}
