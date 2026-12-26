package com.reellits.app.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.core.CubeLut
import com.reellits.app.core.CurveChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-surface shared-context EGL14 + OpenGL ES 3.0 renderer.
 *
 * Single-Pass Compute, Dual-Surface Draw:
 * 1. Runs Passes 1-3 once per frame (skipped when neutral): a 0.78-threshold
 *    glow chain (1/4-res separable Gaussian ping-pong fboA <-> fboB, halation/bloom)
 *    and a separate unthresholded low-frequency clarity chain (fboC <-> fboD),
 *    mirroring phosLit's dual FBO pair.
 * 2. Draws Pass 4 to the Viewfinder EGLSurface with uShowZebra and uBeforeAfter enabled as toggled.
 * 3. When recording is active, switches eglMakeCurrent to the MediaCodec input EGLSurface,
 *    draws Pass 4 with viewfinder overlays forced to 0.0, stamps eglPresentationTimeANDROID
 *    with surfaceTexture.timestamp, swaps buffers, and restores eglMakeCurrent to viewfinder.
 *
 * Zero object allocations occur on the per-frame render path.
 */
class CinemaRenderer(
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onHistogramSample: ((luma: IntArray, r: IntArray, g: IntArray, b: IntArray) -> Unit)? = null,
    private val onRawSceneLuma: ((luma: Float) -> Unit)? = null
) {
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var viewfinderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var viewfinderWidth = 1080
    private var viewfinderHeight = 1920
    private var encoderWidth = 1920
    private var encoderHeight = 1080

    private var oesTextureId = 0
    private var lutTextureId = 0
    private var curveTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null

    // 1/4-res ping-pong blur FBOs (fboA <-> fboB)
    private var blurFboA = 0
    private var blurTexA = 0
    private var blurFboB = 0
    private var blurTexB = 0
    // Separate UNthresholded low-frequency chain for clarity (fboC <-> fboD,
    // final field in texC). phosLit parity: sharing one chain with a conditional
    // threshold re-ungated the halation warm add whenever clarity != 0.
    private var clarityFboC = 0
    private var clarityTexC = 0
    private var clarityFboD = 0
    private var clarityTexD = 0
    private var blurWidth = 0
    private var blurHeight = 0

    // Dedicated pre-grade raw metering FBO (64x36 full-frame downsample)
    private var meterFbo = 0
    private var meterTex = 0

    // Geometry VAO/VBO
    private var vao = 0
    private var vbo = 0

    // Shader programs
    private var blurProgram = 0
    private var compositeProgram = 0
    private var meterProgram = 0

    // Cached uniform locations (zero-alloc render path)
    private var uMeterOesTex = -1
    private var uMeterStMatrix = -1
    private var uBlurTex = -1
    private var uBlurOesTex = -1
    private var uBlurTexel = -1
    private var uBlurDir = -1
    private var uBlurIsOes = -1
    private var uBlurThreshold = -1
    private var uBlurStMatrix = -1
    private var uBlurContentScale = -1

    private var uOesTex = -1
    private var uBlurInputTex = -1
    private var uClarityInputTex = -1
    private var uLutTex = -1
    private var uCurveTex = -1
    private var uStMatrix = -1
    private var uTime = -1
    private var uTexelSize = -1
    private var uSurfaceAspect = -1
    private var uAspectGate = -1
    private var uContentScale = -1
    private var uLutSize = -1
    private var uFrameAspect = -1
    private var uEncoderRot = -1

    private var uIntensity = -1
    private var uExposureEv = -1
    private var uWarmth = -1
    private var uTint = -1
    private var uBrightness = -1
    private var uContrast = -1
    private var uWhites = -1
    private var uBlacks = -1
    private var uShadows = -1
    private var uHighlights = -1
    private var uDehaze = -1
    private var uClarity = -1
    private var uChromaAb = -1
    private var uSharpen = -1
    private var uVibrance = -1
    private var uSaturation = -1
    private var uHslHue = -1
    private var uHslSat = -1
    private var uHslLum = -1
    private var uShadowHue = -1
    private var uShadowSat = -1
    private var uMidtoneHue = -1
    private var uMidtoneSat = -1
    private var uHighlightHue = -1
    private var uHighlightSat = -1
    private var uGlobalHue = -1
    private var uGlobalSat = -1
    private var uSplitBlending = -1
    private var uSplitBalance = -1
    private var uCalib = -1
    private var uHalation = -1
    private var uBloom = -1
    private var uLensSoftness = -1
    private var uHighlightRolloff = -1
    private var uGrain = -1
    private var uGrainSize = -1
    private var uColorGrain = -1
    private var uLightLeak = -1
    private var uFade = -1
    private var uVignette = -1
    private var uGateWeave = -1
    private var uImperfectionShake = -1
    private var uRollingShake = -1
    private var uFlicker = -1
    private var uReelFps = -1
    private var uFrameOffsetJitter = -1
    private var uFrameLineSlip = -1
    private var uLightLeakIntensity = -1
    private var uLightLeakFrequency = -1
    private var uLightLeakSpeed = -1
    private var uLightLeakEdge = -1
    private var uLightLeakTone = -1
    private var uShowZebra = -1
    private var uBeforeAfter = -1
    private var uCompareSplitX = -1

    // Pre-allocated scratch buffers (never allocated in onDrawFrame)
    private val stMatrix = FloatArray(16)
    private val curveFloats = FloatArray(256 * 4)
    private val curveBytes = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.nativeOrder())
    private val hslHueArr = FloatArray(8)
    private val hslSatArr = FloatArray(8)
    private val hslLumArr = FloatArray(8)
    private val calibArr = FloatArray(6)

    // Pre-allocated histogram readback buffers
    private val histW = 64
    private val histH = 36
    private val histReadBuf = ByteBuffer.allocateDirect(histW * histH * 4).order(ByteOrder.nativeOrder())
    private val histLuma = IntArray(256)
    private val histR = IntArray(256)
    private val histG = IntArray(256)
    private val histB = IntArray(256)
    private var lastHistMs = 0L

    // Pre-allocated async PBO state for raw pre-grade metering (zero GL-thread stall)
    private val meterW = 64
    private val meterH = 36
    private val meterSizeBytes = meterW * meterH * 4
    private val meterPbo = IntArray(2)
    private val meterFences = LongArray(2)
    private var meterPboIndex = 0
    @Volatile private var meterPboPrimed = false
    private var meterErrorLogged = false
    private var lastMeterMs = 0L
    private val rawMeteringEnabled = AtomicBoolean(false)

    private val paramsRef = AtomicReference(CinemaLookParams())
    private val curveDirty = AtomicBoolean(true)
    private val pendingLut = AtomicReference<CubeLut?>(null)
    private val lastUploadedLut = AtomicReference<CubeLut?>(null)
    private val showZebraFlag = AtomicBoolean(false)
    private val beforeAfterFlag = AtomicBoolean(false)
    private val compareSplitXRef = AtomicReference(-1f)
    private val recordingActive = AtomicBoolean(false)
    @Volatile private var activeFps: Float = 24f
    @Volatile private var activeLutSize: Int = 17
    @Volatile private var deviceOrientationDeg: Int = 0
    @Volatile private var encoderOrientationDeg: Int = 0
    private var lastTexUpdateNs: Long = 0L
    private var frameClockSec: Float = 0f
    private var lastEncodedFrameTs: Long = -1L
    private var firstVideoPtsNs: Long = -1L
    private var lastVideoPtsNs: Long = -1L

    private val frameAvailableRunnable = Runnable {
        // A GL-thread exception must never crash the app mid-preview: log and
        // keep the pipeline; the next ingested frame retries from a consistent
        // encoder-restore state (drawPass4 is stateless between frames).
        runCatching { renderFrame() }.onFailure {
            android.util.Log.e("CinemaRenderer", "renderFrame failed", it)
        }
    }

    fun attachViewfinder(surface: Surface, width: Int, height: Int) {
        viewfinderWidth = width.coerceAtLeast(1)
        viewfinderHeight = height.coerceAtLeast(1)
        val t = HandlerThread("reelLits-gl").also { it.start() }
        glThread = t
        val h = Handler(t.looper)
        glHandler = h
        h.post {
            initEgl(surface)
            initGlResources()
            val st = SurfaceTexture(oesTextureId).apply {
                setOnFrameAvailableListener({
                    // RENDERMODE_WHEN_DIRTY: only schedule render when a new frame arrives
                    glHandler?.post(frameAvailableRunnable)
                }, glHandler)
            }
            surfaceTexture = st
            onSurfaceTextureReady(st)
        }
    }

    fun updateViewfinderSize(width: Int, height: Int) {
        viewfinderWidth = width.coerceAtLeast(1)
        viewfinderHeight = height.coerceAtLeast(1)
    }

    fun detachViewfinder() {
        val h = glHandler
        val t = glThread
        if (h != null && t != null) {
            h.post { releaseAll() }
            t.quitSafely()
            runCatching { t.join(1000) }
        }
        glHandler = null
        glThread = null
    }

    fun attachEncoderSurface(surface: Surface, width: Int, height: Int, orientationDeg: Int = deviceOrientationDeg) {
        encoderWidth = width.coerceAtLeast(1)
        encoderHeight = height.coerceAtLeast(1)
        encoderOrientationDeg = orientationDeg
        glHandler?.post {
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
            detachEncoderSurfaceInternal()
            val cfg = eglConfig ?: return@post
            val attrs = intArrayOf(EGL14.EGL_NONE)
            encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attrs, 0)
            if (encoderEglSurface == EGL14.EGL_NO_SURFACE) {
                android.util.Log.e(
                    "CinemaRenderer",
                    "eglCreateWindowSurface(encoder) failed: 0x${EGL14.eglGetError().toString(16)}"
                )
            }
            firstVideoPtsNs = -1L
            lastVideoPtsNs = -1L
            lastEncodedFrameTs = -1L
            recordingActive.set(encoderEglSurface != EGL14.EGL_NO_SURFACE)
        }
    }

    /**
     * Blocks (briefly) until the GL thread has actually destroyed the encoder
     * EGL surface: FilmVideoRecorder.stop() releases the underlying codec
     * Surface right after this call, and any still-queued encoder draw against
     * that released native window can SIGSEGV the EGL driver.
     */
    fun detachEncoderSurface() {
        recordingActive.set(false)
        firstVideoPtsNs = -1L
        lastVideoPtsNs = -1L
        lastEncodedFrameTs = -1L
        val h = glHandler
        if (h == null) return
        val done = java.util.concurrent.CountDownLatch(1)
        h.post {
            detachEncoderSurfaceInternal()
            done.countDown()
        }
        runCatching { done.await(300L, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    fun setParams(params: CinemaLookParams) {
        val prev = paramsRef.getAndSet(params)
        if (prev.lumaCurve !== params.lumaCurve ||
            prev.redCurve !== params.redCurve ||
            prev.greenCurve !== params.greenCurve ||
            prev.blueCurve !== params.blueCurve
        ) {
            curveDirty.set(true)
        }
    }

    fun uploadLut(lut: CubeLut) {
        pendingLut.set(lut)
    }

    fun setShowZebra(enabled: Boolean) {
        showZebraFlag.set(enabled)
    }

    fun setBeforeAfter(bypass: Boolean) {
        beforeAfterFlag.set(bypass)
    }

    /** Viewfinder-only split wipe X in [0, 1]; pass negative value to disable. */
    fun setCompareSplitX(splitX: Float) {
        compareSplitXRef.set(splitX)
    }

    fun setTargetFps(fps: Int) {
        activeFps = fps.coerceIn(12, 60).toFloat()
    }

    /** Enables the raw pre-grade PBO metering pass (only needed in S / ISO-Priority modes). */
    fun setRawMeteringEnabled(enabled: Boolean) {
        if (rawMeteringEnabled.getAndSet(enabled) != enabled && !enabled) {
            meterPboPrimed = false
        }
    }

    /** Device physical rotation in degrees (0=portrait, 90=rev-landscape, 180, 270=landscape). */
    fun setDeviceOrientation(deg: Int) {
        deviceOrientationDeg = ((deg % 360) + 360) % 360
    }

    private fun initEgl(surface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            android.util.Log.e("CinemaRenderer", "eglInitialize failed: 0x${EGL14.eglGetError().toString(16)}")
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]
        if (eglConfig == null) {
            android.util.Log.e("CinemaRenderer", "No EGL ES3 config available: 0x${EGL14.eglGetError().toString(16)}")
        }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            android.util.Log.e("CinemaRenderer", "GLES 3.0 context creation failed: 0x${EGL14.eglGetError().toString(16)}")
        }

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        viewfinderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfAttribs, 0)
        if (viewfinderEglSurface == EGL14.EGL_NO_SURFACE) {
            android.util.Log.e("CinemaRenderer", "Viewfinder window surface failed: 0x${EGL14.eglGetError().toString(16)}")
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, viewfinderEglSurface, viewfinderEglSurface, eglContext)) {
            android.util.Log.e("CinemaRenderer", "eglMakeCurrent(viewfinder) failed: 0x${EGL14.eglGetError().toString(16)}")
        }
    }

    private fun initGlResources() {
        // Fullscreen quad VAO/VBO (pos.xy, uv.xy)
        val quadData = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        val fb: FloatBuffer = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadData)
                position(0)
            }
        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vao = vaos[0]
        vbo = vbos[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.size * 4, fb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)

        // External OES camera texture
        val tex = IntArray(3)
        GLES30.glGenTextures(3, tex, 0)
        oesTextureId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // 3D LUT texture (GL_RGB16F, trilinear interpolation)
        lutTextureId = tex[1]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        // 256x1 RGBA Tone Curve texture
        curveTextureId = tex[2]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // ALWAYS upload 3D LUT and 256x1 RGBA Tone Curve on every new EGLContext
        // (prevents uninitialized curve texture returning (0,0,0,1) -> solid blue screen).
        lastTexUpdateNs = 0L
        frameClockSec = 0f
        val activeLut = pendingLut.getAndSet(null) ?: lastUploadedLut.get()
        if (activeLut != null) {
            uploadLutTexture(activeLut)
        } else {
            uploadIdentityLut()
        }
        curveDirty.set(true)
        uploadCurveTextureIfDirty(paramsRef.get())

        // Compile shader programs & cache all uniform locations
        meterProgram = createProgram(QUAD_VERTEX_SHADER, METER_FRAGMENT_SHADER)
        uMeterOesTex = loc(meterProgram, "uOesTex")
        uMeterStMatrix = loc(meterProgram, "uStMatrix")

        blurProgram = createProgram(QUAD_VERTEX_SHADER, BLUR_FRAGMENT_SHADER)
        uBlurTex = loc(blurProgram, "uTex")
        uBlurOesTex = loc(blurProgram, "uOesFallback")
        uBlurTexel = loc(blurProgram, "uTexel")
        uBlurDir = loc(blurProgram, "uDir")
        uBlurIsOes = loc(blurProgram, "uIsOes")
        uBlurThreshold = loc(blurProgram, "uThreshold")
        uBlurStMatrix = loc(blurProgram, "uStMatrix")
        uBlurContentScale = loc(blurProgram, "uContentScale")

        compositeProgram = createProgram(QUAD_VERTEX_SHADER, PASS4_FRAGMENT_SHADER)
        uOesTex = loc(compositeProgram, "uOesTex")
        uBlurInputTex = loc(compositeProgram, "uBlurTex")
        uClarityInputTex = loc(compositeProgram, "uClarityTex")
        uLutTex = loc(compositeProgram, "uLutTex")
        uCurveTex = loc(compositeProgram, "uCurveTex")
        uStMatrix = loc(compositeProgram, "uStMatrix")
        uTime = loc(compositeProgram, "uTime")
        uTexelSize = loc(compositeProgram, "uTexelSize")
        uSurfaceAspect = loc(compositeProgram, "uSurfaceAspect")
        uAspectGate = loc(compositeProgram, "uAspectGate")
        uContentScale = loc(compositeProgram, "uContentScale")
        uLutSize = loc(compositeProgram, "uLutSize")
        uFrameAspect = loc(compositeProgram, "uFrameAspect")
        uEncoderRot = loc(compositeProgram, "uEncoderRot")

        uIntensity = loc(compositeProgram, "uIntensity")
        uExposureEv = loc(compositeProgram, "uExposureEv")
        uWarmth = loc(compositeProgram, "uWarmth")
        uTint = loc(compositeProgram, "uTint")
        uBrightness = loc(compositeProgram, "uBrightness")
        uContrast = loc(compositeProgram, "uContrast")
        uWhites = loc(compositeProgram, "uWhites")
        uBlacks = loc(compositeProgram, "uBlacks")
        uShadows = loc(compositeProgram, "uShadows")
        uHighlights = loc(compositeProgram, "uHighlights")
        uDehaze = loc(compositeProgram, "uDehaze")
        uClarity = loc(compositeProgram, "uClarity")
        uChromaAb = loc(compositeProgram, "uChromaAb")
        uSharpen = loc(compositeProgram, "uSharpen")
        uVibrance = loc(compositeProgram, "uVibrance")
        uSaturation = loc(compositeProgram, "uSaturation")
        uHslHue = loc(compositeProgram, "uHslHue")
        uHslSat = loc(compositeProgram, "uHslSat")
        uHslLum = loc(compositeProgram, "uHslLum")
        uShadowHue = loc(compositeProgram, "uShadowHue")
        uShadowSat = loc(compositeProgram, "uShadowSat")
        uMidtoneHue = loc(compositeProgram, "uMidtoneHue")
        uMidtoneSat = loc(compositeProgram, "uMidtoneSat")
        uHighlightHue = loc(compositeProgram, "uHighlightHue")
        uHighlightSat = loc(compositeProgram, "uHighlightSat")
        uGlobalHue = loc(compositeProgram, "uGlobalHue")
        uGlobalSat = loc(compositeProgram, "uGlobalSat")
        uSplitBlending = loc(compositeProgram, "uSplitBlending")
        uSplitBalance = loc(compositeProgram, "uSplitBalance")
        uCalib = loc(compositeProgram, "uCalib")
        uHalation = loc(compositeProgram, "uHalation")
        uBloom = loc(compositeProgram, "uBloom")
        uLensSoftness = loc(compositeProgram, "uLensSoftness")
        uHighlightRolloff = loc(compositeProgram, "uHighlightRolloff")
        uGrain = loc(compositeProgram, "uGrain")
        uGrainSize = loc(compositeProgram, "uGrainSize")
        uColorGrain = loc(compositeProgram, "uColorGrain")
        uLightLeak = loc(compositeProgram, "uLightLeak")
        uFade = loc(compositeProgram, "uFade")
        uVignette = loc(compositeProgram, "uVignette")
        uGateWeave = loc(compositeProgram, "uGateWeave")
        uImperfectionShake = loc(compositeProgram, "uImperfectionShake")
        uRollingShake = loc(compositeProgram, "uRollingShake")
        uFlicker = loc(compositeProgram, "uFlicker")
        uReelFps = loc(compositeProgram, "uReelFps")
        uFrameOffsetJitter = loc(compositeProgram, "uFrameOffsetJitter")
        uFrameLineSlip = loc(compositeProgram, "uFrameLineSlip")
        uLightLeakIntensity = loc(compositeProgram, "uLightLeakIntensity")
        uLightLeakFrequency = loc(compositeProgram, "uLightLeakFrequency")
        uLightLeakSpeed = loc(compositeProgram, "uLightLeakSpeed")
        uLightLeakEdge = loc(compositeProgram, "uLightLeakEdge")
        uLightLeakTone = loc(compositeProgram, "uLightLeakTone")
        uShowZebra = loc(compositeProgram, "uShowZebra")
        uBeforeAfter = loc(compositeProgram, "uBeforeAfter")
        uCompareSplitX = loc(compositeProgram, "uCompareSplitX")
    }

    private fun renderFrame() {
        val st = surfaceTexture ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || viewfinderEglSurface == EGL14.EGL_NO_SURFACE) return

        val params = paramsRef.get()
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val cadenceFps = params.reelCadence.fps
        if (cadenceFps <= 0f || lastTexUpdateNs == 0L || (nowNs - lastTexUpdateNs) >= (1_000_000_000f / cadenceFps).toLong()) {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            lastTexUpdateNs = nowNs
            // Deterministic capture-clock seed: each ingested reel frame advances
            // the shader time by exactly one frame period instead of wall-clock
            // elapsed time. Flicker/grain/light-leak step identically between the
            // viewfinder draw and the encoder draw of that same frame, and sensor
            // hiccups (e.g. a 10fps thermal drop) can no longer desync the baked
            // temporal effects between preview and .mp4.
            val tickFps = if (cadenceFps > 0f) cadenceFps else activeFps
            frameClockSec += 1f / tickFps.coerceAtLeast(1f)
        }
        val frameTs = st.timestamp
        val timeSec = frameClockSec
        pendingLut.getAndSet(null)?.let { uploadLutTexture(it) }
        uploadCurveTextureIfDirty(params)

        // Passes 1-3: fixed 360x640 reference-edge ping-pong Gaussian blur
        // (ONCE per frame; skip if neutral). Surface-size independent so the
        // preview and every export resolution share one identical glow spread.
        if (params.needsBlurPass) {
            ensureBlurFbos(REF_STREAM_WIDTH, REF_STREAM_HEIGHT)
            runBlurPasses(params)
        }

        // Pass 4a: Viewfinder EGLSurface (zebras + before/after + split wipe allowed)
        val nowMs = SystemClock.elapsedRealtime()
        EGL14.eglMakeCurrent(eglDisplay, viewfinderEglSurface, viewfinderEglSurface, eglContext)
        drawPass4(
            width = viewfinderWidth,
            height = viewfinderHeight,
            params = params,
            timeSec = timeSec,
            showZebra = if (showZebraFlag.get()) 1f else 0f,
            beforeAfter = if (beforeAfterFlag.get()) 1f else 0f,
            compareSplitX = compareSplitXRef.get(),
            isEncoderPass = false
        )

        // Throttled histogram sampling (~10 fps)
        if (onHistogramSample != null && nowMs - lastHistMs >= 95L) {
            lastHistMs = nowMs
            sampleHistogram()
        }

        EGL14.eglSwapBuffers(eglDisplay, viewfinderEglSurface)

        // Pass 4b: MediaCodec Input EGLSurface (overlays ALWAYS forced off).
        // Draw once per real reel frame (frameTs change): the capture clock,
        // stMatrix and camera texture are frozen between ingested frames, so a
        // per-vsync redraw (120Hz panel) would only feed exact duplicate frames
        // to the encoder — wasting bitrate, skewing rate control, and breaking
        // the 1:1 frame mapping. PTS still derives from the real sensor
        // timestamps, so durations stay true even when the camera drops to 10fps.
        if (recordingActive.get() && encoderEglSurface != EGL14.EGL_NO_SURFACE &&
            frameTs != lastEncodedFrameTs
        ) {
            lastEncodedFrameTs = frameTs
            val encoderCurrent = EGL14.eglMakeCurrent(
                eglDisplay, encoderEglSurface, encoderEglSurface, eglContext
            )
            if (!encoderCurrent) {
                android.util.Log.e(
                    "CinemaRenderer",
                    "eglMakeCurrent(encoder) failed: 0x${EGL14.eglGetError().toString(16)}; dropping encode frame"
                )
            } else {
                try {
                    drawPass4(
                        width = encoderWidth,
                        height = encoderHeight,
                        params = params,
                        timeSec = timeSec,
                        showZebra = 0f,
                        beforeAfter = 0f,
                        compareSplitX = -1f,
                        isEncoderPass = true
                    )
                    if (firstVideoPtsNs < 0L) {
                        firstVideoPtsNs = frameTs
                    }
                    var relativePtsNs = (frameTs - firstVideoPtsNs).coerceAtLeast(0L)
                    if (lastVideoPtsNs >= 0L && relativePtsNs <= lastVideoPtsNs) {
                        relativePtsNs = lastVideoPtsNs + 1L
                    }
                    lastVideoPtsNs = relativePtsNs
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, relativePtsNs)
                    if (!EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)) {
                        android.util.Log.e(
                            "CinemaRenderer",
                            "encoder eglSwapBuffers failed: 0x${EGL14.eglGetError().toString(16)}"
                        )
                    }
                } finally {
                    // ALWAYS restore the viewfinder current — even if a draw or
                    // swap throws — otherwise every later viewfinder GL call
                    // lands on the encoder surface (black preview / leaked frameTs).
                    EGL14.eglMakeCurrent(
                        eglDisplay, viewfinderEglSurface, viewfinderEglSurface, eglContext
                    )
                }
            }
        }

        // Throttled async-PBO raw pre-grade metering (~10 fps) for semi-auto AE:
        // runs AFTER both viewfinder and encoder swaps so it never delays display
        // or recording, and skips completely in Full Auto (P) and Full Manual (M).
        if (onRawSceneLuma != null && rawMeteringEnabled.get() && nowMs - lastMeterMs >= 95L) {
            lastMeterMs = nowMs
            sampleRawSceneLuma()
        }
    }

    private fun runBlurPasses(params: CinemaLookParams) {
        GLES30.glUseProgram(blurProgram)
        GLES30.glBindVertexArray(vao)
        GLES30.glViewport(0, 0, blurWidth, blurHeight)

        // Glow chain (halation/bloom): ALWAYS the 0.78 bright-pass, regardless of
        // clarity. Clarity gets its own unthresholded chain below (phosLit dual
        // pair) — sharing one FBO with a conditional threshold used to ungate the
        // warm halation add across the whole frame whenever clarity != 0.
        if (params.halation > 0.001f || params.bloom > 0.001f) {
            // Pass 1: Extract bright highlights & blur horizontally into fboA.
            // The glow field is baked in FULL upright content space (scale 1,1) so it
            // is target-independent: Pass 4 remaps it through each draw's own
            // uContentScale (viewfinder panel crop OR encoder framing), which is what
            // keeps halation/bloom pixel-aligned in the .mp4 — baking the viewfinder
            // crop into this texture previously misaligned the encoder's glow.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, blurFboA)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(uBlurOesTex, 0)
            GLES30.glUniform1i(uBlurTex, 1)
            GLES30.glUniform2f(uBlurTexel, 1f / blurWidth, 1f / blurHeight)
            GLES30.glUniform2f(uBlurDir, 1f, 0f)
            GLES30.glUniform1i(uBlurIsOes, 1)
            GLES30.glUniformMatrix4fv(uBlurStMatrix, 1, false, stMatrix, 0)
            GLES30.glUniform2f(uBlurContentScale, 1f, 1f)
            GLES30.glUniform1f(uBlurThreshold, 0.78f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2: Vertical blur fboA -> fboB
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, blurFboB)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexA)
            GLES30.glUniform2f(uBlurDir, 0f, 1f)
            GLES30.glUniform1i(uBlurIsOes, 0)
            GLES30.glUniform1f(uBlurThreshold, 0.0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 3: Second horizontal pass fboB -> fboA (wider filmic glow)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, blurFboA)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexB)
            GLES30.glUniform2f(uBlurDir, 1.5f, 0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Clarity chain: full-frame (unthresholded) low-frequency field,
        // phosLit-exact symmetric shape: 1c pure downsample -> fboC,
        // 2c horizontal -> fboD, 3c vertical -> fboC (final field lives in texC).
        // Zero direction collapses the 9-tap kernel to the center texel (weights
        // sum 1.0), so 1c is a plain resample, and H x V stays isotropic.
        if (kotlin.math.abs(params.clarity) > 0.001f) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clarityFboC)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(uBlurOesTex, 0)
            GLES30.glUniform1i(uBlurTex, 1)
            GLES30.glUniform2f(uBlurTexel, 1f / blurWidth, 1f / blurHeight)
            GLES30.glUniform2f(uBlurDir, 0f, 0f)
            GLES30.glUniform1i(uBlurIsOes, 1)
            GLES30.glUniformMatrix4fv(uBlurStMatrix, 1, false, stMatrix, 0)
            GLES30.glUniform2f(uBlurContentScale, 1f, 1f)
            GLES30.glUniform1f(uBlurThreshold, 0.0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clarityFboD)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clarityTexC)
            GLES30.glUniform2f(uBlurDir, 1f, 0f)
            GLES30.glUniform1i(uBlurIsOes, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clarityFboC)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clarityTexD)
            GLES30.glUniform2f(uBlurDir, 0f, 1f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun drawPass4(
        width: Int,
        height: Int,
        params: CinemaLookParams,
        timeSec: Float,
        showZebra: Float,
        beforeAfter: Float,
        compareSplitX: Float,
        isEncoderPass: Boolean
    ) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(compositeProgram)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uOesTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexA)
        GLES30.glUniform1i(uBlurInputTex, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clarityTexC)
        GLES30.glUniform1i(uClarityInputTex, 4)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(uLutTex, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTextureId)
        GLES30.glUniform1i(uCurveTex, 3)

        GLES30.glUniformMatrix4fv(uStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniform1f(uTime, timeSec)
        // Fixed virtual-frame texel basis: 4K encodes must not sample sharpen
        // taps 2x farther apart than the 1080p preview.
        GLES30.glUniform2f(uTexelSize, VIRTUAL_TEXEL_X, VIRTUAL_TEXEL_Y)
        val orientDeg = if (isEncoderPass) encoderOrientationDeg else deviceOrientationDeg
        val isLandscape = orientDeg == 90 || orientDeg == 270
        val encoderRot = if (!isEncoderPass) {
            0
        } else {
            when (orientDeg) {
                270 -> 1 // Standard landscape (phone top left)
                180 -> 2 // Upside-down portrait
                90 -> 3  // Reverse landscape (phone top right)
                else -> 0
            }
        }
        val surfaceAspect = width.toFloat() / height.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (isEncoderPass) {
            // Encoder surface (1920x1080 landscape or 1080x1920 portrait) matches
            // the native 16:9 / 9:16 camera stream aspect 1:1.
            scaleX = 1f
            scaleY = 1f
        } else {
            val streamAspect = 9f / 16f
            if (surfaceAspect < streamAspect) {
                // Viewfinder is taller/narrower than 9:16 (e.g. S24 Ultra 19.5:9) -> crop left/right
                scaleX = surfaceAspect / streamAspect
                scaleY = 1f
            } else {
                // Surface is wider than 9:16 -> crop top/bottom
                scaleX = 1f
                scaleY = streamAspect / surfaceAspect
            }
        }
        val effectiveGate = when {
            params.aspectGate == com.reellits.app.core.AspectGate.FULL_16_9 -> 0f
            !isEncoderPass && isLandscape -> 1f / params.aspectGate.ratio
            else -> params.aspectGate.ratio
        }
        GLES30.glUniform1f(uSurfaceAspect, surfaceAspect)
        GLES30.glUniform1f(uAspectGate, effectiveGate)
        GLES30.glUniform2f(uContentScale, scaleX, scaleY)
        GLES30.glUniform1i(uEncoderRot, encoderRot)
        // Half-texel corrected LUT lookup needs the live cube size.
        GLES30.glUniform1f(uLutSize, activeLutSize.toFloat())
        // Vignette oval is anchored to the recorded frame aspect, identical on
        // every viewfinder shape and every export resolution.
        GLES30.glUniform1f(uFrameAspect, FRAME_ASPECT)

        bindLookUniforms(params, timeSec, showZebra, beforeAfter, compareSplitX)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    /**
     * SINGLE-SOURCE uniform binding: the viewfinder pass and the MediaCodec
     * encoder pass route through this exact block, so no grading/motion slider
     * can ever diverge between preview and .mp4. The isEncoderPass overlay
     * values (zebra/before-after/split) are supplied as 0f/-1f by the caller.
     */
    private fun bindLookUniforms(
        params: CinemaLookParams,
        timeSec: Float,
        showZebra: Float,
        beforeAfter: Float,
        compareSplitX: Float
    ) {
        GLES30.glUniform1f(uIntensity, params.intensity)
        GLES30.glUniform1f(uExposureEv, params.exposureEv)
        GLES30.glUniform1f(uWarmth, params.warmth)
        GLES30.glUniform1f(uTint, params.tint)
        GLES30.glUniform1f(uBrightness, params.brightness)
        GLES30.glUniform1f(uContrast, params.contrast)
        GLES30.glUniform1f(uWhites, params.whites)
        GLES30.glUniform1f(uBlacks, params.blacks)
        GLES30.glUniform1f(uShadows, params.shadows)
        GLES30.glUniform1f(uHighlights, params.highlights)
        GLES30.glUniform1f(uDehaze, params.dehaze)
        GLES30.glUniform1f(uClarity, params.clarity)
        GLES30.glUniform1f(uChromaAb, params.chromaAberration)
        GLES30.glUniform1f(uSharpen, params.sharpen)
        GLES30.glUniform1f(uVibrance, params.vibrance)
        GLES30.glUniform1f(uSaturation, params.saturation)

        val bands = params.hslBands
        for (i in 0 until 8) {
            if (i < bands.size) {
                hslHueArr[i] = bands[i].hue
                hslSatArr[i] = bands[i].saturation
                hslLumArr[i] = bands[i].luminance
            } else {
                hslHueArr[i] = 0f; hslSatArr[i] = 0f; hslLumArr[i] = 0f
            }
        }
        GLES30.glUniform1fv(uHslHue, 8, hslHueArr, 0)
        GLES30.glUniform1fv(uHslSat, 8, hslSatArr, 0)
        GLES30.glUniform1fv(uHslLum, 8, hslLumArr, 0)

        GLES30.glUniform1f(uShadowHue, params.shadowHue / 360f)
        GLES30.glUniform1f(uShadowSat, params.shadowSat)
        GLES30.glUniform1f(uMidtoneHue, params.midtoneHue / 360f)
        GLES30.glUniform1f(uMidtoneSat, params.midtoneSat)
        GLES30.glUniform1f(uHighlightHue, params.highlightHue / 360f)
        GLES30.glUniform1f(uHighlightSat, params.highlightSat)
        GLES30.glUniform1f(uGlobalHue, params.globalHue / 360f)
        GLES30.glUniform1f(uGlobalSat, params.globalSat)
        GLES30.glUniform1f(uSplitBlending, params.splitBlending)
        GLES30.glUniform1f(uSplitBalance, params.splitBalance)

        calibArr[0] = params.calibRedHue; calibArr[1] = params.calibRedSat
        calibArr[2] = params.calibGreenHue; calibArr[3] = params.calibGreenSat
        calibArr[4] = params.calibBlueHue; calibArr[5] = params.calibBlueSat
        GLES30.glUniform1fv(uCalib, 6, calibArr, 0)

        GLES30.glUniform1f(uHalation, params.halation)
        GLES30.glUniform1f(uBloom, params.bloom)
        GLES30.glUniform1f(uLensSoftness, params.lensSoftness.coerceIn(0f, 1f))
        GLES30.glUniform1f(uHighlightRolloff, params.highlightRolloff)
        GLES30.glUniform1f(uGrain, params.grain)
        GLES30.glUniform1f(uGrainSize, params.grainSize)
        GLES30.glUniform1f(uColorGrain, params.colorGrain)
        GLES30.glUniform1f(uLightLeak, params.lightLeak)
        GLES30.glUniform1f(uFade, params.fade)
        GLES30.glUniform1f(uVignette, params.vignette)

        GLES30.glUniform1f(uGateWeave, params.gateWeave)
        GLES30.glUniform1f(uImperfectionShake, params.imperfectionShake)
        GLES30.glUniform1f(uRollingShake, params.rollingShake)
        GLES30.glUniform1f(uFlicker, params.flicker)
        val effectiveReelFps = if (params.reelCadence.fps > 0f) params.reelCadence.fps else activeFps
        GLES30.glUniform1f(uReelFps, effectiveReelFps)
        GLES30.glUniform1f(uFrameOffsetJitter, params.frameOffsetJitter)
        GLES30.glUniform1f(uFrameLineSlip, params.frameLineSlip)
        GLES30.glUniform1f(uLightLeakIntensity, params.lightLeakIntensity)
        GLES30.glUniform1f(uLightLeakFrequency, params.lightLeakFrequency)
        GLES30.glUniform1f(uLightLeakSpeed, params.lightLeakSpeed)
        GLES30.glUniform1i(uLightLeakEdge, params.lightLeakEdge.ordinal)
        GLES30.glUniform1i(uLightLeakTone, params.lightLeakTone.ordinal)

        GLES30.glUniform1f(uShowZebra, showZebra)
        GLES30.glUniform1f(uBeforeAfter, beforeAfter)
        GLES30.glUniform1f(uCompareSplitX, compareSplitX)
    }

    private fun sampleHistogram() {
        histReadBuf.position(0)
        val ox = ((viewfinderWidth - histW) / 2).coerceAtLeast(0)
        val oy = ((viewfinderHeight - histH) / 2).coerceAtLeast(0)
        GLES30.glReadPixels(ox, oy, histW, histH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histReadBuf)
        histLuma.fill(0); histR.fill(0); histG.fill(0); histB.fill(0)
        var i = 0
        val count = histW * histH
        while (i < count) {
            val base = i * 4
            val r = histReadBuf.get(base).toInt() and 0xFF
            val g = histReadBuf.get(base + 1).toInt() and 0xFF
            val b = histReadBuf.get(base + 2).toInt() and 0xFF
            val y = ((r * 54 + g * 183 + b * 19) shr 8).coerceIn(0, 255)
            histR[r]++
            histG[g]++
            histB[b]++
            histLuma[y]++
            i++
        }
        onHistogramSample?.invoke(histLuma, histR, histG, histB)
    }

    private fun ensureMeterFbo(): Boolean {
        if (meterFbo != 0) return true
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)
        meterFbo = fbos[0]
        meterTex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, meterTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, meterW, meterH, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, meterTex, 0
        )
        val fbStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (fbStatus != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            android.util.Log.e("CinemaRenderer", "Meter FBO incomplete: 0x${fbStatus.toString(16)}")
            deleteMeterFbo()
            return false
        }

        GLES30.glGenBuffers(2, meterPbo, 0)
        for (i in 0..1) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, meterPbo[i])
            GLES30.glBufferData(
                GLES30.GL_PIXEL_PACK_BUFFER, meterSizeBytes, null, GLES30.GL_STREAM_READ
            )
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        meterPboIndex = 0
        meterPboPrimed = false
        meterErrorLogged = false
        return true
    }

    private fun deleteMeterFbo() {
        for (i in 0..1) {
            if (meterFences[i] != 0L) {
                GLES30.glDeleteSync(meterFences[i])
                meterFences[i] = 0L
            }
        }
        if (meterPbo[0] != 0 || meterPbo[1] != 0) {
            GLES30.glDeleteBuffers(2, meterPbo, 0)
            meterPbo[0] = 0
            meterPbo[1] = 0
        }
        meterPboPrimed = false
        if (meterFbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(meterFbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(meterTex), 0)
            meterFbo = 0
            meterTex = 0
        }
    }

    /**
     * Downsamples the raw, ungraded OES camera frame into a 64x36 FBO and reads
     * back via double-buffered async PBOs + fence sync (strictly non-blocking)
     * to compute a centre-weighted Rec.709 average luma in [0, 1] for semi-auto AE.
     */
    private fun sampleRawSceneLuma() {
        if (meterProgram == 0 || oesTextureId == 0) return
        if (!ensureMeterFbo()) return

        // Drain any prior unrelated GL error so we only report meter-pass failures.
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* drain */ }

        val writeIdx = meterPboIndex
        val readIdx = 1 - writeIdx

        // Check previous read PBO fence before doing any map (strictly non-blocking).
        var readReady = false
        if (meterPboPrimed) {
            val readFence = meterFences[readIdx]
            if (readFence == 0L) {
                readReady = true
            } else {
                val status = GLES30.glClientWaitSync(readFence, 0, 0L)
                if (status == GLES30.GL_ALREADY_SIGNALED || status == GLES30.GL_CONDITION_SATISFIED) {
                    GLES30.glDeleteSync(readFence)
                    meterFences[readIdx] = 0L
                    readReady = true
                } else {
                    // GPU still packing the previous sample; retry on next tick without blocking.
                    return
                }
            }
        }

        // Also avoid overwriting writeIdx if an older fence on it is still in flight.
        val writeFence = meterFences[writeIdx]
        if (writeFence != 0L) {
            val status = GLES30.glClientWaitSync(writeFence, 0, 0L)
            if (status == GLES30.GL_ALREADY_SIGNALED || status == GLES30.GL_CONDITION_SATISFIED) {
                GLES30.glDeleteSync(writeFence)
                meterFences[writeIdx] = 0L
            } else {
                return
            }
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glViewport(0, 0, meterW, meterH)
        GLES30.glUseProgram(meterProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uMeterOesTex, 0)
        GLES30.glUniformMatrix4fv(uMeterStMatrix, 1, false, stMatrix, 0)
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Issue asynchronous GPU -> PBO pack for the current frame + fence.
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, meterPbo[writeIdx])
        GLES30.glReadPixels(0, 0, meterW, meterH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        meterFences[writeIdx] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)

        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            if (!meterErrorLogged) {
                meterErrorLogged = true
                android.util.Log.e("CinemaRenderer", "Raw meter pass GL error: 0x${err.toString(16)}")
            }
            if (meterFences[writeIdx] != 0L) {
                GLES30.glDeleteSync(meterFences[writeIdx])
                meterFences[writeIdx] = 0L
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return
        }

        // Read back the signaled PREVIOUS sample's PBO (no CPU stall).
        var lumaSample = -1f
        if (readReady) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, meterPbo[readIdx])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, meterSizeBytes, GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            if (mapped != null) {
                try {
                    mapped.position(0)
                    var weightedSum = 0.0
                    var weightTotal = 0.0
                    val cx = (meterW - 1) * 0.5
                    val cy = (meterH - 1) * 0.5
                    val invRx = 2.0 / meterW
                    val invRy = 2.0 / meterH
                    var idx = 0
                    for (py in 0 until meterH) {
                        val dy = (py - cy) * invRy
                        val dy2 = dy * dy
                        for (px in 0 until meterW) {
                            val dx = (px - cx) * invRx
                            val r2 = dx * dx + dy2
                            // Centre-weighted: ~1.0 at center, ~0.25 toward outer corners.
                            val w = 0.25 + 0.75 * kotlin.math.exp(-r2 * 1.8)
                            val base = idx * 4
                            val r = mapped.get(base).toInt() and 0xFF
                            val g = mapped.get(base + 1).toInt() and 0xFF
                            val b = mapped.get(base + 2).toInt() and 0xFF
                            val y = (r * 0.2126 + g * 0.7152 + b * 0.0722) / 255.0
                            weightedSum += y * w
                            weightTotal += w
                            idx++
                        }
                    }
                    if (weightTotal > 0.0) {
                        lumaSample = (weightedSum / weightTotal).toFloat().coerceIn(0f, 1f)
                    }
                } finally {
                    GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                }
            }
        }

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        meterPboIndex = readIdx
        meterPboPrimed = true

        if (lumaSample >= 0f) {
            onRawSceneLuma?.invoke(lumaSample)
        }
    }

    private fun ensureBlurFbos(w: Int, h: Int) {
        val nw = w.coerceAtLeast(64)
        val nh = h.coerceAtLeast(64)
        if (blurFboA != 0 && nw == blurWidth && nh == blurHeight) return
        deleteBlurFbos()
        blurWidth = nw
        blurHeight = nh

        val fbos = IntArray(4)
        val texs = IntArray(4)
        GLES30.glGenFramebuffers(4, fbos, 0)
        GLES30.glGenTextures(4, texs, 0)
        blurFboA = fbos[0]; blurTexA = texs[0]
        blurFboB = fbos[1]; blurTexB = texs[1]
        clarityFboC = fbos[2]; clarityTexC = texs[2]
        clarityFboD = fbos[3]; clarityTexD = texs[3]

        for (idx in 0..3) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[idx])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, nw, nh, 0,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[idx])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texs[idx], 0
            )
            val fbStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (fbStatus != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                android.util.Log.e("CinemaRenderer", "Blur FBO[$idx] incomplete: 0x${fbStatus.toString(16)}")
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun deleteBlurFbos() {
        if (blurFboA != 0 || clarityFboC != 0) {
            if (blurFboA != 0) {
                GLES30.glDeleteFramebuffers(2, intArrayOf(blurFboA, blurFboB), 0)
                GLES30.glDeleteTextures(2, intArrayOf(blurTexA, blurTexB), 0)
            }
            if (clarityFboC != 0) {
                GLES30.glDeleteFramebuffers(2, intArrayOf(clarityFboC, clarityFboD), 0)
                GLES30.glDeleteTextures(2, intArrayOf(clarityTexC, clarityTexD), 0)
            }
            blurFboA = 0; blurFboB = 0; blurTexA = 0; blurTexB = 0
            clarityFboC = 0; clarityFboD = 0; clarityTexC = 0; clarityTexD = 0
        }
    }

    private fun loc(program: Int, name: String): Int {
        val l = GLES30.glGetUniformLocation(program, name)
        if (l == -1) {
            // Dead/typoed uniform name: slider would silently do nothing.
            android.util.Log.w("CinemaRenderer", "Uniform '$name' missing or optimized out")
        }
        return l
    }

    private fun uploadIdentityLut() {
        val n = 17
        val data = FloatArray(n * n * n * 3)
        var idx = 0
        val inv = 1f / (n - 1f)
        for (bi in 0 until n) for (gi in 0 until n) for (ri in 0 until n) {
            data[idx++] = ri * inv
            data[idx++] = gi * inv
            data[idx++] = bi * inv
        }
        uploadLutTexture(CubeLut("identity", "Identity", n, data, isBuiltIn = true))
    }

    private fun uploadLutTexture(lut: CubeLut) {
        lastUploadedLut.set(lut)
        activeLutSize = lut.size
        val buf = ByteBuffer.allocateDirect(lut.data.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(lut.data)
                position(0)
            }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_FLOAT, buf
        )
    }

    private fun uploadCurveTextureIfDirty(params: CinemaLookParams) {
        if (!curveDirty.compareAndSet(true, false)) return
        params.sampleCurveLut256(CurveChannel.LUMA, curveFloats, offset = 0, stride = 4)
        params.sampleCurveLut256(CurveChannel.RED, curveFloats, offset = 1, stride = 4)
        params.sampleCurveLut256(CurveChannel.GREEN, curveFloats, offset = 2, stride = 4)
        params.sampleCurveLut256(CurveChannel.BLUE, curveFloats, offset = 3, stride = 4)
        curveBytes.position(0)
        for (i in curveFloats.indices) {
            curveBytes.put((curveFloats[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
        }
        curveBytes.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTextureId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 256, 1, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, curveBytes
        )
    }

    private fun detachEncoderSurfaceInternal() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (viewfinderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, viewfinderEglSurface, viewfinderEglSurface, eglContext)
        }
    }

    private fun releaseAll() {
        detachEncoderSurfaceInternal()
        deleteBlurFbos()
        deleteMeterFbo()
        surfaceTexture?.release()
        surfaceTexture = null
        if (oesTextureId != 0) {
            GLES30.glDeleteTextures(3, intArrayOf(oesTextureId, lutTextureId, curveTextureId), 0)
            oesTextureId = 0; lutTextureId = 0; curveTextureId = 0
        }
        if (meterProgram != 0) { GLES30.glDeleteProgram(meterProgram); meterProgram = 0 }
        if (blurProgram != 0) { GLES30.glDeleteProgram(blurProgram); blurProgram = 0 }
        if (compositeProgram != 0) { GLES30.glDeleteProgram(compositeProgram); compositeProgram = 0 }
        if (vao != 0) { GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0); vao = 0 }
        if (vbo != 0) { GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0); vbo = 0 }
        lastTexUpdateNs = 0L
        frameClockSec = 0f
        curveDirty.set(true)
        if (viewfinderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, viewfinderEglSurface)
            viewfinderEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun createProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        return GLES30.glCreateProgram().also { prog ->
            GLES30.glAttachShader(prog, vs)
            GLES30.glAttachShader(prog, fs)
            GLES30.glLinkProgram(prog)
            val status = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                android.util.Log.e("CinemaRenderer", "Program link failed: ${GLES30.glGetProgramInfoLog(prog)}")
            }
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        return GLES30.glCreateShader(type).also { s ->
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val status = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                android.util.Log.e("CinemaRenderer", "Shader compile failed ($type): ${GLES30.glGetShaderInfoLog(s)}")
            }
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        /**
         * phosLit OffscreenFilmBaker.GLOW_REFERENCE_SHORT_EDGE parity: the glow
         * (halation/bloom/clarity) blur chain is always computed on a fixed
         * reference-edge FBO (9:16 stream -> 360 x 640), never surfaceWidth / 4.
         * Identical kernel radius for viewfinder, 1080p and 4K .mp4.
         */
        private const val GLOW_REFERENCE_SHORT_EDGE = 360
        private const val REF_STREAM_WIDTH = GLOW_REFERENCE_SHORT_EDGE
        private const val REF_STREAM_HEIGHT = GLOW_REFERENCE_SHORT_EDGE * 16 / 9 // 640

        // Fixed virtual-frame texel basis (recorded 1080 x 1920 portrait):
        // sharpen & detail steps must not shrink on 4K encodes.
        private const val VIRTUAL_TEXEL_X = 1f / 1080f
        private const val VIRTUAL_TEXEL_Y = 1f / 1920f
        private const val FRAME_ASPECT = 1080f / 1920f

        private const val QUAD_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        // Raw pre-grade OES passthrough for 64x36 centre-weighted AE metering
        private const val METER_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vUv;
out vec4 fragColor;
uniform samplerExternalOES uOesTex;
uniform mat4 uStMatrix;
void main() {
    vec2 t = (uStMatrix * vec4(clamp(vUv, 0.0, 1.0), 0.0, 1.0)).xy;
    fragColor = vec4(texture(uOesTex, clamp(t, 0.0, 1.0)).rgb, 1.0);
}
"""

        // Separable 9-tap Gaussian blur for 1/4-res ping-pong FBOs (Passes 1-3)
        private const val BLUR_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vUv;
out vec4 fragColor;
uniform samplerExternalOES uOesFallback;
uniform sampler2D uTex;
uniform vec2 uTexel;
uniform vec2 uDir;
uniform int uIsOes;
uniform float uThreshold;
uniform mat4 uStMatrix;
uniform vec2 uContentScale;

vec3 fetch(vec2 uv) {
    vec2 c = clamp(uv, 0.0, 1.0);
    vec3 col;
    if (uIsOes == 1) {
        vec2 sc = (c - 0.5) * uContentScale + 0.5;
        vec2 t = (uStMatrix * vec4(clamp(sc, 0.0, 1.0), 0.0, 1.0)).xy;
        col = texture(uOesFallback, clamp(t, 0.0, 1.0)).rgb;
    } else {
        col = texture(uTex, c).rgb;
    }
    if (uThreshold > 0.0) {
        float l = dot(col, vec3(0.2126, 0.7152, 0.0722));
        float knee = smoothstep(uThreshold, 0.98, l);
        col *= knee;
    }
    return col;
}

void main() {
    vec2 stepUv = uDir * uTexel;
    vec3 sum = fetch(vUv) * 0.227027;
    sum += fetch(vUv + stepUv * 1.0) * 0.1945946;
    sum += fetch(vUv - stepUv * 1.0) * 0.1945946;
    sum += fetch(vUv + stepUv * 2.0) * 0.1216216;
    sum += fetch(vUv - stepUv * 2.0) * 0.1216216;
    sum += fetch(vUv + stepUv * 3.0) * 0.054054;
    sum += fetch(vUv - stepUv * 3.0) * 0.054054;
    sum += fetch(vUv + stepUv * 4.0) * 0.016216;
    sum += fetch(vUv - stepUv * 4.0) * 0.016216;
    fragColor = vec4(sum, 1.0);
}
"""

        // Pass 4: Single-source motion + Pre-LUT + 3D LUT + Post-LUT + Finish + Flicker + Aspect Gate
        private const val PASS4_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp sampler3D;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uOesTex;
uniform sampler2D uBlurTex;
uniform sampler2D uClarityTex;
uniform sampler3D uLutTex;
uniform sampler2D uCurveTex;
uniform mat4 uStMatrix;
uniform float uTime;
uniform vec2 uTexelSize;
uniform float uSurfaceAspect;
uniform float uAspectGate;
uniform vec2 uContentScale;
uniform float uLutSize;
uniform float uFrameAspect;
uniform int uEncoderRot;

uniform float uIntensity;
uniform float uExposureEv;
uniform float uWarmth;
uniform float uTint;
uniform float uBrightness;
uniform float uContrast;
uniform float uWhites;
uniform float uBlacks;
uniform float uShadows;
uniform float uHighlights;
uniform float uDehaze;
uniform float uClarity;
uniform float uChromaAb;
uniform float uSharpen;
uniform float uVibrance;
uniform float uSaturation;
uniform float uHslHue[8];
uniform float uHslSat[8];
uniform float uHslLum[8];
uniform float uShadowHue;
uniform float uShadowSat;
uniform float uMidtoneHue;
uniform float uMidtoneSat;
uniform float uHighlightHue;
uniform float uHighlightSat;
uniform float uGlobalHue;
uniform float uGlobalSat;
uniform float uSplitBlending;
uniform float uSplitBalance;
uniform float uCalib[6];
uniform float uHalation;
uniform float uBloom;
uniform float uLensSoftness;
uniform float uHighlightRolloff;
uniform float uGrain;
uniform float uGrainSize;
uniform float uColorGrain;
uniform float uLightLeak;
uniform float uFade;
uniform float uVignette;

uniform float uGateWeave;
uniform float uImperfectionShake;
uniform float uRollingShake;
uniform float uFlicker;
uniform float uReelFps;
uniform float uFrameOffsetJitter;
uniform float uFrameLineSlip;
uniform float uLightLeakIntensity;
uniform float uLightLeakFrequency;
uniform float uLightLeakSpeed;
uniform int uLightLeakEdge;
uniform int uLightLeakTone;

uniform float uShowZebra;
uniform float uBeforeAfter;
uniform float uCompareSplitX;

float curveCoord(float v) {
    // Texel-center u for the 256x1 ramp (phosLit parity): texel i centers
    // (i+0.5)/256 with value i/255.
    return (clamp(v, 0.0, 1.0) * 255.0 + 0.5) / 256.0;
}

vec3 sampleCam(vec2 uv) {
    vec2 c = (uv - 0.5) * uContentScale + 0.5;
    vec2 t = (uStMatrix * vec4(clamp(c, 0.0, 1.0), 0.0, 1.0)).xy;
    return texture(uOesTex, clamp(t, 0.0, 1.0)).rgb;
}

vec3 rgbToHsv(vec3 c) {
    vec4 K = vec4(0.0, -1.0/3.0, 2.0/3.0, -1.0);
    vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
    vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
    float d = q.x - min(q.w, q.y);
    float e = 1.0e-10;
    return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
}

vec3 hsvToRgb(vec3 c) {
    vec4 K = vec4(1.0, 2.0/3.0, 1.0/3.0, 3.0);
    vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
    return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float hash11(float p) {
    p = fract(p * 0.1031);
    p *= p + 33.33;
    p *= p + p;
    return fract(p);
}

vec2 applySuper8ReelMotion(vec2 uv, out float frameLineMask) {
    frameLineMask = 1.0;
    if (uFrameOffsetJitter <= 0.001 && uFrameLineSlip <= 0.001) return uv;

    // 1. Discrete per-frame index (snaps once per film frame)
    float frameIdx = floor(uTime * max(uReelFps, 1.0));

    // 2. Per-frame X/Y registration jump (vertical jitter ~2x stronger on real 8mm gates)
    float jx = (hash11(frameIdx * 1.13 + 17.0) - 0.5) * 2.0 * uFrameOffsetJitter * 0.006;
    float jy = (hash11(frameIdx * 2.71 + 43.0) - 0.5) * 2.0 * uFrameOffsetJitter * 0.012;

    // 3. Subtle per-frame micro-rotation (±0.4 degrees max)
    float angle = (hash11(frameIdx * 3.91 + 91.0) - 0.5) * uFrameOffsetJitter * 0.014;
    float c = cos(angle);
    float s = sin(angle);
    vec2 centered = uv - 0.5;
    float jitterOverscan = 1.0 + uFrameOffsetJitter * 0.018;
    centered = (mat2(c, -s, s, c) * centered) / jitterOverscan;

    vec2 outUv = centered + 0.5 + vec2(jx, jy);

    // 4. Vertical Frame-Line Slip (intermittent claw slip revealing dark inter-frame bar)
    if (uFrameLineSlip > 0.001) {
        float slipTrigger = hash11(frameIdx * 5.37 + 11.0);
        float slipAmount = smoothstep(0.75 - uFrameLineSlip * 0.35, 1.0, slipTrigger);
        float slipDir = (hash11(frameIdx * 7.19) > 0.5) ? 1.0 : -1.0;
        float slipY = slipAmount * slipDir * uFrameLineSlip * 0.055;
        outUv.y += slipY;

        float barThickness = 0.018 * uFrameLineSlip;
        float distToEdge = min(abs(outUv.y), abs(1.0 - outUv.y));
        if (outUv.y < 0.0 || outUv.y > 1.0) {
            outUv.y = fract(outUv.y);
            frameLineMask = smoothstep(0.0, barThickness, min(outUv.y, 1.0 - outUv.y));
        } else if (slipAmount > 0.1 && distToEdge < barThickness) {
            frameLineMask = smoothstep(0.0, barThickness, distToEdge);
        }
    }

    return clamp(outUv, 0.0, 1.0);
}

vec3 applySuper8LightLeak(vec3 color, vec2 uv, float t) {
    if (uLightLeakIntensity <= 0.001) return color;

    float speed = mix(0.6, 3.8, uLightLeakSpeed);
    float phase = t * speed;

    float wave = sin(phase * 0.73) * sin(phase * 1.91 + 1.3);
    float threshold = mix(0.85, 0.05, uLightLeakFrequency);
    float pulse = smoothstep(threshold, 1.0, wave * 0.5 + 0.5);
    if (pulse <= 0.001) return color;

    float driftY = 0.5 + 0.35 * sin(phase * 0.53);
    float driftX = 0.5 + 0.35 * cos(phase * 0.47);
    vec2 origin = vec2(0.0, driftY);
    if (uLightLeakEdge == 1) {
        origin = vec2(1.0, driftY);
    } else if (uLightLeakEdge == 2) {
        origin = vec2(driftX, (sin(phase * 0.31) > 0.0) ? 0.0 : 1.0);
    } else if (uLightLeakEdge == 3) {
        float pick = fract(sin(floor(phase * 0.25) * 12.9898) * 43758.5453);
        origin = (pick < 0.5) ? vec2(0.0, driftY) : vec2(1.0, driftY);
    }

    vec2 d = (uv - origin) * vec2(1.15, 0.75);
    float blob = exp(-dot(d, d) * 4.5);
    float core = exp(-dot(d, d) * 14.0);

    vec3 outerCol = vec3(1.0, 0.28, 0.04); // Amber Burn
    vec3 coreCol  = vec3(1.0, 0.78, 0.25);
    if (uLightLeakTone == 1) {             // Solar
        outerCol = vec3(1.0, 0.55, 0.08);
        coreCol  = vec3(1.0, 0.96, 0.65);
    } else if (uLightLeakTone == 2) {      // Magenta Bleed
        outerCol = vec3(0.95, 0.12, 0.35);
        coreCol  = vec3(1.0, 0.55, 0.35);
    }

    vec3 leak = (outerCol * blob + coreCol * core * 0.6) * pulse * uLightLeakIntensity;
    return 1.0 - (1.0 - color) * (1.0 - clamp(leak, 0.0, 1.0));
}

vec2 rotateEncoderUv(vec2 uv, int rot) {
    if (rot == 1) return vec2(1.0 - uv.y, uv.x);
    if (rot == 2) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (rot == 3) return vec2(uv.y, 1.0 - uv.x);
    return uv;
}

void main() {
    vec2 surfUv = rotateEncoderUv(vUv, uEncoderRot);

    // Viewfinder-only Before/After: full bypass, or split wipe left of the handle.
    // The encoder pass always receives uCompareSplitX = -1.0 and uBeforeAfter = 0.0,
    // so overlays are never burned into exported .mp4 frames.
    if (uBeforeAfter > 0.5 || (uCompareSplitX >= 0.0 && vUv.x < uCompareSplitX)) {
        fragColor = vec4(sampleCam(surfUv), 1.0);
        return;
    }
    // Amber 2px split hairline on the graded side (#FF9F0A)
    if (uCompareSplitX >= 0.0 && abs(vUv.x - uCompareSplitX) < 0.0025) {
        fragColor = vec4(1.0, 0.6235, 0.0392, 1.0);
        return;
    }

    // 1. UV Transform & Overscan (BEFORE all texture sampling)
    // Stage-0 motion overscan includes rolling shake and 8mm jitter so no motion slider streaks edges.
    float overscan = 1.0 + (uGateWeave + uImperfectionShake + uRollingShake + uFrameOffsetJitter) * 0.015;
    vec2 uv = (surfUv - 0.5) / overscan + 0.5;

    // Gate weave: low-frequency organic X/Y micro-drift <= 0.004 UV
    vec2 weave = vec2(
        sin(uTime * 1.13) * 0.6 + sin(uTime * 2.41) * 0.4,
        cos(uTime * 0.97) * 0.6 + sin(uTime * 1.89) * 0.4
    ) * (uGateWeave * 0.004);

    // Imperfection handheld micro-shake
    vec2 shake = vec2(
        sin(uTime * 7.3) * 0.5 + sin(uTime * 13.7) * 0.5,
        cos(uTime * 6.1) * 0.5 + sin(uTime * 11.9) * 0.5
    ) * (uImperfectionShake * 0.0055);

    // Rolling shutter wobble driven by surfUv.y & uTime
    float rollX = sin(surfUv.y * 18.0 + uTime * 9.5) * uRollingShake * 0.006;
    uv += weave + shake + vec2(rollX, 0.0);

    // Super 8mm discrete per-frame registration jitter & frame-line slip
    float frameLineMask = 1.0;
    uv = applySuper8ReelMotion(uv, frameLineMask);

    // 2a. Stage-1 OPTICS — Lens Softness: color-neutral, energy-conserving
    // 13-tap two-ring radial blur sampled DIRECTLY from the camera frame (never
    // the bright-pass uBlurTex) with fixed portrait virtual texels (uTexelSize)
    // so the diffusion radius is identical in viewfinder, 1080p and 4K exports.
    // Kernel weights sum to exactly 1.0 (0.16 + 4x0.09 + 4x0.07 + 4x0.05): zero
    // brightness gain, zero channel skew; strict mix blend, never additive.
    // Sparse two-ring taps approximate radial diffusion (some edge ghosting can
    // appear on hard high-contrast edges at max 9 virtual px softness).
    // Runs BEFORE chromatic aberration so fringes are never smeared, and
    // uLensSoftness <= 0.001 is a bit-exact no-op (zero extra taps).
    vec3 col = sampleCam(uv);
    if (uLensSoftness > 0.001) {
        vec2 stepUv = uTexelSize * mix(1.5, 9.0, uLensSoftness);
        vec2 halfStep = stepUv * 0.5;
        vec3 soft = col * 0.16
            + sampleCam(uv + vec2(halfStep.x, 0.0)) * 0.09
            + sampleCam(uv - vec2(halfStep.x, 0.0)) * 0.09
            + sampleCam(uv + vec2(0.0, halfStep.y)) * 0.09
            + sampleCam(uv - vec2(0.0, halfStep.y)) * 0.09
            + sampleCam(uv + vec2(stepUv.x, 0.0)) * 0.07
            + sampleCam(uv - vec2(stepUv.x, 0.0)) * 0.07
            + sampleCam(uv + vec2(0.0, stepUv.y)) * 0.07
            + sampleCam(uv - vec2(0.0, stepUv.y)) * 0.07
            + sampleCam(uv + stepUv) * 0.05
            + sampleCam(uv - stepUv) * 0.05
            + sampleCam(uv + vec2(stepUv.x, -stepUv.y)) * 0.05
            + sampleCam(uv + vec2(-stepUv.x, stepUv.y)) * 0.05;
        col = mix(col, soft, clamp(uLensSoftness * 0.95, 0.0, 0.95));
    }

    // 2b. Pre-LUT: Edge-weighted radial chromatic aberration
    // Combines linear + cubic falloff so fringes read cleanly inward from the
    // corners at high values while staying subtle near center and zero at 0.0.
    vec2 caCentered = uv - 0.5;
    if (uChromaAb > 0.001) {
        vec2 off = caCentered * (dot(caCentered, caCentered) + 0.12) * (uChromaAb * 0.045);
        col = vec3(
            sampleCam(uv + off).r,
            col.g,
            sampleCam(uv - off).b
        );
    }

    // 5-tap unsharp mask sharpen
    if (uSharpen > 0.001) {
        vec3 n = sampleCam(uv + vec2(0.0, uTexelSize.y));
        vec3 s = sampleCam(uv - vec2(0.0, uTexelSize.y));
        vec3 e = sampleCam(uv + vec2(uTexelSize.x, 0.0));
        vec3 w = sampleCam(uv - vec2(uTexelSize.x, 0.0));
        vec3 lap = col * 4.0 - (n + s + e + w);
        col = clamp(col + lap * (uSharpen * 0.45), 0.0, 1.0);
    }

    // Light & WB (phosLit R/B & G/M white-balance multipliers; brightness keeps
    // reelLit's -1..1 slider mapping since phosLit's uniform range differs)
    col *= exp2(uExposureEv);
    col.r *= (1.0 + uWarmth * 0.15);
    col.b *= (1.0 - uWarmth * 0.15);
    col.r *= (1.0 + uTint * 0.07);
    col.g *= (1.0 - uTint * 0.14);
    col.b *= (1.0 + uTint * 0.07);
    col += uBrightness * 0.22;

    float cFactor = 1.0 + uContrast * 0.55;
    col = (col - 0.5) * cFactor + 0.5;

    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float shadowW = pow(clamp(1.0 - luma, 0.0, 1.0), 2.0);
    float highlightW = pow(clamp(luma, 0.0, 1.0), 2.0);
    col += uShadows * shadowW * 0.35;
    col += uHighlights * highlightW * 0.35;
    col += uWhites * smoothstep(0.65, 1.0, luma) * 0.25;
    col -= uBlacks * smoothstep(0.35, 0.0, luma) * 0.25;
    col = (col - 0.35 * (1.0 - luma)) * (1.0 + uDehaze * 0.30) + 0.35 * (1.0 - luma);

    col = clamp(col, 0.0, 1.0);

    // 3. 256x1 RGBA Tone Curve (phosLit order: per-channel splines first, then
    // the LUMA channel as a hue-preserving gain; ramp packing r=luma, g=red,
    // b=green, a=blue; texel-center sampling)
    col.r = texture(uCurveTex, vec2(curveCoord(col.r), 0.5)).g;
    col.g = texture(uCurveTex, vec2(curveCoord(col.g), 0.5)).b;
    col.b = texture(uCurveTex, vec2(curveCoord(col.b), 0.5)).a;
    float curLuma = max(dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722)), 1e-4);
    float curvedLuma = texture(uCurveTex, vec2(curveCoord(curLuma), 0.5)).r;
    col *= curvedLuma / curLuma;
    col = clamp(col, 0.0, 1.0);

    // 4. Optical glow from the shared 360x640 bright-pass blur (phosLit stage 3:
    // AFTER the tone curve, BEFORE the LUT). Blur lives in full content space —
    // remap through this draw's own framing crop (identical transform to
    // sampleCam) so viewfinder and encoder glow land on the same scene point.
    // Lens Softness is NOT here anymore: it is a Stage-1 neutral camera-space
    // mix; sharing this thresholded field caused a full-frame tinted wash.
    // Clarity reads its OWN unthresholded chain (uClarityTex): reading the glow
    // bright-pass as the low-frequency field left mid/shadow local contrast at
    // zero, and forcing that chain unthresholded ungated the warm halation add.
    if (uHalation > 0.001 || uBloom > 0.001 || abs(uClarity) > 0.001) {
        vec2 blurUv = clamp((uv - 0.5) * uContentScale + 0.5, 0.0, 1.0);
        if (abs(uClarity) > 0.001) {
            col += (col - texture(uClarityTex, blurUv).rgb) * (uClarity * 0.6);
        }
        if (uHalation > 0.001 || uBloom > 0.001) {
            vec3 blurCol = texture(uBlurTex, blurUv).rgb;
            // Halation: red-orange scatter added onto the bright-pass field
            // (phosLit coefficients: vec3(1.0, 0.24, 0.04) * uHalation * 1.15)
            if (uHalation > 0.001) {
                col += blurCol * vec3(1.0, 0.24, 0.04) * (uHalation * 1.15);
            }
            // Bloom: neutral Pro-Mist diffusion (phosLit: glow * uBloom * 0.45)
            col += blurCol * (uBloom * 0.45);
        }
        col = clamp(col, 0.0, 1.0);
    }

    // 4b. Filmic highlight shoulder (phosLit stage 3b: endpoint-preserving
    // rational roll-off above 0.65 luma, faint warm print tint; AFTER glow,
    // BEFORE the LUT, so lamps roll into creamy highlights not flat white)
    if (uHighlightRolloff > 0.001) {
        float shoulderLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        if (shoulderLuma > 0.65) {
            float t = (shoulderLuma - 0.65) / 0.35;
            float a = uHighlightRolloff * 1.9;
            float cT = t / (1.0 + a * t);
            float c1 = 1.0 / (1.0 + a);
            float hRaw = cT / c1;
            float h = t + (hRaw - t) * smoothstep(0.0, 0.40, t);
            float targetLuma = 0.65 + 0.35 * h;
            col *= targetLuma / max(shoulderLuma, 1e-4);
            col += vec3(0.014, 0.006, 0.0) * h * uHighlightRolloff;
            col = clamp(col, 0.0, 1.0);
        }
    }

    // 3. 3D LUT (trilinear GL_RGB16F) with half-texel corrected lookup, blended by uIntensity
    vec3 lutUv = (clamp(col, 0.0, 1.0) * (uLutSize - 1.0) + 0.5) / uLutSize;
    vec3 lutCol = texture(uLutTex, lutUv).rgb;
    col = mix(col, lutCol, clamp(uIntensity, 0.0, 1.0));

    // 4. Post-LUT: Skin-safe Vibrance & Global Saturation (phosLit stage 4b —
    // hue-windowed skin guard centred 28°±26°, attenuation weighted on mid-sat
    // pixels; reelLit's saturation slider is -1..1 neutral-0, so the mix gain
    // becomes 1.0 + uSaturation vs phosLit's direct multiplier at neutral 1.0)
    if (abs(uVibrance) > 0.001) {
        float vMax = max(col.r, max(col.g, col.b));
        float vMin = min(col.r, min(col.g, col.b));
        float vSat = vMax - vMin;
        float vibLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float skinHue = rgbToHsv(clamp(col, 0.0, 1.0)).x * 360.0;
        float skin = (1.0 - smoothstep(0.0, 26.0, abs(skinHue - 28.0)))
            * smoothstep(0.08, 0.20, vSat) * (1.0 - smoothstep(0.45, 0.75, vSat));
        float gain = uVibrance * (1.0 - smoothstep(0.1, 0.6, vSat) * 0.85) * (1.0 - 0.55 * skin);
        col = mix(vec3(vibLuma), col, clamp(1.0 + gain, 0.0, 2.2));
    }
    if (abs(uSaturation) > 0.001) {
        float satLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        col = mix(vec3(satLuma), col, clamp(1.0 + uSaturation, 0.0, 2.5));
    }

    // 8-Band HSL Mixer (phosLit stage 4b: uniform 45°-spaced centers, full
    // weight inside 15°, feathered to 0 at 37.5° so neighbouring bands
    // cross-fade with no hard seams; hue ±30°, saturation x<=2.5, value ±30%)
    float hslMx = max(col.r, max(col.g, col.b));
    float hslMn = min(col.r, min(col.g, col.b));
    float hslHue = rgbToHsv(clamp(col, 0.0, 1.0)).x * 360.0;
    float hueShift = 0.0; float satMul = 1.0; float valAdd = 0.0;
    for (int i = 0; i < 8; i++) {
        float center = float(i) * 45.0;
        float dist = abs(hslHue - center);
        dist = min(dist, 360.0 - dist);
        float w = 1.0 - smoothstep(15.0, 37.5, dist);
        hueShift += uHslHue[i] * 30.0 * w;
        satMul += uHslSat[i] * w;
        valAdd += uHslLum[i] * 0.30 * w;
    }
    float hslS = (hslMx - hslMn) / max(hslMx, 1e-4);
    col = hsvToRgb(vec3(
        mod(hslHue + hueShift, 360.0) / 360.0,
        clamp(hslS * clamp(satMul, 0.0, 2.5), 0.0, 1.0),
        clamp(hslMx * (1.0 + valAdd), 0.0, 1.0)
    ));

    // Calibration RGB shifts (hue crosstalk + per-primary saturation; phosLit has no
    // calibration stage, so zero values are a bit-exact no-op for 1:1 parity)
    col.g += col.r * uCalib[0] * 0.15;
    col.r += col.b * uCalib[2] * 0.12;
    col.b += col.g * uCalib[4] * 0.12;
    if (abs(uCalib[1]) > 0.001 || abs(uCalib[3]) > 0.001 || abs(uCalib[5]) > 0.001) {
        float calLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        col.r = calLuma + (col.r - calLuma) * clamp(1.0 + uCalib[1], 0.0, 2.0);
        col.g = calLuma + (col.g - calLuma) * clamp(1.0 + uCalib[3], 0.0, 2.0);
        col.b = calLuma + (col.b - calLuma) * clamp(1.0 + uCalib[5], 0.0, 2.0);
        col = clamp(col, 0.0, 1.0);
    }

    // Split Toning / Color Grading (Shadows, Midtones, Highlights, Global)
    float balL = clamp(dot(col, vec3(0.2126, 0.7152, 0.0722)) + uSplitBalance * 0.35, 0.0, 1.0);
    float spread = mix(0.15, 0.55, uSplitBlending);
    float shMask = 1.0 - smoothstep(0.0, 0.5 + spread * 0.4, balL);
    float hiMask = smoothstep(0.5 - spread * 0.4, 1.0, balL);
    float midMask = clamp(1.0 - shMask - hiMask, 0.0, 1.0);
    col += (hsvToRgb(vec3(uShadowHue, 1.0, 0.5)) - 0.5) * (uShadowSat * shMask * 0.35);
    col += (hsvToRgb(vec3(uMidtoneHue, 1.0, 0.5)) - 0.5) * (uMidtoneSat * midMask * 0.25);
    col += (hsvToRgb(vec3(uHighlightHue, 1.0, 0.5)) - 0.5) * (uHighlightSat * hiMask * 0.35);
    col += (hsvToRgb(vec3(uGlobalHue, 1.0, 0.5)) - 0.5) * (uGlobalSat * 0.25);

    // 5. Film Finish & Temporal Flicker (highlight shoulder moved pre-LUT above)

    if (uGrain > 0.001) {
        float gScale = mix(1.0, 3.2, clamp(uGrainSize, 0.0, 1.0));
        // phosLit stage 5 emulsion grain: normalized-UV 900-cell grid (identical
        // cell count across viewfinder, 1080p and 4K), midtone bell weight
        // 0.25 + 3*l*(1-l), amplitude 0.42, per-frame seed fract(uTime)*257.
        vec2 gUv = floor(surfUv * (900.0 / gScale));
        float gMono = hash12(gUv + fract(uTime) * 257.0) - 0.5;
        float grainLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float grainWeight = 0.25 + 3.0 * grainLuma * (1.0 - grainLuma);
        col += vec3(gMono * uGrain * grainWeight * 0.42);
    }
    // phosLit stage 5b: RGB dye-cloud grain (per-channel silver-halide speckle,
    // blue layer coarsest / green finest), clustered in midtones + shadows like
    // a scanned color negative instead of uniform monochrome static.
    if (uColorGrain > 0.001) {
        float cgScale = mix(1.0, 3.2, clamp(uGrainSize, 0.0, 1.0));
        vec2 dyeCell = floor(surfUv * (820.0 / cgScale));
        float dyeSeed = fract(uTime) * 257.0;
        float nr = hash12(dyeCell + dyeSeed + vec2(0.0, 0.0)) - 0.5;
        float ng = hash12(dyeCell + dyeSeed + vec2(31.7, 11.3)) - 0.5;
        float nb = hash12(dyeCell + dyeSeed + vec2(57.1, 91.7)) - 0.5;
        float dyeLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float dyeWeight = 0.30 + 2.0 * dyeLuma * (1.0 - dyeLuma) + 0.55 * (1.0 - dyeLuma);
        col += vec3(nr, ng * 0.55, nb * (1.25 + (1.0 - dyeLuma) * 0.5))
            * uColorGrain * dyeWeight * 0.30;
    }

    // phosLit stage 5c: analog edge light leak — asymmetric amber-crimson wash
    // anchored on a drifting point around the frame border, per-shot uTime seed.
    if (uLightLeak > 0.001) {
        float leakPhase = fract(uTime * 0.021);
        vec2 anchor = vec2(
            0.5 + 0.62 * sin(leakPhase * 6.28318),
            0.5 + 0.62 * cos(leakPhase * 4.71)
        );
        vec2 leakD = (surfUv - anchor) * vec2(1.12, 1.0);
        float leakMask = pow(max(1.0 - length(leakD) / 0.95, 0.0), 2.3);
        float breath = max(0.72 + 0.28 * sin(uTime * 0.55), 0.0);
        col += vec3(0.34, 0.12, 0.03) * leakMask * uLightLeak * 0.85 * breath;
    }

    // Matte Fade (phosLit stage 5d print washout: exposure-like contrast drop
    // across the whole ramp with a +0.10*f black floor — identical at f=1 to
    // the old mix form but with phosLit's exact floor constant)
    col = col * (1.0 - uFade * 0.14) + (uFade * 0.10);

    // Vignette (phosLit stage 5 falloff shape: distSq * uVignette * 2.4 in
    // normalized output UV — the same uv region maps to the same pixels in the
    // viewfinder crop and the encoded frame, so preview and .mp4 match exactly)
    if (uVignette > 0.001) {
        vec2 vigC = surfUv - 0.5;
        float distSq = dot(vigC, vigC);
        col *= clamp(1.0 - distSq * uVignette * 2.4, 0.0, 1.0);
    }

    // Temporal Light Flicker
    float flickerMod = 1.0 + sin(uTime * 1.7) * sin(uTime * 0.63) * uFlicker * 0.045;
    col *= flickerMod;

    // Super 8mm Light Leaks (screen blend before frame-line & Aspect Gate masks)
    col = applySuper8LightLeak(clamp(col, 0.0, 1.0), surfUv, uTime);

    col = clamp(col, 0.0, 1.0);

    // Viewfinder-only Exposure Zebras (forced 0.0 on encoder pass)
    if (uShowZebra > 0.5) {
        float zl = dot(col, vec3(0.2126, 0.7152, 0.0722));
        float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) * 0.06 + uTime * 2.0));
        if (zl > 0.94 && stripe > 0.5) {
            col = mix(col, vec3(1.0, 0.23, 0.19), 0.75);
        } else if (zl < 0.03 && stripe > 0.5) {
            col = mix(col, vec3(0.04, 0.52, 1.0), 0.75);
        }
    }

    // Apply Super 8mm inter-frame dark divider bar before Aspect Gate mask
    col *= frameLineMask;

    // 6. Aspect Gate Mask (last stage: identical in viewfinder & MP4)
    if (uAspectGate > 0.0) {
        if (uAspectGate > uSurfaceAspect + 0.01) {
            // Letterbox (top & bottom black bars for 1.85:1, 2.39:1)
            float visibleHeight = uSurfaceAspect / uAspectGate;
            float margin = (1.0 - visibleHeight) * 0.5;
            if (vUv.y < margin || vUv.y > 1.0 - margin) {
                fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }
        } else if (uAspectGate < uSurfaceAspect - 0.01) {
            // Pillarbox (left & right black bars for 4:3, 1:1, 9:16)
            float visibleWidth = uAspectGate / uSurfaceAspect;
            float margin = (1.0 - visibleWidth) * 0.5;
            if (vUv.x < margin || vUv.x > 1.0 - margin) {
                fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }
        }
    }

    fragColor = vec4(col, 1.0);
}
"""
    }
}
