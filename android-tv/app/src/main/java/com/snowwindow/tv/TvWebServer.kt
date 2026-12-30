package com.snowwindow.tv

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Lightweight embedded HTTP server running directly on the Sony TV (port 8080 / fallback 8081).
 * Serves the Alpine Glasshouse phone setup & couch remote UI and enforces 4-digit pairing PIN auth.
 */
class TvWebServer(
    private val context: Context,
    private val vault: LocalVault,
    private val pairingPin: String,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun getState(): SnowState
        fun updateState(patch: JSONObject): SnowState
        fun triggerGust()
        fun getCameraStatus(): JSONObject
        fun connectTapo(config: TapoConfig): JSONObject
        fun disconnectTapo(): JSONObject
        fun captureSnapshotJpeg(): ByteArray?
        fun onTwinUpdated()
    }

    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    var port: Int = 8080
        private set

    fun start(): Int {
        if (running) return port
        serverSocket = try {
            ServerSocket(8080).also { port = 8080 }
        } catch (_: Exception) {
            ServerSocket(8081).also { port = 8081 }
        }
        running = true
        pool.execute {
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handle(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        return port
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    fun getPairingUrl(): String = "http://${getLanIp()}:$port/?pin=$pairingPin"

    private fun getLanIp(): String {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            val candidates = mutableListOf<String>()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val ip = a.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            candidates.add(0, ip)
                        } else {
                            candidates.add(ip)
                        }
                    }
                }
            }
            candidates.firstOrNull() ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()

            val reqLine = readAsciiLine(input) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]
            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) parseQuery(fullTarget.substring(qIdx + 1)) else emptyMap()

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }

            val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = if (contentLen > 0) readExact(input, contentLen.coerceAtMost(24 * 1024 * 1024)) else ByteArray(0)

            fun send(status: Int, statusText: String, contentType: String, bytes: ByteArray) {
                val head = "HTTP/1.1 $status $statusText\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.US_ASCII))
                output.write(bytes)
                output.flush()
            }

            fun sendJson(status: Int, json: JSONObject) {
                val st = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Error" }
                send(status, st, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
            }

            val suppliedPin = headers["x-snow-pin"] ?: query["pin"] ?: ""
            val pinOk = suppliedPin == pairingPin

            try {
                if (path == "/" && method == "GET") {
                    val html = context.assets.open("tv-remote.html").use { it.readBytes() }
                    send(200, "OK", "text/html; charset=utf-8", html)
                    return
                }

                // All API endpoints require the 4-digit pairing PIN displayed on the TV
                if (path.startsWith("/api/") && !pinOk) {
                    sendJson(403, JSONObject().put("error", "Valid 4-digit TV pairing PIN required."))
                    return
                }

                when {
                    path == "/api/state" && method == "GET" -> sendJson(200, callbacks.getState().toJson())
                    path == "/api/state" && method == "POST" -> {
                        val patch = JSONObject(String(bodyBytes, Charsets.UTF_8))
                        sendJson(200, callbacks.updateState(patch).toJson())
                    }
                    path == "/api/gust" && method == "POST" -> {
                        callbacks.triggerGust()
                        sendJson(200, JSONObject().put("ok", true))
                    }
                    path == "/api/camera/status" && method == "GET" -> sendJson(200, callbacks.getCameraStatus())
                    path == "/api/camera/connect" && method == "POST" -> {
                        val body = JSONObject(String(bodyBytes, Charsets.UTF_8))
                        val cfg = TapoConfig(
                            host = body.optString("host", "").trim(),
                            port = body.optInt("port", 554),
                            username = body.optString("username", "").trim(),
                            password = body.optString("password", ""),
                            stream = if (body.optString("stream") == "stream2") "stream2" else "stream1",
                        )
                        vault.saveTapoConfig(cfg)
                        sendJson(200, callbacks.connectTapo(cfg))
                    }
                    path == "/api/camera/disconnect" && method == "POST" -> {
                        sendJson(200, callbacks.disconnectTapo())
                    }
                    path == "/api/snapshot.jpg" && method == "GET" -> {
                        val jpg = callbacks.captureSnapshotJpeg()
                        if (jpg != null) send(200, "OK", "image/jpeg", jpg)
                        else sendJson(500, JSONObject().put("error", "No frame available yet."))
                    }
                    path == "/api/secrets" && method == "GET" -> sendJson(200, vault.getAiSecretSummary())
                    path == "/api/secrets" && method == "POST" -> {
                        val body = JSONObject(String(bodyBytes, Charsets.UTF_8))
                        val apiKey = body.optString("apiKey", "").trim()
                        val provider = SecretUtils.detectProvider(apiKey)
                            ?: return sendJson(400, JSONObject().put("error", "Expected Gemini (AIza...) or OpenAI (sk-...) key."))
                        vault.saveApiKey(provider, apiKey)
                        sendJson(200, JSONObject().put("ok", true).put("secrets", vault.getAiSecretSummary()))
                    }
                    path == "/api/secrets" && method == "DELETE" -> {
                        vault.clearApiKeys()
                        sendJson(200, JSONObject().put("ok", true).put("secrets", vault.getAiSecretSummary()))
                    }
                    path == "/api/twin/generate" && method == "POST" -> {
                        val body = JSONObject(String(bodyBytes, Charsets.UTF_8))
                        val intensity = body.optString("intensity", "cozy")
                        val rawKey = body.optString("apiKey", "").trim()
                        val saveKey = body.optBoolean("saveKey", false)

                        val resolved: Pair<String, String> = if (rawKey.isNotEmpty()) {
                            val prov = SecretUtils.detectProvider(rawKey) ?: "gemini"
                            if (saveKey) vault.saveApiKey(prov, rawKey)
                            prov to rawKey
                        } else {
                            vault.resolveApiKey()
                                ?: return sendJson(400, JSONObject().put("error", "Paste a Gemini (AIza...) or OpenAI (sk-...) key first."))
                        }

                        val snap = callbacks.captureSnapshotJpeg()
                            ?: return sendJson(500, JSONObject().put("error", "Could not capture TV frame."))
                        val result = AiSnowClient.generateSnowTwin(
                            imageBytes = snap,
                            mimeType = "image/jpeg",
                            intensity = intensity,
                            apiKey = resolved.second,
                            preferredProvider = resolved.first,
                        )
                        File(context.filesDir, "base-snapshot.img").writeBytes(snap)
                        File(context.filesDir, "snow-twin.img").writeBytes(result.bytes)
                        callbacks.onTwinUpdated()
                        sendJson(
                            200,
                            JSONObject()
                                .put("ok", true)
                                .put("provider", result.provider)
                                .put("savedToVault", rawKey.isNotEmpty() && saveKey),
                        )
                    }
                    path == "/api/twin/upload" && method == "POST" -> {
                        val body = JSONObject(String(bodyBytes, Charsets.UTF_8))
                        val dataUrl = body.optString("snowDataUrl", "")
                        val comma = dataUrl.indexOf(',')
                        val b64 = if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl
                        val snowBytes = Base64.decode(b64, Base64.DEFAULT)
                        if (snowBytes.isEmpty()) {
                            sendJson(400, JSONObject().put("error", "Invalid image data."))
                            return
                        }
                        callbacks.captureSnapshotJpeg()?.let {
                            File(context.filesDir, "base-snapshot.img").writeBytes(it)
                        }
                        File(context.filesDir, "snow-twin.img").writeBytes(snowBytes)
                        callbacks.onTwinUpdated()
                        sendJson(200, JSONObject().put("ok", true))
                    }
                    path == "/api/twin" && method == "DELETE" -> {
                        File(context.filesDir, "snow-twin.img").delete()
                        File(context.filesDir, "base-snapshot.img").delete()
                        callbacks.onTwinUpdated()
                        sendJson(200, JSONObject().put("ok", true))
                    }
                    else -> sendJson(404, JSONObject().put("error", "Not found"))
                }
            } catch (e: Exception) {
                sendJson(500, JSONObject().put("error", SecretUtils.scrubSecrets(e.message ?: "Server error")))
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("US-ASCII")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("US-ASCII")
    }

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n <= 0) break
            read += n
        }
        return if (read == len) buf else buf.copyOf(read)
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split("&").mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
        }.toMap()
}
