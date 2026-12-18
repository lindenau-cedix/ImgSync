package app.imgsync.client.net

import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.RemoteFile
import app.imgsync.client.core.RemoteStore
import app.imgsync.client.core.SyncException
import app.imgsync.client.core.UploadResult
import org.json.JSONException
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Talks to imgsyncd over HTTP. */
class HttpRemoteStore(
    baseUrl: String,
    private val token: String,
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
        require(token.isNotBlank()) { "token must not be blank" }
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

    override fun pending(limit: Int): List<RemoteFile> {
        val connection = open("GET", "/api/files?state=pending&limit=$limit")
        try {
            val status = connection.responseCode
            val body = readResponse(connection, status)
            checkStatus(status, body)
            val files = parseJson(body).optJSONArray("files") ?: return emptyList()
            return (0 until files.length()).map { index -> parseFile(files.getJSONObject(index)) }
        } catch (e: IOException) {
            throw SyncException.Transient("listing pending files failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    override fun download(file: RemoteFile): InputStream {
        val connection = open("GET", "/api/files/${file.id}/content")
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                val body = readResponse(connection, status)
                connection.disconnect()
                checkStatus(status, body)
            }
            return object : FilterInputStream(connection.inputStream) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        connection.disconnect()
                    }
                }
            }
        } catch (e: IOException) {
            connection.disconnect()
            throw SyncException.Transient("download of ${file.filename} failed: ${e.message}", e)
        }
    }

    override fun ack(id: String) {
        val connection = open("POST", "/api/files/$id/ack")
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(0)
            connection.outputStream.close()
            val status = connection.responseCode
            val body = readResponse(connection, status)
            checkStatus(status, body)
        } catch (e: IOException) {
            throw SyncException.Transient("ack of $id failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(method: String, path: String): HttpURLConnection {
        val connection = URL(base + path).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Accept", "application/json")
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
        val message = if (detail.isEmpty()) "HTTP $status" else "HTTP $status: $detail"
        throw when {
            status == 401 || status == 403 -> SyncException.Auth(message)
            status == 408 || status == 429 || status >= 500 -> SyncException.Transient(message)
            else -> SyncException.Permanent(message)
        }
    }

    private fun parseJson(body: String): JSONObject = try {
        JSONObject(body)
    } catch (e: JSONException) {
        throw SyncException.Permanent("malformed server response: ${e.message}", e)
    }

    private fun parseFile(json: JSONObject): RemoteFile = RemoteFile(
        id = json.getString("id"),
        filename = json.getString("filename"),
        mimeType = json.getString("mime_type"),
        size = json.getLong("size"),
        sha256 = json.getString("sha256"),
        mtimeSec = json.getLong("mtime_sec"),
        dateTakenMs = if (json.isNull("date_taken_ms")) null else json.getLong("date_taken_ms"),
        device = json.optString("device", ""),
    )

    private fun encodeHeader(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val COPY_BUFFER = 64 * 1024
    }
}
