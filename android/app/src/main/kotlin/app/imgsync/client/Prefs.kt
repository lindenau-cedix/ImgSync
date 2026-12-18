package app.imgsync.client

import android.content.Context
import android.os.Build
import app.imgsync.client.core.TargetPaths

enum class SyncMode { UPLOADER, DOWNLOADER }

/** All user-visible settings, stored in SharedPreferences. */
class Prefs(context: Context) {

    private val prefs = context.getSharedPreferences("imgsync", Context.MODE_PRIVATE)

    var mode: SyncMode
        get() = if (prefs.getString(KEY_MODE, null) == SyncMode.DOWNLOADER.name) {
            SyncMode.DOWNLOADER
        } else {
            SyncMode.UPLOADER
        }
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    val modeChosen: Boolean get() = prefs.contains(KEY_MODE)

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BASE_URL, value.trim()).apply()

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value.trim()).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE, defaultDeviceName()) ?: defaultDeviceName()
        set(value) = prefs.edit().putString(KEY_DEVICE, value.trim()).apply()

    var targetFolder: String
        get() = prefs.getString(KEY_FOLDER, TargetPaths.DEFAULT_FOLDER) ?: TargetPaths.DEFAULT_FOLDER
        set(value) = prefs.edit().putString(KEY_FOLDER, value.trim()).apply()

    var lastStatus: String
        get() = prefs.getString(KEY_STATUS, "No sync has run yet.") ?: ""
        set(value) = prefs.edit().putString(KEY_STATUS, value).apply()

    val isConfigured: Boolean get() = baseUrl.isNotBlank() && token.isNotBlank()

    private fun defaultDeviceName(): String =
        "android-" + Build.MODEL.replace(Regex("[^A-Za-z0-9._-]"), "-")

    private companion object {
        const val KEY_MODE = "mode"
        const val KEY_BASE_URL = "base_url"
        const val KEY_TOKEN = "token"
        const val KEY_DEVICE = "device"
        const val KEY_FOLDER = "folder"
        const val KEY_STATUS = "last_status"
    }
}
