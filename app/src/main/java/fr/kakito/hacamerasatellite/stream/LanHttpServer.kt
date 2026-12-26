package fr.kakito.hacamerasatellite.stream

import android.util.Log
import fr.kakito.hacamerasatellite.system.NetworkInfo
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/** Callbacks into the service for the HA -> phone control endpoints. */
interface LanCallbacks {
    fun onSpeak(text: String)
    fun onSnapshotRequest(): Boolean
    fun statusJson(): String
}

/**
 * The phone's single LAN HTTP server (one port, token-authenticated):
 *
 *  - `GET  /stream.mjpeg` (aliases: /stream, /mjpeg) — MJPEG stream
 *  - `GET  /snapshot.jpg` (alias: /snapshot)          — latest JPEG
 *  - `POST /speak`    {"text": "..."}                 — local TTS
 *  - `POST /snapshot`                                 — nudge a fresh frame
 *  - `GET  /status`                                   — JSON status
 *  - `GET  /healthz`                                  — liveness
 *
 * Bound to the LAN IPv4 interface specifically (never 0.0.0.0, never a
 * public address). Auth: `X-Satellite-Token` header (preferred) or
 * `Authorization: Bearer <token>`; `?token=` query is also accepted for
 * Home Assistant generic-camera compatibility (documented tradeoff:
 * query strings end up in other systems' logs — prefer the header).
 * This is plain HTTP: LAN-only, token is not encryption. Do not expose
 * this port beyond your LAN (see README security notes).
 */
class LanHttpServer(
    private val port: Int,
    private val tokenProvider: () -> String,
    private val jpegProvider: () -> ByteArray?,
    private val jpegAtMsProvider: () -> Long,
    private val callbacks: LanCallbacks,
    private val streamingEnabledProvider: () -> Boolean = { true }
) : StreamProvider {

    override val name: String = "mjpeg-http"

    @Volatile var boundDescription: String = "not started"
        private set
    @Volatile var isRunning: Boolean = false
        private set

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var stopped: Boolean = false

    override fun start() {
        if (isRunning) return
        stopped = false
        val lan = NetworkInfo.findLanIpv4()
        val bindAddr = lan?.let {
            boundDescription = "${it.ip}:${port} on ${it.interfaceName}"
            try {
                NetworkInfo.toInetAddress(it.ip)
            } catch (_: Exception) {
                java.net.InetAddress.getLoopbackAddress()
            }
        } ?: run {
            boundDescription = "127.0.0.1:$port (no LAN interface found)"
            java.net.InetAddress.getLoopbackAddress()
        }
        val socket = ServerSocket(port, 8, bindAddr)
        serverSocket = socket
        isRunning = true
        Log.i(TAG, "listening on $boundDescription")
        acceptThread = Thread({
            while (!stopped) {
                try {
                    val client = socket.accept()
                    Thread({ handle(client) }, "lan-http-client").apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: Exception) {
                    if (!stopped) {
                        Log.w(TAG, "accept failed (${e.javaClass.simpleName})")
                    }
                    break
                }
            }
        }, "lan-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        stopped = true
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread = null
    }

    private fun handle(client: Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                val requestLine = readLine(input, MAX_LINE) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeResponse(output, 400, "Bad Request", "application/json",
                        jsonError("malformed request line"))
                    return
                }
                val method = parts[0].uppercase()
                val rawPath = parts[1]
                val headers = readHeaders(input)
                val body = readBody(input, headers)

                val qIndex = rawPath.indexOf('?')
                val path = if (qIndex >= 0) rawPath.substring(0, qIndex) else rawPath
                val query = if (qIndex >= 0) parseQuery(rawPath.substring(qIndex + 1)) else emptyMap()

                if (!isAuthorized(headers, query)) {
                    writeResponse(output, 401, "Unauthorized", "application/json",
                        jsonError("unauthorized"))
                    return
                }

                when {
                    method == "GET" && (path == "/healthz") -> {
                        writeResponse(output, 200, "OK", "application/json",
                            JSONObject().put("ok", true)
                                .put("service", "ha-camera-satellite").toString())
                    }
                    method == "GET" && path in STREAM_PATHS -> handleStream(output)
                    method == "GET" && path in SNAPSHOT_PATHS -> {
                        val jpeg = jpegProvider()
                        if (jpeg == null) {
                            writeResponse(output, 503, "Service Unavailable",
                                "application/json", jsonError("no frame yet"))
                        } else {
                            writeResponse(output, 200, "OK", "image/jpeg", jpeg)
                        }
                    }
                    method == "POST" && path == "/speak" -> {
                        val text = try {
                            JSONObject(body).optString("text", "")
                        } catch (_: Exception) {
                            ""
                        }
                        if (text.isBlank()) {
                            writeResponse(output, 400, "Bad Request", "application/json",
                                jsonError("missing text"))
                        } else {
                            callbacks.onSpeak(text)
                            writeResponse(output, 200, "OK", "application/json",
                                JSONObject().put("ok", true).toString())
                        }
                    }
                    method == "POST" && path == "/snapshot" -> {
                        val ok = callbacks.onSnapshotRequest()
                        val code = if (ok) 202 else 503
                        writeResponse(output, code, if (ok) "Accepted" else "Unavailable",
                            "application/json",
                            JSONObject().put("ok", ok)
                                .put("last_snapshot_at_ms", jpegAtMsProvider()).toString())
                    }
                    method == "GET" && path == "/status" -> {
                        writeResponse(output, 200, "OK", "application/json",
                            callbacks.statusJson())
                    }
                    else -> {
                        writeResponse(output, 404, "Not Found", "application/json",
                            jsonError("not found: $method $path"))
                    }
                }
                output.flush()
            } catch (_: Exception) {
                // Client went away mid-stream etc. — normal for MJPEG clients.
            }
        }
    }

    private fun handleStream(output: OutputStream) {
        if (!streamingEnabledProvider()) {
            writeResponse(output, 503, "Service Unavailable", "application/json",
                jsonError("streaming disabled"))
            return
        }
        val header = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        output.write(header)
        output.flush()
        var lastSentAt = Long.MIN_VALUE
        while (!stopped) {
            val jpeg = jpegProvider()
            val at = jpegAtMsProvider()
            if (jpeg != null && at != lastSentAt) {
                lastSentAt = at
                val partHeader = (
                    "--$BOUNDARY\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${jpeg.size}\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8)
                output.write(partHeader)
                output.write(jpeg)
                output.write("\r\n".toByteArray(Charsets.UTF_8))
                output.flush()
            } else {
                Thread.sleep(STREAM_POLL_MS)
            }
        }
    }

    private fun isAuthorized(headers: Map<String, String>, query: Map<String, String>): Boolean {
        val expected = tokenProvider()
        if (expected.isBlank()) return false
        val candidates = listOfNotNull(
            headers["x-satellite-token"],
            headers["authorization"]?.removePrefix("Bearer ")?.trim()
                ?.takeIf { it.isNotEmpty() },
            query["token"]
        )
        return candidates.any { constantTimeEquals(it, expected) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    private fun readLine(input: BufferedInputStream, max: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > max) throw IllegalArgumentException("line too long")
        }
        return sb.toString()
    }

    private fun readHeaders(input: BufferedInputStream): Map<String, String> {
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input, MAX_LINE) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
        }
        return headers
    }

    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): String {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return ""
        if (len > MAX_BODY) throw IllegalArgumentException("body too large")
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n == -1) break
            off += n
        }
        return String(buf, 0, off, Charsets.UTF_8)
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (pair in qs.split('&')) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            if (idx > 0) {
                map[pair.substring(0, idx)] = java.net.URLDecoder.decode(
                    pair.substring(idx + 1), "UTF-8"
                )
            }
        }
        return map
    }

    private fun writeResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String
    ) = writeResponse(output, code, reason, contentType, body.toByteArray(Charsets.UTF_8))

    private fun writeResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val header = (
            "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        output.write(header)
        output.write(body)
        output.flush()
    }

    private fun jsonError(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    companion object {
        private const val TAG = "LanHttpServer"
        private const val BOUNDARY = "frame"
        private const val MAX_LINE = 8192
        private const val MAX_BODY = 64 * 1024
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val STREAM_POLL_MS = 100L
        private val STREAM_PATHS = setOf("/stream.mjpeg", "/stream", "/mjpeg")
        private val SNAPSHOT_PATHS = setOf("/snapshot.jpg", "/snapshot")
    }
}
