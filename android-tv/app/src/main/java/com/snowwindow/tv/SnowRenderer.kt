package com.snowwindow.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * OpenGL ES 3.0 renderer for Android TV GPUs (1080p surface -> TV upscales to 4K).
 * TV GPUs are fill-rate bound, so anything wide, noisy or static is computed once at low resolution
 * (motion mask, light averages, sky mask, noise) and the full-resolution composite only reads the results.
 * v1.1: Day + Night Snow Twins, OLED scene-lit instanced snowflakes, aspect-ratio cover UV scaling,
 *       9-tap jitter-free motion cutout, multi-scale Shader mode, and Sobel NCC alignment/nudge detection.
 */
class SnowRenderer(
    private val context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onAmbientUpdate: ((Float, Float) -> Unit)? = null,
    private val onAlignmentChange: ((AlignmentTracker.Result, Int) -> Unit)? = null,
    private val onVideoSizeRef: CameraPlayer? = null,
) : GLSurfaceView.Renderer {

    private val sceneDir get() = SceneFiles.dir(context.filesDir, state.source)
    private val snowTwinDayFile get() = File(sceneDir, "snow-twin.img")
    private val snowTwinNightFile get() = File(sceneDir, "snow-twin-night.img")
    private val baseSnapFile get() = File(sceneDir, "base-snapshot.img")
    private val baseSnapNightFile get() = File(sceneDir, "base-snapshot-night.img")
    private val depthMapFile get() = File(sceneDir, "depth-map.img")

    @Volatile private var state = SnowState()
    @Volatile private var gustTarget = 0f
    @Volatile private var gustVelocity = 0f
    private val reloadTwinPending = AtomicBoolean(false)
    private val bgNeedsReset = AtomicBoolean(true)

    private val snapshotLatchRef = AtomicReference<CountDownLatch?>(null)
    private val snapshotBytesRef = AtomicReference<ByteArray?>(null)

    private var surfaceWidth = 1920
    private var surfaceHeight = 1080
    private val srcW = 1280
    private val srcH = 720
    private val bgW = 640
    private val bgH = 360
    private val tinyW = 160
    private val tinyH = 90
    private val morphW = 320
    private val morphH = 180
    private val densityW = 40
    private val densityH = 22
    private val noiseW = 960
    private val noiseH = 540
    private val alignW = 64
    private val alignH = 36
    private val particleCount = 10240 // most are distant and tiny

    private var vao = 0
    private var src2dProg = 0
    private var srcOesProg = 0
    private var bgProg = 0
    private var blitProg = 0
    private var boxProg = 0
    private var avgProg = 0
    private var motionProg = 0
    private var morphProg = 0
    private var maskProg = 0
    private var skyProg = 0
    private var noiseProg = 0
    private var compProg = 0
    private var partProg = 0

    private var demoClearTex = 0
    private var baseSnapTex = 0
    private var baseSnapNightTex = 0
    private var snowTwinTex = 0
    private var snowTwinNightTex = 0
    private var depthMapTex = 0
    private var oesTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var oesSurface: Surface? = null
    private val frameAvailable = AtomicBoolean(false)
    private val stMatrix = FloatArray(16)

    private var sourceTex = 0
    private var sourceFbo = 0
    private val bgTex = IntArray(2)
    private val bgFbo = IntArray(2)
    private val steadyTex = IntArray(2)
    private val steadyFbo = IntArray(2)
    private var steadyIdx = 0
    private var densityTex = 0
    private var densityFbo = 0
    private val habitTex = IntArray(2)
    private val habitFbo = IntArray(2)
    private var habitIdx = 0
    private var liveCoarseTex = 0
    private var liveCoarseFbo = 0
    private var bgCoarseTex = 0
    private var bgCoarseFbo = 0
    private var leafyTex = 0
    private var leafyFbo = 0
    private var habitProg = 0
    private var habitNeedsReset = true
    private var detailTex = 0
    private var detailFbo = 0
    private var lastDetailNs = 0L
    private var detailSamples = 0
    private var sceneTex = 0
    private var sceneFbo = 0
    private var sceneReady = false
    private var scenePending = false
    private var lastSceneNs = 0L
    private var lastSceneState: SnowState? = null
    private var bgIdx = 0
    private var bgUpdates = 0
    private var lowTex = 0
    private var lowFbo = 0
    private var scratchTex = 0
    private var scratchFbo = 0
    private var tinyTex = 0
    private var tinyFbo = 0
    private var liveAvgTex = 0
    private var liveAvgFbo = 0
    private var baseAvgTex = 0
    private var baseAvgFbo = 0
    private var baseAvgNightTex = 0
    private var baseAvgNightFbo = 0
    private var motionTex = 0
    private var motionFbo = 0
    private var maskTex = 0
    private var maskFbo = 0
    private val morphTex = IntArray(2)
    private val morphFbo = IntArray(2)
    private var skyTex = 0
    private var skyFbo = 0
    private var noiseTex = 0
    private var noiseFbo = 0
    private val uniformLocations = HashMap<Int, HashMap<String, Int>>()
    private val sourceNeedsRedraw = AtomicBoolean(true)
    private var staticMapsDirty = true
    private var noiseDirty = true
    private var lastSourceNs = 0L
    private var lastMotionCutout = -1f
    private var fpsFrames = 0
    private var fpsWindowStartNs = 0L
    private var lastFpsLogNs = 0L
    private var alignTex = 0
    private var alignFbo = 0
    private val alignBuf = ByteBuffer.allocateDirect(alignW * alignH * 4).order(ByteOrder.nativeOrder())
    private val alignBytes = ByteArray(alignW * alignH * 4)

    private var hasTwin = false
    private var hasNightTwin = false
    private var hasBaseNight = false
    private var hasDepthMap = false
    private var baseEdges: FloatArray? = null
    private var twinOffX = 0f
    private var twinOffY = 0f
    private var targetOffX = 0f
    private var targetOffY = 0f
    private var lastAlignNs = 0L
    private var consecutiveNudged = 0
    private var cameraFrameSeen = false
    private var photoTex = 0
    private var photoReady = false
    private val croppedStMatrix = FloatArray(16)
    private var lastBgUpdateNs = 0L

    // Pictures saved each hour while the camera works, shown when it does not
    private val savedViews = SavedViews(File(context.filesDir, "saved-views"))
    private val savedViewExecutor = Executors.newSingleThreadExecutor()
    private val savedViewBusy = AtomicBoolean(false)
    private val loadedView = AtomicReference<Pair<SavedViews.View, Bitmap>?>(null)
    private var shownView: SavedViews.View? = null
    private var viewTex = 0
    private var viewFromTex = 0
    private var viewFromFbo = 0
    private var viewFadeStartNs = 0L
    private var viewSettled = true
    private var lastCameraFrameNs = 0L
    private var steadySinceNs = 0L
    private var lastViewCheckNs = 0L

    /** True while a saved picture is on screen because no camera picture is arriving. */
    @Volatile var showingSavedView: Boolean = false
        private set

    private var startNs = System.nanoTime()
    private var lastNs = System.nanoTime()
    private var fallOffset = 0f
    private var windOffset = 0f
    private var smoothGround = 0.78f
    private var ambientEstimate = 0.68f
    private var smoothNightBlend = 0f
    private var shownState: SnowState? = null
    private var shownFor: SnowState? = null
    private var lastLookNs = 0L

    @Volatile var latestAmbientLuma: Float = 0.68f
        private set
    @Volatile var hasCustomDay: Boolean = false
        private set
    @Volatile var hasCustomNight: Boolean = false
        private set
    @Volatile var hasLoadedTwin: Boolean = false
        private set
    @Volatile var hasLoadedNightTwin: Boolean = false
        private set
    @Volatile var hasLoadedDepth: Boolean = false
        private set
    @Volatile var currentNightBlend: Float = 0f
        private set
    /** Frames actually drawn per second, averaged over about 5 seconds (0 until the first window completes). */
    @Volatile var measuredFps: Float = 0f
        private set

    fun updateState(newState: SnowState) {
        val srcChanged = newState.source != state.source
        state = newState
        if (srcChanged) {
            bgNeedsReset.set(true)
            sourceNeedsRedraw.set(true)
            cameraFrameSeen = false
            lastBgUpdateNs = 0L
            reloadTwinPending.set(true)
            targetOffX = 0f
            targetOffY = 0f
            twinOffX = 0f
            twinOffY = 0f
            consecutiveNudged = 0
        }
    }

    fun triggerGust(strength: Float = 0.95f, direction: Float = 1f) {
        gustTarget = (strength * direction).coerceIn(-1.6f, 1.6f)
    }

    fun currentGust(): Float = abs(gustVelocity)

    fun requestTwinReload() {
        reloadTwinPending.set(true)
    }

    fun isDemoMode(): Boolean = state.source == "demo"

    fun captureSnapshotJpeg(glView: GLSurfaceView, timeoutMs: Long = 2000L): ByteArray? {
        val latch = CountDownLatch(1)
        snapshotBytesRef.set(null)
        snapshotLatchRef.set(latch)
        glView.requestRender()
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return snapshotBytesRef.get()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.05f, 0.07f, 0.09f, 1f)
        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        vao = vaos[0]

        uniformLocations.clear()
        // Names from a lost GL context must not be deleted in the new one
        sceneTex = 0
        sceneFbo = 0
        sceneReady = false
        src2dProg = createProgram(FULLSCREEN_VERT, SRC_2D_FRAG)
        srcOesProg = createProgram(FULLSCREEN_VERT, SRC_OES_FRAG)
        bgProg = createProgram(FULLSCREEN_VERT, BG_FRAG)
        blitProg = createProgram(FULLSCREEN_VERT, BLIT_FRAG)
        boxProg = createProgram(FULLSCREEN_VERT, BOX4_FRAG)
        avgProg = createProgram(FULLSCREEN_VERT, AVG_FRAG)
        motionProg = createProgram(FULLSCREEN_VERT, MOTION_FRAG)
        morphProg = createProgram(FULLSCREEN_VERT, MORPH_FRAG)
        maskProg = createProgram(FULLSCREEN_VERT, MASK_FRAG)
        habitProg = createProgram(FULLSCREEN_VERT, HABIT_FRAG)
        skyProg = createProgram(FULLSCREEN_VERT, SKY_FRAG)
        noiseProg = createProgram(FULLSCREEN_VERT, NOISE_FRAG)
        compProg = createProgram(FULLSCREEN_VERT, COMP_FRAG)
        partProg = createProgram(PARTICLE_VERT, PARTICLE_FRAG)

        sourceTex = createRgbaTex(srcW, srcH)
        sourceFbo = createFbo(sourceTex)
        for (i in 0..1) {
            bgTex[i] = createRgbaTex(bgW, bgH)
            bgFbo[i] = createFbo(bgTex[i])
            steadyTex[i] = createRgbaTex(srcW, srcH)
            steadyFbo[i] = createFbo(steadyTex[i])
        }
        lowTex = createRgbaTex(bgW, bgH)
        lowFbo = createFbo(lowTex)
        scratchTex = createRgbaTex(bgW, bgH)
        scratchFbo = createFbo(scratchTex)
        tinyTex = createRgbaTex(tinyW, tinyH)
        tinyFbo = createFbo(tinyTex)
        liveAvgTex = createRgbaTex(tinyW, tinyH)
        liveAvgFbo = createFbo(liveAvgTex)
        baseAvgTex = createRgbaTex(tinyW, tinyH)
        baseAvgFbo = createFbo(baseAvgTex)
        baseAvgNightTex = createRgbaTex(tinyW, tinyH)
        baseAvgNightFbo = createFbo(baseAvgNightTex)
        motionTex = createRgbaTex(bgW, bgH)
        motionFbo = createFbo(motionTex)
        maskTex = createRgbaTex(bgW, bgH)
        maskFbo = createFbo(maskTex)
        for (i in 0..1) {
            morphTex[i] = createRgbaTex(morphW, morphH)
            morphFbo[i] = createFbo(morphTex[i])
        }
        densityTex = createRgbaTex(densityW, densityH)
        densityFbo = createFbo(densityTex)
        for (i in 0..1) {
            habitTex[i] = createRgbaTex(densityW, densityH)
            habitFbo[i] = createFbo(habitTex[i])
        }
        habitNeedsReset = true
        liveCoarseTex = createRgbaTex(densityW, densityH)
        liveCoarseFbo = createFbo(liveCoarseTex)
        bgCoarseTex = createRgbaTex(densityW, densityH)
        bgCoarseFbo = createFbo(bgCoarseTex)
        leafyTex = createRgbaTex(densityW, densityH)
        leafyFbo = createFbo(leafyTex)
        detailTex = createRgbaTex(morphW, morphH)
        detailFbo = createFbo(detailTex)
        lastDetailNs = 0L
        detailSamples = 0
        skyTex = createRgbaTex(bgW, bgH)
        skyFbo = createFbo(skyTex)
        noiseTex = createRgbaTex(noiseW, noiseH)
        noiseFbo = createFbo(noiseTex)
        noiseDirty = true
        sourceNeedsRedraw.set(true)
        lastMotionCutout = -1f
        fpsFrames = 0
        fpsWindowStartNs = 0L
        measuredFps = 0f
        alignTex = createRgbaTex(alignW, alignH)
        alignFbo = createFbo(alignTex)

        viewTex = createRgbaTex(1, 1)
        viewFromTex = createRgbaTex(srcW, srcH)
        viewFromFbo = createFbo(viewFromTex)
        showingSavedView = false
        shownView = null
        lastViewCheckNs = 0L

        photoTex = createRgbaTex(1, 1)
        demoClearTex = createRgbaTex(1, 1)
        baseSnapTex = createRgbaTex(1, 1)
        baseSnapNightTex = createRgbaTex(1, 1)
        snowTwinTex = createRgbaTex(1, 1)
        snowTwinNightTex = createRgbaTex(1, 1)
        depthMapTex = createRgbaTex(1, 1)

        loadAssetTexture(demoClearTex, "demo-clear.jpg")
        loadTwinOrDemoTextures()

        val oesArr = IntArray(1)
        GLES30.glGenTextures(1, oesArr, 0)
        oesTex = oesArr[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener { frameAvailable.set(true) }
        surfaceTexture = st
        val surf = Surface(st)
        oesSurface = surf
        android.opengl.Matrix.setIdentityM(stMatrix, 0)
        onSurfaceReady(surf)

        startNs = System.nanoTime()
        lastNs = startNs
        lastAlignNs = startNs
        smoothGround = state.effective(System.currentTimeMillis()).effectiveGroundSnow()
        cameraFrameSeen = false
        lastBgUpdateNs = 0L
        bgNeedsReset.set(true)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
        noiseDirty = true
        releaseSceneTarget()
        sceneTex = createRgbaTex(surfaceWidth, surfaceHeight)
        sceneFbo = createFbo(sceneTex)
    }

    private fun releaseSceneTarget() {
        if (sceneTex != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(sceneFbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(sceneTex), 0)
        }
        sceneTex = 0
        sceneFbo = 0
        sceneReady = false
    }

    private fun drawTo(fbo: Int, w: Int, h: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    /** Wide light average of [tex], stored in the small [dstFbo]. Live and snapshot go through identical filtering. */
    private fun renderLightAverage(tex: Int, dstFbo: Int) {
        GLES30.glUseProgram(boxProg)
        bindTex(0, tex, boxProg, "u_tex")
        GLES30.glUniform2f(loc(boxProg, "u_texel"), 1f / bgW, 1f / bgH)
        drawTo(tinyFbo, tinyW, tinyH)
        GLES30.glUseProgram(avgProg)
        bindTex(0, tinyTex, avgProg, "u_tex")
        drawTo(dstFbo, tinyW, tinyH)
    }

    /** Average over large cells (about 48 pixels wide on a 1080p screen). */
    private fun coarseAverage(tex: Int, w: Int, h: Int, dstFbo: Int) {
        GLES30.glUseProgram(boxProg)
        bindTex(0, tex, boxProg, "u_tex")
        GLES30.glUniform2f(loc(boxProg, "u_texel"), 1f / w, 1f / h)
        drawTo(tinyFbo, tinyW, tinyH)
        bindTex(0, tinyTex, boxProg, "u_tex")
        GLES30.glUniform2f(loc(boxProg, "u_texel"), 1f / tinyW, 1f / tinyH)
        drawTo(dstFbo, densityW, densityH)
    }

    private fun downsampleTo(tex: Int, dstFbo: Int) {
        GLES30.glUseProgram(blitProg)
        bindTex(0, tex, blitProg, "u_tex")
        drawTo(dstFbo, bgW, bgH)
    }

    /** Results that only change when the Snow Twin, snapshot or depth map changes. */
    private fun bakeStaticMaps() {
        downsampleTo(baseSnapTex, scratchFbo)
        renderLightAverage(scratchTex, baseAvgFbo)
        if (hasBaseNight) {
            downsampleTo(baseSnapNightTex, scratchFbo)
            renderLightAverage(scratchTex, baseAvgNightFbo)
        }
        if (hasDepthMap) {
            GLES30.glUseProgram(skyProg)
            bindTex(0, depthMapTex, skyProg, "u_depthMap")
            GLES30.glUniform2f(loc(skyProg, "u_texelSize"), 1f / srcW, 1f / srcH)
            drawTo(skyFbo, bgW, bgH)
        }
    }

    /**
     * Morphological closing (grow, then shrink back). A vehicle panel that matches the road's colour is not
     * detected as motion, so without this the snowy road shows through the middle of a passing car.
     * Leaves in the wind would be filled too, stripping the snow off whole plants. They are finely textured
     * and stir most of the time, while a road is plain and still between cars, so such places are left alone.
     */
    private fun fillMotionGaps(learnHabit: Boolean) {
        GLES30.glUseProgram(morphProg)
        var src = motionTex
        for (pass in 0..3) {
            val dst = pass and 1
            bindTex(0, src, morphProg, "u_tex")
            GLES30.glUniform2f(loc(morphProg, "u_step"), if (dst == 0) 1f / morphW else 0f, if (dst == 1) 1f / morphH else 0f)
            GLES30.glUniform1f(loc(morphProg, "u_sign"), if (pass < 2) 1f else -1f)
            drawTo(morphFbo[dst], morphW, morphH)
            src = morphTex[dst]
        }
        coarseAverage(motionTex, bgW, bgH, densityFbo)
        coarseAverage(lowTex, bgW, bgH, liveCoarseFbo)
        if (learnHabit) coarseAverage(bgTex[bgIdx], bgW, bgH, bgCoarseFbo)
        if (learnHabit) {
            val next = 1 - habitIdx
            GLES30.glUseProgram(habitProg)
            bindTex(0, habitTex[habitIdx], habitProg, "u_prev")
            bindTex(1, densityTex, habitProg, "u_density")
            GLES30.glUniform1f(loc(habitProg, "u_keep"), if (habitNeedsReset) 0f else 1f)
            drawTo(habitFbo[next], densityW, densityH)
            habitIdx = next
            habitNeedsReset = false
        }
        GLES30.glUseProgram(maskProg)
        bindTex(0, motionTex, maskProg, "u_motion")
        bindTex(1, src, maskProg, "u_closed")
        bindTex(2, detailTex, maskProg, "u_detail")
        bindTex(3, densityTex, maskProg, "u_density")
        bindTex(4, habitTex[habitIdx], maskProg, "u_habit")
        bindTex(5, leafyTex, maskProg, "u_leafy")
        bindTex(6, bgTex[bgIdx], maskProg, "u_scene")
        bindTex(7, liveCoarseTex, maskProg, "u_liveCoarse")
        bindTex(8, bgCoarseTex, maskProg, "u_sceneCoarse")
        val night = hasNightTwin && smoothNightBlend > 0.5f
        bindTex(9, if (night) snowTwinNightTex else snowTwinTex, maskProg, "u_snowy")
        bindTex(10, lowTex, maskProg, "u_live")
        GLES30.glUniform2f(loc(maskProg, "u_twinOffset"), twinOffX, twinOffY)
        drawTo(maskFbo, bgW, bgH)
    }

    /**
     * Where the real scene has fine detail (leaves, tiles, wires), some of it stays visible through the snow.
     * v1.4.0 did this by accident, from single noisy frames, which flickered. Comparing two slow averages gives
     * the same lighter snow, but steady, and the half-size result softens it so no single pixels stand out.
     */
    private fun renderSceneDetail(motionCutout: Float) {
        GLES30.glUseProgram(motionProg)
        bindTex(0, steadyTex[steadyIdx], motionProg, "u_live")
        bindTex(1, bgTex[bgIdx], motionProg, "u_bg")
        GLES30.glUniform2f(loc(motionProg, "u_texelSize"), 1f / srcW, 1f / srcH)
        // Half a camera pixel off, so one sharp pixel is read instead of an average that hides the detail
        GLES30.glUniform2f(loc(motionProg, "u_offset"), 0.5f / srcW, 0.5f / srcH)
        GLES30.glUniform1f(loc(motionProg, "u_motionCutout"), motionCutout)
        drawTo(scratchFbo, bgW, bgH)
        GLES30.glUseProgram(blitProg)
        bindTex(0, scratchTex, blitProg, "u_tex")
        // Averaged over about a minute, so the real colours that show through do not come and go with the wind
        detailSamples++
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_CONSTANT_ALPHA, GLES30.GL_ONE_MINUS_CONSTANT_ALPHA)
        GLES30.glBlendColor(0f, 0f, 0f, maxOf(1f / detailSamples, 0.03f))
        drawTo(detailFbo, morphW, morphH)
        GLES30.glDisable(GLES30.GL_BLEND)
        // How finely textured each area is overall: high for trees and hedges, low for a road
        coarseAverage(detailTex, morphW, morphH, leafyFbo)
    }

    private fun bakeNoise() {
        GLES30.glUseProgram(noiseProg)
        GLES30.glUniform1f(loc(noiseProg, "u_aspect"), surfaceWidth.toFloat() / surfaceHeight.toFloat())
        drawTo(noiseFbo, noiseW, noiseH)
    }

    /** The settings to draw now. While the evening runs itself they drift, so they are worked out once a second. */
    private fun currentLook(nowNs: Long): SnowState {
        val chosen = state
        val nowMs = System.currentTimeMillis()
        if (!chosen.eveningRunning(nowMs)) {
            shownState = null
            shownFor = chosen
            return chosen
        }
        val shown = shownState
        if (shown != null && chosen === shownFor && nowNs - lastLookNs < 1_000_000_000L) return shown
        val target = chosen.effective(nowMs)
        val from = shown?.look ?: if (shownFor == null) target.look else shownFor!!.look
        lastLookNs = nowNs
        shownFor = chosen
        return target.withLook(from.stepTowards(target.look, 0.04f)).also { shownState = it }
    }

    private fun trackFps(nowNs: Long) {
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = nowNs
            return
        }
        fpsFrames++
        val elapsed = nowNs - fpsWindowStartNs
        if (elapsed < 5_000_000_000L) return
        measuredFps = (fpsFrames * 1_000_000_000.0 / elapsed).toFloat()
        fpsFrames = 0
        fpsWindowStartNs = nowNs
        if (nowNs - lastFpsLogNs >= 30_000_000_000L) {
            lastFpsLogNs = nowNs
            Log.i("SnowWindow", "Render fps=%.1f surface=%dx%d".format(java.util.Locale.US, measuredFps, surfaceWidth, surfaceHeight))
        }
    }

    private fun computeCoverUv(mediaW: Float, mediaH: Float): FloatArray {
        val viewAspect = surfaceWidth.toFloat() / surfaceHeight.coerceAtLeast(1).toFloat()
        val mediaAspect = mediaW / mediaH.coerceAtLeast(1f)
        var sx = 1f; var sy = 1f; var ox = 0f; var oy = 0f
        if (viewAspect > mediaAspect) {
            sy = mediaAspect / viewAspect
            oy = (1f - sy) * 0.5f
        } else {
            sx = viewAspect / mediaAspect
            ox = (1f - sx) * 0.5f
        }
        return floatArrayOf(sx, sy, ox, oy)
    }

    private fun showsDemo(st: SnowState) = st.source == "demo" || (st.source == "photo" && !photoReady)

    /**
     * Crops the camera picture to the window's shape on the way in, so that a square-ish or upright camera is never
     * squashed, neither on screen nor in the picture sent for painting. Ordinary wide cameras pass through untouched.
     */
    private fun croppedToWindow(): FloatArray {
        val w = (onVideoSizeRef?.videoWidth ?: srcW).toFloat()
        val h = (onVideoSizeRef?.videoHeight ?: srcH).toFloat().coerceAtLeast(1f)
        val ratio = (w / h) / (srcW.toFloat() / srcH)
        if (abs(ratio - 1f) < 0.02f) return stMatrix
        val sx = min(1f, 1f / ratio)
        val sy = min(1f, ratio)
        android.opengl.Matrix.translateM(croppedStMatrix, 0, stMatrix, 0, (1f - sx) / 2f, (1f - sy) / 2f, 0f)
        android.opengl.Matrix.scaleM(croppedStMatrix, 0, sx, sy, 1f)
        return croppedStMatrix
    }

    override fun onDrawFrame(gl: GL10?) {
        val nowNs = System.nanoTime()
        val dt = ((nowNs - lastNs) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.1f)
        val t = ((nowNs - startNs) / 1_000_000_000.0).toFloat()
        // Time spent paused says nothing about the camera
        if (nowNs - lastNs > 1_000_000_000L) lastCameraFrameNs = nowNs
        lastNs = nowNs
        trackFps(nowNs)

        val st = currentLook(nowNs)
        gustVelocity += (gustTarget - gustVelocity) * min(1f, dt * 3.8f)
        gustTarget *= exp(-dt * 1.15f)

        val effWind = st.wind + gustVelocity
        fallOffset += dt * (0.28f + st.snowfall * 0.25f + abs(effWind) * 0.12f)
        windOffset += dt * effWind * 0.42f

        val targetGround = st.effectiveGroundSnow()
        smoothGround += (targetGround - smoothGround) * min(1f, dt * 4.5f)

        if (reloadTwinPending.getAndSet(false)) {
            loadTwinOrDemoTextures()
        }

        var sourceDirty = sourceNeedsRedraw.getAndSet(false)
        // A new camera frame is prepared in one frame and drawn into the scene in the next, so neither takes long
        // enough to hold up the falling snow
        if (!scenePending && frameAvailable.getAndSet(false)) {
            try {
                surfaceTexture?.updateTexImage()
                surfaceTexture?.getTransformMatrix(stMatrix)
                sourceDirty = true
                if (st.source == "camera" && (!cameraFrameSeen || showingSavedView)) {
                    cameraFrameSeen = true
                    showingSavedView = false
                    bgNeedsReset.set(true)
                }
                lastCameraFrameNs = nowNs
            } catch (_: Exception) {}
        }

        GLES30.glBindVertexArray(vao)

        GLES30.glDisable(GLES30.GL_BLEND)
        if (noiseDirty) {
            noiseDirty = false
            bakeNoise()
        }
        if (staticMapsDirty) {
            staticMapsDirty = false
            bakeStaticMaps()
        }
        // The camera delivers fewer frames than the TV draws, and the demo only has a slow cloud sweep
        if (showsDemo(st) && nowNs - lastSourceNs >= 66_000_000L) sourceDirty = true

        if (updateSavedView(st, nowNs)) sourceDirty = true

        // Pass 1: Normalize current video source into sourceFbo (bottom-left UV = 0,0), only when it changed
        if (sourceDirty) {
            lastSourceNs = nowNs
            if (showingSavedView) {
                drawSavedView(nowNs)
            } else if (st.source == "camera") {
                GLES30.glUseProgram(srcOesProg)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
                GLES30.glUniform1i(loc(srcOesProg, "u_oes"), 0)
                GLES30.glUniformMatrix4fv(loc(srcOesProg, "u_stMatrix"), 1, false, croppedToWindow(), 0)
            } else if (!showsDemo(st)) {
                GLES30.glUseProgram(blitProg)
                bindTex(0, photoTex, blitProg, "u_tex")
            } else {
                GLES30.glUseProgram(src2dProg)
                bindTex(0, demoClearTex, src2dProg, "u_tex")
                GLES30.glUniform1f(loc(src2dProg, "u_time"), t)
            }
            if (!showingSavedView) drawTo(sourceFbo, srcW, srcH)
            downsampleTo(sourceTex, lowFbo)
            renderLightAverage(lowTex, liveAvgFbo)
        }

        val latch = snapshotLatchRef.getAndSet(null)
        if (latch != null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sourceFbo)
            snapshotBytesRef.set(readSourceFboAsJpeg())
            latch.countDown()
        }

        // Pass 2: Temporal background ping-pong FBO update (4 Hz cadence so GL_RGBA8 never stalls)
        val hasRealSource = st.source != "camera" || cameraFrameSeen || showingSavedView
        val resetPending = bgNeedsReset.get()
        var bgChanged = false
        if (hasRealSource && (resetPending || nowNs - lastBgUpdateNs >= 250_000_000L)) {
            val resetNow = bgNeedsReset.getAndSet(false)
            val alpha = if (resetNow) 1.0f else 0.08f
            val nextBg = 1 - bgIdx
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bgFbo[nextBg])
            GLES30.glViewport(0, 0, bgW, bgH)
            GLES30.glUseProgram(bgProg)
            bindTex(0, bgTex[bgIdx], bgProg, "u_prevBg")
            bindTex(1, lowTex, bgProg, "u_video")
            GLES30.glUniform1f(loc(bgProg, "u_alpha"), alpha)
            // Large differences move by less than one 8-bit step per update and would never settle, so once a second
            // every difference shrinks by at least one step
            bgUpdates++
            GLES30.glUniform1f(loc(bgProg, "u_settle"), if (bgUpdates % 4 == 0) 1f else 0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            bgIdx = nextBg
            // The same slow average at full camera detail
            val nextSteady = 1 - steadyIdx
            bindTex(0, steadyTex[steadyIdx], bgProg, "u_prevBg")
            bindTex(1, sourceTex, bgProg, "u_video")
            drawTo(steadyFbo[nextSteady], srcW, srcH)
            steadyIdx = nextSteady
            if (resetNow) {
                habitNeedsReset = true
                detailSamples = 0
                steadySinceNs = nowNs
            }
            if (resetNow || nowNs - lastDetailNs >= 1_000_000_000L) {
                lastDetailNs = nowNs
                renderSceneDetail(st.motionCutout)
            }
            lastBgUpdateNs = nowNs
            bgChanged = true
        }

        saveViewIfDue(st, nowNs)

        var maskChanged = false
        // Motion mask: live and background are compared at the SAME resolution. Comparing the sharper
        // full-size frame made every hard edge look like movement and punched holes in the snow.
        if (sourceDirty || bgChanged || st.motionCutout != lastMotionCutout) {
            lastMotionCutout = st.motionCutout
            GLES30.glUseProgram(motionProg)
            bindTex(0, lowTex, motionProg, "u_live")
            bindTex(1, bgTex[bgIdx], motionProg, "u_bg")
            GLES30.glUniform2f(loc(motionProg, "u_texelSize"), 1f / srcW, 1f / srcH)
            GLES30.glUniform2f(loc(motionProg, "u_offset"), 0f, 0f)
            GLES30.glUniform1f(loc(motionProg, "u_motionCutout"), st.motionCutout)
            drawTo(motionFbo, bgW, bgH)
            fillMotionGaps(bgChanged)
            maskChanged = true
        }

        // Periodic ambient luminance & Sobel NCC camera alignment check (~every 4 seconds)
        if (nowNs - lastAlignNs > 4_000_000_000L) {
            lastAlignNs = nowNs
            runAmbientAndAlignmentPass(st)
        }

        val targetNight = when (st.nightMode) {
            "night" -> 1f
            "day" -> 0f
            else -> {
                val x = ((0.44f - ambientEstimate) / (0.44f - 0.20f)).coerceIn(0f, 1f)
                x * x * (3f - 2f * x)
            }
        }
        smoothNightBlend += (targetNight - smoothNightBlend) * min(1f, dt * 3.0f)
        currentNightBlend = smoothNightBlend
        twinOffX += (targetOffX - twinOffX) * min(1f, dt * 2.0f)
        twinOffY += (targetOffY - twinOffY) * min(1f, dt * 2.0f)

        // Every source is already cropped to the shape of the source texture
        val uvMap = computeCoverUv(srcW.toFloat(), srcH.toFloat())

        // Pass 3: The snowy scene changes only with the camera, the settings or slow fades, so it is kept in a
        // texture and redrawn when needed. Only the falling snow is drawn every frame.
        val sceneDue = scenePending || !sceneReady || st != lastSceneState || nowNs - lastSceneNs >= 100_000_000L
        if (sceneDue) {
            renderScene(st, uvMap)
            sceneReady = true
            lastSceneNs = nowNs
            lastSceneState = st
        }
        scenePending = maskChanged && !sceneDue
        GLES30.glUseProgram(blitProg)
        bindTex(0, sceneTex, blitProg, "u_tex")
        drawTo(0, surfaceWidth, surfaceHeight)

        // Pass 4: Tumbling, wind-swirled, 3D-occluded & locally light-cone-lit instanced snowflakes
        if (st.snowfall > 0.005f) {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glUseProgram(partProg)
            bindTex(0, sourceTex, partProg, "u_video")
            bindTex(1, snowTwinTex, partProg, "u_snowTwin")
            bindTex(2, snowTwinNightTex, partProg, "u_snowTwinNight")
            bindTex(3, depthMapTex, partProg, "u_depthMap")
            GLES30.glUniform1i(loc(partProg, "u_hasTwin"), if (hasTwin) 1 else 0)
            GLES30.glUniform1i(loc(partProg, "u_hasNightTwin"), if (hasNightTwin) 1 else 0)
            GLES30.glUniform1i(loc(partProg, "u_hasDepth"), if (hasDepthMap) 1 else 0)
            GLES30.glUniform1i(loc(partProg, "u_depthOcclusion"), if (st.depthOcclusion) 1 else 0)
            GLES30.glUniform2f(loc(partProg, "u_uvScale"), uvMap[0], uvMap[1])
            GLES30.glUniform2f(loc(partProg, "u_uvOffset"), uvMap[2], uvMap[3])
            GLES30.glUniform2f(loc(partProg, "u_twinOffset"), twinOffX, twinOffY)
            val activeCount = (particleCount * (0.14f + st.snowfall * 0.86f)).toInt()
            GLES30.glUniform1f(loc(partProg, "u_aspect"), surfaceWidth.toFloat() / surfaceHeight.toFloat())
            GLES30.glUniform1f(loc(partProg, "u_time"), t)
            GLES30.glUniform1f(loc(partProg, "u_snowfall"), st.snowfall)
            GLES30.glUniform1f(loc(partProg, "u_fallOffset"), fallOffset)
            GLES30.glUniform1f(loc(partProg, "u_windOffset"), windOffset)
            GLES30.glUniform1f(loc(partProg, "u_wind"), effWind)
            GLES30.glUniform1f(loc(partProg, "u_flakeSize"), st.flakeSize)
            GLES30.glUniform1f(loc(partProg, "u_nightBlend"), smoothNightBlend)
            GLES30.glUniform1i(loc(partProg, "u_splitCompare"), if (st.splitCompare) 1 else 0)
            GLES30.glUniform1f(loc(partProg, "u_splitPos"), st.splitPos)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, activeCount)
            GLES30.glDisable(GLES30.GL_BLEND)
        }

        onAmbientUpdate?.invoke(st.wind, abs(gustVelocity))
    }

    fun savedViewCount(): Int = savedViews.all().size

    fun clearSavedViews() {
        runInBackground { savedViews.clear() }
    }

    private fun runInBackground(work: () -> Unit): Boolean = try {
        savedViewExecutor.execute {
            try {
                work()
            } catch (e: Throwable) {
                Log.w("SnowWindow", "Saved view failed: ${e.message}")
            }
        }
        true
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        false // already released
    }

    /**
     * Without a camera picture, shows the saved one closest to the time of day. Changes fade in slowly enough for the
     * background model to follow, so they do not count as movement and cut holes in the snow.
     * Returns true when the source has to be redrawn.
     */
    private fun updateSavedView(st: SnowState, nowNs: Long): Boolean {
        val cameraSilent = !cameraFrameSeen || nowNs - lastCameraFrameNs > CAMERA_SILENT_NS
        if (st.source != "camera" || !cameraSilent) {
            showingSavedView = false
            shownView = null
            return false
        }
        if ((lastViewCheckNs == 0L || nowNs - lastViewCheckNs >= 5_000_000_000L) && savedViewBusy.compareAndSet(false, true)) {
            lastViewCheckNs = nowNs
            val current = shownView
            val started = runInBackground {
                try {
                    val next = savedViews.closest(System.currentTimeMillis())
                    if (next != null && next != current) {
                        BitmapFactory.decodeFile(next.file.absolutePath)?.let { bmp ->
                            val flipped = flipAndCapBitmap(bmp)
                            if (flipped !== bmp) bmp.recycle()
                            loadedView.set(next to flipped)
                        }
                    }
                } finally {
                    savedViewBusy.set(false)
                }
            }
            if (!started) savedViewBusy.set(false)
        }
        loadedView.getAndSet(null)?.let { (view, bmp) ->
            if (showingSavedView || cameraFrameSeen) {
                // The slow average of the camera has no passing cars or people in it, unlike its last frame
                GLES30.glUseProgram(blitProg)
                bindTex(0, if (showingSavedView) sourceTex else steadyTex[steadyIdx], blitProg, "u_tex")
                drawTo(viewFromFbo, srcW, srcH)
                viewFadeStartNs = nowNs
            } else {
                viewFadeStartNs = nowNs - VIEW_FADE_NS
                bgNeedsReset.set(true)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, viewTex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            shownView = view
            showingSavedView = true
            viewSettled = false
            return true
        }
        return showingSavedView && !viewSettled && nowNs - lastSourceNs >= 250_000_000L
    }

    private fun drawSavedView(nowNs: Long) {
        val mix = ((nowNs - viewFadeStartNs).toFloat() / VIEW_FADE_NS).coerceIn(0f, 1f)
        GLES30.glUseProgram(blitProg)
        if (mix < 1f) {
            bindTex(0, viewFromTex, blitProg, "u_tex")
            drawTo(sourceFbo, srcW, srcH)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_CONSTANT_ALPHA, GLES30.GL_ONE_MINUS_CONSTANT_ALPHA)
            GLES30.glBlendColor(0f, 0f, 0f, mix)
        }
        bindTex(0, viewTex, blitProg, "u_tex")
        drawTo(sourceFbo, srcW, srcH)
        GLES30.glDisable(GLES30.GL_BLEND)
        viewSettled = mix >= 1f
    }

    /** Saves this hour's picture from the slow average, so nobody walking past is frozen into it. */
    private fun saveViewIfDue(st: SnowState, nowNs: Long) {
        if (st.source != "camera" || !cameraFrameSeen || showingSavedView) return
        if (nowNs - lastCameraFrameNs > 2_000_000_000L || nowNs - steadySinceNs < STEADY_READY_NS) return
        if (nowNs - lastViewCheckNs < 30_000_000_000L) return
        lastViewCheckNs = nowNs
        val wallMs = System.currentTimeMillis()
        if (!savedViews.isDue(wallMs) || !savedViewBusy.compareAndSet(false, true)) return
        val buf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, steadyFbo[steadyIdx])
        GLES30.glReadPixels(0, 0, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        val started = runInBackground {
            try {
                val rgba = ByteArray(srcW * srcH * 4)
                buf.rewind()
                buf.get(rgba)
                savedViews.save(encodeJpeg(buf), SavedViews.thumbnail(rgba, srcW, srcH), wallMs)
                Log.i("SnowWindow", "Saved this hour's view (${savedViews.all().size} of 24)")
            } finally {
                savedViewBusy.set(false)
            }
        }
        if (!started) savedViewBusy.set(false)
    }

    private fun renderScene(st: SnowState, uvMap: FloatArray) {
        GLES30.glUseProgram(compProg)
        // Nothing moves in a photo, so it can be shown at its full detail
        bindTex(0, if (st.source == "photo" && photoReady) photoTex else sourceTex, compProg, "u_video")
        bindTex(1, maskTex, compProg, "u_motion")
        bindTex(2, snowTwinTex, compProg, "u_snowTwin")
        bindTex(3, snowTwinNightTex, compProg, "u_snowTwinNight")
        bindTex(4, baseSnapTex, compProg, "u_baseSnap")
        bindTex(5, skyTex, compProg, "u_sky")
        bindTex(6, baseSnapNightTex, compProg, "u_baseSnapNight")
        bindTex(7, liveAvgTex, compProg, "u_liveAvg")
        bindTex(8, baseAvgTex, compProg, "u_baseAvg")
        bindTex(9, baseAvgNightTex, compProg, "u_baseAvgNight")
        bindTex(10, noiseTex, compProg, "u_noise")

        GLES30.glUniform1i(loc(compProg, "u_hasTwin"), if (hasTwin) 1 else 0)
        GLES30.glUniform1i(loc(compProg, "u_hasNightTwin"), if (hasNightTwin) 1 else 0)
        GLES30.glUniform1i(loc(compProg, "u_hasBaseNight"), if (hasBaseNight) 1 else 0)
        GLES30.glUniform1i(loc(compProg, "u_hasDepth"), if (hasDepthMap) 1 else 0)
        GLES30.glUniform1i(loc(compProg, "u_depthOcclusion"), if (st.depthOcclusion) 1 else 0)
        GLES30.glUniform2f(loc(compProg, "u_resolution"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES30.glUniform2f(loc(compProg, "u_uvScale"), uvMap[0], uvMap[1])
        GLES30.glUniform2f(loc(compProg, "u_uvOffset"), uvMap[2], uvMap[3])
        GLES30.glUniform2f(loc(compProg, "u_twinOffset"), twinOffX, twinOffY)
        GLES30.glUniform1f(loc(compProg, "u_groundSnow"), smoothGround)
        GLES30.glUniform1f(loc(compProg, "u_nightBlend"), smoothNightBlend)
        GLES30.glUniform1f(loc(compProg, "u_haze"), st.haze)
        GLES30.glUniform1f(loc(compProg, "u_frost"), st.frost)
        GLES30.glUniform1f(loc(compProg, "u_horizon"), st.horizon)
        GLES30.glUniform1f(loc(compProg, "u_lightingAdapt"), st.lightingAdapt)
        GLES30.glUniform1i(loc(compProg, "u_splitCompare"), if (st.splitCompare) 1 else 0)
        GLES30.glUniform1f(loc(compProg, "u_splitPos"), st.splitPos)
        drawTo(sceneFbo, surfaceWidth, surfaceHeight)
    }

    private fun runAmbientAndAlignmentPass(st: SnowState) {
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, alignFbo)
            GLES30.glViewport(0, 0, alignW, alignH)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glUseProgram(blitProg)
            bindTex(0, bgTex[bgIdx], blitProg, "u_tex")
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            alignBuf.rewind()
            GLES30.glReadPixels(0, 0, alignW, alignH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, alignBuf)
            alignBuf.rewind()
            alignBuf.get(alignBytes)

            ambientEstimate = AutoCapturePolicy.computeEffectiveAmbientLuma(alignBytes, alignW, alignH, bottomUp = true)
            latestAmbientLuma = ambientEstimate

            val edges = baseEdges
            if (st.source == "camera" && hasTwin && edges != null && ambientEstimate >= 0.20f) {
                val liveEdges = AlignmentTracker.computeEdgeMap(alignBytes, alignW, alignH)
                val res = AlignmentTracker.estimateShiftAndScore(liveEdges, edges, alignW, alignH, 3)
                if (res.status == "nudged") {
                    consecutiveNudged++
                } else {
                    consecutiveNudged = 0
                    if (res.status == "shifted") {
                        targetOffX = res.dxUv
                        targetOffY = res.dyUv
                    } else {
                        targetOffX = 0f
                        targetOffY = 0f
                    }
                }
                onAlignmentChange?.invoke(res, consecutiveNudged)
            }
        } catch (_: Exception) {}
    }

    fun release() {
        savedViewExecutor.shutdown()
        oesSurface?.release()
        oesSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
    }

    private fun loc(prog: Int, name: String): Int =
        uniformLocations.getOrPut(prog) { HashMap() }.getOrPut(name) { GLES30.glGetUniformLocation(prog, name) }

    private fun bindTex(unit: Int, tex: Int, prog: Int, name: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(loc(prog, name), unit)
    }

    private fun readSourceFboAsJpeg(): ByteArray? {
        return try {
            val buf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            encodeJpeg(buf)
        } catch (_: Exception) {
            null
        }
    }

    /** [buf] holds a source-sized picture as read from the GPU, bottom row first. */
    private fun encodeJpeg(buf: ByteBuffer): ByteArray {
        val pixels = IntArray(srcW * srcH)
        val outPixels = IntArray(srcW * srcH)
        buf.rewind()
        buf.asIntBuffer().get(pixels)
        for (y in 0 until srcH) {
            val srcOff = y * srcW
            val dstOff = (srcH - 1 - y) * srcW
            for (x in 0 until srcW) {
                val c = pixels[srcOff + x]
                val r = c and 0xFF
                val g = (c shr 8) and 0xFF
                val b = (c shr 16) and 0xFF
                val a = (c shr 24) and 0xFF
                outPixels[dstOff + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(outPixels, srcW, srcH, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun cacheBaseEdgesFromBitmap(bmpBottomUp: Bitmap) {
        try {
            val scaled = Bitmap.createScaledBitmap(bmpBottomUp, alignW, alignH, true)
            val argb = if (scaled.config == Bitmap.Config.ARGB_8888) {
                scaled
            } else {
                scaled.copy(Bitmap.Config.ARGB_8888, false)
            }
            val buf = ByteBuffer.allocate(alignW * alignH * 4)
            argb.copyPixelsToBuffer(buf)
            if (argb !== scaled) argb.recycle()
            if (scaled !== bmpBottomUp) scaled.recycle()
            baseEdges = AlignmentTracker.computeEdgeMap(buf.array(), alignW, alignH)
            targetOffX = 0f
            targetOffY = 0f
            twinOffX = 0f
            twinOffY = 0f
            consecutiveNudged = 0
        } catch (_: Exception) {
            baseEdges = null
        }
    }

    private fun loadTwinOrDemoTextures() {
        staticMapsDirty = true
        val isPhoto = state.source == "photo"
        photoReady = isPhoto && loadFileTexture(photoTex, SceneFiles.photo(context.filesDir))
        if (isPhoto) {
            bgNeedsReset.set(true)
            sourceNeedsRedraw.set(true)
        }
        if (state.source == "demo" || (isPhoto && !photoReady)) {
            hasCustomDay = false
            hasCustomNight = false
            hasBaseNight = false
            hasDepthMap = false
            loadAssetTexture(baseSnapTex, "demo-clear.jpg", cacheEdges = true)
            hasTwin = loadAssetTexture(snowTwinTex, "demo-snow.jpg")
            hasNightTwin = loadAssetTexture(snowTwinNightTex, "demo-snow-night.jpg")
            hasLoadedTwin = hasTwin
            hasLoadedNightTwin = hasNightTwin
            hasLoadedDepth = hasDepthMap
            return
        }

        hasDepthMap = depthMapFile.exists() && loadFileTexture(depthMapTex, depthMapFile)

        val hasDayFile = snowTwinDayFile.exists()
        val hasNightFile = snowTwinNightFile.exists()
        when {
            !hasDayFile && !hasNightFile -> {
                hasTwin = false
                hasNightTwin = false
                hasBaseNight = false
                hasCustomDay = false
                hasCustomNight = false
                baseEdges = null
            }
            hasDayFile && hasNightFile -> {
                hasTwin = loadFileTexture(snowTwinTex, snowTwinDayFile)
                hasNightTwin = loadFileTexture(snowTwinNightTex, snowTwinNightFile)
                hasCustomDay = hasTwin
                hasCustomNight = hasNightTwin
                val loadedBase = (baseSnapFile.exists() && loadFileTexture(baseSnapTex, baseSnapFile, cacheEdges = true)) ||
                    (baseSnapNightFile.exists() && loadFileTexture(baseSnapTex, baseSnapNightFile, cacheEdges = true))
                if (!loadedBase) {
                    baseEdges = null
                    loadFileTexture(baseSnapTex, snowTwinDayFile, cacheEdges = false)
                }
                hasBaseNight = baseSnapNightFile.exists() && loadFileTexture(baseSnapNightTex, baseSnapNightFile)
            }
            hasDayFile -> {
                hasTwin = loadFileTexture(snowTwinTex, snowTwinDayFile)
                hasNightTwin = false
                hasBaseNight = false
                hasCustomDay = hasTwin
                hasCustomNight = false
                val loadedBase = baseSnapFile.exists() && loadFileTexture(baseSnapTex, baseSnapFile, cacheEdges = true)
                if (!loadedBase) {
                    baseEdges = null
                    loadFileTexture(baseSnapTex, snowTwinDayFile, cacheEdges = false)
                }
            }
            else -> {
                // Night-only custom twin: bind into both slots so the demo backyard never bleeds in
                val loaded = loadFileTexture(snowTwinNightTex, snowTwinNightFile) &&
                    loadFileTexture(snowTwinTex, snowTwinNightFile)
                hasTwin = loaded
                hasNightTwin = loaded
                hasCustomDay = false
                hasCustomNight = loaded
                val loadedBase = (baseSnapNightFile.exists() && loadFileTexture(baseSnapTex, baseSnapNightFile, cacheEdges = true)) ||
                    (baseSnapFile.exists() && loadFileTexture(baseSnapTex, baseSnapFile, cacheEdges = true))
                if (!loadedBase) {
                    baseEdges = null
                    loadFileTexture(baseSnapTex, snowTwinNightFile, cacheEdges = false)
                }
                hasBaseNight = baseSnapNightFile.exists() && loadFileTexture(baseSnapNightTex, baseSnapNightFile)
            }
        }
        hasLoadedTwin = hasTwin
        hasLoadedNightTwin = hasNightTwin
        hasLoadedDepth = hasDepthMap
    }

    private fun flipAndCapBitmap(src: Bitmap, maxWidth: Int = 1920, maxHeight: Int = 1080): Bitmap {
        val scale = minOf(
            1f,
            maxWidth.toFloat() / src.width.coerceAtLeast(1),
            maxHeight.toFloat() / src.height.coerceAtLeast(1),
        )
        val m = Matrix().apply { postScale(scale, -scale) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun loadAssetTexture(tex: Int, assetName: String, cacheEdges: Boolean = false): Boolean {
        return try {
            val bmp = context.assets.open(assetName).use { BitmapFactory.decodeStream(it) } ?: return false
            val flipped = flipAndCapBitmap(bmp, 1920, 1080)
            if (flipped !== bmp) bmp.recycle()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, flipped, 0)
            if (cacheEdges) cacheBaseEdgesFromBitmap(flipped)
            flipped.recycle()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun loadFileTexture(tex: Int, file: File, cacheEdges: Boolean = false): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 3840 || bounds.outHeight / sample > 2160) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = try {
                BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            } catch (_: OutOfMemoryError) {
                val retryOpts = BitmapFactory.Options().apply {
                    inSampleSize = (sample * 2).coerceAtLeast(2)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFile(file.absolutePath, retryOpts)
            } ?: return false
            val flipped = flipAndCapBitmap(bmp, 1920, 1080)
            if (flipped !== bmp) bmp.recycle()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, flipped, 0)
            if (cacheEdges) cacheBaseEdgesFromBitmap(flipped)
            flipped.recycle()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun createRgbaTex(w: Int, h: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        return ids[0]
    }

    private fun createFbo(tex: Int): Int {
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return fbos[0]
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw RuntimeException("Shader compile failed: $log")
        }
        return s
    }

    private fun createProgram(vert: String, frag: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vert)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, frag)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(p)
            GLES30.glDeleteProgram(p)
            throw RuntimeException("Program link failed: $log")
        }
        return p
    }

    companion object {
        private const val CAMERA_SILENT_NS = 10_000_000_000L
        private const val VIEW_FADE_NS = 60_000_000_000L
        private const val STEADY_READY_NS = 180_000_000_000L

        private const val FULLSCREEN_VERT = """#version 300 es
precision highp float;
out vec2 v_uv;
void main() {
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    v_uv = pos * 0.5 + 0.5;
    gl_Position = vec4(pos, 0.0, 1.0);
}
"""

        private const val BLIT_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_tex;
void main() { outColor = texture(u_tex, v_uv); }
"""

        private const val SRC_2D_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_tex;
uniform float u_time;
void main() {
    vec3 c = texture(u_tex, v_uv).rgb;
    float sweep = fract(u_time * 0.045);
    float cx = sweep * 1.8 - 0.4;
    float dist = length((v_uv - vec2(cx, 0.52)) * vec2(1.0, 0.65));
    float cloud = smoothstep(0.45, 0.05, dist) * (0.06 + 0.05 * (0.5 + 0.5 * sin(u_time * 0.25)));
    c *= (1.0 - cloud);
    outColor = vec4(c, 1.0);
}
"""

        private const val SRC_OES_FRAG = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform samplerExternalOES u_oes;
uniform mat4 u_stMatrix;
void main() {
    vec2 uv = (u_stMatrix * vec4(v_uv, 0.0, 1.0)).xy;
    outColor = vec4(texture(u_oes, clamp(uv, 0.0, 1.0)).rgb, 1.0);
}
"""

        private const val BG_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_prevBg;
uniform sampler2D u_video;
uniform float u_alpha;
uniform float u_settle;
void main() {
    vec3 prev = texture(u_prevBg, v_uv).rgb;
    vec3 curr = texture(u_video, v_uv).rgb;
    float diff = length(curr - prev);
    float moving = smoothstep(0.08, 0.22, diff);
    float a = (u_alpha >= 0.99) ? 1.0 : mix(u_alpha, u_alpha * 0.18, moving);
    vec3 delta = curr - prev;
    vec3 stepVec = delta * a;
    float minStep = (u_alpha >= 0.99) ? 0.0 : mix(1.0 / 255.0, u_settle / 255.0, moving);
    vec3 nudged = sign(delta) * max(abs(stepVec), min(abs(delta), vec3(minStep)));
    outColor = vec4(clamp(prev + nudged, 0.0, 1.0), 1.0);
}
"""

        // Exact 4x4 box reduction using four bilinear taps
        private const val BOX4_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_tex;
uniform vec2 u_texel;
void main() {
    vec3 c = texture(u_tex, v_uv + u_texel * vec2(-1.0, -1.0)).rgb;
    c += texture(u_tex, v_uv + u_texel * vec2(1.0, -1.0)).rgb;
    c += texture(u_tex, v_uv + u_texel * vec2(-1.0, 1.0)).rgb;
    c += texture(u_tex, v_uv + u_texel * vec2(1.0, 1.0)).rgb;
    outColor = vec4(c * 0.25, 1.0);
}
"""

        private const val AVG_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_tex;
vec3 blur5(sampler2D t, vec2 uv, vec2 s) {
    vec3 c = texture(t, uv).rgb * 0.36;
    c += texture(t, clamp(uv + vec2(s.x, 0.0), 0.0, 1.0)).rgb * 0.16;
    c += texture(t, clamp(uv - vec2(s.x, 0.0), 0.0, 1.0)).rgb * 0.16;
    c += texture(t, clamp(uv + vec2(0.0, s.y), 0.0, 1.0)).rgb * 0.16;
    c += texture(t, clamp(uv - vec2(0.0, s.y), 0.0, 1.0)).rgb * 0.16;
    return c;
}

void main() { outColor = vec4(blur5(u_tex, v_uv, vec2(0.045)), 1.0); }
"""

        // 9-tap coherent trimmed-mean + headlight/taillight spike cutout (solid cars, ignores swaying branches)
        private const val MOTION_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_live;
uniform sampler2D u_bg;
uniform vec2 u_texelSize;
uniform vec2 u_offset;
uniform float u_motionCutout;
float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
void main() {
    vec2 at = v_uv + u_offset;
    float motion = 0.0;
    if (u_motionCutout > 0.01) {
        vec2 ms = u_texelSize * 2.2;
        float sumD = 0.0;
        float maxD = 0.0;
        float hits = 0.0;
        for (int oy = -1; oy <= 1; oy++) {
            for (int ox = -1; ox <= 1; ox++) {
                vec2 suv = clamp(at + vec2(float(ox) * ms.x, float(oy) * ms.y), 0.0, 1.0);
                float d = length(texture(u_live, suv).rgb - texture(u_bg, suv).rgb);
                sumD += d;
                maxD = max(maxD, d);
                hits += step(0.075, d);
            }
        }
        float trimmed = (sumD - maxD) / 8.0;
        float coherence = smoothstep(2.0, 5.5, hits);
        float lo = mix(0.16, 0.068, u_motionCutout);
        float hi = mix(0.30, 0.145, u_motionCutout);
        float enable = smoothstep(0.0, 0.15, u_motionCutout);
        motion = smoothstep(lo, hi, trimmed) * coherence * enable;
        vec3 live = texture(u_live, at).rgb;
        vec3 bgCenter = texture(u_bg, at).rgb;
        float lumaJump = max(0.0, luma(live) - luma(bgCenter));
        float lightSpike = smoothstep(0.22, 0.38, max(length(live - bgCenter), lumaJump * 1.4)) * enable;
        motion = max(motion, lightSpike);
    }
    outColor = vec4(motion, 0.0, 0.0, 1.0);
}
"""

        // One-axis grow (u_sign = 1) or shrink (u_sign = -1) of a mask
        private const val MORPH_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_tex;
uniform vec2 u_step;
uniform float u_sign;
void main() {
    float m = -1.0;
    for (int i = -8; i <= 8; i++) m = max(m, u_sign * texture(u_tex, v_uv + u_step * float(i)).r);
    outColor = vec4(u_sign * m, 0.0, 0.0, 1.0);
}
"""

        // How often each area has been moving lately (4 updates per second): averaged over ~12 s
        private const val HABIT_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_prev;
uniform sampler2D u_density;
uniform float u_keep;
void main() {
    float stirring = smoothstep(0.004, 0.02, texture(u_density, v_uv).r);
    float prev = texture(u_prev, v_uv).r;
    outColor = vec4(mix(prev, stirring, 0.02) * u_keep, 0.0, 0.0, 1.0);
}
"""

        private const val MASK_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_motion;
uniform sampler2D u_closed;
uniform sampler2D u_detail;
uniform sampler2D u_density;
uniform sampler2D u_habit;
uniform sampler2D u_leafy;
uniform sampler2D u_scene;
uniform sampler2D u_liveCoarse;
uniform sampler2D u_sceneCoarse;
uniform sampler2D u_snowy;
uniform sampler2D u_live;
uniform vec2 u_twinOffset;
// The snowy image here, averaged over a few pixels
vec3 snowyArea() {
    vec3 c = vec3(0.0);
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++)
        c += textureLod(u_snowy, clamp(v_uv + u_twinOffset + vec2(float(x), float(y)) * vec2(0.002, 0.0035), 0.001, 0.999), 0.0).rgb;
    return c / 9.0;
}
// How far a colour is from plain snow, which is white, or blue in shade
float snowyColour(vec3 c) { return (max(c.r, c.g) - c.b) / max(max(c.r, max(c.g, c.b)), 0.05); }
// Grass stays greener than it is red or blue in sun and in shade; walls, roads, skin and most vehicles do not
float green(vec3 c) { return min(c.g - c.b, c.g - 0.9 * c.r) / max(c.g, 0.05); }
float saturation(vec3 c) {
    float hi = max(c.r, max(c.g, c.b));
    return (hi - min(c.r, min(c.g, c.b))) / max(hi, 0.05);
}
void main() {
    float stirring = smoothstep(0.30, 0.55, texture(u_habit, v_uv).r);
    float leafy = texture(u_leafy, v_uv).r;
    float fill = smoothstep(0.01, 0.05, texture(u_density, v_uv).r) * (1.0 - stirring) * (1.0 - smoothstep(0.10, 0.20, leafy));
    float moving = max(texture(u_motion, v_uv).r, texture(u_closed, v_uv).r * fill);

    // Wind only shuffles a plant's own colours around, while a vehicle changes the colour of the whole area. Where
    // plants are likely (colourful, finely textured or often stirring), movement must do that to cut the snow away.
    vec3 sceneCoarse = texture(u_sceneCoarse, v_uv).rgb;
    float plant = max(stirring, max(smoothstep(0.05, 0.12, leafy), smoothstep(0.10, 0.25, saturation(sceneCoarse))));
    float change = length(texture(u_liveCoarse, v_uv).rgb - sceneCoarse);
    // Elsewhere a much smaller change will do, but not none: a slight wobble of the camera moves sharp edges, such as
    // a lawn against a wall, without changing the colour of the area.
    moving *= smoothstep(mix(0.025, 0.06, plant), mix(0.055, 0.14, plant), change);

    // Colourful detail (leaves, tiles) may show; dark overhead wires would only blur against their snowy copies
    float detail = texture(u_detail, v_uv).r * 0.75 * smoothstep(0.06, 0.22, saturation(texture(u_scene, v_uv).rgb));
    // Never on solid snow: a lawn's edge is colourful and finely textured too, but it should stay covered
    vec3 snowy = snowyArea();
    float colour = snowyColour(snowy);
    detail *= smoothstep(0.05, 0.18, colour);

    // Grass that the snowy image shows as plain snow stays covered whatever the reason it seems to have changed: a
    // creeping shadow or a nudge of the camera. The area must normally be green, so that a green car on a road still
    // shows.
    float usual = green(texture(u_scene, v_uv).rgb);
    for (int i = 0; i < 8; i++) {
        float a = float(i) * 0.7854;
        usual = max(usual, green(texture(u_scene, v_uv + vec2(cos(a), sin(a) * 1.78) * 0.008).rgb));
    }
    float lawn = smoothstep(0.05, 0.12, green(texture(u_live, v_uv).rgb)) * smoothstep(0.05, 0.12, usual)
        * (1.0 - smoothstep(0.02, 0.10, colour)) * smoothstep(0.35, 0.50, dot(snowy, vec3(0.299, 0.587, 0.114)));
    outColor = vec4(max(moving, detail) * (1.0 - lawn), lawn, 0.0, 1.0);
}
"""

        // 5-tap dilated depth (gates cloud drift from punching holes in the sky & keeps dark night sky)
        private const val SKY_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_depthMap;
uniform vec2 u_texelSize;
float depthAt(vec2 uv) { return dot(texture(u_depthMap, clamp(uv, 0.001, 0.999)).rgb, vec3(0.299, 0.587, 0.114)); }
void main() {
    vec2 ds = u_texelSize * 3.0;
    float d = depthAt(v_uv);
    d = max(d, max(depthAt(v_uv + vec2(ds.x, 0.0)), depthAt(v_uv - vec2(ds.x, 0.0))));
    d = max(d, max(depthAt(v_uv + vec2(0.0, ds.y)), depthAt(v_uv - vec2(0.0, ds.y))));
    outColor = vec4(d, 0.0, 0.0, 1.0);
}
"""

        // R = snow drift pattern (media UV), G = window ice pattern (screen UV)
        private const val NOISE_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform float u_aspect;
float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}
float valueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(hash21(i), hash21(i + vec2(1.0, 0.0)), u.x),
        mix(hash21(i + vec2(0.0, 1.0)), hash21(i + vec2(1.0, 1.0)), u.x),
        u.y
    );
}
float fbm(vec2 p) {
    float s = 0.0; float a = 0.5;
    mat2 rot = mat2(0.8, 0.6, -0.6, 0.8);
    for (int i = 0; i < 4; i++) { s += a * valueNoise(p); p = rot * p * 2.04 + vec2(11.3, 7.1); a *= 0.5; }
    return s;
}
float ridgedFbm(vec2 p) {
    float s = 0.0; float a = 0.55;
    mat2 rot = mat2(0.8, 0.6, -0.6, 0.8);
    for (int i = 0; i < 3; i++) { float n = 1.0 - abs(valueNoise(p) * 2.0 - 1.0); s += a * n * n; p = rot * p * 2.1 + vec2(3.7, 9.2); a *= 0.48; }
    return s;
}
void main() {
    float drift = fbm(v_uv * vec2(7.5, 6.0) + vec2(2.1, 4.3));
    float ice = ridgedFbm(v_uv * vec2(u_aspect, 1.0) * 7.5 + vec2(4.2, 1.7));
    outColor = vec4(drift, ice, 0.0, 1.0);
}
"""

        private const val COMP_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;

uniform sampler2D u_video;
uniform sampler2D u_motion;
uniform sampler2D u_snowTwin;
uniform sampler2D u_snowTwinNight;
uniform sampler2D u_baseSnap;
uniform sampler2D u_baseSnapNight;
uniform sampler2D u_sky;
uniform sampler2D u_liveAvg;
uniform sampler2D u_baseAvg;
uniform sampler2D u_baseAvgNight;
uniform sampler2D u_noise;

uniform int u_hasTwin;
uniform int u_hasNightTwin;
uniform int u_hasBaseNight;
uniform int u_hasDepth;
uniform int u_depthOcclusion;
uniform vec2 u_resolution;
uniform vec2 u_uvScale;
uniform vec2 u_uvOffset;
uniform vec2 u_twinOffset;
uniform float u_groundSnow;
uniform float u_nightBlend;
uniform float u_haze;
uniform float u_frost;
uniform float u_horizon;
uniform float u_lightingAdapt;
uniform int u_splitCompare;
uniform float u_splitPos;

float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
    vec2 mUv = v_uv * u_uvScale + u_uvOffset;
    vec2 uv = clamp(mUv, 0.001, 0.999);
    vec2 twinUv = clamp(uv + u_twinOffset, 0.001, 0.999);
    vec3 live = texture(u_video, uv).rgb;

    if (u_splitCompare == 1 && v_uv.x < u_splitPos) {
        vec3 left = live;
        if (abs(v_uv.x - u_splitPos) * u_resolution.x < 2.0) left = mix(left, vec3(0.95, 0.97, 1.0), 0.85);
        outColor = vec4(left, 1.0);
        return;
    }

    float skyMask = 0.0;
    if (u_hasDepth == 1 && u_depthOcclusion == 1) {
        skyMask = (1.0 - smoothstep(0.02, 0.095, texture(u_sky, twinUv).r)) * smoothstep(0.22, 0.42, uv.y);
    }
    vec2 mask = texture(u_motion, uv).rg;
    float motion = mask.r * (1.0 - skyMask * 0.92);

    vec3 liveAvg = texture(u_liveAvg, uv).rgb;
    float drift = texture(u_noise, uv).r;
    vec3 scene = live;

    if (u_hasTwin == 1) {
        // Day-only and night-only frames (nearly all of them) skip the other slot's textures
        bool useDay = u_nightBlend < 0.999;
        bool useNight = u_nightBlend > 0.001;
        vec3 baseAvg = vec3(0.0);
        vec3 basePx = vec3(0.0);
        vec3 twinRaw = vec3(0.0);
        if (useDay || u_hasBaseNight == 0) {
            baseAvg = texture(u_baseAvg, twinUv).rgb;
            basePx = texture(u_baseSnap, twinUv).rgb;
        }
        if (useNight && u_hasBaseNight == 1) {
            baseAvg = mix(baseAvg, texture(u_baseAvgNight, twinUv).rgb, useDay ? u_nightBlend : 1.0);
            basePx = mix(basePx, texture(u_baseSnapNight, twinUv).rgb, useDay ? u_nightBlend : 1.0);
        }
        if (useDay || u_hasNightTwin == 0) {
            twinRaw = texture(u_snowTwin, twinUv).rgb;
        }
        if (useNight) {
            vec3 nightTwin = u_hasNightTwin == 1
                ? texture(u_snowTwinNight, twinUv).rgb
                : twinRaw * mix(vec3(0.86, 0.92, 1.04), vec3(0.42, 0.50, 0.66), smoothstep(0.32, 0.62, luma(liveAvg)));
            twinRaw = mix(twinRaw, nightTwin, useDay ? u_nightBlend : 1.0);
        }

        float twinLum = luma(twinRaw);
        float liveLum = max(0.04, luma(liveAvg));
        float baseLum = max(0.06, luma(baseAvg));
        float ratio = clamp(liveLum / baseLum, mix(0.58, 0.78, u_nightBlend), 1.06);
        float adapt = u_lightingAdapt * mix(0.65, u_hasNightTwin == 1 ? 0.22 : 0.45, u_nightBlend);
        float lumGain = mix(1.0, ratio, adapt);
        if (lumGain > 1.0) {
            float hlProtect = 1.0 - smoothstep(0.42, 0.82, twinLum) * 0.88;
            lumGain = 1.0 + (lumGain - 1.0) * hlProtect;
        }
        vec3 rawTint = (liveAvg + 0.18) / (baseAvg + 0.18);
        float tintLum = max(0.01, luma(rawTint));
        vec3 chromaTint = clamp(rawTint / tintLum, 0.92, 1.08);
        vec3 adapted = clamp(twinRaw * lumGain * mix(vec3(1.0), chromaTint, adapt * 0.28), 0.0, 1.0);

        float diff = clamp((twinLum - luma(basePx)) * mix(1.4, 2.2, u_nightBlend), -0.1, 0.8);
        float thr = clamp(0.60 - diff * 0.55 - (drift - 0.5) * 0.32 - (1.0 - uv.y) * 0.07, 0.02, 0.98);
        float accum = 0.0;
        if (u_groundSnow > 0.002) {
            accum = smoothstep(thr - 0.19, thr + 0.19, u_groundSnow * 1.24 - 0.08);
            accum = mix(accum, smoothstep(0.0, 0.15, u_groundSnow), smoothstep(0.68, 0.85, u_groundSnow));
        }
        accum = max(accum, mask.g * smoothstep(0.55, 0.75, u_groundSnow));
        accum *= (1.0 - motion);
        float skyNightKeep = skyMask * smoothstep(0.35, 0.75, u_nightBlend) * smoothstep(0.30, 0.12, luma(liveAvg)) * smoothstep(0.04, 0.18, luma(adapted) - luma(live));
        accum *= (1.0 - skyNightKeep * 0.94);
        float liveOverride = clamp(max(motion, skyNightKeep * 0.94), 0.0, 1.0);
        float brightDay = smoothstep(0.28, 0.58, luma(liveAvg));
        vec3 gradedBase = mix(live, live * vec3(0.32, 0.38, 0.54), u_nightBlend * 0.65 * brightDay * (1.0 - liveOverride));
        scene = mix(gradedBase, adapted, accum);
        scene = mix(scene, vec3(luma(scene)) * vec3(0.92, 0.97, 1.05), 0.14 * u_groundSnow * (1.0 - accum) * (1.0 - liveOverride));
    }

    if (u_haze > 0.005) {
        float hy = 1.0 - u_horizon;
        float band = exp(-pow((uv.y - hy) * 3.2, 2.0));
        float localNight = max(u_nightBlend, smoothstep(0.38, 0.14, luma(liveAvg)));
        float hazeScale = (u_hasTwin == 1) ? 0.24 : 0.36;
        float amt = clamp((band * 0.78 + smoothstep(0.10, 0.95, uv.y) * 0.05) * u_haze * hazeScale * (1.0 - skyMask * 0.55) * (1.0 - motion * 0.80), 0.0, 0.34);
        vec3 dayMist = vec3(0.74, 0.80, 0.88) * mix(0.72, 1.0, smoothstep(0.20, 0.65, luma(liveAvg)));
        vec3 nightMist = vec3(0.08, 0.11, 0.18);
        vec3 mistCol = mix(dayMist, nightMist, localNight * 0.95);
        scene = mix(scene, mistCol, amt);
    }

    if (u_frost > 0.005) {
        vec2 c = v_uv - 0.5;
        float corner = smoothstep(0.32, 0.82, length(c * vec2(1.12, 1.25)));
        float edge = min(min(v_uv.x, 1.0 - v_uv.x) * 1.15, min(v_uv.y, 1.0 - v_uv.y)) - corner * 0.14;
        float ice = texture(u_noise, v_uv).g;
        float reach = u_frost * 0.34;
        float fm = clamp(smoothstep(reach, reach * 0.12 - 0.08, edge - (ice - 0.5) * 0.18) * (0.45 + u_frost * 0.55), 0.0, 0.86);
        vec3 dayIce = mix(vec3(0.76, 0.85, 0.96), vec3(0.95, 0.98, 1.0), ice);
        vec3 nightIce = mix(vec3(0.18, 0.25, 0.38), vec3(0.55, 0.66, 0.82), ice);
        scene = mix(scene, mix(dayIce, nightIce, u_nightBlend * 0.85), fm * 0.80);
    }

    if (u_splitCompare == 1 && abs(v_uv.x - u_splitPos) * u_resolution.x < 2.0) {
        scene = mix(scene, vec3(0.95, 0.97, 1.0), 0.85);
    }

    outColor = vec4(scene, 1.0);
}
"""

        // Single-draw-call instanced snow particles with swirling eddies, velocity-aligned blur, 3D depth occlusion & wide night light-spill cones
        private const val PARTICLE_VERT = """#version 300 es
precision highp float;
uniform float u_aspect;
uniform float u_time;
uniform float u_snowfall;
uniform float u_fallOffset;
uniform float u_windOffset;
uniform float u_wind;
uniform float u_flakeSize;
uniform float u_nightBlend;
uniform sampler2D u_video;
uniform sampler2D u_snowTwin;
uniform sampler2D u_snowTwinNight;
uniform sampler2D u_depthMap;
uniform int u_hasTwin;
uniform int u_hasNightTwin;
uniform int u_hasDepth;
uniform int u_depthOcclusion;
uniform vec2 u_uvScale;
uniform vec2 u_uvOffset;
uniform vec2 u_twinOffset;
uniform int u_splitCompare;
uniform float u_splitPos;
out vec2 v_local;
flat out float v_alpha;
flat out float v_soft;
flat out float v_seed;
flat out float v_tumble;
flat out vec3 v_color;

vec3 tap(sampler2D t, vec2 uv) { return textureLod(t, clamp(uv, 0.001, 0.999), 0.0).rgb; }
float hash(float n) { return fract(sin(n) * 43758.5453123); }

void main() {
    float id = float(gl_InstanceID);
    float r1 = hash(id * 1.13 + 0.7);
    float r2 = hash(id * 2.37 + 1.9);
    float r3 = hash(id * 3.71 + 4.3);
    float r4 = hash(id * 5.19 + 8.1);
    float r5 = hash(id * 7.41 + 2.9);

    // Apparent scale (1 = a couple of metres from the window). A view widens with distance, so most flakes are
    // far away: small and slow. Only a few pass close by, and none sit on the lens.
    float near = 0.12 / sqrt(1.0 - r4 * (1.0 - 0.0144));
    float depth = mix(0.08, 0.88, pow(clamp((near - 0.12) / 0.88, 0.0, 1.0), 0.45));

    // Shared waves read as a pattern at a smooth frame rate, so each flake has its own fall speed, a new column on
    // every fall and an uneven wander, with only a faint shared eddy
    float speedMult = 1.45 * near * (0.82 + 0.36 * r3);
    float windMult = 1.35 * near * (0.55 + 0.90 * r5);
    float fall = r2 - u_fallOffset * speedMult;
    float cycle = mod(floor(fall), 512.0);
    float w1 = 0.45 + r3 * 0.65;
    float w2 = 1.10 + r5 * 1.25;
    float p1 = r2 * 6.28318;
    float p2 = r1 * 6.28318;
    float amp = 0.038 * near;
    float wander = amp * (sin(u_time * w1 + p1) + 0.42 * sin(u_time * w2 + p2));
    float wanderVel = amp * (w1 * cos(u_time * w1 + p1) + 0.42 * w2 * cos(u_time * w2 + p2));
    float eddy = 0.010 * near * sin(r1 * 31.0 + u_time * 0.21);
    // Wrap just outside the picture so flakes never pop at an edge
    float x = mix(-0.03, 1.03, fract(r1 + cycle * 0.618034 + u_windOffset * windMult)) + wander + eddy;
    float y = mix(-0.03, 1.03, fract(fall));

    vec2 corner = vec2((gl_VertexID & 1) == 0 ? -1.0 : 1.0, (gl_VertexID & 2) == 0 ? -1.0 : 1.0);
    v_seed = r5;
    v_tumble = u_time * (0.8 + r3 * 1.8) + r1 * 6.28318;
    // Tumbling squash is constant per flake
    v_local = vec2(corner.x / mix(0.68, 1.0, abs(cos(v_tumble * 0.92))), corner.y);

    float baseRadius = max(0.0018, 0.0125 * near);
    baseRadius *= (0.68 + u_flakeSize * 0.72) * (0.76 + r5 * 0.52);

    float vx = (u_wind * 0.42 * windMult + cos(u_time * (0.8 + r3 * 1.4) + r2 * 6.28318) * 0.08) * (0.6 + 0.6 * depth);
    float vy = -(0.28 + u_snowfall * 0.25 + abs(u_wind) * 0.12) * speedMult;
    float stretch = 1.0 + clamp(length(vec2(vx, vy)) * (1.25 + u_nightBlend * 0.75), 0.0, 2.5);
    // Streaks point the way the flake really travels
    vx = (u_wind * 0.42 * windMult + wanderVel) * u_aspect;
    float ang = atan(vx, max(0.05, -vy));

    vec2 scaled = vec2(corner.x * baseRadius, corner.y * baseRadius * stretch);
    vec2 rot = vec2(scaled.x * cos(ang) - scaled.y * sin(ang), scaled.x * sin(ang) + scaled.y * cos(ang));
    rot.x /= max(1.0, u_aspect);

    gl_Position = vec4(vec2(x, y) * 2.0 - 1.0 + rot, 0.0, 1.0);

    float fadeIn = smoothstep(0.0, 0.16, u_snowfall);
    v_alpha = mix(0.42, 0.88, depth) * fadeIn;
    v_soft = mix(0.36, 0.20, depth);

    // Occlusion and lighting are constant across a flake, so they are sampled once per flake, not per pixel
    vec2 mUv = clamp(vec2(x, y) * u_uvScale + u_uvOffset, 0.001, 0.999);
    float sceneClose = 0.0;
    if (u_hasDepth == 1 && u_depthOcclusion == 1) {
        vec2 dUv = clamp(mUv + u_twinOffset, 0.001, 0.999);
        sceneClose = dot(tap(u_depthMap, dUv), vec3(0.299, 0.587, 0.114));
        float occ = smoothstep(-0.07, 0.07, depth - sceneClose * 0.88);
        v_alpha *= occ;
    }
    float inSky = (u_hasDepth == 1 && u_depthOcclusion == 1)
        ? (1.0 - smoothstep(0.02, 0.095, sceneClose)) * smoothstep(0.22, 0.42, mUv.y)
        : 0.0;

    // 5-tap wide light spill so flakes flash warmly in porch lights & streetlamps and stay subtle against dark night sky
    vec2 sp = vec2(0.032, 0.045);
    vec3 spill = tap(u_video, mUv) * 0.36
               + (tap(u_video, mUv + vec2(-sp.x, 0.0))
                + tap(u_video, mUv + vec2(sp.x, 0.0))
                + tap(u_video, mUv + vec2(0.0, sp.y))
                + tap(u_video, mUv + vec2(0.0, -sp.y))) * 0.16;

    if (u_hasNightTwin == 1 && u_nightBlend > 0.01) {
        vec3 nC = tap(u_snowTwinNight, mUv);
        vec3 nSp = (tap(u_snowTwinNight, mUv + vec2(sp.x, 0.0))
                  + tap(u_snowTwinNight, mUv + vec2(-sp.x, 0.0))) * 0.5;
        spill = mix(spill, nC * 0.55 + nSp * 0.45, u_nightBlend * 0.30 * (1.0 - inSky));
    } else if (u_hasTwin == 1 && u_nightBlend > 0.01) {
        spill = mix(spill, tap(u_snowTwin, mUv) * vec3(0.24, 0.30, 0.44), u_nightBlend * 0.25 * (1.0 - inSky));
    }

    float lum = dot(spill, vec3(0.299, 0.587, 0.114));
    float warm = clamp((spill.r - spill.b) * 1.65, 0.0, 1.0);
    float lightCone = smoothstep(0.10, 0.58, lum);

    vec3 dayCol = vec3(0.96, 0.98, 1.0);
    vec3 nightCool = mix(vec3(0.28, 0.35, 0.48), vec3(0.84, 0.90, 0.98), lightCone);
    vec3 nightCol = mix(nightCool, vec3(1.0, 0.87, 0.64), warm * 0.78 * smoothstep(0.12, 0.52, lum));
    float nearAmbient = depth > 0.76 ? 0.14 : 0.0;
    float nightAlpha = mix(1.0, clamp(mix(0.18, 0.98, lightCone) + nearAmbient, 0.0, 1.0), u_nightBlend);
    v_color = mix(dayCol, nightCol, u_nightBlend);
    v_alpha *= nightAlpha;

    // Collapse invisible flakes so they cost no fill
    if (v_alpha < 0.008 || (u_splitCompare == 1 && x < u_splitPos)) gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
}
"""

        private const val PARTICLE_FRAG = """#version 300 es
precision highp float;
in vec2 v_local;
flat in float v_alpha;
flat in float v_soft;
flat in float v_seed;
flat in float v_tumble;
flat in vec3 v_color;
out vec4 outColor;
void main() {
    // Tumbling organic 3/5-lobe snow clump silhouette
    float d = length(v_local);
    float fa = atan(v_local.y, v_local.x) + v_tumble * 0.38;
    d /= max(0.55, 1.0 + 0.19 * sin(fa * 3.0 + v_seed * 6.28318) + 0.10 * cos(fa * 5.0 - v_seed * 11.3));
    float a = smoothstep(1.0, v_soft, d) * v_alpha;
    if (a < 0.008) discard;
    outColor = vec4(v_color, a);
}
"""
    }
}
