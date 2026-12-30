package com.snowwindow.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import org.json.JSONObject

/**
 * Hardware-accelerated RTSP over TCP player using Media3 ExoPlayer.
 * Falls back to the camera's smaller video when the full one keeps failing, as when two TVs share one camera.
 */
@OptIn(UnstableApi::class)
class CameraPlayer(
    private val context: Context,
    private val onStatusChange: (JSONObject) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var surface: Surface? = null
    @Volatile private var currentConfig: CameraConfig? = null
    @Volatile private var shouldRun = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var fallbackActive = false
    private var reconnectRunnable: Runnable? = null

    @Volatile var status: String = "disconnected"
        private set
    @Volatile var lastError: String = ""
        private set
    /** When the picture last came up, or 0 while there is none. */
    @Volatile var liveSinceMs: Long = 0L
        private set
    @Volatile var videoWidth: Int = 1280
        private set
    @Volatile var videoHeight: Int = 720
        private set

    fun setSurface(newSurface: Surface?) {
        mainHandler.post {
            surface = newSurface
            player?.setVideoSurface(newSurface)
        }
    }

    fun connect(config: CameraConfig) {
        val validationError = CameraConfig.validate(config)
        if (validationError != null) {
            currentConfig = config
            shouldRun = false
            reconnectAttempt = 0
            fallbackActive = false
            status = "error"
            lastError = validationError
            Log.w(TAG, "Camera details rejected: $validationError")
            mainHandler.post {
                disconnectInternal(keepConfig = false)
                status = "error"
                lastError = validationError
                emitStatus()
            }
            return
        }

        currentConfig = config
        shouldRun = true
        reconnectAttempt = 0
        fallbackActive = false
        status = "connecting"
        lastError = ""
        mainHandler.post {
            disconnectInternal(keepConfig = true)
            currentConfig = config
            shouldRun = true
            reconnectAttempt = 0
            fallbackActive = false
            lastError = ""
            startPlayer()
        }
    }

    fun disconnect() {
        mainHandler.post {
            disconnectInternal(keepConfig = false)
            fallbackActive = false
            reconnectAttempt = 0
            lastError = ""
            emitStatus()
        }
    }

    fun release() {
        mainHandler.post {
            disconnectInternal(keepConfig = false)
            surface = null
        }
    }

    fun getStatusJson(): JSONObject {
        val cfg = currentConfig
        return JSONObject().apply {
            put("status", status)
            put("connected", status == "live")
            put("host", cfg?.host ?: "")
            put("port", cfg?.port ?: CameraConfig.DEFAULT_PORT)
            put("username", cfg?.username ?: "")
            put("viewId", cfg?.viewId() ?: "")
            put("lowQuality", cfg?.lowQuality ?: false)
            put("hasLowQuality", cfg?.lowPath != null)
            put("autoFallback", cfg?.autoFallback ?: true)
            put("fallbackActive", fallbackActive)
            put("reconnectAttempt", reconnectAttempt)
            put("redactedUrl", cfg?.redactedUrl(fallbackActive || cfg.lowQuality) ?: "")
            put("videoWidth", videoWidth)
            put("videoHeight", videoHeight)
            put("lastError", SecretUtils.scrubSecrets(lastError))
            put("message", PlainWords.camera(status, SecretUtils.scrubSecrets(lastError)))
        }
    }

    private fun emitStatus() {
        onStatusChange(getStatusJson())
    }

    private fun disconnectInternal(keepConfig: Boolean) {
        if (!keepConfig) shouldRun = false
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        player?.let { p ->
            try {
                p.stop()
                p.release()
            } catch (_: Exception) {}
        }
        player = null
        status = if (shouldRun) "reconnecting" else "disconnected"
    }

    private fun startPlayer() {
        val cfg = currentConfig ?: return
        if (!shouldRun) return

        val low = fallbackActive || cfg.lowQuality
        status = if (reconnectAttempt > 0) "reconnecting" else "connecting"
        Log.i(TAG, "Connecting RTSP (${cfg.redactedUrl(low)}, attempt=$reconnectAttempt)")
        emitStatus()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(400, 1500, 250, 400)
            .build()

        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
        }

        val exo = ExoPlayer.Builder(context)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .build()

        exo.volume = 0f
        surface?.let { exo.setVideoSurface(it) }

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== exo) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        reconnectAttempt = 0
                        if (status != "live") liveSinceMs = SystemClock.elapsedRealtime()
                        status = "live"
                        lastError = ""
                        Log.i(TAG, "RTSP live (${cfg.redactedUrl(low)})")
                        emitStatus()
                    }
                    Player.STATE_ENDED -> scheduleReconnect("RTSP stream ended")
                    Player.STATE_BUFFERING -> if (status != "live") emitStatus()
                    else -> {}
                }
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) {
                    videoWidth = size.width
                    videoHeight = size.height
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== exo) return
                val detail = formatPlaybackError(error)
                Log.w(TAG, "RTSP playback error (${cfg.redactedUrl(low)}): $detail")
                scheduleReconnect(detail)
            }
        })

        player = exo
        try {
            val rtspFactory = RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)
                .setTimeoutMs(8_000L)
            val mediaSource = rtspFactory.createMediaSource(MediaItem.fromUri(cfg.buildRtspUrl(low)))
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = true
        } catch (e: Exception) {
            val detail = SecretUtils.scrubSecrets(e.message ?: "Invalid RTSP URL")
            Log.w(TAG, "RTSP start failed: $detail")
            scheduleReconnect(detail)
        }
    }

    private fun scheduleReconnect(reason: String) {
        lastError = SecretUtils.scrubSecrets(reason)
        if (!shouldRun) {
            status = "error"
            emitStatus()
            return
        }
        disconnectInternal(keepConfig = true)
        val delays = longArrayOf(2000L, 4000L, 8000L, 15000L)
        val delay = delays[minOf(reconnectAttempt, delays.size - 1)]
        reconnectAttempt++

        val cfg = currentConfig
        if (cfg != null && cfg.autoFallback && !cfg.lowQuality && cfg.lowPath != null && !fallbackActive && reconnectAttempt >= 3) {
            fallbackActive = true
            Log.i(TAG, "Switching to the smaller video after $reconnectAttempt failed attempts")
        }
        status = "reconnecting"
        emitStatus()

        val task = Runnable {
            reconnectRunnable = null
            startPlayer()
        }
        reconnectRunnable = task
        mainHandler.postDelayed(task, delay)
    }

    companion object {
        private const val TAG = "SnowWindow"

        fun formatPlaybackError(error: PlaybackException): String {
            var root: Throwable? = error.cause
            var depth = 0
            while (root?.cause != null && depth < 6) {
                root = root.cause
                depth++
            }
            val baseMsg = error.message?.takeIf { it.isNotBlank() } ?: "RTSP error"
            val rootMsg = root?.let {
                val cls = it.javaClass.simpleName
                val m = it.message?.takeIf { msg -> msg.isNotBlank() }
                if (m != null) "$cls: $m" else cls
            }
            val combined = if (rootMsg != null && !baseMsg.contains(rootMsg)) {
                "$baseMsg ($rootMsg)"
            } else {
                baseMsg
            }
            return SecretUtils.scrubSecrets(combined)
        }
    }
}
