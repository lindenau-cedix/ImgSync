package app.imgsync.client.net

import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.RemoteStore
import app.imgsync.client.core.ServerStatus
import app.imgsync.client.core.SyncException
import app.imgsync.client.core.UploadResult
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Talks to imgsyncd over HTTP, authenticating with a Cloudflare Access service token. */
class HttpRemoteStore(
    baseUrl: String,
    private val clientId: String,
    private val clientSecret: String,
    private val deviceName: String,
    private val connectTimeoutMs: Int = 30_000,
    private val readTimeoutMs: Int = 120_000,
) : RemoteStore {

    private val base = baseUrl.trim().trimEnd('/').also {
        require(it.startsWith("http://") || it.startsWith("https://")) {
            "server URL must start with http:// or https://"
        }
    }

    init {
        require(clientId.isNotBlank()) { "Cloudflare Client ID must not be blank" }
        require(clientSecret.isNotBlank()) { "Cloudflare Client Secret must not be blank" }
    }

    override fun upload(item: MediaItem, input: InputStream): UploadResult {
        val connection = open("POST", "/api/files")
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(item.size)
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("X-Filename", encodeHeader(item.displayName))
            connection.setRequestProperty("X-Mime-Type", item.mimeType)
            connection.setRequestProperty("X-Mtime-Sec", item.mtimeSec.toString())
            connection.setRequestProperty("X-Device", deviceName)
            item.dateTakenMs?.let { connection.setRequestProperty("X-Date-Taken-Ms", it.toString()) }
            connection.outputStream.use { output -> input.copyTo(output, COPY_BUFFER) }

            val status = connection.responseCode
            val body = readResponse(connection, status)
            checkStatus(status, body)
            val json = parseJson(body)
            return UploadResult(json.getString("id"), json.optBoolean("duplicate", false))
        } catch (e: IOException) {
            throw SyncException.Transient("upload of ${item.displayName} failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    override fun status(): ServerStatus {
        val connection = open("GET", "/api/stats")
        try {
            val status = connection.responseCode
            val body = readResponse(connection, status)
            checkStatus(status, body)
            val json = parseJson(body)
            return ServerStatus(
                pending = json.getInt("pending"),
                pendingBytes = json.getLong("pending_bytes"),
                uploaded = json.getInt("uploaded"),
                failed = json.getInt("failed"),
                googlePhotos = json.optString("google_photos", "missing"),
            )
        } catch (e: IOException) {
            throw SyncException.Transient("reading the server status failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(method: String, path: String): HttpURLConnection {
        val connection = URL(base + path).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        // Cloudflare Access checks this service token at the edge; the relay
        // behind it needs no token of its own.
        connection.setRequestProperty("CF-Access-Client-Id", clientId)
        connection.setRequestProperty("CF-Access-Client-Secret", clientSecret)
        connection.setRequestProperty("Accept", "application/json")
        // A rejected service token can come back as a redirect to the Access
        // login page; report that instead of following it into an HTML page.
        connection.instanceFollowRedirects = false
        return connection
    }

    private fun readResponse(connection: HttpURLConnection, status: Int): String {
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        return stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
    }

    private fun checkStatus(status: Int, body: String) {
        if (status in 200..299) return
        val detail = try {
            JSONObject(body).optString("error", "")
        } catch (e: JSONException) {
            ""
        }
        // Cloudflare answers with HTML, not the relay's JSON, so no detail is
        // available for what it rejected.
        val message = when {
            detail.isNotEmpty() -> "HTTP $status: $detail"
            status in 300..399 ->
                "HTTP $status: redirected, most likely to a Cloudflare Access login page — " +
                    "check the Client ID and Client Secret"
            status == 401 || status == 403 ->
                "HTTP $status: rejected — check the Cloudflare Client ID and Client Secret"
            status == 413 -> "HTTP 413: the file is too large for the server or Cloudflare"
            else -> "HTTP $status"
        }
        throw when {
            status == 401 || status == 403 || status in 300..399 -> SyncException.Auth(message)
            status == 408 || status == 429 || status >= 500 -> SyncException.Transient(message)
            else -> SyncException.Permanent(message)
        }
    }

    private fun parseJson(body: String): JSONObject = try {
        JSONObject(body)
    } catch (e: JSONException) {
        throw SyncException.Permanent("malformed server response: ${e.message}", e)
    }

    private fun encodeHeader(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val COPY_BUFFER = 64 * 1024
    }
}
