package com.snowwindow.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone fullscreen Sony Android TV / Google TV activity (v1.2).
 * Features persistent state, Day/Night Twins, auto-slot & budget-capped auto-capture,
 * live SSE phone sync, PIN rotation, and Sony remote D-pad controls.
 */
class MainActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var vault: LocalVault
    private lateinit var pinGuard: PinGuard
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: SnowRenderer
    private lateinit var rtspPlayer: TapoRtspPlayer
    private lateinit var audioSynth: WinterAudioSynth
    private lateinit var webServer: TvWebServer

    private lateinit var qrCard: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var qrUrlText: TextView
    private lateinit var qrPinHint: TextView
    private lateinit var hudBar: LinearLayout
    private lateinit var toastPill: TextView

    private val autoCaptureExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val autoCaptureInFlight = AtomicBoolean(false)
    @Volatile private var autoCaptureStability = AutoCapturePolicy.StabilityState()

    @Volatile private var state = SnowState()
    private var lastBackMs = 0L
    private val hideHudTask = Runnable { hudBar.animate().alpha(0f).setDuration(260).withEndAction { hudBar.visibility = View.GONE }.start() }
    private val hideQrTask = Runnable { qrCard.animate().alpha(0f).setDuration(400).withEndAction { qrCard.visibility = View.GONE }.start() }
    private val hideToastTask = Runnable { toastPill.animate().alpha(0f).setDuration(300).withEndAction { toastPill.visibility = View.GONE }.start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        vault = LocalVault(filesDir)
        state = vault.loadState()
        val pairingPin = vault.getOrCreatePairingPin()
        pinGuard = PinGuard(pairingPin)
        audioSynth = WinterAudioSynth()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0D1117")) }

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            holder.setFixedSize(1920, 1080)
            preserveEGLContextOnPause = true
        }

        rtspPlayer = TapoRtspPlayer(this) { statusJson ->
            if (::webServer.isInitialized) webServer.broadcastEvent("camera", withSavedViews(statusJson))
            val stStr = statusJson.optString("status")
            if (stStr == "live") {
                val fb = statusJson.optBoolean("fallbackActive", false)
                showToast(if (fb) "Tapo C120 live (stream2)" else "Tapo C120 live")
            }
        }

        renderer = SnowRenderer(
            context = this,
            onSurfaceReady = { surface -> rtspPlayer.setSurface(surface) },
            onAmbientUpdate = { wind, gust ->
                val s = state
                audioSynth.update(s.audioEnabled, wind, s.windVolume, s.fireplaceVolume, gust)
            },
            onAlignmentChange = { res, consecutiveNudged ->
                if (::webServer.isInitialized) {
                    webServer.broadcastEvent(
                        "alignment",
                        JSONObject()
                            .put("status", res.status)
                            .put("score", res.score.toDouble())
                            .put("dxPx", res.dxPx.toDouble())
                            .put("dyPx", res.dyPx.toDouble()),
                    )
                }
            },
            onVideoSizeRef = rtspPlayer,
        )
        renderer.updateState(state)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        root.addView(glView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        qrCard = buildQrCard(pairingPin)
        root.addView(
            qrCard,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(0, 0, dp(32), dp(32))
            },
        )

        hudBar = buildHudBar()
        root.addView(
            hudBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(36))
            },
        )

        toastPill = TextView(this).apply {
            setTextColor(Color.parseColor("#F3F6FA"))
            textSize = 14f
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = pillBg(Color.parseColor("#CC0D1117"), Color.parseColor("#33FFFFFF"), dp(99))
            visibility = View.GONE
            alpha = 0f
        }
        root.addView(
            toastPill,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(28), 0, 0)
            },
        )

        setContentView(root)

        webServer = TvWebServer(
            context = this,
            vault = vault,
            pinGuard = pinGuard,
            callbacks = object : TvWebServer.Callbacks {
                override fun getState(): SnowState = state
                override fun updateState(patch: JSONObject): SnowState {
                    val next = state.applyJsonPatch(patch)
                    applyState(next, announce = patch.has("preset") && patch.optString("preset") != "custom")
                    return next
                }
                override fun triggerGust() {
                    val dir = if (state.wind >= 0f) 1f else -1f
                    renderer.triggerGust(0.95f, dir)
                    showToast("Wind gust")
                }
                override fun getCameraStatus(): JSONObject = withSavedViews(rtspPlayer.getStatusJson())
                override fun connectTapo(config: TapoConfig): JSONObject {
                    val previousHost = rtspPlayer.getStatusJson().optString("host")
                    if (previousHost.isNotEmpty() && previousHost != config.host) renderer.clearSavedViews()
                    rtspPlayer.connect(config)
                    applyState(state.copy(source = "tapo"), announce = false)
                    showToast("Connecting to Tapo C120…")
                    return rtspPlayer.getStatusJson()
                }
                override fun disconnectTapo(): JSONObject {
                    rtspPlayer.disconnect()
                    applyState(state.copy(source = "demo"), announce = false)
                    showToast("Switched to Demo Backyard")
                    return rtspPlayer.getStatusJson()
                }
                override fun captureSnapshotJpeg(): ByteArray? = renderer.captureSnapshotJpeg(glView)
                override fun getAmbientLuma(): Float = renderer.latestAmbientLuma
                override fun getRenderStatus(): JSONObject = JSONObject()
                    .put("rendererHasTwin", renderer.hasLoadedTwin)
                    .put("rendererHasNightTwin", renderer.hasLoadedNightTwin)
                    .put("rendererHasDepth", renderer.hasLoadedDepth)
                    .put("nightBlend", renderer.currentNightBlend.toDouble())
                    .put("fps", renderer.measuredFps.toDouble())
                override fun onTwinUpdated(slot: String) {
                    renderer.requestTwinReload()
                    when (slot) {
                        "all" -> showToast("Snow Twins cleared")
                        "night" -> {
                            applyState(state.copy(engineMode = "twin", nightMode = "auto"), announce = false)
                            showToast("Night Snow Twin updated!")
                        }
                        else -> {
                            applyState(state.copy(engineMode = "twin", nightMode = "auto"), announce = false)
                            showToast("Day Snow Twin updated!")
                        }
                    }
                }
                override fun onDepthUpdated() {
                    renderer.requestTwinReload()
                    showToast(if (File(filesDir, "depth-map.img").exists()) "3D Depth Map updated!" else "3D Depth Map cleared")
                }
            },
        )
        webServer.start()
        refreshQrUi(pairingPin)
        showQr(autoHideMs = 25_000L)

        vault.loadTapoConfig()?.takeIf { it.host.isNotBlank() }?.let { saved ->
            rtspPlayer.connect(saved)
            applyState(state.copy(source = "tapo"), announce = false)
        }

        autoCaptureExecutor.scheduleWithFixedDelay({ checkAutoCapture() }, 60L, 60L, TimeUnit.SECONDS)
    }

    private fun withSavedViews(camera: JSONObject): JSONObject = camera
        .put("showingSavedView", renderer.showingSavedView)
        .put("savedViewCount", renderer.savedViewCount())

    private fun checkAutoCapture() {
        val st = state
        val resolvedKey = vault.resolveApiKey()
        val hasDay = File(filesDir, "snow-twin.img").exists()
        val hasNight = File(filesDir, "snow-twin-night.img").exists()
        val decision = AutoCapturePolicy.evaluate(
            enabled = st.autoCaptureTwins,
            isLiveTapo = st.source == "tapo" && rtspPlayer.status == "live",
            hasApiKey = resolvedKey != null,
            hasDayTwin = hasDay,
            hasNightTwin = hasNight,
            autoCaptureCount = st.autoCaptureCount,
            ambientLuma = renderer.latestAmbientLuma,
            nowMs = System.currentTimeMillis(),
            prev = autoCaptureStability,
        )
        autoCaptureStability = decision.nextState
        val targetSlot = decision.targetSlot ?: return
        if (resolvedKey == null || !autoCaptureInFlight.compareAndSet(false, true)) return

        try {
            val snap = renderer.captureSnapshotJpeg(glView) ?: return
            val result = AiSnowClient.generateSnowTwin(
                imageBytes = snap,
                mimeType = "image/jpeg",
                intensity = "cozy",
                timeOfDay = targetSlot,
                apiKey = resolvedKey.second,
                preferredProvider = resolvedKey.first,
            )
            if (targetSlot == "night") {
                File(filesDir, "base-snapshot-night.img").writeBytes(snap)
                File(filesDir, "snow-twin-night.img").writeBytes(result.bytes)
            } else {
                File(filesDir, "base-snapshot.img").writeBytes(snap)
                File(filesDir, "snow-twin.img").writeBytes(result.bytes)
            }
            val nextCount = state.autoCaptureCount + 1
            applyState(state.copy(autoCaptureCount = nextCount, engineMode = "twin", nightMode = "auto"), announce = false)
            renderer.requestTwinReload()
            if (::webServer.isInitialized) {
                val depthFile = File(filesDir, "depth-map.img")
                webServer.broadcastEvent(
                    "twin",
                    JSONObject()
                        .put("hasDayTwin", File(filesDir, "snow-twin.img").exists())
                        .put("hasNightTwin", File(filesDir, "snow-twin-night.img").exists())
                        .put("hasDepthMap", depthFile.exists())
                        .put("dayUpdatedAt", File(filesDir, "snow-twin.img").lastModified())
                        .put("nightUpdatedAt", File(filesDir, "snow-twin-night.img").lastModified())
                        .put("depthUpdatedAt", if (depthFile.exists()) depthFile.lastModified() else 0L)
                        .put("depthOcclusion", state.depthOcclusion)
                        .put("ambientLuma", renderer.latestAmbientLuma.toDouble())
                        .put("detectedSlot", AutoCapturePolicy.resolveSlot("auto", renderer.latestAmbientLuma))
                        .put("autoCaptureTwins", state.autoCaptureTwins)
                        .put("autoCaptureCount", nextCount)
                        .put("autoCaptureLimit", AutoCapturePolicy.MAX_AUTO_CAPTURES),
                )
            }
            showToast(if (targetSlot == "night") "Auto-captured Night Snow Twin!" else "Auto-captured Day Snow Twin!")
        } catch (_: Exception) {
            // Stay silent; cooldown prevents repeated retries/billing
        } finally {
            autoCaptureInFlight.set(false)
        }
    }

    private fun refreshQrUi(pin: String) {
        val pairUrl = webServer.getPairingUrl()
        qrImage.setImageBitmap(QrMatrix.toBitmap(pairUrl, dp(164), 3))
        qrUrlText.text = pairUrl.substringBefore("?") + "\nPIN: $pin"
        qrPinHint.text = "Down toggles QR • PIN $pin"
    }

    private fun rotatePin() {
        val newPin = vault.rotatePairingPin()
        webServer.updatePin(newPin)
        refreshQrUi(newPin)
        showQr(autoHideMs = 30_000L)
        showToast("New pairing PIN: $newPin")
    }

    private fun applyState(next: SnowState, announce: Boolean) {
        state = next
        vault.saveState(next)
        renderer.updateState(next)
        audioSynth.update(next.audioEnabled, next.wind, next.windVolume, next.fireplaceVolume, renderer.currentGust())
        if (::webServer.isInitialized) webServer.broadcastEvent("state", next.toJson())
        if (announce) {
            val label = SnowPresets.byId(next.preset)?.label ?: next.preset
            showToast(label)
        }
    }

    private fun cyclePreset(delta: Int) {
        val list = SnowPresets.ALL
        val idx = list.indexOfFirst { it.id == state.preset }.let { if (it < 0) 1 else it }
        val nextPreset = list[(idx + delta + list.size) % list.size]
        applyState(nextPreset.apply(state), announce = true)
    }

    private fun cycleNightMode() {
        val nextMode = when (state.nightMode) {
            "auto" -> "day"
            "day" -> "night"
            else -> "auto"
        }
        applyState(state.copy(nightMode = nextMode), announce = false)
        showToast("Lighting: ${nextMode.replaceFirstChar { it.uppercase() }}")
    }

    private fun showHud() {
        uiHandler.removeCallbacks(hideHudTask)
        hudBar.visibility = View.VISIBLE
        hudBar.animate().alpha(1f).setDuration(180).start()
        uiHandler.postDelayed(hideHudTask, 5_000L)
    }

    private fun showQr(autoHideMs: Long = 18_000L) {
        uiHandler.removeCallbacks(hideQrTask)
        qrCard.visibility = View.VISIBLE
        qrCard.animate().alpha(1f).setDuration(220).start()
        if (autoHideMs > 0) uiHandler.postDelayed(hideQrTask, autoHideMs)
    }

    private fun toggleQr() {
        if (qrCard.visibility == View.VISIBLE && qrCard.alpha > 0.5f) {
            uiHandler.removeCallbacks(hideQrTask)
            qrCard.animate().alpha(0f).setDuration(200).withEndAction { qrCard.visibility = View.GONE }.start()
        } else {
            showQr(autoHideMs = 30_000L)
        }
    }

    private fun showToast(text: String) {
        uiHandler.post {
            uiHandler.removeCallbacks(hideToastTask)
            toastPill.text = text
            toastPill.visibility = View.VISIBLE
            toastPill.animate().alpha(1f).setDuration(160).start()
            uiHandler.postDelayed(hideToastTask, 2_400L)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (hudBar.visibility == View.VISIBLE) { showHud(); return super.onKeyDown(keyCode, event) }
                cyclePreset(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (hudBar.visibility == View.VISIBLE) { showHud(); return super.onKeyDown(keyCode, event) }
                cyclePreset(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (hudBar.visibility == View.VISIBLE) { showHud(); return super.onKeyDown(keyCode, event) }
                renderer.triggerGust(0.95f, if (state.wind >= 0f) 1f else -1f)
                showToast("Wind gust")
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU -> { showHud(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { toggleQr(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                val nextBuildup = !state.autoBuildup
                applyState(
                    state.copy(
                        autoBuildup = nextBuildup,
                        autoBuildupStartedAt = if (nextBuildup) System.currentTimeMillis() else 0L,
                    ),
                    announce = false,
                )
                showToast(if (nextBuildup) "Blizzard Buildup started" else "Buildup paused")
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (hudBar.visibility == View.VISIBLE) {
                    uiHandler.removeCallbacks(hideHudTask)
                    hudBar.visibility = View.GONE
                    return true
                }
                if (qrCard.visibility == View.VISIBLE) {
                    uiHandler.removeCallbacks(hideQrTask)
                    qrCard.visibility = View.GONE
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastBackMs < 2000L) return super.onKeyDown(keyCode, event)
                lastBackMs = now
                showToast("Press Back again to exit")
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        glView.onResume()
        if (state.audioEnabled) audioSynth.start()
    }

    override fun onPause() {
        super.onPause()
        glView.onPause()
        audioSynth.stop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        autoCaptureExecutor.shutdownNow()
        webServer.stop()
        audioSynth.stop()
        rtspPlayer.release()
        renderer.release()
        super.onDestroy()
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    private fun buildQrCard(pin: String): LinearLayout {
        qrImage = ImageView(this).apply {
            background = pillBg(Color.parseColor("#F4F7FB"), Color.TRANSPARENT, dp(10))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        qrUrlText = TextView(this).apply {
            setTextColor(Color.parseColor("#A6B4C4"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        qrPinHint = TextView(this).apply {
            text = "Down toggles QR • PIN $pin"
            setTextColor(Color.parseColor("#E2A45B"))
            textSize = 10f
            setPadding(0, dp(4), 0, 0)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = pillBg(Color.parseColor("#D90D1117"), Color.parseColor("#2EFFFFFF"), dp(16))
            addView(
                TextView(context).apply {
                    text = "Phone Setup & Remote"
                    setTextColor(Color.parseColor("#F3F6FA"))
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, 0, 0, dp(8))
                },
            )
            addView(qrImage, LinearLayout.LayoutParams(dp(164), dp(164)))
            addView(
                qrUrlText,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            addView(qrPinHint)
        }
    }

    private fun buildHudBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = pillBg(Color.parseColor("#D90D1117"), Color.parseColor("#2EFFFFFF"), dp(16))
            visibility = View.GONE
            alpha = 0f
        }

        fun addBtn(label: String, accent: Boolean = false, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(if (accent) Color.parseColor("#17120B") else Color.parseColor("#F3F6FA"))
                setTypeface(typeface, if (accent) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(11), dp(8), dp(11), dp(8))
                isFocusable = true
                isFocusableInTouchMode = true
                val idleBg = pillBg(
                    if (accent) Color.parseColor("#E2A45B") else Color.parseColor("#14FFFFFF"),
                    Color.parseColor("#24FFFFFF"),
                    dp(10),
                )
                val focusBg = pillBg(Color.parseColor("#E2A45B"), Color.parseColor("#FFFFFFFF"), dp(10))
                background = idleBg
                setOnFocusChangeListener { _, hasFocus ->
                    background = if (hasFocus) focusBg else idleBg
                    setTextColor(if (hasFocus || accent) Color.parseColor("#17120B") else Color.parseColor("#F3F6FA"))
                    if (hasFocus) showHud()
                }
                setOnClickListener { onClick(); showHud() }
            }
            bar.addView(
                tv,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                },
            )
        }

        SnowPresets.ALL.forEach { p ->
            addBtn(p.shortLabel) { applyState(p.apply(state), announce = true) }
        }
        addBtn("Gust", accent = true) { renderer.triggerGust(0.95f, if (state.wind >= 0f) 1f else -1f) }
        addBtn("Day/Night") { cycleNightMode() }
        addBtn("Split") { applyState(state.copy(splitCompare = !state.splitCompare), announce = false) }
        addBtn("Audio") { applyState(state.copy(audioEnabled = !state.audioEnabled), announce = false); showToast(if (state.audioEnabled) "Audio on" else "Audio muted") }
        addBtn("QR") { toggleQr() }
        addBtn("New PIN") { rotatePin() }
        return bar
    }

    private fun pillBg(fill: Int, stroke: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx.toFloat()
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
