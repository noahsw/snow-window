package com.snowwindow.tv

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * Embedded HTTP + Server-Sent Events (SSE) server running directly on the TV.
 * Uses constant-time PIN verification + per-IP rate limiting (PinGuard) and pushes real-time updates.
 */
class TvWebServer(
    private val context: Context,
    private val vault: LocalVault,
    private val pinGuard: PinGuard,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun getState(): SnowState
        fun updateState(patch: JSONObject): SnowState
        fun triggerGust()
        fun getCameraStatus(): JSONObject
        fun connectCamera(config: CameraConfig): JSONObject
        fun disconnectCamera(): JSONObject
        /** Shows a new photo, or the saved one when [jpeg] is null. False while a snowy picture is being made. */
        fun showPhoto(jpeg: ByteArray?): Boolean
        fun captureSnapshotJpeg(): ByteArray?
        fun getAmbientLuma(): Float
        fun getRenderStatus(): JSONObject
        fun onTwinUpdated(slot: String)
        fun onDepthUpdated()
        fun getPublicState(): JSONObject
        fun getMakeStatus(): JSONObject
        /** Starts "Make it snow" in the background. False if one is already running. */
        fun makeItSnow(key: Pair<String, String>, keepKey: Boolean): Boolean
    }

    private fun sniffImageMime(bytes: ByteArray): String =
        if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            "image/png"
        } else {
            "image/jpeg"
        }

    private fun sceneDir(): File = SceneFiles.dir(context.filesDir, callbacks.getState().source)

    fun buildTwinStatusJson(): JSONObject {
        val dayFile = File(sceneDir(), "snow-twin.img")
        val nightFile = File(sceneDir(), "snow-twin-night.img")
        val depthFile = File(sceneDir(), "depth-map.img")
        val luma = callbacks.getAmbientLuma()
        val st = callbacks.getState()
        val renderStatus = callbacks.getRenderStatus()
        val activeEngine = if (renderStatus.optBoolean("rendererHasTwin", false)) "twin" else "live"
        return JSONObject()
            .put("hasDayTwin", dayFile.exists())
            .put("hasNightTwin", nightFile.exists())
            .put("hasDepthMap", depthFile.exists())
            .put("dayUpdatedAt", if (dayFile.exists()) dayFile.lastModified() else 0L)
            .put("nightUpdatedAt", if (nightFile.exists()) nightFile.lastModified() else 0L)
            .put("depthUpdatedAt", if (depthFile.exists()) depthFile.lastModified() else 0L)
            .put("depthOcclusion", st.depthOcclusion)
            .put("ambientLuma", luma.toDouble())
            .put("detectedSlot", AutoCapturePolicy.resolveSlot("auto", luma))
            .put("rendererHasTwin", renderStatus.optBoolean("rendererHasTwin", false))
            .put("rendererHasNightTwin", renderStatus.optBoolean("rendererHasNightTwin", false))
            .put("rendererHasDepth", renderStatus.optBoolean("rendererHasDepth", false))
            .put("nightBlend", renderStatus.optDouble("nightBlend", 0.0))
            .put("fps", renderStatus.optDouble("fps", 0.0))
            .put("activeEngine", activeEngine)
            .put("autoCaptureTwins", st.autoCaptureTwins)
            .put("autoCaptureCount", st.autoCaptureCount)
            .put("autoCaptureLimit", AutoCapturePolicy.MAX_AUTO_CAPTURES)
    }

    private val pool = Executors.newCachedThreadPool()
    private val sseClients = CopyOnWriteArraySet<OutputStream>()
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    var port: Int = 8080
        private set

    fun updatePin(newPin: String) {
        pinGuard.updatePin(newPin)
    }

    fun broadcastEvent(event: String, json: JSONObject) {
        val frame = "event: $event\ndata: $json\n\n".toByteArray(Charsets.UTF_8)
        for (out in sseClients) {
            try {
                synchronized(out) {
                    out.write(frame)
                    out.flush()
                }
            } catch (_: Exception) {
                sseClients.remove(out)
            }
        }
    }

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
        for (out in sseClients) {
            try { out.close() } catch (_: Exception) {}
        }
        sseClients.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    fun getPairingUrl(): String = "http://${getLanIp()}:$port/?pin=${pinGuard.getPin()}"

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
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        var keepOpenSse = false
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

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
                val st = when (status) {
                    200 -> "OK"
                    400 -> "Bad Request"
                    403 -> "Forbidden"
                    404 -> "Not Found"
                    429 -> "Too Many Requests"
                    else -> "Error"
                }
                send(status, st, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
            }

            if (path == "/" && method == "GET") {
                val html = context.assets.open("tv-remote.html").use { it.readBytes() }
                send(200, "OK", "text/html; charset=utf-8", html)
                return
            }

            if (path.startsWith("/api/")) {
                val suppliedPin = headers["x-snow-pin"] ?: query["pin"] ?: ""
                when (pinGuard.check(remoteIp, suppliedPin)) {
                    PinGuard.CheckResult.RATE_LIMITED -> {
                        sendJson(429, JSONObject().put("error", "Too many wrong PIN attempts. Try again in 60s."))
                        return
                    }
                    PinGuard.CheckResult.INVALID -> {
                        sendJson(403, JSONObject().put("error", "Valid 4-digit TV pairing PIN required."))
                        return
                    }
                    PinGuard.CheckResult.OK -> {}
                }
            }

            when {
                path == "/api/events" && method == "GET" -> {
                    keepOpenSse = true
                    socket.soTimeout = 0
                    val head = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: keep-alive\r\n\r\n"
                    synchronized(output) {
                        // Added first, so a change during these lines is sent after them instead of being missed
                        sseClients.add(output)
                        output.write(head.toByteArray(Charsets.US_ASCII))
                        output.write("event: state\ndata: ${callbacks.getPublicState()}\n\n".toByteArray(Charsets.UTF_8))
                        output.write("event: camera\ndata: ${callbacks.getCameraStatus()}\n\n".toByteArray(Charsets.UTF_8))
                        output.write("event: make\ndata: ${callbacks.getMakeStatus()}\n\n".toByteArray(Charsets.UTF_8))
                        output.write("event: twin\ndata: ${buildTwinStatusJson()}\n\n".toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                    // Keep thread alive with periodic SSE keepalive comments until disconnect
                    while (running && !socket.isClosed) {
                        try {
                            Thread.sleep(20_000L)
                            synchronized(output) {
                                output.write(": keepalive\n\n".toByteArray(Charsets.US_ASCII))
                                output.flush()
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                    sseClients.remove(output)
                }
                path == "/api/state" && method == "GET" -> sendJson(200, callbacks.getPublicState())
                path == "/api/state" && method == "POST" -> {
                    val patch = JSONObject(String(bodyBytes, Charsets.UTF_8))
                    callbacks.updateState(patch)
                    sendJson(200, callbacks.getPublicState())
                }
                path == "/api/gust" && method == "POST" -> {
                    callbacks.triggerGust()
                    sendJson(200, JSONObject().put("ok", true))
                }
                path == "/api/camera/status" && method == "GET" -> sendJson(200, callbacks.getCameraStatus())
                path == "/api/camera/connect" && method == "POST" -> {
                    val body = JSONObject(String(bodyBytes, Charsets.UTF_8))
                    try {
                        sendJson(200, callbacks.connectCamera(cameraFrom(body, vault.loadCamera())))
                    } catch (e: CameraConfig.Problem) {
                        sendJson(400, JSONObject().put("error", e.message))
                    }
                }
                path == "/api/camera/disconnect" && method == "POST" -> sendJson(200, callbacks.disconnectCamera())
                path == "/api/photo" && method == "POST" -> {
                    // An empty request brings back the photo from last time
                    if (bodyBytes.isEmpty() && !SceneFiles.photo(context.filesDir).exists()) {
                        return sendJson(400, JSONObject().put("error", "Choose a photo first."))
                    }
                    if (bodyBytes.isNotEmpty() && (bodyBytes.size < contentLen || !isWidePicture(bodyBytes))) {
                        return sendJson(400, JSONObject().put("error", "The TV couldn't open that photo. Try another one."))
                    }
                    if (!callbacks.showPhoto(bodyBytes.takeIf { it.isNotEmpty() })) {
                        return sendJson(409, JSONObject().put("error", "A snowy picture is being made. Give it a minute."))
                    }
                    sendJson(200, callbacks.getPublicState())
                }
                path == "/api/snapshot.jpg" && method == "GET" -> {
                    val jpg = callbacks.captureSnapshotJpeg()
                    if (jpg != null) send(200, "OK", "image/jpeg", jpg)
                    else sendJson(500, JSONObject().put("error", "No frame available yet."))
                }
                path == "/api/make" && method == "GET" -> sendJson(200, callbacks.getMakeStatus())
                path == "/api/make" && method == "POST" -> {
                    val body = if (bodyBytes.isNotEmpty()) JSONObject(String(bodyBytes, Charsets.UTF_8)) else JSONObject()
                    val rawKey = body.optString("apiKey", "").trim()
                    val key = if (rawKey.isNotEmpty()) {
                        val provider = SecretUtils.detectProvider(rawKey)
                            ?: return sendJson(400, JSONObject().put("error", "That doesn't look like a Gemini or OpenAI key. Check that you copied all of it."))
                        provider to rawKey
                    } else {
                        vault.resolveApiKey() ?: return sendJson(400, JSONObject().put("error", "Paste a Gemini or OpenAI key first."))
                    }
                    if (!callbacks.makeItSnow(key, rawKey.isEmpty() || body.optBoolean("keepKey", true))) {
                        return sendJson(409, JSONObject().put("error", "A picture is already being made. Give it a minute."))
                    }
                    sendJson(200, callbacks.getMakeStatus())
                }
                path == "/api/twin/status" && method == "GET" -> sendJson(200, buildTwinStatusJson())
                path == "/api/twin/snow" && method == "GET" -> {
                    val reqSlot = if (query["slot"] == "night") "night" else "day"
                    val f = File(sceneDir(), if (reqSlot == "night") "snow-twin-night.img" else "snow-twin.img")
                    if (query["demo"] == "1") {
                        val bytes = context.assets.open(if (reqSlot == "night") "demo-snow-night.jpg" else "demo-snow.jpg").use { it.readBytes() }
                        send(200, "OK", "image/jpeg", bytes)
                    } else if (f.exists()) {
                        val bytes = f.readBytes()
                        send(200, "OK", sniffImageMime(bytes), bytes)
                    } else {
                        sendJson(404, JSONObject().put("error", "No custom $reqSlot Snow Twin yet."))
                    }
                }
                path == "/api/twin/base" && method == "GET" -> {
                    val reqSlot = if (query["slot"] == "night") "night" else "day"
                    val f = File(sceneDir(), if (reqSlot == "night") "base-snapshot-night.img" else "base-snapshot.img")
                    if (f.exists()) {
                        val bytes = f.readBytes()
                        send(200, "OK", sniffImageMime(bytes), bytes)
                    } else {
                        sendJson(404, JSONObject().put("error", "No saved base snapshot for $reqSlot."))
                    }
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
                    val slot = AutoCapturePolicy.resolveSlot(body.optString("slot", "auto"), callbacks.getAmbientLuma())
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
                        timeOfDay = slot,
                        apiKey = resolved.second,
                        preferredProvider = resolved.first,
                    )
                    if (slot == "night") {
                        File(sceneDir(), "base-snapshot-night.img").writeBytes(snap)
                        File(sceneDir(), "snow-twin-night.img").writeBytes(result.bytes)
                    } else {
                        File(sceneDir(), "base-snapshot.img").writeBytes(snap)
                        File(sceneDir(), "snow-twin.img").writeBytes(result.bytes)
                    }
                    callbacks.onTwinUpdated(slot)
                    broadcastEvent("twin", buildTwinStatusJson())
                    sendJson(
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("slot", slot)
                            .put("provider", result.provider)
                            .put("model", result.model)
                            .put("savedToVault", rawKey.isNotEmpty() && saveKey)
                            .put("twinStatus", buildTwinStatusJson()),
                    )
                }
                path == "/api/twin/upload" && method == "POST" -> {
                    val body = JSONObject(String(bodyBytes, Charsets.UTF_8))
                    val slot = AutoCapturePolicy.resolveSlot(body.optString("slot", "auto"), callbacks.getAmbientLuma())
                    val dataUrl = body.optString("snowDataUrl", "")
                    val comma = dataUrl.indexOf(',')
                    val b64 = if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl
                    val snowBytes = Base64.decode(b64, Base64.DEFAULT)
                    if (snowBytes.isEmpty()) {
                        sendJson(400, JSONObject().put("error", "Invalid image data."))
                        return
                    }
                    if (slot == "night") {
                        callbacks.captureSnapshotJpeg()?.let {
                            File(sceneDir(), "base-snapshot-night.img").writeBytes(it)
                        }
                        File(sceneDir(), "snow-twin-night.img").writeBytes(snowBytes)
                    } else {
                        callbacks.captureSnapshotJpeg()?.let {
                            File(sceneDir(), "base-snapshot.img").writeBytes(it)
                        }
                        File(sceneDir(), "snow-twin.img").writeBytes(snowBytes)
                    }
                    callbacks.onTwinUpdated(slot)
                    broadcastEvent("twin", buildTwinStatusJson())
                    sendJson(200, JSONObject().put("ok", true).put("slot", slot).put("twinStatus", buildTwinStatusJson()))
                }
                path == "/api/twin" && method == "DELETE" -> {
                    val slotParam = query["slot"] ?: "all"
                    if (slotParam == "day" || slotParam == "all") {
                        File(sceneDir(), "snow-twin.img").delete()
                        File(sceneDir(), "base-snapshot.img").delete()
                    }
                    if (slotParam == "night" || slotParam == "all") {
                        File(sceneDir(), "snow-twin-night.img").delete()
                        File(sceneDir(), "base-snapshot-night.img").delete()
                    }
                    callbacks.onTwinUpdated(slotParam)
                    broadcastEvent("twin", buildTwinStatusJson())
                    sendJson(200, JSONObject().put("ok", true).put("twinStatus", buildTwinStatusJson()))
                }
                path == "/api/depth" && method == "GET" -> {
                    val f = File(sceneDir(), "depth-map.img")
                    if (f.exists()) {
                        val bytes = f.readBytes()
                        send(200, "OK", sniffImageMime(bytes), bytes)
                    } else {
                        sendJson(404, JSONObject().put("error", "No 3D depth map generated yet."))
                    }
                }
                path == "/api/depth/generate" && method == "POST" -> {
                    val body = if (bodyBytes.isNotEmpty()) JSONObject(String(bodyBytes, Charsets.UTF_8)) else JSONObject()
                    val rawKey = body.optString("apiKey", "").trim()
                    val saveKey = body.optBoolean("saveKey", false)

                    val resolved: Pair<String, String> = if (rawKey.isNotEmpty()) {
                        val prov = SecretUtils.detectProvider(rawKey) ?: "gemini"
                        if (saveKey) vault.saveApiKey(prov, rawKey)
                        prov to rawKey
                    } else {
                        vault.resolveApiKey()
                            ?: return sendJson(400, JSONObject().put("error", "Paste a Gemini (AIza...) or OpenAI (sk-...) key above first (or save one)."))
                    }

                    // In near-total darkness (< 0.12), fall back to an existing Snow Twin; Starlight night cams keep the live frame (dark sky, no AI clouds)
                    val srcBytes: ByteArray = if (callbacks.getAmbientLuma() < 0.12f) {
                        val dayFile = File(sceneDir(), "snow-twin.img")
                        val nightFile = File(sceneDir(), "snow-twin-night.img")
                        when {
                            dayFile.exists() -> dayFile.readBytes()
                            nightFile.exists() -> nightFile.readBytes()
                            else -> callbacks.captureSnapshotJpeg()
                                ?: return sendJson(500, JSONObject().put("error", "Could not capture TV frame."))
                        }
                    } else {
                        callbacks.captureSnapshotJpeg()
                            ?: return sendJson(500, JSONObject().put("error", "Could not capture TV frame."))
                    }

                    val result = AiSnowClient.generateDepthMap(
                        imageBytes = srcBytes,
                        mimeType = sniffImageMime(srcBytes),
                        apiKey = resolved.second,
                        preferredProvider = resolved.first,
                    )
                    File(sceneDir(), "depth-map.img").writeBytes(result.bytes)
                    callbacks.updateState(JSONObject().put("depthOcclusion", true))
                    callbacks.onDepthUpdated()
                    val twinStatus = buildTwinStatusJson()
                    broadcastEvent("twin", twinStatus)
                    sendJson(
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("provider", result.provider)
                            .put("model", result.model)
                            .put("savedToVault", rawKey.isNotEmpty() && saveKey)
                            .put("twinStatus", twinStatus),
                    )
                }
                path == "/api/depth" && method == "DELETE" -> {
                    File(sceneDir(), "depth-map.img").delete()
                    callbacks.onDepthUpdated()
                    val twinStatus = buildTwinStatusJson()
                    broadcastEvent("twin", twinStatus)
                    sendJson(200, JSONObject().put("ok", true).put("twinStatus", twinStatus))
                }
                else -> sendJson(404, JSONObject().put("error", "Not found"))
            }
        } catch (e: Exception) {
            try {
                val msg = JSONObject().put("error", SecretUtils.scrubSecrets(e.message ?: "Server error")).toString().toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 500 Error\r\nContent-Type: application/json\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(head.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().write(msg)
                socket.getOutputStream().flush()
            } catch (_: Exception) {}
        } finally {
            if (!keepOpenSse) {
                try { socket.close() } catch (_: Exception) {}
            } else {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    /** The phone crops photos to the window's shape before sending them. */
    private fun isWidePicture(bytes: ByteArray): Boolean {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return o.outMimeType == "image/jpeg" && o.outHeight > 0 && kotlin.math.abs(o.outWidth.toFloat() / o.outHeight - 16f / 9f) < 0.05f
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

    companion object {
        /**
         * Turns what the phone sent into a camera that can be opened, or throws [CameraConfig.Problem]. It asks the
         * camera first when only the address is known, so a typing mistake never replaces a camera that works.
         */
        fun cameraFrom(body: JSONObject, saved: CameraConfig?, finder: CameraFinder = CameraFinder()): CameraConfig {
            val low = body.optBoolean("lowQuality", false)
            val fallback = body.optBoolean("autoFallback", true)
            if (body.optBoolean("reconnect", false)) {
                val camera = saved ?: throw CameraConfig.Problem("No camera is saved on this TV yet.")
                return camera.copy(
                    lowQuality = if (body.has("lowQuality")) low else camera.lowQuality,
                    autoFallback = if (body.has("autoFallback")) fallback else camera.autoFallback,
                )
            }
            val typed = CameraConfig.parse(body.optString("address"))
            val username = typed.username ?: body.optString("username").trim()
            val sameCamera = saved?.takeIf { it.host.equals(typed.host, ignoreCase = true) && (typed.port == null || it.port == typed.port) }
            val config = CameraConfig(
                host = typed.host,
                port = typed.port ?: sameCamera?.port ?: CameraConfig.DEFAULT_PORT,
                username = username,
                // The page never sees the saved password, so an empty box means "keep it"
                password = typed.password.orEmpty().ifEmpty { body.optString("password") }.ifEmpty {
                    sameCamera?.takeIf { it.username == username }?.password.orEmpty()
                },
                path = typed.path ?: CameraConfig.DEFAULT_PATH,
                lowQuality = low,
                autoFallback = fallback,
            )
            CameraConfig.validate(config)?.let { throw CameraConfig.Problem(it) }
            return if (typed.path != null) config else finder.find(config, typed.port ?: sameCamera?.port, sameCamera?.path)
        }
    }
}
