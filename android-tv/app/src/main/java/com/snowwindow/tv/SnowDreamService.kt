package com.snowwindow.tv

import android.graphics.Color
import android.opengl.GLSurfaceView
import android.service.dreams.DreamService
import android.view.View

/**
 * Native Android TV / Google TV Screensaver (DreamService).
 * Select "Snow Window" in Settings -> System -> Ambient Mode / Screen Saver
 * so your Sony UR2 or XR-55A80J quietly turns into a snowy window when idle.
 */
class SnowDreamService : DreamService() {
    private var glView: GLSurfaceView? = null
    private var renderer: SnowRenderer? = null
    private var rtspPlayer: TapoRtspPlayer? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        isScreenBright = true

        val vault = LocalVault(filesDir)
        val savedState = vault.loadState().copy(audioEnabled = false)

        val view = GLSurfaceView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
            setEGLContextClientVersion(3)
            holder.setFixedSize(1920, 1080)
            preserveEGLContextOnPause = true
        }

        val player = TapoRtspPlayer(this) {}
        val snowRenderer = SnowRenderer(
            context = this,
            onSurfaceReady = { surface -> player.setSurface(surface) },
            onVideoSizeRef = player,
        )
        snowRenderer.updateState(savedState)
        view.setRenderer(snowRenderer)
        view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            )

        glView = view
        renderer = snowRenderer
        rtspPlayer = player
        setContentView(view)

        vault.loadTapoConfig()?.takeIf { it.host.isNotBlank() }?.let { cfg ->
            player.connect(cfg)
            snowRenderer.updateState(savedState.copy(source = "tapo"))
        }
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        glView?.onResume()
    }

    override fun onDreamingStopped() {
        glView?.onPause()
        super.onDreamingStopped()
    }

    override fun onDetachedFromWindow() {
        rtspPlayer?.release()
        renderer?.release()
        rtspPlayer = null
        renderer = null
        glView = null
        super.onDetachedFromWindow()
    }
}
