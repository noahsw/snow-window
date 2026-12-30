package com.snowwindow.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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

/**
 * The fullscreen snowy window: picture, on-screen messages, remote control keys and the phone page's server.
 * Everyday controls sit in the quick bar; anything technical is behind its Advanced button.
 */
class MainActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var vault: LocalVault
    private lateinit var pinGuard: PinGuard
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: SnowRenderer
    private lateinit var rtspPlayer: CameraPlayer
    private lateinit var audioSynth: WinterAudioSynth
    private lateinit var webServer: TvWebServer

    private lateinit var qrCard: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var qrUrlText: TextView
    private lateinit var qrPinHint: TextView
    private lateinit var hudBar: LinearLayout
    private lateinit var toastPill: TextView

    private val autoCaptureExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val makeExecutor = Executors.newSingleThreadExecutor()
    private lateinit var snowMaker: SnowMaker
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

        rtspPlayer = CameraPlayer(this) { statusJson ->
            if (::webServer.isInitialized) webServer.broadcastEvent("camera", withSaved(statusJson))
            onCameraStatus(statusJson.optString("status"))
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
                // Clear of the quick bar along the bottom
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                setMargins(0, 0, dp(32), 0)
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
                    val finished = next.setupDone && !state.setupDone
                    applyState(
                        if (finished) next.finishSetup() else next,
                        announce = !finished && patch.has("preset") && patch.optString("preset") != "custom",
                    )
                    return state
                }
                override fun triggerGust() {
                    val dir = if (state.wind >= 0f) 1f else -1f
                    renderer.triggerGust(0.95f, dir)
                    showToast("Wind gust")
                }
                override fun getCameraStatus(): JSONObject = withSaved(rtspPlayer.getStatusJson())
                override fun connectCamera(config: CameraConfig): JSONObject {
                    uiHandler.post { announceCamera = true }
                    val previous = vault.loadCamera()?.viewId()
                    if (!previous.isNullOrEmpty() && previous != config.viewId()) renderer.clearSavedViews()
                    vault.saveCamera(config)
                    rtspPlayer.connect(config)
                    applyState(state.copy(source = "camera"), announce = false)
                    return getCameraStatus()
                }
                override fun disconnectCamera(): JSONObject {
                    rtspPlayer.disconnect()
                    applyState(state.copy(source = "demo"), announce = false)
                    showToast("Showing the demo yard")
                    return getCameraStatus()
                }
                override fun showPhoto(jpeg: ByteArray?): Boolean {
                    if (snowMaker.busy.get()) return false
                    if (jpeg != null) SceneFiles.replacePhoto(filesDir, jpeg)
                    rtspPlayer.disconnect()
                    photoSinceMs = SystemClock.elapsedRealtime()
                    renderer.requestTwinReload()
                    applyState(state.copy(source = "photo"), announce = false)
                    webServer.broadcastEvent("twin", webServer.buildTwinStatusJson())
                    webServer.broadcastEvent("camera", getCameraStatus())
                    showToast("Showing your photo")
                    return true
                }
                override fun captureSnapshotJpeg(): ByteArray? = captureView()
                override fun getAmbientLuma(): Float = renderer.latestAmbientLuma
                override fun getRenderStatus(): JSONObject = JSONObject()
                    .put("rendererHasTwin", renderer.hasLoadedTwin)
                    .put("rendererHasNightTwin", renderer.hasLoadedNightTwin)
                    .put("rendererHasDepth", renderer.hasLoadedDepth)
                    .put("nightBlend", renderer.currentNightBlend.toDouble())
                    .put("fps", renderer.measuredFps.toDouble())
                override fun onTwinUpdated(slot: String) {
                    renderer.requestTwinReload()
                    if (slot != "all") applyState(state.copy(engineMode = "twin", nightMode = "auto"), announce = false)
                }
                override fun onDepthUpdated() = renderer.requestTwinReload()
                override fun getPublicState(): JSONObject = publicStateJson()
                override fun getMakeStatus(): JSONObject = snowMaker.status
                override fun makeItSnow(key: Pair<String, String>, keepKey: Boolean): Boolean {
                    if (!snowMaker.begin()) return false
                    makeExecutor.execute { snowMaker.run(key, keepKey) }
                    return true
                }
            },
        )
        snowMaker = SnowMaker(snowWork)
        webServer.start()
        refreshQrUi(pairingPin)
        // Once set up, the window opens on the yard and nothing else
        if (!state.setupDone) showQr(autoHideMs = 0L)

        // Someone who chose the demo yard keeps it, even with a camera saved
        if (state.source == "photo" && !SceneFiles.photo(filesDir).exists()) applyState(state.copy(source = "demo"), announce = false)
        photoSinceMs = SystemClock.elapsedRealtime()
        if (state.source == "camera") {
            vault.loadCamera()?.takeIf { it.host.isNotBlank() }?.let { rtspPlayer.connect(it) }
        }

        autoCaptureExecutor.scheduleWithFixedDelay({ checkAutoCapture() }, 60L, 60L, TimeUnit.SECONDS)
    }

    @Volatile private var photoSinceMs = 0L
    private var announceCamera = false
    private var cameraTrouble = false
    private val cameraTroubleTask = Runnable { showToast(rtspPlayer.getStatusJson().optString("message"), 8_000L) }

    /** Speaks up when a camera someone just added connects, or when the picture has been gone for a while. */
    private fun onCameraStatus(status: String) {
        if (status == "live" || status == "disconnected") {
            uiHandler.removeCallbacks(cameraTroubleTask)
            cameraTrouble = false
            if (status == "live" && announceCamera) showToast("Your camera is connected")
            if (status == "live") announceCamera = false
        } else if (!cameraTrouble) {
            cameraTrouble = true
            uiHandler.postDelayed(cameraTroubleTask, 45_000L)
        }
    }

    private fun publicStateJson(): JSONObject {
        val s = state
        return s.toJson().put("eveningNow", s.eveningJson(System.currentTimeMillis()))
    }

    private val snowWork = object : SnowMaker.Work {
        override fun dir(): File = SceneFiles.dir(filesDir, state.source)
        override fun viewReadyMs(): Long? = when {
            state.source == "photo" -> SystemClock.elapsedRealtime() - photoSinceMs
            state.source == "camera" && rtspPlayer.status == "live" -> SystemClock.elapsedRealtime() - rtspPlayer.liveSinceMs
            else -> null
        }
        override fun captureFrame(): ByteArray? = captureView()
        override fun slotNow(): String = AutoCapturePolicy.resolveSlot("auto", renderer.latestAmbientLuma)
        override fun isVeryDark(): Boolean = renderer.latestAmbientLuma < 0.12f
        override fun makeSnowy(frame: ByteArray, slot: String, key: Pair<String, String>): ByteArray =
            AiSnowClient.generateSnowTwin(frame, timeOfDay = slot, apiKey = key.second, preferredProvider = key.first).bytes
        override fun makeDepth(frame: ByteArray, key: Pair<String, String>): ByteArray =
            AiSnowClient.generateDepthMap(frame, apiKey = key.second, preferredProvider = key.first).bytes
        override fun onProgress(status: JSONObject) = webServer.broadcastEvent("make", status)
        override fun onPicture(slot: String, key: Pair<String, String>, keepKey: Boolean) {
            if (keepKey) vault.saveApiKey(key.first, key.second)
            // Saved camera pictures of the old view would not line up with the new snow
            val camera = state.source == "camera"
            if (camera) renderer.clearSavedViews()
            renderer.requestTwinReload()
            uiHandler.post {
                applyState(
                    (if (camera) state.copy(autoCaptureTwins = keepKey, autoCaptureCount = 0) else state)
                        .copy(engineMode = "twin", nightMode = "auto")
                        .finishSetup(),
                    announce = false,
                )
            }
            webServer.broadcastEvent("twin", webServer.buildTwinStatusJson())
        }
        override fun onFinished() {
            renderer.requestTwinReload()
            webServer.broadcastEvent("twin", webServer.buildTwinStatusJson())
        }
    }

    /** The photo itself has more detail than the copy the renderer works with. */
    private fun captureView(): ByteArray? =
        if (state.source == "photo") SceneFiles.photo(filesDir).takeIf { it.exists() }?.readBytes()
        else renderer.captureSnapshotJpeg(glView)

    private fun withSaved(camera: JSONObject): JSONObject = camera
        .put("hasSavedCamera", vault.loadCamera() != null)
        .put("hasSavedPhoto", SceneFiles.photo(filesDir).exists())
        .put("showingSavedView", renderer.showingSavedView)
        .put("savedViewCount", renderer.savedViewCount())

    private fun checkAutoCapture() {
        val st = state
        val resolvedKey = vault.resolveApiKey()
        val hasDay = File(filesDir, "snow-twin.img").exists()
        val hasNight = File(filesDir, "snow-twin-night.img").exists()
        val decision = AutoCapturePolicy.evaluate(
            enabled = st.autoCaptureTwins,
            cameraLive = st.source == "camera" && rtspPlayer.status == "live",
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
        if (resolvedKey == null || !snowMaker.busy.compareAndSet(false, true)) return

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
            webServer.broadcastEvent("twin", webServer.buildTwinStatusJson())
        } catch (_: Exception) {
            // Stay silent; cooldown prevents repeated retries/billing
        } finally {
            snowMaker.busy.set(false)
        }
    }

    private fun refreshQrUi(pin: String) {
        val pairUrl = webServer.getPairingUrl()
        qrImage.setImageBitmap(QrMatrix.toBitmap(pairUrl, dp(164), 3))
        qrUrlText.text = pairUrl.substringBefore("?")
        qrPinHint.text = "PIN $pin"
    }

    private fun rotatePin() {
        val newPin = vault.rotatePairingPin()
        webServer.updatePin(newPin)
        refreshQrUi(newPin)
        showQr(autoHideMs = 30_000L)
        showToast("New PIN: $newPin. Phones need to scan again.")
    }

    private fun applyState(next: SnowState, announce: Boolean) {
        if (next.setupDone && !state.setupDone) uiHandler.post(hideQrTask)
        val viewChanged = next.source != state.source
        state = next
        vault.saveState(next)
        renderer.updateState(next)
        audioSynth.update(next.audioEnabled, next.wind, next.windVolume, next.fireplaceVolume, renderer.currentGust())
        if (::webServer.isInitialized) {
            webServer.broadcastEvent("state", publicStateJson())
            // Each view has its own snowy pictures
            if (viewChanged) webServer.broadcastEvent("twin", webServer.buildTwinStatusJson())
        }
        if (announce) {
            val label = SnowPresets.byId(next.preset)?.label ?: next.preset
            showToast(if (next.evening && next.setupDone) "$label for now" else label)
        }
    }

    private fun cyclePreset(delta: Int) {
        val list = SnowPresets.ALL
        val idx = list.indexOfFirst { it.id == state.preset }.let { if (it < 0) 1 else it }
        val nextPreset = list[(idx + delta + list.size) % list.size]
        pickScene(nextPreset)
    }

    private fun pickScene(preset: SnowPreset) =
        applyState(preset.apply(state).pickedByHand(System.currentTimeMillis()), announce = true)

    private fun resumeEvening() {
        applyState(state.copy(evening = true, eveningPausedUntil = 0L), announce = false)
        showToast("The evening is running itself")
    }

    private fun cycleNightMode() {
        val nextMode = when (state.nightMode) {
            "auto" -> "day"
            "day" -> "night"
            else -> "auto"
        }
        applyState(state.copy(nightMode = nextMode), announce = false)
        showToast(when (nextMode) { "day" -> "Always daytime"; "night" -> "Always night"; else -> "Follows the real light" })
    }

    private fun showHud() {
        uiHandler.removeCallbacks(hideHudTask)
        if (hudBar.visibility != View.VISIBLE) {
            hudBar.visibility = View.VISIBLE
            hudBar.getChildAt(0).requestFocus()
        }
        hudBar.animate().alpha(1f).setDuration(180).start()
        uiHandler.postDelayed(hideHudTask, 8_000L)
    }

    private fun showQr(autoHideMs: Long = 18_000L) {
        uiHandler.removeCallbacks(hideQrTask)
        // The TV may have joined the network, or changed address, since the app opened
        refreshQrUi(pinGuard.getPin())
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

    private fun showToast(text: String, ms: Long = 2_400L) {
        uiHandler.post {
            uiHandler.removeCallbacks(hideToastTask)
            toastPill.text = text
            toastPill.visibility = View.VISIBLE
            toastPill.animate().alpha(1f).setDuration(160).start()
            uiHandler.postDelayed(hideToastTask, ms)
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
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (hudBar.visibility == View.VISIBLE) {
                    uiHandler.removeCallbacks(hideHudTask)
                    hudBar.visibility = View.GONE
                } else {
                    toggleQr()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                val nextBuildup = !state.autoBuildup
                applyState(
                    state.copy(
                        autoBuildup = nextBuildup,
                        autoBuildupStartedAt = if (nextBuildup) System.currentTimeMillis() else 0L,
                    ).pickedByHand(System.currentTimeMillis()),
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
        makeExecutor.shutdownNow()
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
            text = "PIN $pin"
            setTextColor(Color.parseColor("#E2A45B"))
            textSize = 10f
            setPadding(0, dp(4), 0, 0)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = pillBg(Color.parseColor("#D90D1117"), Color.parseColor("#2EFFFFFF"), dp(16))
            // Only showQr brings it up, so a TV that is already set up opens on nothing but the yard
            visibility = View.GONE
            alpha = 0f
            addView(
                TextView(context).apply {
                    text = "Scan with your phone"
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

        fun addBtn(label: String, accent: Boolean = false, onClick: () -> Unit): View {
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
            return tv
        }

        addBtn("Evening", accent = true) { resumeEvening() }
        val scenes = SnowPresets.ALL.map { p -> addBtn(p.shortLabel) { pickScene(p) } }
        addBtn("Gust") { renderer.triggerGust(0.95f, if (state.wind >= 0f) 1f else -1f) }
        addBtn("Sound") {
            applyState(state.copy(audioEnabled = !state.audioEnabled), announce = false)
            showToast(if (state.audioEnabled) "Sound on" else "Sound off")
        }
        addBtn("Phone") { toggleQr() }

        val advanced = mutableListOf<View>()
        addBtn("Advanced") {
            val show = advanced.first().visibility != View.VISIBLE
            advanced.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
            // One screen width does not fit both
            scenes.forEach { it.visibility = if (show) View.GONE else View.VISIBLE }
        }
        advanced += addBtn("Day/Night") { cycleNightMode() }
        advanced += addBtn("Before/After") { applyState(state.copy(splitCompare = !state.splitCompare), announce = false) }
        advanced += addBtn("New PIN") { rotatePin() }
        advanced.forEach { it.visibility = View.GONE }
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
