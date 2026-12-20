package app.imgsync.client

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.imgsync.client.android.MediaStoreSink
import app.imgsync.client.android.MediaStoreSource
import app.imgsync.client.android.SqliteStateStore
import app.imgsync.client.core.Downloader
import app.imgsync.client.core.RemoteStore
import app.imgsync.client.core.SyncState
import app.imgsync.client.core.Uploader
import app.imgsync.client.net.HttpRemoteStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** One sync pass in whichever direction the current profile is configured for. */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private data class Outcome(
        val message: String,
        val retry: Boolean,
        val fatal: Boolean,
        val remaining: Int,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = Prefs(applicationContext)
        if (!prefs.isConfigured) {
            prefs.lastStatus = "Set the server URL, Cloudflare Client ID and Client Secret first."
            return@withContext Result.success()
        }
        val remote = try {
            HttpRemoteStore(prefs.baseUrl, prefs.cfClientId, prefs.cfClientSecret, prefs.deviceName)
        } catch (e: IllegalArgumentException) {
            prefs.lastStatus = "Invalid settings: ${e.message}"
            return@withContext Result.failure()
        }
        val state = SqliteStateStore(applicationContext)

        val outcome = try {
            val label = if (prefs.mode == SyncMode.UPLOADER) "Uploading media…" else "Downloading media…"
            // Best effort: Android 12+ refuses foreground services started from the
            // background, and the pass still works (in 10-minute slices) without one.
            try {
                setForeground(foregroundInfo(label))
            } catch (e: Exception) {
                Log.i(TAG, "no foreground notification: ${e.message}")
            }
            when (prefs.mode) {
                SyncMode.UPLOADER -> upload(remote, state)
                SyncMode.DOWNLOADER -> download(prefs, remote, state)
            }
        } catch (e: SecurityException) {
            Outcome("Photo/video permission is missing.", retry = false, fatal = true, remaining = 0)
        } catch (e: Exception) {
            Outcome(
                "Sync failed: ${e.javaClass.simpleName}: ${e.message}",
                retry = true,
                fatal = false,
                remaining = 0,
            )
        }

        prefs.lastStatus = timestamp() + " " + outcome.message
        when {
            outcome.fatal -> Result.failure()
            outcome.retry -> Result.retry()
            outcome.remaining > 0 -> {
                SyncScheduler.continueRun(applicationContext)
                Result.success()
            }
            else -> Result.success()
        }
    }

    private fun upload(remote: RemoteStore, state: SyncState): Outcome {
        if (!hasMediaPermission()) {
            return Outcome("Photo/video permission is missing.", retry = false, fatal = true, remaining = 0)
        }
        val report = Uploader(MediaStoreSource(applicationContext), remote, state).runOnce()
        val message = buildString {
            append("Uploaded ${report.uploaded}")
            if (report.duplicates > 0) append(", ${report.duplicates} already on the server")
            if (report.failed > 0) append(", ${report.failed} failed")
            if (report.remaining > 0) append(", ${report.remaining} left")
            report.error?.let { append(" — stopped: $it") }
        }
        return Outcome(
            message = message,
            retry = report.aborted && !report.authFailed,
            fatal = report.authFailed,
            remaining = if (report.aborted) 0 else report.remaining,
        )
    }

    private fun download(prefs: Prefs, remote: RemoteStore, state: SyncState): Outcome {
        val scratch = File(applicationContext.cacheDir, "imgsync-scratch").apply { mkdirs() }
        val sink = MediaStoreSink(applicationContext, prefs.targetFolder)
        val report = Downloader(remote, sink, state, scratch.toPath()).runOnce()
        val message = buildString {
            append("Downloaded ${report.downloaded}")
            if (report.reacked > 0) append(", ${report.reacked} re-acked")
            if (report.duplicates > 0) append(", ${report.duplicates} duplicates")
            if (report.failed > 0) append(", ${report.failed} failed")
            if (report.remaining > 0) append(", ${report.remaining} left")
            report.error?.let { append(" — stopped: $it") }
        }
        return Outcome(
            message = message,
            retry = report.aborted && !report.authFailed,
            fatal = report.authFailed,
            remaining = if (report.aborted) 0 else report.remaining,
        )
    }

    private fun hasMediaPermission(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return permissions.all {
            ContextCompat.checkSelfPermission(applicationContext, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** Used by WorkManager for expedited jobs, which must show a notification. */
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Syncing media…")

    private fun foregroundInfo(text: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Sync progress", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("ImgSync")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        return ForegroundInfo(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private companion object {
        const val CHANNEL_ID = "imgsync-progress"
        const val NOTIFICATION_ID = 4711
        const val TAG = "ImgSync"
    }
}

/** Schedules the periodic and on-demand sync jobs. */
object SyncScheduler {

    private const val PERIODIC = "imgsync-periodic"
    private const val ONE_SHOT = "imgsync-now"
    private const val FOLLOW_UP = "imgsync-followup"

    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun syncNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONE_SHOT,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    /** Queues another pass after the current one, for large backlogs. */
    fun continueRun(context: Context) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            FOLLOW_UP,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }
}
