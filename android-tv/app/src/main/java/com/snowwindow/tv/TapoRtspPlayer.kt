package com.snowwindow.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import org.json.JSONObject

/**
 * Hardware-accelerated RTSP over TCP player using Media3 ExoPlayer.
 * Supports automatic stream1 -> stream2 fallback when dual Sony TVs share one Tapo C120.
 */
@OptIn(UnstableApi::class)
class TapoRtspPlayer(
    private val context: Context,
    private val onStatusChange: (JSONObject) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var surface: Surface? = null
    private var currentConfig: TapoConfig? = null
    private var shouldRun = false
    private var reconnectAttempt = 0
    private var fallbackActive = false
    private var reconnectRunnable: Runnable? = null

    @Volatile var status: String = "disconnected"
        private set
    @Volatile var lastError: String = ""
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

    fun connect(config: TapoConfig) {
        mainHandler.post {
            if (config.host.isBlank()) {
                status = "error"
                lastError = "Camera IP address is required."
                emitStatus()
                return@post
            }
            disconnectInternal(keepConfig = false)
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
        val activeStream = if (fallbackActive) "stream2" else (currentConfig?.stream ?: "stream1")
        return JSONObject().apply {
            put("status", status)
            put("connected", status == "live")
            put("host", currentConfig?.host ?: "")
            put("port", currentConfig?.port ?: 554)
            put("username", currentConfig?.username ?: "")
            put("stream", activeStream)
            put("requestedStream", currentConfig?.stream ?: "stream1")
            put("fallbackActive", fallbackActive)
            put("redactedUrl", currentConfig?.redactedUrl(activeStream) ?: "")
            put("videoWidth", videoWidth)
            put("videoHeight", videoHeight)
            put("lastError", SecretUtils.scrubSecrets(lastError))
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

        val activeStream = if (fallbackActive) "stream2" else cfg.stream
        status = if (reconnectAttempt > 0) "reconnecting" else "connecting"
        emitStatus()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(400, 1500, 250, 400)
            .build()

        val exo = ExoPlayer.Builder(context)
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
                        status = "live"
                        lastError = ""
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
                scheduleReconnect(SecretUtils.scrubSecrets(error.message ?: "RTSP connection error"))
            }
        })

        player = exo
        try {
            val rtspFactory = RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)
                .setTimeoutMs(8_000L)
            val mediaSource = rtspFactory.createMediaSource(MediaItem.fromUri(cfg.buildRtspUrl(activeStream)))
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = true
        } catch (e: Exception) {
            scheduleReconnect(SecretUtils.scrubSecrets(e.message ?: "Invalid RTSP URL"))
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
        if (cfg != null && cfg.autoFallbackSubstream && cfg.stream == "stream1" && !fallbackActive && reconnectAttempt >= 3) {
            fallbackActive = true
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
}
