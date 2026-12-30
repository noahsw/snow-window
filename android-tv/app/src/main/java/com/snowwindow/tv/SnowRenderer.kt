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
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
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
 * Locked-60fps OpenGL ES 3.0 renderer optimized for Sony Bravia Android TV GPUs (1080p surface -> X1/XR 4K upscale).
 * Supports both AI Snow Twin mode and Real-Time GPU Snow Shader mode plus 1,400 instanced volumetric snow particles.
 */
class SnowRenderer(
    private val context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onAmbientUpdate: ((Float, Float) -> Unit)? = null,
) : GLSurfaceView.Renderer {

    private val snowTwinFile get() = File(context.filesDir, "snow-twin.img")
    private val baseSnapFile get() = File(context.filesDir, "base-snapshot.img")

    @Volatile private var state = SnowState()
    @Volatile private var gustTarget = 0f
    @Volatile private var gustVelocity = 0f
    @Volatile private var reloadTwinPending = AtomicBoolean(false)
    @Volatile private var bgNeedsReset = AtomicBoolean(true)

    // Snapshot capture handshake
    private val snapshotLatchRef = AtomicReference<CountDownLatch?>(null)
    private val snapshotBytesRef = AtomicReference<ByteArray?>(null)

    private var surfaceWidth = 1920
    private var surfaceHeight = 1080

    private val srcW = 1280
    private val srcH = 720
    private val bgW = 640
    private val bgH = 360
    private val particleCount = 1400

    private var vao = 0
    private var src2dProg = 0
    private var srcOesProg = 0
    private var bgProg = 0
    private var compProg = 0
    private var partProg = 0

    private var demoClearTex = 0
    private var baseSnapTex = 0
    private var snowTwinTex = 0
    private var oesTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var oesSurface: Surface? = null
    private val frameAvailable = AtomicBoolean(false)
    private val stMatrix = FloatArray(16)

    private var sourceTex = 0
    private var sourceFbo = 0
    private val bgTex = IntArray(2)
    private val bgFbo = IntArray(2)
    private var bgIdx = 0
    private var hasTwin = false

    private var startNs = System.nanoTime()
    private var lastNs = System.nanoTime()
    private var fallOffset = 0f
    private var windOffset = 0f
    private var smoothGround = 0.78f

    fun updateState(newState: SnowState) {
        val srcChanged = newState.source != state.source
        state = newState
        if (srcChanged) bgNeedsReset.set(true)
    }

    fun triggerGust(strength: Float = 0.95f, direction: Float = 1f) {
        gustTarget = (strength * direction).coerceIn(-1.6f, 1.6f)
    }

    fun currentGust(): Float = abs(gustVelocity)

    fun requestTwinReload() {
        reloadTwinPending.set(true)
    }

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

        src2dProg = createProgram(FULLSCREEN_VERT, SRC_2D_FRAG)
        srcOesProg = createProgram(FULLSCREEN_VERT, SRC_OES_FRAG)
        bgProg = createProgram(FULLSCREEN_VERT, BG_FRAG)
        compProg = createProgram(FULLSCREEN_VERT, COMP_FRAG)
        partProg = createProgram(PARTICLE_VERT, PARTICLE_FRAG)

        sourceTex = createRgbaTex(srcW, srcH)
        sourceFbo = createFbo(sourceTex)
        for (i in 0..1) {
            bgTex[i] = createRgbaTex(bgW, bgH)
            bgFbo[i] = createFbo(bgTex[i])
        }

        demoClearTex = createRgbaTex(1, 1)
        baseSnapTex = createRgbaTex(1, 1)
        snowTwinTex = createRgbaTex(1, 1)

        loadAssetTexture(demoClearTex, "demo-clear.jpg")
        loadTwinOrDemoTextures()

        // External OES SurfaceTexture for zero-copy Tapo C120 hardware decode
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
        smoothGround = state.effectiveGroundSnow()
        bgNeedsReset.set(true)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        val nowNs = System.nanoTime()
        val dt = ((nowNs - lastNs) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.1f)
        val t = ((nowNs - startNs) / 1_000_000_000.0).toFloat()
        lastNs = nowNs

        val st = state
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

        if (frameAvailable.getAndSet(false)) {
            try {
                surfaceTexture?.updateTexImage()
                surfaceTexture?.getTransformMatrix(stMatrix)
            } catch (_: Exception) {}
        }

        GLES30.glBindVertexArray(vao)

        // Pass 1: Normalize current video source (Tapo OES or Demo 2D) into sourceFbo (bottom-left UV = 0,0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sourceFbo)
        GLES30.glViewport(0, 0, srcW, srcH)
        GLES30.glDisable(GLES30.GL_BLEND)
        if (st.source == "tapo") {
            GLES30.glUseProgram(srcOesProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(srcOesProg, "u_oes"), 0)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(srcOesProg, "u_stMatrix"), 1, false, stMatrix, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        } else {
            GLES30.glUseProgram(src2dProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, demoClearTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(src2dProg, "u_tex"), 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(src2dProg, "u_time"), t)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }

        // Optional Snapshot Readback for AI Snow Twin Wizard
        val latch = snapshotLatchRef.getAndSet(null)
        if (latch != null) {
            snapshotBytesRef.set(readSourceFboAsJpeg())
            latch.countDown()
        }

        // Pass 2: Temporal background ping-pong FBO update
        val nextBg = 1 - bgIdx
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bgFbo[nextBg])
        GLES30.glViewport(0, 0, bgW, bgH)
        GLES30.glUseProgram(bgProg)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bgTex[bgIdx])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProg, "u_prevBg"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(bgProg, "u_video"), 1)
        val resetNow = bgNeedsReset.getAndSet(false)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(bgProg, "u_alpha"), if (resetNow) 1.0f else 0.015f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        bgIdx = nextBg

        // Pass 3: Ground snow composite (Twin or Shader) + haze + frost + split compare
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES30.glUseProgram(compProg)
        bindTex(0, sourceTex, compProg, "u_video")
        bindTex(1, bgTex[bgIdx], compProg, "u_bg")
        bindTex(2, snowTwinTex, compProg, "u_snowTwin")
        bindTex(3, baseSnapTex, compProg, "u_baseSnap")

        GLES30.glUniform1i(GLES30.glGetUniformLocation(compProg, "u_engineMode"), if (st.engineMode == "shader") 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compProg, "u_hasTwin"), if (hasTwin) 1 else 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(compProg, "u_resolution"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES30.glUniform2f(GLES30.glGetUniformLocation(compProg, "u_texelSize"), 1f / srcW, 1f / srcH)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_time"), t)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_groundSnow"), smoothGround)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_haze"), st.haze)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_frost"), st.frost)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_horizon"), st.horizon)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_motionCutout"), st.motionCutout)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_lightingAdapt"), st.lightingAdapt)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compProg, "u_splitCompare"), if (st.splitCompare) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compProg, "u_splitPos"), st.splitPos)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Pass 4: 1,400 instanced GPU volumetric snowflakes in ONE draw call
        if (st.snowfall > 0.005f) {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glUseProgram(partProg)
            val activeCount = (particleCount * (0.18f + st.snowfall * 0.82f)).toInt().coerceIn(0, particleCount)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_aspect"), surfaceWidth.toFloat() / surfaceHeight.toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_time"), t)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_fallOffset"), fallOffset)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_windOffset"), windOffset)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_wind"), effWind)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_flakeSize"), st.flakeSize)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(partProg, "u_splitCompare"), if (st.splitCompare) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(partProg, "u_splitPos"), st.splitPos)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, activeCount)
            GLES30.glDisable(GLES30.GL_BLEND)
        }

        onAmbientUpdate?.invoke(st.wind, abs(gustVelocity))
    }

    fun release() {
        oesSurface?.release()
        oesSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
    }

    private fun bindTex(unit: Int, tex: Int, prog: Int, name: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, name), unit)
    }

    private fun readSourceFboAsJpeg(): ByteArray? {
        return try {
            val buf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            val pixels = IntArray(srcW * srcH)
            val outPixels = IntArray(srcW * srcH)
            buf.rewind()
            buf.asIntBuffer().get(pixels)
            // Flip rows vertically and swap ABGR->ARGB for Android Bitmap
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
            baos.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun loadTwinOrDemoTextures() {
        val loadedCustomSnow = if (snowTwinFile.exists()) loadFileTexture(snowTwinTex, snowTwinFile) else false
        if (loadedCustomSnow) {
            val loadedBase = if (baseSnapFile.exists()) loadFileTexture(baseSnapTex, baseSnapFile) else false
            if (!loadedBase) loadAssetTexture(baseSnapTex, "demo-clear.jpg")
            hasTwin = true
        } else {
            loadAssetTexture(baseSnapTex, "demo-clear.jpg")
            hasTwin = loadAssetTexture(snowTwinTex, "demo-snow.jpg")
        }
    }

    private fun flipVertical(src: Bitmap): Bitmap {
        val m = Matrix().apply { postScale(1f, -1f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
    }

    private fun loadAssetTexture(tex: Int, assetName: String): Boolean {
        return try {
            val bmp = context.assets.open(assetName).use { BitmapFactory.decodeStream(it) } ?: return false
            val flipped = flipVertical(bmp)
            if (flipped !== bmp) bmp.recycle()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, flipped, 0)
            flipped.recycle()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun loadFileTexture(tex: Int, file: File): Boolean {
        return try {
            val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return false
            val flipped = flipVertical(bmp)
            if (flipped !== bmp) bmp.recycle()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, flipped, 0)
            flipped.recycle()
            true
        } catch (_: Exception) {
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
        private const val FULLSCREEN_VERT = """#version 300 es
precision highp float;
out vec2 v_uv;
void main() {
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    v_uv = pos * 0.5 + 0.5;
    gl_Position = vec4(pos, 0.0, 1.0);
}
"""

        // Animated Demo Backyard blit (subtle drifting cloud shadow proves live lighting tracking!)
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
void main() {
    outColor = vec4(mix(texture(u_prevBg, v_uv).rgb, texture(u_video, v_uv).rgb, u_alpha), 1.0);
}
"""

        private const val COMP_FRAG = """#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;

uniform sampler2D u_video;
uniform sampler2D u_bg;
uniform sampler2D u_snowTwin;
uniform sampler2D u_baseSnap;

uniform int u_engineMode;
uniform int u_hasTwin;
uniform vec2 u_resolution;
uniform vec2 u_texelSize;
uniform float u_time;
uniform float u_groundSnow;
uniform float u_haze;
uniform float u_frost;
uniform float u_horizon;
uniform float u_motionCutout;
uniform float u_lightingAdapt;
uniform int u_splitCompare;
uniform float u_splitPos;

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
float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

vec3 blur5(sampler2D t, vec2 uv, vec2 s) {
    vec3 c = texture(t, uv).rgb * 0.36;
    c += texture(t, clamp(uv + vec2(s.x, 0.0), 0.0, 1.0)).rgb * 0.16;
    c += texture(t, clamp(uv - vec2(s.x, 0.0), 0.0, 1.0)).rgb * 0.16;
    c += texture(t, clamp(uv + vec2(0.0, s.y), 0.0, 1.0)).rgb * 0.16;
    c += texture(t, clamp(uv - vec2(0.0, s.y), 0.0, 1.0)).rgb * 0.16;
    return c;
}

void main() {
    vec2 uv = clamp(v_uv, 0.001, 0.999);
    vec3 live = texture(u_video, uv).rgb;

    if (u_splitCompare == 1 && v_uv.x < u_splitPos) {
        float distLine = abs(v_uv.x - u_splitPos) * u_resolution.x;
        vec3 left = live;
        if (distLine < 2.0) left = mix(left, vec3(0.95, 0.97, 1.0), 0.85);
        outColor = vec4(left, 1.0);
        return;
    }

    float motion = 0.0;
    if (u_motionCutout > 0.01) {
        vec2 ms = u_texelSize * 2.5;
        float d = length(live - texture(u_bg, uv).rgb);
        d += length(texture(u_video, clamp(uv + vec2(ms.x, 0.0), 0.0, 1.0)).rgb - texture(u_bg, clamp(uv + vec2(ms.x, 0.0), 0.0, 1.0)).rgb);
        d += length(texture(u_video, clamp(uv - vec2(ms.x, 0.0), 0.0, 1.0)).rgb - texture(u_bg, clamp(uv - vec2(ms.x, 0.0), 0.0, 1.0)).rgb);
        motion = smoothstep(0.075, 0.21, d / 3.0) * u_motionCutout;
    }

    float drift = fbm(uv * vec2(7.5, 6.0) + vec2(2.1, 4.3));
    vec3 scene = live;

    if (u_engineMode == 0 && u_hasTwin == 1) {
        vec3 twinRaw = texture(u_snowTwin, uv).rgb;
        vec3 liveAvg = blur5(u_video, uv, vec2(0.045));
        vec3 baseAvg = blur5(u_baseSnap, uv, vec2(0.045));
        float ratio = clamp(max(0.04, luma(liveAvg)) / max(0.04, luma(baseAvg)), 0.30, 1.65);
        vec3 relTint = clamp((liveAvg + 0.08) / (baseAvg + 0.08), 0.65, 1.45);
        float lumRatio = mix(1.0, ratio, u_lightingAdapt);
        vec3 adapted = clamp(twinRaw * mix(vec3(lumRatio), relTint * 0.98, u_lightingAdapt * 0.45), 0.0, 1.0);

        float diff = clamp((luma(twinRaw) - luma(texture(u_baseSnap, uv).rgb)) * 1.4, -0.1, 0.8);
        float thr = clamp(0.68 - diff * 0.55 - (drift - 0.5) * 0.36 - (1.0 - uv.y) * 0.16, 0.02, 0.98);
        float accum = 0.0;
        if (u_groundSnow > 0.002) {
            accum = smoothstep(thr - 0.19, thr + 0.19, u_groundSnow * 1.24 - 0.08);
            accum = mix(accum, smoothstep(0.0, 0.15, u_groundSnow), smoothstep(0.82, 1.0, u_groundSnow));
        }
        accum *= (1.0 - motion * 0.92);
        scene = mix(live, adapted, accum);
        scene = mix(scene, vec3(luma(scene)) * vec3(0.92, 0.97, 1.05), 0.18 * u_groundSnow * (1.0 - accum * 0.5));
    } else {
        float lum = luma(live);
        float maxC = max(live.r, max(live.g, live.b));
        float minC = min(live.r, min(live.g, live.b));
        float sat = maxC > 0.001 ? (maxC - minC) / maxC : 0.0;
        float hy = 1.0 - u_horizon;
        float below = 1.0 - smoothstep(hy - 0.16, hy + 0.09, uv.y);
        float sky = smoothstep(0.56, 0.78, lum) * (1.0 - smoothstep(0.18, 0.42, sat)) * smoothstep(hy - 0.18, hy + 0.04, uv.y);
        vec2 dx = vec2(u_texelSize.x * 2.0, 0.0);
        vec2 dy = vec2(0.0, u_texelSize.y * 2.0);
        float gY = abs(luma(texture(u_video, clamp(uv + dy, 0.0, 1.0)).rgb) - luma(texture(u_video, clamp(uv - dy, 0.0, 1.0)).rgb));
        float gX = abs(luma(texture(u_video, clamp(uv + dx, 0.0, 1.0)).rgb) - luma(texture(u_video, clamp(uv - dx, 0.0, 1.0)).rgb));
        float ledge = smoothstep(0.035, 0.16, gY - gX * 0.75) * smoothstep(0.22, 0.72, lum + 0.15);
        float green = smoothstep(-0.02, 0.09, live.g - live.r * 0.92) * smoothstep(-0.03, 0.09, live.g - live.b * 0.95);
        float ground = smoothstep(hy + 0.04, 0.14, uv.y);
        float affinity = (ground * (0.58 + green * 0.65) + ledge * 0.92) * below * clamp(1.0 - sky * 0.95, 0.0, 1.0);
        float mask = smoothstep(0.58 - u_groundSnow * 0.66 - (drift - 0.5) * 0.30, 0.86 - u_groundSnow * 0.58, affinity * (0.55 + u_groundSnow * 0.65));
        mask = max(mask, smoothstep(0.18, 0.95, u_groundSnow) * green * below * (0.45 + drift * 0.55));
        mask *= (1.0 - motion * 0.92);
        vec3 snowCol = mix(vec3(0.57, 0.67, 0.82), vec3(0.95, 0.97, 1.0), smoothstep(0.08, 0.72, lum * 1.15));
        vec3 graded = mix(live, vec3(lum) * vec3(0.91, 0.96, 1.05), 0.28 * u_groundSnow + 0.08);
        scene = mix(graded, snowCol, clamp(mask, 0.0, 0.94));
    }

    if (u_haze > 0.005) {
        float hy = 1.0 - u_horizon;
        float band = exp(-pow((uv.y - hy) * 2.5, 2.0));
        float amt = clamp((band * 0.78 + smoothstep(0.05, 0.95, uv.y) * 0.32) * u_haze * 0.70, 0.0, 0.75);
        scene = mix(scene, vec3(0.82, 0.87, 0.94), amt);
    }

    if (u_frost > 0.005) {
        vec2 c = v_uv - 0.5;
        vec2 asp = vec2(u_resolution.x / max(1.0, u_resolution.y), 1.0);
        float corner = smoothstep(0.32, 0.82, length(c * vec2(1.12, 1.25)));
        float edge = min(min(v_uv.x, 1.0 - v_uv.x) * 1.15, min(v_uv.y, 1.0 - v_uv.y)) - corner * 0.14;
        float ice = ridgedFbm(v_uv * asp * 7.5 + vec2(4.2, 1.7));
        float reach = u_frost * 0.34;
        float fm = clamp(smoothstep(reach, reach * 0.12 - 0.08, edge - (ice - 0.5) * 0.18) * (0.45 + u_frost * 0.55), 0.0, 0.86);
        vec3 iceCol = mix(vec3(0.76, 0.85, 0.96), vec3(0.95, 0.98, 1.0), ice);
        scene = mix(scene, iceCol, fm * 0.80);
    }

    if (u_splitCompare == 1 && abs(v_uv.x - u_splitPos) * u_resolution.x < 2.0) {
        scene = mix(scene, vec3(0.95, 0.97, 1.0), 0.85);
    }

    outColor = vec4(scene, 1.0);
}
"""

        // Single-draw-call instanced snow particles (far mist -> mid tumble -> foreground bokeh)
        private const val PARTICLE_VERT = """#version 300 es
precision highp float;
uniform float u_aspect;
uniform float u_time;
uniform float u_fallOffset;
uniform float u_windOffset;
uniform float u_wind;
uniform float u_flakeSize;
out vec2 v_local;
out float v_alpha;
out float v_soft;
out float v_screenX;

float hash(float n) { return fract(sin(n) * 43758.5453123); }

void main() {
    float id = float(gl_InstanceID);
    float r1 = hash(id * 1.13 + 0.7);
    float r2 = hash(id * 2.37 + 1.9);
    float r3 = hash(id * 3.71 + 4.3);
    float r4 = hash(id * 5.19 + 8.1);

    // Depth tier: most flakes far/mid, ~7% large foreground lens bokeh
    float depth = (r4 > 0.93) ? (0.85 + r1 * 0.15) : (0.12 + r4 * 0.72);
    float speedMult = mix(0.28, 1.85, depth);
    float windMult = mix(0.18, 1.75, depth);

    float x = fract(r1 + u_windOffset * windMult + sin(u_time * (0.7 + r3 * 1.3) + r2 * 6.28) * 0.025 * (0.4 + depth));
    float y = fract(r2 - u_fallOffset * speedMult);

    vec2 corner = vec2((gl_VertexID & 1) == 0 ? -1.0 : 1.0, (gl_VertexID & 2) == 0 ? -1.0 : 1.0);
    v_local = corner;
    v_screenX = x;

    float baseRadius = mix(0.0028, 0.022, depth * depth) * (0.65 + u_flakeSize * 0.75);
    float stretch = 1.0 + clamp(abs(u_wind) * 1.05 * depth, 0.0, 1.4);
    float ang = -atan(u_wind * 0.58, 1.0);
    vec2 scaled = vec2(corner.x * baseRadius, corner.y * baseRadius * stretch);
    vec2 rot = vec2(scaled.x * cos(ang) - scaled.y * sin(ang), scaled.x * sin(ang) + scaled.y * cos(ang));
    rot.x /= max(1.0, u_aspect);

    vec2 centerClip = vec2(x, y) * 2.0 - 1.0;
    gl_Position = vec4(centerClip + rot, 0.0, 1.0);

    v_alpha = (r4 > 0.93) ? (0.16 + 0.18 * r3) : mix(0.26, 0.82, depth);
    v_soft = (r4 > 0.93) ? 0.06 : mix(0.32, 0.22, depth);
}
"""

        private const val PARTICLE_FRAG = """#version 300 es
precision highp float;
in vec2 v_local;
in float v_alpha;
in float v_soft;
in float v_screenX;
uniform int u_splitCompare;
uniform float u_splitPos;
out vec4 outColor;
void main() {
    if (u_splitCompare == 1 && v_screenX < u_splitPos) discard;
    float d = length(v_local);
    float a = smoothstep(1.0, v_soft, d) * v_alpha;
    if (a < 0.01) discard;
    outColor = vec4(0.96, 0.98, 1.0, a);
}
"""
    }
}
