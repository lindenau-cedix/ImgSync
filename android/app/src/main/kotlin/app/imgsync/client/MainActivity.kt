package app.imgsync.client

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

/** Settings, manual sync trigger and last-run status. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var modeGroup: RadioGroup
    private lateinit var baseUrlInput: EditText
    private lateinit var clientIdInput: EditText
    private lateinit var clientSecretInput: EditText
    private lateinit var deviceInput: EditText
    private lateinit var folderInput: EditText
    private lateinit var statusView: TextView
    private lateinit var warningView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        modeGroup = findViewById(R.id.mode_group)
        baseUrlInput = findViewById(R.id.base_url)
        clientIdInput = findViewById(R.id.cf_client_id)
        clientSecretInput = findViewById(R.id.cf_client_secret)
        deviceInput = findViewById(R.id.device)
        folderInput = findViewById(R.id.folder)
        statusView = findViewById(R.id.status)
        warningView = findViewById(R.id.warning)

        if (prefs.modeChosen) {
            modeGroup.check(if (prefs.mode == SyncMode.UPLOADER) R.id.mode_uploader else R.id.mode_downloader)
        } else {
            // No Play Services usually means the googleless profile: upload from here.
            modeGroup.check(if (hasPlayServices()) R.id.mode_downloader else R.id.mode_uploader)
        }
        baseUrlInput.setText(prefs.baseUrl)
        clientIdInput.setText(prefs.cfClientId)
        clientSecretInput.setText(prefs.cfClientSecret)
        deviceInput.setText(prefs.deviceName)
        folderInput.setText(prefs.targetFolder)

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

        SyncScheduler.schedulePeriodic(this)
        requestNotificationPermission()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun save() {
        prefs.mode = if (modeGroup.checkedRadioButtonId == R.id.mode_downloader) {
            SyncMode.DOWNLOADER
        } else {
            SyncMode.UPLOADER
        }
        prefs.baseUrl = baseUrlInput.text.toString()
        prefs.cfClientId = clientIdInput.text.toString()
        prefs.cfClientSecret = clientSecretInput.text.toString()
        prefs.deviceName = deviceInput.text.toString()
        prefs.targetFolder = folderInput.text.toString()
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

    private fun hasPlayServices(): Boolean = try {
        packageManager.getPackageInfo("com.google.android.gms", 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun mediaPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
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
    }
}
