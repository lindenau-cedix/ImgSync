package app.imgsync.client.net

import app.imgsync.client.core.MediaItem
import app.imgsync.client.core.RemoteStore
import app.imgsync.client.core.DEFAULT_CHUNK_BYTES
import app.imgsync.client.core.ServerStatus
import app.imgsync.client.core.SyncException
import app.imgsync.client.core.UploadResult
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Streams exactly [length] bytes; a stream that ends before that is a file that changed. */
private fun InputStream.copyExactly(output: OutputStream, length: Long) {
    val buffer = ByteArray(64 * 1024)
    var left = length
    while (left > 0) {
        val read = read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (read < 0) throw SyncException.Permanent("the file ended before all bytes were sent")
        output.write(buffer, 0, read)
        left -= read
    }
}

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

    override fun confirmed(ids: List<String>): Set<String> {
        if (ids.isEmpty()) return emptySet()
        val confirmed = mutableSetOf<String>()
        for (batch in ids.chunked(CONFIRM_BATCH)) {
            val connection = open("POST", "/api/confirmed")
            try {
                val body = JSONObject().put("ids", JSONArray(batch)).toString().toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body) }

                val status = connection.responseCode
                val response = readResponse(connection, status)
                if (status == 404) {
                    throw SyncException.Permanent(
                        "the relay does not answer /api/confirmed: update imgsyncd on the server",
                    )
                }
                checkStatus(status, response)
                confirmed += parseConfirmed(response)
            } catch (e: IOException) {
                throw SyncException.Transient(
                    "asking the server what Google Photos has failed: ${e.message}",
                    e,
                )
            } finally {
                connection.disconnect()
            }
        }
        return confirmed
    }

    private fun parseConfirmed(body: String): List<String> = try {
        val array = parseJson(body).getJSONArray("confirmed")
        (0 until array.length()).map { array.getString(it) }
    } catch (e: JSONException) {
        throw SyncException.Permanent("malformed server response: ${e.message}", e)
    }

    // -- chunked uploads ---------------------------------------------------

    override val chunkBytes: Long = DEFAULT_CHUNK_BYTES

    override fun beginUpload(item: MediaItem): String {
        val body = JSONObject().apply {
            put("filename", item.displayName)
            put("mime_type", item.mimeType)
            put("size", item.size)
            put("mtime_sec", item.mtimeSec)
            put("device", deviceName)
            item.dateTakenMs?.let { put("date_taken_ms", it) }
        }.toString().toByteArray(Charsets.UTF_8)
        return parseString(postJson("/api/uploads", body, routeMissing = true), "upload_id")
    }

    override fun uploadOffset(uploadId: String): Long? {
        val connection = open("GET", "/api/uploads/$uploadId")
        try {
            val status = connection.responseCode
            val body = readResponse(connection, status)
            if (status == 404) return null
            checkStatus(status, body)
            return parseLong(body, "received")
        } catch (e: IOException) {
            throw SyncException.Transient("reading the upload progress failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    override fun uploadChunk(uploadId: String, offset: Long, input: InputStream, length: Long): Long {
        val connection = open("PUT", "/api/uploads/$uploadId")
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(length)
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("X-Chunk-Offset", offset.toString())
            connection.outputStream.use { output -> input.copyExactly(output, length) }

            val status = connection.responseCode
            val body = readResponse(connection, status)
            if (status == 404) throw SyncException.Permanent("the relay no longer knows this upload")
            if (status == 409) {
                // The relay holds a different amount than the app thought; the
                // next pass asks for its offset and goes on from there.
                throw SyncException.Transient("the relay has other bytes for this upload: ${detailOf(body)}")
            }
            checkStatus(status, body)
            return parseLong(body, "received")
        } catch (e: IOException) {
            throw SyncException.Transient("sending the chunk at $offset failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    override fun completeUpload(uploadId: String): UploadResult {
        val body = postJson("/api/uploads/$uploadId/complete", ByteArray(0), routeMissing = false)
        return UploadResult(parseString(body, "id"), parseJson(body).optBoolean("duplicate", false))
    }

    /** POSTs a small JSON body; a 404 means the relay is too old or forgot the upload. */
    private fun postJson(path: String, body: ByteArray, routeMissing: Boolean): String {
        val connection = open("POST", path)
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body) }

            val status = connection.responseCode
            val response = readResponse(connection, status)
            if (status == 404) {
                throw SyncException.Permanent(
                    if (routeMissing) {
                        "the relay does not answer $path: update imgsyncd on the server"
                    } else {
                        "the relay no longer knows this upload"
                    },
                )
            }
            checkStatus(status, response)
            return response
        } catch (e: IOException) {
            throw SyncException.Transient("request to $path failed: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun parseString(body: String, field: String): String = try {
        parseJson(body).getString(field)
    } catch (e: JSONException) {
        throw SyncException.Permanent("malformed server response: ${e.message}", e)
    }

    private fun parseLong(body: String, field: String): Long = try {
        parseJson(body).getLong(field)
    } catch (e: JSONException) {
        throw SyncException.Permanent("malformed server response: ${e.message}", e)
    }

    private fun detailOf(body: String): String = try {
        JSONObject(body).optString("error", "")
    } catch (e: JSONException) {
        ""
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

        /** Ids per /api/confirmed request; the relay caps a request at 1000. */
        const val CONFIRM_BATCH = 500
    }
}
