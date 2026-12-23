package app.imgsync.client

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import app.imgsync.client.android.DeleteConsent
import app.imgsync.client.android.MediaStoreDeleter
import app.imgsync.client.android.MediaStoreSource
import app.imgsync.client.android.SqliteStateStore
import app.imgsync.client.core.CleanPlan
import app.imgsync.client.core.CleanReport
import app.imgsync.client.core.Cleaner
import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.formatBytes
import app.imgsync.client.net.HttpRemoteStore

/** Settings, manual sync trigger, last-run status and the clean-up of uploaded media. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var baseUrlInput: EditText
    private lateinit var clientIdInput: EditText
    private lateinit var clientSecretInput: EditText
    private lateinit var deviceInput: EditText
    private lateinit var statusView: TextView
    private lateinit var warningView: TextView
    private lateinit var cleanStatusView: TextView

    private val consent = DeleteConsent(this, REQUEST_DELETE)
    private var cleaning = false

    /** What a clean run has done so far, across its passes and the system dialogs. */
    private class CleanRun {
        var removed = 0
        var failed = 0
        var notConfirmed = 0
        var keptByUser = 0
        var stillNeedsConsent = 0

        fun add(report: CleanReport) {
            removed += report.deleted + report.alreadyGone
            failed += report.failed
            notConfirmed += report.notConfirmed
            stillNeedsConsent = report.needsConsent.size
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        baseUrlInput = findViewById(R.id.base_url)
        clientIdInput = findViewById(R.id.cf_client_id)
        clientSecretInput = findViewById(R.id.cf_client_secret)
        deviceInput = findViewById(R.id.device)
        statusView = findViewById(R.id.status)
        warningView = findViewById(R.id.warning)
        cleanStatusView = findViewById(R.id.clean_status)

        baseUrlInput.setText(prefs.baseUrl)
        clientIdInput.setText(prefs.cfClientId)
        clientSecretInput.setText(prefs.cfClientSecret)
        deviceInput.setText(prefs.deviceName)

        findViewById<Button>(R.id.save_button).setOnClickListener {
            save()
            toast("Settings saved")
        }
        findViewById<Button>(R.id.sync_button).setOnClickListener {
            save()
            requestMediaPermissionsIfNeeded()
            SyncScheduler.syncNow(this)
            toast("Sync started")
        }
        findViewById<Button>(R.id.refresh_button).setOnClickListener { refreshStatus() }
        findViewById<Button>(R.id.clean_button).setOnClickListener {
            save()
            startClean()
        }

        SyncScheduler.schedulePeriodic(this)
        StatusScheduler.schedule(this)
        requestNotificationPermission()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_DELETE) consent.onActivityResult(resultCode)
    }

    private fun save() {
        prefs.baseUrl = baseUrlInput.text.toString()
        prefs.cfClientId = clientIdInput.text.toString()
        prefs.cfClientSecret = clientSecretInput.text.toString()
        prefs.deviceName = deviceInput.text.toString()
        refreshStatus()
    }

    private fun refreshStatus() {
        statusView.text = getString(R.string.status_label, prefs.lastStatus)
        warningView.text = when {
            prefs.baseUrl.startsWith("http://") ->
                getString(R.string.warning_cleartext)
            prefs.baseUrl.isBlank() || prefs.cfClientId.isBlank() || prefs.cfClientSecret.isBlank() ->
                getString(R.string.warning_incomplete)
            else -> ""
        }
    }

    // -- deleting what Google Photos has -------------------------------------

    /**
     * Asks the server which of this device's uploads Google Photos has confirmed,
     * then offers to delete exactly those from the phone.
     */
    private fun startClean() {
        if (cleaning || consent.isRunning) return
        if (!hasMediaPermission()) {
            requestMediaPermissionsIfNeeded()
            toast(getString(R.string.clean_permission))
            return
        }
        cleaning = true
        cleanStatusView.text = getString(R.string.clean_checking)
        background(
            work = { cleaner().plan() },
            then = { plan -> confirmClean(plan) },
            onError = { error -> failClean("Could not ask the server what Google Photos has: ${error.message}") },
        )
    }

    private fun confirmClean(plan: CleanPlan) {
        if (plan.items.isEmpty()) {
            cleaning = false
            cleanStatusView.text = buildString {
                append(getString(R.string.clean_nothing))
                if (plan.awaitingGoogle > 0) {
                    append(" ").append(
                        resources.getQuantityString(
                            R.plurals.delete_waiting,
                            plan.awaitingGoogle,
                            plan.awaitingGoogle,
                        ),
                    )
                }
            }
            return
        }
        val message = buildString {
            append(
                resources.getQuantityString(
                    R.plurals.delete_message,
                    plan.items.size,
                    plan.items.size,
                    formatBytes(plan.bytes),
                ),
            )
            if (plan.awaitingGoogle > 0) {
                append(
                    resources.getQuantityString(
                        R.plurals.delete_waiting,
                        plan.awaitingGoogle,
                        plan.awaitingGoogle,
                    ),
                )
            }
            if (plan.notSent > 0) {
                append(
                    resources.getQuantityString(R.plurals.delete_not_sent, plan.notSent, plan.notSent),
                )
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cleaning = false }
            .setPositiveButton(R.string.delete_confirm) { _, _ ->
                deletePass(plan.items, CleanRun(), askConsent = true)
            }
            .setOnCancelListener { cleaning = false }
            .show()
    }

    private fun deletePass(items: List<MediaItem>, run: CleanRun, askConsent: Boolean) {
        cleanStatusView.text = getString(R.string.clean_deleting)
        background(
            work = { cleaner().delete(items) },
            then = { report ->
                run.add(report)
                when {
                    report.needsConsent.isEmpty() || !askConsent -> finishClean(run)
                    else -> consent.start(report.needsConsent) { granted, denied ->
                        run.keptByUser += denied
                        run.stillNeedsConsent = 0
                        if (granted > 0) {
                            // Android may have deleted them itself; a second pass
                            // takes what the dialog left behind.
                            deletePass(report.needsConsent, run, askConsent = false)
                        } else {
                            finishClean(run)
                        }
                    }
                }
            },
            onError = { error -> failClean("Deleting stopped: ${error.message}") },
        )
    }

    private fun finishClean(run: CleanRun) {
        cleaning = false
        cleanStatusView.text = buildString {
            append(resources.getQuantityString(R.plurals.clean_done, run.removed, run.removed))
            if (run.failed > 0) append(", ").append(getString(R.string.clean_failed, run.failed))
            if (run.notConfirmed > 0) {
                append(", ").append(getString(R.string.clean_not_confirmed, run.notConfirmed))
            }
            if (run.keptByUser > 0) append(", ").append(getString(R.string.clean_kept, run.keptByUser))
            if (run.stillNeedsConsent > 0) {
                append(", ").append(getString(R.string.clean_needs_consent, run.stillNeedsConsent))
            }
        }
        StatusScheduler.refreshNow(this)
    }

    private fun failClean(message: String) {
        cleaning = false
        cleanStatusView.text = message
    }

    private fun cleaner(): Cleaner = Cleaner(
        MediaStoreSource(this),
        HttpRemoteStore(prefs.baseUrl, prefs.cfClientId, prefs.cfClientSecret, prefs.deviceName),
        SqliteStateStore(this),
        MediaStoreDeleter(this),
    )

    /** Runs [work] off the main thread and its outcome back on it. */
    private fun <T> background(work: () -> T, then: (T) -> Unit, onError: (Exception) -> Unit) {
        Thread {
            var value: T? = null
            var error: Exception? = null
            try {
                value = work()
            } catch (e: Exception) {
                error = e
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val failure = error
                if (failure != null) onError(failure) else then(value!!)
            }
        }.start()
    }

    // -- permissions ---------------------------------------------------------

    private fun mediaPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasMediaPermission(): Boolean = mediaPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMediaPermissionsIfNeeded() {
        val missing = mediaPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_MEDIA)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQUEST_MEDIA = 1
        const val REQUEST_NOTIFICATIONS = 2
        const val REQUEST_DELETE = 3
    }
}
