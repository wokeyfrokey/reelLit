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

    @Volatile private var viewfinderWidth = 1080
    @Volatile private var viewfinderHeight = 1920
    @Volatile private var encoderWidth = 1920
    @Volatile private var encoderHeight = 1080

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
    private var uHasHsl = -1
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
    private var uColorDensity = -1
    private var uGrain = -1
    private var uGrainSize = -1
    private var uGrainSoftness = -1
    private var uGrainColor = -1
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
    private var uMirrorX = -1
    private var uGrainFineTex = -1
    private var uGrainCloudTex = -1
    private var uGrainOffset0 = -1
    private var uGrainOffset1 = -1
    private var uGrainOffset2 = -1
    private var grainFineTexId = 0
    private var grainCloudTexId = 0
    private var cameraFrameIndex = 0
    private var grainOff0X = 0f
    private var grainOff0Y = 0f
    private var grainOff1X = 0f
    private var grainOff1Y = 0f
    private var grainOff2X = 0f
    private var grainOff2Y = 0f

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
    private val framePending = AtomicBoolean(false)
    private val histogramEnabledFlag = AtomicBoolean(false)
    private val beforeAfterFlag = AtomicBoolean(false)
    private val mirrorXFlag = AtomicBoolean(false)
    private val compareSplitXRef = AtomicReference(-1f)
    private val recordingActive = AtomicBoolean(false)
    private var perfWindowStartMs = 0L
    private var perfFrameCount = 0L
    private var perfDrawNsSum = 0L
    private var perfEncSwapNsSum = 0L
    private var perfEncFrames = 0L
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
        framePending.set(false)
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
        val t = HandlerThread("reelLits-gl", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        glThread = t
        val h = Handler(t.looper)
        glHandler = h
        h.post {
            initEgl(surface)
            initGlResources()
            val st = SurfaceTexture(oesTextureId).apply {
                setOnFrameAvailableListener({
                    // RENDERMODE_WHEN_DIRTY: coalesce callbacks so queued draws never pile up
                    if (framePending.compareAndSet(false, true)) {
                        glHandler?.post(frameAvailableRunnable)
                    }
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
        framePending.set(false)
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
        val safe = params.sanitized()
        val prev = paramsRef.getAndSet(safe)
        if (prev.reelCadence != safe.reelCadence) {
            lastTexUpdateNs = 0L
        }
        if (prev.lumaCurve !== safe.lumaCurve ||
            prev.redCurve !== safe.redCurve ||
            prev.greenCurve !== safe.greenCurve ||
            prev.blueCurve !== safe.blueCurve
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

    fun setMirrorX(mirrored: Boolean) {
        mirrorXFlag.set(mirrored)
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

        // External OES camera texture + LUT + Curve + dual seamless 256x256 grain tiles
        val tex = IntArray(5)
        GLES30.glGenTextures(5, tex, 0)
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

        // Seamless 256x256 RGBA8 grain textures (fine dust + 2-pass Gaussian clouds)
        grainFineTexId = tex[3]
        grainCloudTexId = tex[4]
        uploadProceduralGrainTextures()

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
        uHasHsl = loc(compositeProgram, "uHasHsl")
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
        uColorDensity = loc(compositeProgram, "uColorDensity")
        uGrain = loc(compositeProgram, "uGrain")
        uGrainSize = loc(compositeProgram, "uGrainSize")
        uGrainSoftness = loc(compositeProgram, "uGrainSoftness")
        uGrainColor = loc(compositeProgram, "uGrainColor")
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
        uMirrorX = loc(compositeProgram, "uMirrorX")
        uGrainFineTex = loc(compositeProgram, "uGrainFineTex")
        uGrainCloudTex = loc(compositeProgram, "uGrainCloudTex")
        uGrainOffset0 = loc(compositeProgram, "uGrainOffset0")
        uGrainOffset1 = loc(compositeProgram, "uGrainOffset1")
        uGrainOffset2 = loc(compositeProgram, "uGrainOffset2")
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
            cameraFrameIndex++
            updateGrainOffsetsForFrame(cameraFrameIndex)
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
        val drawStartNs = SystemClock.elapsedRealtimeNanos()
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
        perfDrawNsSum += (SystemClock.elapsedRealtimeNanos() - drawStartNs)

        // Throttled histogram sampling (~10 fps), only when visible and not recording 4K
        if (onHistogramSample != null &&
            histogramEnabledFlag.get() &&
            !(recordingActive.get() && maxOf(encoderWidth, encoderHeight) >= 3840) &&
            nowMs - lastHistMs >= 95L
        ) {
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
                    val encSwapStartNs = SystemClock.elapsedRealtimeNanos()
                    if (!EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)) {
                        android.util.Log.e(
                            "CinemaRenderer",
                            "encoder eglSwapBuffers failed: 0x${EGL14.eglGetError().toString(16)}"
                        )
                    }
                    perfEncSwapNsSum += (SystemClock.elapsedRealtimeNanos() - encSwapStartNs)
                    perfEncFrames++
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

        // Zero-alloc 1s / 60-frame profiler
        perfFrameCount++
        if (perfWindowStartMs == 0L) {
            perfWindowStartMs = nowMs
        } else {
            val elapsedMs = nowMs - perfWindowStartMs
            if (elapsedMs >= 1000L || perfFrameCount >= 60L) {
                val camFps = perfFrameCount * 1000f / elapsedMs.coerceAtLeast(1L)
                val avgDrawMs = (perfDrawNsSum / perfFrameCount.coerceAtLeast(1L)) / 1_000_000f
                val avgEncSwapMs = if (perfEncFrames > 0L) (perfEncSwapNsSum / perfEncFrames) / 1_000_000f else 0f
                android.util.Log.d(
                    "ReelPerf",
                    "camFps=${"%.1f".format(camFps)} drawMs=${"%.2f".format(avgDrawMs)} " +
                        "encSwapMs=${"%.2f".format(avgEncSwapMs)} res=${encoderWidth}x${encoderHeight} rec=${recordingActive.get()}"
                )
                perfWindowStartMs = nowMs
                perfFrameCount = 0L
                perfDrawNsSum = 0L
                perfEncSwapNsSum = 0L
                perfEncFrames = 0L
            }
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
            GLES30.glUniform1f(uBlurThreshold, 0.86f)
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

        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, grainFineTexId)
        GLES30.glUniform1i(uGrainFineTex, 5)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE6)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, grainCloudTexId)
        GLES30.glUniform1i(uGrainCloudTex, 6)

        GLES30.glUniformMatrix4fv(uStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniform1f(uTime, timeSec)
        // Fixed virtual-frame texel basis: 4K encodes must not sample sharpen
        // taps 2x farther apart than the 1080p preview.
        GLES30.glUniform2f(uTexelSize, VIRTUAL_TEXEL_X, VIRTUAL_TEXEL_Y)
        val orientDeg = if (isEncoderPass) encoderOrientationDeg else deviceOrientationDeg
        val isLandscape = width > height
        val surfaceRot = when (orientDeg) {
            270 -> 1 // ROTATION_90 (phone top left, standard landscape)
            180 -> 2 // ROTATION_180 (upside-down)
            90 -> 3  // ROTATION_270 (phone top right, reverse landscape)
            else -> 0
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
            val streamAspect = if (isLandscape) 16f / 9f else 9f / 16f
            if (surfaceAspect < streamAspect) {
                scaleX = surfaceAspect / streamAspect
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = streamAspect / surfaceAspect
            }
        }
        val effectiveGate = if (params.aspectGate == com.reellits.app.core.AspectGate.FULL_16_9) {
            0f
        } else {
            params.aspectGate.ratio
        }
        GLES30.glUniform1f(uSurfaceAspect, surfaceAspect)
        GLES30.glUniform1f(uAspectGate, effectiveGate)
        GLES30.glUniform2f(uContentScale, scaleX, scaleY)
        GLES30.glUniform1i(uEncoderRot, surfaceRot)
        // Half-texel corrected LUT lookup needs the live cube size.
        GLES30.glUniform1f(uLutSize, activeLutSize.toFloat())
        // Vignette oval is anchored to the recorded frame aspect, identical on
        // every viewfinder shape and every export resolution.
        GLES30.glUniform1f(uFrameAspect, FRAME_ASPECT)

        // Viewfinder-only overlays: unconditionally forced off on the encoder
        // pass here (belt-and-braces, in addition to the caller's 0f/0f/-1f) so
        // no zebra, before/after or split wipe can ever be burned into an .mp4.
        val effZebra = if (isEncoderPass) 0f else showZebra
        val effBeforeAfter = if (isEncoderPass) 0f else beforeAfter
        val effCompareSplitX = if (isEncoderPass) -1f else compareSplitX
        GLES30.glUniform1f(uMirrorX, if (!isEncoderPass && mirrorXFlag.get()) 1f else 0f)
        bindLookUniforms(params, timeSec, effZebra, effBeforeAfter, effCompareSplitX)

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
        var hasHsl = false
        for (i in 0 until 8) {
            if (i < bands.size) {
                val b = bands[i]
                hslHueArr[i] = b.hue
                hslSatArr[i] = b.saturation
                hslLumArr[i] = b.luminance
                if (kotlin.math.abs(b.hue) > 0.001f ||
                    kotlin.math.abs(b.saturation) > 0.001f ||
                    kotlin.math.abs(b.luminance) > 0.001f
                ) {
                    hasHsl = true
                }
            } else {
                hslHueArr[i] = 0f; hslSatArr[i] = 0f; hslLumArr[i] = 0f
            }
        }
        GLES30.glUniform1fv(uHslHue, 8, hslHueArr, 0)
        GLES30.glUniform1fv(uHslSat, 8, hslSatArr, 0)
        GLES30.glUniform1fv(uHslLum, 8, hslLumArr, 0)
        GLES30.glUniform1f(uHasHsl, if (hasHsl) 1f else 0f)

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
        GLES30.glUniform1f(uHighlightRolloff, params.highlightRolloff.coerceIn(0f, 1f))
        GLES30.glUniform1f(uColorDensity, params.colorDensity.coerceIn(0f, 1f))
        GLES30.glUniform1f(uGrain, params.grain)
        GLES30.glUniform1f(uGrainSize, params.grainSize)
        GLES30.glUniform1f(uGrainSoftness, params.grainSoftness.coerceIn(0f, 1f))
        GLES30.glUniform1f(uGrainColor, params.grainColor.coerceIn(0f, 1f))
        GLES30.glUniform2f(uGrainOffset0, grainOff0X, grainOff0Y)
        GLES30.glUniform2f(uGrainOffset1, grainOff1X, grainOff1Y)
        GLES30.glUniform2f(uGrainOffset2, grainOff2X, grainOff2Y)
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

    fun setHistogramEnabled(enabled: Boolean) {
        histogramEnabledFlag.set(enabled)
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
                // Half-float color attachments are not renderable on every
                // ES 3.0 driver: fall back to 8-bit RGBA so clarity/glow never
                // silently sample an incomplete FBO.
                android.util.Log.w(
                    "CinemaRenderer",
                    "Blur FBO[$idx] RGBA16F incomplete: 0x${fbStatus.toString(16)}; falling back to GL_RGBA8"
                )
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[idx])
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, nw, nh, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
                )
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[idx])
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texs[idx], 0
                )
                val fb2 = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
                if (fb2 != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    android.util.Log.e(
                        "CinemaRenderer",
                        "Blur FBO[$idx] RGBA8 also incomplete: 0x${fb2.toString(16)}"
                    )
                }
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
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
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
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTextureId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 256, 1, 0,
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

    private fun hashFrameUnit(frame: Int, salt: Int): Float {
        var h = frame xor salt
        h = (h xor (h ushr 16)) * 0x7FEB352D
        h = (h xor (h ushr 15)) * 0x846CA68B.toInt()
        h = h xor (h ushr 16)
        return ((h ushr 8) and 0x00FFFFFF) / 16_777_216f
    }

    private fun updateGrainOffsetsForFrame(frame: Int) {
        grainOff0X = hashFrameUnit(frame, 0x517CC1B7)
        grainOff0Y = hashFrameUnit(frame, 0x9E3779B9.toInt())
        grainOff1X = hashFrameUnit(frame, 0x85EBCA6B.toInt())
        grainOff1Y = hashFrameUnit(frame, 0xC2B2AE35.toInt())
        grainOff2X = hashFrameUnit(frame, 0x27D4EB2D)
        grainOff2Y = hashFrameUnit(frame, 0x165667B1)
    }

    private fun uploadProceduralGrainTextures() {
        val size = 256
        val count = size * size
        val rgba = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())

        // Fixed deterministic PCG32 PRNG (identical grain across sessions)
        var pcgState = 0x853C49E6748FEA9BUL
        val pcgInc = 0xDA3E39CB94B95BDBUL
        fun nextUnit(): Float {
            val old = pcgState
            pcgState = old * 6364136223846793005UL + pcgInc
            val xorshifted = (((old shr 18) xor old) shr 27).toUInt()
            val rot = (old shr 59).toInt()
            val res = (xorshifted shr rot) or (xorshifted shl ((-rot) and 31))
            return (res shr 8).toFloat() / 16_777_216f
        }
        fun nextTpdf(): Float = nextUnit() + nextUnit() - 1f

        // 1) Fine silver-halide dust (3 uncorrelated TPDF channels, std ~ 0.22)
        rgba.position(0)
        for (i in 0 until count) {
            for (c in 0 until 3) {
                val v = (128f + nextTpdf() * 0.5389f * 255f).toInt().coerceIn(0, 255)
                rgba.put(v.toByte())
            }
            rgba.put(255.toByte())
        }
        rgba.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, grainFineTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, size, size, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgba
        )

        // 2) Seamless 2-pass wrapping 5-tap Gaussian dye clouds [1,4,6,4,1]/16
        val channels = Array(3) { FloatArray(count) { nextTpdf() } }
        val scratch = FloatArray(count)
        val mask = size - 1
        for (ch in channels) {
            repeat(2) {
                // Horizontal wrapping pass
                for (y in 0 until size) {
                    val row = y * size
                    for (x in 0 until size) {
                        scratch[row + x] = (
                            ch[row + ((x - 2) and mask)] +
                                4f * ch[row + ((x - 1) and mask)] +
                                6f * ch[row + x] +
                                4f * ch[row + ((x + 1) and mask)] +
                                ch[row + ((x + 2) and mask)]
                            ) * (1f / 16f)
                    }
                }
                // Vertical wrapping pass
                for (y in 0 until size) {
                    val rM2 = ((y - 2) and mask) * size
                    val rM1 = ((y - 1) and mask) * size
                    val r0 = y * size
                    val rP1 = ((y + 1) and mask) * size
                    val rP2 = ((y + 2) and mask) * size
                    for (x in 0 until size) {
                        ch[r0 + x] = (
                            scratch[rM2 + x] +
                                4f * scratch[rM1 + x] +
                                6f * scratch[r0 + x] +
                                4f * scratch[rP1 + x] +
                                scratch[rP2 + x]
                            ) * (1f / 16f)
                    }
                }
            }
            // Re-normalize to zero mean and RMS std = 0.22
            var sum = 0.0
            for (v in ch) sum += v
            val mean = (sum / count).toFloat()
            var sq = 0.0
            for (i in 0 until count) {
                val d = ch[i] - mean
                ch[i] = d
                sq += d * d
            }
            val std = kotlin.math.sqrt(sq / count).toFloat().coerceAtLeast(1e-5f)
            val gain = 0.22f / std
            for (i in 0 until count) ch[i] *= gain
        }

        rgba.position(0)
        for (i in 0 until count) {
            for (c in 0 until 3) {
                val v = (128f + channels[c][i] * 255f).toInt().coerceIn(0, 255)
                rgba.put(v.toByte())
            }
            rgba.put(255.toByte())
        }
        rgba.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, grainCloudTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, size, size, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgba
        )
    }

    private fun releaseAll() {
        detachEncoderSurfaceInternal()
        deleteBlurFbos()
        deleteMeterFbo()
        surfaceTexture?.release()
        surfaceTexture = null
        if (oesTextureId != 0) {
            GLES30.glDeleteTextures(
                5,
                intArrayOf(oesTextureId, lutTextureId, curveTextureId, grainFineTexId, grainCloudTexId),
                0
            )
            oesTextureId = 0; lutTextureId = 0; curveTextureId = 0
            grainFineTexId = 0; grainCloudTexId = 0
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
        float knee = smoothstep(uThreshold, 0.99, l);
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
precision highp int;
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
uniform float uHasHsl;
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
uniform float uColorDensity;
uniform float uGrain;
uniform float uGrainSize;
uniform float uGrainSoftness;
uniform float uGrainColor;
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
uniform float uMirrorX;
uniform sampler2D uGrainFineTex;
uniform sampler2D uGrainCloudTex;
uniform vec2 uGrainOffset0;
uniform vec2 uGrainOffset1;
uniform vec2 uGrainOffset2;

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

// Chromatic-aberration-aware camera sample: R at +caOff, G centered, B at
// -caOff. Used by every Stage-1 optical tap (softness kernel AND the plain
// center) so Chroma Aberration and Lens Softness compose: all three channels
// get the SAME diffusion kernel at their own CA-shifted centers instead of
// CA re-inserting sharp R/B samples over a softened G.
vec3 sampleCamCA(vec2 p, vec2 caOff) {
    if (uChromaAb <= 0.001) return sampleCam(p);
    return vec3(sampleCam(p + caOff).r, sampleCam(p).g, sampleCam(p - caOff).b);
}

// Luma-preserving 4-tap diagonal bilateral YCbCr chroma-only denoise: strips
// high-ISO blue/green/magenta Bayer confetti when Samsung HAL aborts TNR
// mid-pan while leaving Rec.709 luminance sharpness 100% untouched. Uses plain
// sampleCam (4 OES fetches total instead of 24 when CA is active).
vec3 denoiseChromaPreGrade(vec3 centerCol, vec2 uv, vec2 caOff, vec2 baseTexel) {
    const vec3 LW = vec3(0.2126, 0.7152, 0.0722);
    float yC = dot(centerCol, LW);
    vec2 cc = vec2(centerCol.b - yC, centerCol.r - yC);
    vec2 cSum = cc;
    float wSum = 1.0;

    vec2 offs[4] = vec2[4](
        vec2( 2.0,  2.0), vec2(-2.0,  2.0), vec2( 2.0, -2.0), vec2(-2.0, -2.0)
    );
    for (int i = 0; i < 4; i++) {
        vec3 s = sampleCam(uv + offs[i] * baseTexel);
        float yS = dot(s, LW);
        vec2 cs = vec2(s.b - yS, s.r - yS);
        float dy = yS - yC;
        float dc = length(cs - cc);
        float wY = exp(-dy * dy * 500.0);
        float wC = 1.0 - 0.65 * smoothstep(0.18, 0.40, dc);
        float w = wY * wC;
        cSum += cs * w;
        wSum += w;
    }

    float amt = mix(0.88, 0.35, smoothstep(0.25, 0.80, yC));
    vec2 finalC = mix(cc, cSum / wSum, amt);
    float cb = finalC.x;
    float cr = finalC.y;
    return clamp(vec3(
        yC + cr,
        yC - 0.29725951 * cr - 0.10095078 * cb,
        yC + cb
    ), 0.0, 1.0);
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
    centered = mat2(c, -s, s, c) * centered;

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

// Film-print dye-cloud noise helpers (Stage 7 grain softness / 3-layer CMY grain)
// Integer (explicit highp uint) PCG bit-hash for the 1-LSB output TPDF dither:
// 32-bit integer math never truncates to mediump and never decays in fract().
float printHash21(vec2 p) {
    highp uvec2 q = uvec2(highp ivec2(floor(p)) + ivec2(100000));
    q = q * 1664525u + 1013904223u;
    q.x += q.y * 1664525u;
    q.y += q.x * 1664525u;
    q = q ^ (q >> 16u);
    q.x += q.y * 1664525u;
    q.y += q.x * 1664525u;
    q = q ^ (q >> 16u);
    return float(q.x & 0x00FFFFFFu) * (1.0 / 16777216.0);
}

void main() {
    vec2 dispUv = vec2(mix(vUv.x, 1.0 - vUv.x, uMirrorX), vUv.y);
    vec2 surfUv = rotateEncoderUv(dispUv, uEncoderRot);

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

    // 2a. Stage-1 OPTICS — Lens Softness (13-tap circular diffusion) composed
    // with radial Chromatic Aberration: every kernel tap uses sampleCamCA so
    // R/G/B are each diffused at their own CA-shifted center (previously the
    // CA pass after this block re-inserted SHARP R/B samples over a softened G,
    // which made Lens Softness look like it was splitting colours into CA
    // fringes). With uChromaAb <= 0.001 sampleCamCA == sampleCam (color-neutral).
    // 13-tap two-ring circular optical diffusion sampled DIRECTLY from the
    // camera frame (never the bright-pass uBlurTex).
    // uTexelSize is one portrait virtual pixel (1/1080, 1/1920) and is divided
    // by uContentScale so the disc stays perfectly circular in content space for
    // BOTH the cropped viewfinder and the 1:1 encoder pass (no anisotropic
    // stretch, identical diffusion radius in preview, 1080p and 4K exports).
    // Two concentric rings (inner r1, outer r2) avoid the empty gaps of a wide
    // single-ring jump, so high-contrast lines soften smoothly with no
    // double-edge ghosting. Radii sweep 1.2..3.6 px (inner) and 2.4..7.2 px
    // (outer) in 1080p virtual pixels with blend up to 0.85 -> effective sigma
    // ~1.8 px at 0.5 and ~3.9 px at 1.0 (clearly visible creamy diffusion,
    // about half the old 9 px kernel's smear so no mush). Kernel weights sum to
    // exactly 1.0 (0.24 + 4x0.10 + 4x0.06 + 4x0.03): zero brightness gain, zero
    // channel skew; strict mix blend, never additive. uLensSoftness <= 0.001
    // is a bit-exact no-op (plain CA sample only).
    vec2 pScale = vec2(1.0, 1.0 / max(uFrameAspect, 1e-4));
    vec2 caOff = vec2(0.0);
    if (uChromaAb > 0.001) {
        vec2 dRaw = (uv - 0.5) * pScale;
        float cornerLen = max(0.5 * length(pScale), 1e-4);
        vec2 d = dRaw * (0.7071 / cornerLen);
        caOff = d * dot(d, d) * (uChromaAb * 0.018) / pScale;
    }
    vec3 col = sampleCamCA(uv, caOff);
    if (uLensSoftness > 0.001) {
        vec2 soft = (vec2(0.0028) * vec2(1.0, uFrameAspect)) / max(uContentScale, vec2(1e-3));
        vec3 softSum = col * 0.36
            + (sampleCam(uv + soft)
                + sampleCam(uv - soft)
                + sampleCam(uv + vec2(soft.x, -soft.y))
                + sampleCam(uv + vec2(-soft.x, soft.y))) * 0.16;
        col = mix(col, softSum, clamp(uLensSoftness * 0.85, 0.0, 0.85));
    }

    // Stage 1b: Luma-preserving bilateral YCbCr chroma-only denoise.
    vec2 baseTexel = uTexelSize / max(uContentScale, vec2(1e-3));
    col = denoiseChromaPreGrade(col, uv, caOff, baseTexel);

    // 5-tap unsharp mask sharpen — luma-only: the 4-1-4-1-4 detail kernel sums
    // to 0 (zero average brightness shift) and a single scalar delta is added
    // equally to R/G/B (hue-neutral; per-channel RGB sharpening fringed colors
    // on high-contrast edges).
    if (uSharpen > 0.001) {
        vec2 sharpTexel = uTexelSize / max(uContentScale, vec2(1e-3));
        vec3 n = sampleCam(uv + vec2(0.0, sharpTexel.y));
        vec3 s = sampleCam(uv - vec2(0.0, sharpTexel.y));
        vec3 e = sampleCam(uv + vec2(sharpTexel.x, 0.0));
        vec3 w = sampleCam(uv - vec2(sharpTexel.x, 0.0));
        vec3 LW = vec3(0.2126, 0.7152, 0.0722);
        float lC = dot(col, LW);
        float lapL = lC * 4.0 - (dot(n, LW) + dot(s, LW) + dot(e, LW) + dot(w, LW));
        float sharpCore = smoothstep(0.010, 0.035, abs(lapL));
        col = clamp(col + vec3(lapL * sharpCore * (uSharpen * 0.45)), 0.0, 1.0);
    }

    // Pre-grade camera luminance for Clarity, captured right after Stage 1
    // (sampleCam + softness/CA/sharpen) and BEFORE any Stage 2 grading — the
    // exact same ungraded space as uClarityTex (raw camera blur), so Exposure,
    // Warmth, Tint, Contrast, Dehaze or a LUT can never leak into Clarity.
    float rawPreGradeLuma = dot(max(col, 0.0), vec3(0.2126, 0.7152, 0.0722));

    // Light & WB (phosLit R/B & G/M white-balance multipliers; brightness keeps
    // reelLit's -1..1 slider mapping since phosLit's uniform range differs)
    col *= exp2(uExposureEv);
    col.r *= (1.0 + uWarmth * 0.15);
    col.b *= (1.0 - uWarmth * 0.15);
    col.r *= (1.0 + uTint * 0.07);
    col.g *= (1.0 - uTint * 0.14);
    col.b *= (1.0 + uTint * 0.07);
    col += uBrightness * 0.22;

    float cFactor = clamp(1.0 + uContrast, 0.2, 2.0);
    col = (col - 0.5) * cFactor + 0.5;

    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float shadowW = pow(clamp(1.0 - luma, 0.0, 1.0), 2.0);
    float highlightW = pow(clamp(luma, 0.0, 1.0), 2.0);
    col += uShadows * shadowW * 0.35;
    col += uHighlights * highlightW * 0.35;
    col += uWhites * smoothstep(0.65, 1.0, luma) * 0.25;
    col += uBlacks * (1.0 - smoothstep(0.0, 0.5, luma)) * 0.35;
    col = (col - 0.35 * (1.0 - luma)) * (1.0 + uDehaze * 0.30) + 0.35 * (1.0 - luma);

    // Stage 2 Clarity — strict pre-grade, hue-preserving luminance local contrast.
    // detailLuma compares the ungraded camera luma (rawPreGradeLuma) against the
    // ungraded raw-camera blur luma (uClarityTex, full-range unthresholded FBO,
    // sampled in the same content space as sampleCam — never uBlurTex and never
    // stMatrix'd twice). The signed luminance detail is converted to a single
    // scalar luma scale applied to col, so RGB chromaticity ratios are preserved
    // exactly (zero hue/saturation shift). Flat surface: detail 0 -> scale 1.
    // uClarity == 0 -> block skipped -> exact phosLit parity.
    if (abs(uClarity) > 0.001) {
        vec2 clarUv = clamp((uv - 0.5) * uContentScale + 0.5, 0.0, 1.0);
        vec3 blurPreGrade = texture(uClarityTex, clarUv).rgb;
        float blurPreGradeLuma = dot(max(blurPreGrade, vec3(0.0)), vec3(0.2126, 0.7152, 0.0722));
        float detailLuma = rawPreGradeLuma - blurPreGradeLuma;
        float noiseCore = smoothstep(0.010, 0.035, abs(detailLuma));
        float curLuma = dot(max(col, vec3(0.0)), vec3(0.2126, 0.7152, 0.0722));
        float midtoneWeight = 4.0 * curLuma * (1.0 - curLuma);
        float targetLuma = max(curLuma + detailLuma * noiseCore * (uClarity * 0.90) * midtoneWeight, 0.0);
        float lumaScale = clamp(targetLuma / max(curLuma, 1e-4), 0.35, 2.25);
        col *= lumaScale;
    }

    // Stage 2 upper clamp: at highlightRolloff == 0 this is the exact original
    // [0, 1] clamp (phosLit parity). With the print shoulder active, keep
    // headroom above 1.0 (up to 4.0) so EV/contrast/whites-boosted highlights
    // are smoothly absorbed by Stage 2B's tanh instead of being hard-clipped
    // to 1.0 here first. Stage 2B always returns values < 1.0 (tanh < 1), and
    // for tiny rolloff the downstream curve clamps identically, so nothing
    // past Stage 2B ever sees an out-of-range value.
    col = (uHighlightRolloff > 0.001) ? clamp(col, 0.0, 4.0) : clamp(col, 0.0, 1.0);

    // 2B. Stage 2B — Photochemical Highlight Shoulder (print film roll-off BEFORE
    // the tone curve so LUT/grade work on print-compressed highlights).
    // C^1-continuous, peak-aware tanh shoulder: peak white lands at a creamy
    // ~0.90-0.94 print white instead of muddy grey, >1.0 highlights (EV/contrast)
    // are absorbed smoothly without clipping, and saturated neon cores (high
    // max-channel, low Rec.709 luma) are pulled toward warm cream, not darkened.
    if (uHighlightRolloff > 0.001) {
        vec3 hrIn = max(col, 0.0);
        float hrLuma = dot(hrIn, vec3(0.2126, 0.7152, 0.0722));
        float hrPeak = max(hrLuma, max(hrIn.r, max(hrIn.g, hrIn.b)));
        float knee = mix(0.86, 0.58, uHighlightRolloff);
        if (hrPeak > knee) {
            float headroom = max(1.0 - knee, 1e-4);
            float u = (hrPeak - knee) / headroom;
            float rollBlend = smoothstep(0.0, 0.20, uHighlightRolloff);
            float newPeak = mix(hrPeak, knee + headroom * tanh(u), rollBlend);
            vec3 compressed = hrIn * (newPeak / max(hrPeak, 1e-4));
            float compLuma = dot(compressed, vec3(0.2126, 0.7152, 0.0722));
            float pathLuma = mix(compLuma, newPeak, 0.65);
            float desatAmt = smoothstep(knee, 1.05, hrPeak) * uHighlightRolloff * 0.38;
            vec3 warmBase = vec3(pathLuma) * vec3(1.0, 0.985, 0.955);
            col = mix(compressed, warmBase, clamp(desatAmt, 0.0, 0.60));
        }
    }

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
    // Lens Softness is NOT here (Stage-1 neutral camera-space mix); Clarity is
    // NOT here anymore either (moved to Stage 2 as a luminance-only scalar gain
    // against its own unthresholded uClarityTex chain). This block only adds
    // highlight-gated halation/bloom from the 0.84 bright-pass field.
    if (uHalation > 0.001 || uBloom > 0.001) {
        vec2 blurUv = clamp((uv - 0.5) * uContentScale + 0.5, 0.0, 1.0);
        vec3 blurCol = texture(uBlurTex, blurUv).rgb;
        vec3 blurEnergy = pow(max(blurCol, vec3(0.0)), vec3(1.8));
        float scatter = mix(1.0, 0.35, smoothstep(0.65, 1.0, dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722))));
        vec3 glow = vec3(0.0);
        if (uHalation > 0.001) {
            glow += blurEnergy * vec3(1.0, 0.24, 0.04) * (uHalation * 1.05 * scatter);
        }
        if (uBloom > 0.001) {
            glow += blurEnergy * (uBloom * 0.72 * scatter);
        }
        // Screen blend (never additive): bright cloud cores / sunlit windows
        // roll off smoothly without hazing dark bezels, skin, or mid-tone walls.
        col = 1.0 - (1.0 - clamp(col, 0.0, 1.0)) * (1.0 - clamp(glow, 0.0, 1.0));
    }

    // 4b. Filmic highlight shoulder (phosLit stage 3b: endpoint-preserving
    // rational roll-off above 0.65 luma, faint warm print tint; AFTER glow,
    // BEFORE the LUT, so lamps roll into creamy highlights not flat white).
    // Cross-faded OUT as Stage 2B's tanh shoulder takes over: running both at
    // full strength double-compressed highlights into visible 8-bit banding.
    // At uHighlightRolloff <= 0.001 neither shoulder runs (phosLit parity).
    float s4bRoll = uHighlightRolloff * (1.0 - smoothstep(0.0, 0.20, uHighlightRolloff));
    if (s4bRoll > 0.001) {
        float shoulderLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        if (shoulderLuma > 0.65) {
            float t = (shoulderLuma - 0.65) / 0.35;
            float a = s4bRoll * 1.9;
            float cT = t / (1.0 + a * t);
            float c1 = 1.0 / (1.0 + a);
            float hRaw = cT / c1;
            float h = t + (hRaw - t) * smoothstep(0.0, 0.40, t);
            float targetLuma = 0.65 + 0.35 * h;
            col *= targetLuma / max(shoulderLuma, 1e-4);
            col += vec3(0.014, 0.006, 0.0) * h * s4bRoll;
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

    // 6B. Stage 6B — Subtractive CMY Print Density (dye absorption grows with
    // saturation; concave sat^0.75 engages real-world 0.15..0.55 saturations;
    // display-space Beer-Lambert exp(-tau/2.2) calibrates visible print bite;
    // subtractive dye purity deepens weaker channels faster than the dominant
    // one; yellow-protected, shadow-guarded by MAX CHANNEL so deep blues stay
    // active; neutrals and uColorDensity <= 0.001 are exact identity)
    if (uColorDensity > 0.001) {
        vec3 cdIn = max(col, 0.0);
        float maxC = max(max(cdIn.r, cdIn.g), cdIn.b);
        float minC = min(min(cdIn.r, cdIn.g), cdIn.b);
        float sat = (maxC > 1e-4) ? (maxC - minC) / maxC : 0.0;
        if (maxC > 1e-4 && sat > 1e-4) {
            // Protect near-black noise while keeping saturated deep blues active
            float shadowGuard = smoothstep(0.02, 0.18, maxC);
            // Taper dye darkening out of clipped/near-white clouds so blue sky
            // never gets carved with sharp solarized borders at cloud edges
            float highlightGuard = 1.0 - smoothstep(0.72, 0.96, maxC);
            // Smooth zero-slope curve (pow(sat,0.75) had infinite slope at
            // sat==0, stepping hard right where blue sky meets white cloud)
            float satCurve = smoothstep(0.02, 0.65, clamp(sat, 0.0, 1.0));
            // Yellow dye absorbs perceptually dim blue light -> softer pull on pure yellow
            float yellowProt = clamp((min(cdIn.r, cdIn.g) - cdIn.b) / max(maxC, 1e-4), 0.0, 1.0);
            float dyeWeight = mix(1.0, 0.55, yellowProt);
            // Beer-Lambert optical depth mapped directly to display space: exp(-tau / 2.2)
            float tau = uColorDensity * 2.15 * satCurve * dyeWeight * shadowGuard * highlightGuard;
            float displayTrans = exp(-tau / 2.2);
            // Subtractive dye purity: weaker channels deepen faster than dominant channel
            vec3 normChroma = clamp(cdIn / max(maxC, 1e-4), 0.0, 1.0);
            float dyeGamma = 1.0 + uColorDensity * 0.45 * satCurve * shadowGuard * highlightGuard;
            col = clamp(pow(normChroma, vec3(dyeGamma)) * (maxC * displayTrans), 0.0, 1.0);
        }
    }

    // 8-Band HSL Mixer (exact HslBand enum centers 0/30/60/120/180/240/275/315,
    // neighbor-gap half-widths; linear triangular weights partition unity around
    // the full 360° hue circle so bands cross-fade seamlessly and red wraps at
    // 0°/360°; hue ±30°, saturation x<=2.5, value ±30%)
    if (uHasHsl > 0.5) {
        const float HSL_CENTERS[8]   = float[8](0.0, 30.0, 60.0, 120.0, 180.0, 240.0, 275.0, 315.0);
        const float HSL_PREV_GAPS[8] = float[8](45.0, 30.0, 30.0, 60.0, 60.0, 60.0, 35.0, 40.0);
        const float HSL_NEXT_GAPS[8] = float[8](30.0, 30.0, 60.0, 60.0, 60.0, 35.0, 40.0, 45.0);
        float hslMx = max(col.r, max(col.g, col.b));
        float hslMn = min(col.r, min(col.g, col.b));
        float hslHue = rgbToHsv(clamp(col, 0.0, 1.0)).x * 360.0;
        float hueShift = 0.0; float satMul = 1.0; float valAdd = 0.0;
        for (int i = 0; i < 8; i++) {
            float dHue = mod(hslHue - HSL_CENTERS[i] + 540.0, 360.0) - 180.0;
            float halfW = (dHue >= 0.0) ? HSL_NEXT_GAPS[i] : HSL_PREV_GAPS[i];
            float w = clamp(1.0 - abs(dHue) / max(halfW, 1.0), 0.0, 1.0);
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
    }

    // Calibration RGB shifts (hue crosstalk + per-primary saturation; phosLit has no
    // calibration stage, so zero values are a bit-exact no-op for 1:1 parity)
    col.g += col.r * uCalib[0] * 0.15;
    col.r += col.b * uCalib[2] * 0.12;
    col.b += col.g * uCalib[4] * 0.12;
    float calibSatTotal = abs(uCalib[1]) + abs(uCalib[3]) + abs(uCalib[5]);
    if (calibSatTotal > 0.001) {
        vec3 cPos = max(col, 0.0);
        float cSum = cPos.r + cPos.g + cPos.b + 1e-4;
        vec3 pWeight = cPos / cSum;
        float calibSatDelta = pWeight.r * uCalib[1] + pWeight.g * uCalib[3] + pWeight.b * uCalib[5];
        float calibLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = clamp(mix(vec3(calibLuma), col, clamp(1.0 + calibSatDelta * 0.75, 0.0, 2.0)), 0.0, 1.0);
    }

    // Split Toning / Color Grading (Shadows, Midtones, Highlights, Global)
    if (uShadowSat > 0.001 || uMidtoneSat > 0.001 || uHighlightSat > 0.001 || uGlobalSat > 0.001) {
        float balL = clamp(dot(col, vec3(0.2126, 0.7152, 0.0722)) + uSplitBalance * 0.35, 0.0, 1.0);
        float spread = mix(0.15, 0.55, uSplitBlending);
        float shMask = 1.0 - smoothstep(0.0, 0.5 + spread * 0.4, balL);
        float hiMask = smoothstep(0.5 - spread * 0.4, 1.0, balL);
        float midMask = clamp(1.0 - shMask - hiMask, 0.0, 1.0);
        if (uShadowSat > 0.001) col += (hsvToRgb(vec3(uShadowHue, 1.0, 0.5)) - 0.5) * (uShadowSat * shMask * 0.35);
        if (uMidtoneSat > 0.001) col += (hsvToRgb(vec3(uMidtoneHue, 1.0, 0.5)) - 0.5) * (uMidtoneSat * midMask * 0.25);
        if (uHighlightSat > 0.001) col += (hsvToRgb(vec3(uHighlightHue, 1.0, 0.5)) - 0.5) * (uHighlightSat * hiMask * 0.35);
        if (uGlobalSat > 0.001) col += (hsvToRgb(vec3(uGlobalHue, 1.0, 0.5)) - 0.5) * (uGlobalSat * 0.25);
    }

    // 5. Film Finish & Temporal Flicker (highlight shoulder moved pre-LUT above)

    if (uGrain > 0.001) {
        // Aspect-neutral virtual grain coordinates: portrait base 540x960,
        // coarsening smoothly from fine dust to 8mm/16mm clumps with Grain Size.
        float cellScale = mix(1.0, 4.0, clamp(uGrainSize, 0.0, 1.0));
        vec2 gUv = (uv * vec2(540.0, 960.0)) / cellScale;
        const mat2 G_ROT1 = mat2(0.9205, -0.3907, 0.3907, 0.9205);
        const mat2 G_ROT2 = mat2(0.4848, -0.8746, 0.8746, 0.4848);
        vec2 tileUv = gUv * (1.0 / 256.0);

        // Tap 1: Fine silver-halide dust (all 3 RGB dye layers in ONE hardware fetch)
        vec3 fineRgb = texture(uGrainFineTex, G_ROT1 * tileUv + uGrainOffset0).rgb - 0.5;

        float cloudMix = clamp(max(uGrainSoftness, smoothstep(0.05, 0.45, uGrainSize)), 0.0, 1.0);
        vec3 grainRgb = fineRgb;
        if (cloudMix > 0.001) {
            // Tap 2 & 3: Two-octave non-axis-aligned organic dye clouds (all 3 RGB channels per fetch)
            vec3 c1 = texture(uGrainCloudTex, G_ROT1 * tileUv + uGrainOffset1).rgb - 0.5;
            vec3 c2 = texture(uGrainCloudTex, (G_ROT2 * tileUv) * 0.53 + uGrainOffset2).rgb - 0.5;
            vec3 cloudsRgb = (0.65 * c1 + 0.35 * c2) * 1.30;
            grainRgb = mix(fineRgb, cloudsRgb, cloudMix);
        }

        // Monochrome vs 3-layer CMY chromatic grain (ZERO extra texture lookups!)
        float grainLuma = dot(grainRgb, vec3(0.333333));
        vec3 dyeNoise = mix(vec3(grainLuma), grainRgb, clamp(uGrainColor, 0.0, 1.0) * 0.65);

        float gLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float grainWeight = mix(0.25 + 3.0 * gLuma * (1.0 - gLuma), 4.0 * gLuma * (1.0 - gLuma), uGrainSoftness);
        float grainAmp = mix(0.48, 0.28, clamp(max(uGrainSoftness, uGrainColor), 0.0, 1.0));
        col = clamp(col + dyeNoise * (uGrain * grainAmp) * grainWeight, 0.0, 1.0);
    }
    // phosLit stage 5b: RGB dye-cloud grain (1 cached texture fetch)
    if (uColorGrain > 0.001) {
        float cgScale = mix(1.0, 3.2, clamp(uGrainSize, 0.0, 1.0));
        vec2 cgUv = (surfUv * (820.0 / cgScale)) * (1.0 / 256.0);
        vec3 cgn = texture(uGrainFineTex, cgUv + uGrainOffset2).rgb - 0.5;
        float dyeLuma = dot(clamp(col, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float dyeWeight = 0.30 + 2.0 * dyeLuma * (1.0 - dyeLuma) + 0.55 * (1.0 - dyeLuma);
        col += vec3(cgn.r, cgn.g * 0.55, cgn.b * (1.25 + (1.0 - dyeLuma) * 0.5))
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
    col = col * (1.0 - uFade * 0.24) + (uFade * 0.16);

    // Vignette (pixel-isotropic circular corner-normalized falloff matching phosLit)
    if (uVignette > 0.001) {
        vec2 vigC = (surfUv - 0.5) * pScale;
        float cornerSq = max(0.25 * dot(pScale, pScale), 1e-4);
        float nd = dot(vigC, vigC) / cornerSq;
        col *= clamp(1.0 - nd * uVignette * 1.2, 0.0, 1.0);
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

    // 1-LSB Triangular PDF Dither before 8-bit framebuffer/encoder quantization
    // (zero-mean, breaks up 8-bit gradient banding on smooth walls). Runs only in
    // the graded path (uBeforeAfter < 0.5) and BEFORE the Aspect Gate so pure
    // #000000 gate bars stay exact 0, 0, 0.
    if (uBeforeAfter < 0.5) {
        float d1 = printHash21(gl_FragCoord.xy + uGrainOffset0 * 4096.0);
        float d2 = printHash21(gl_FragCoord.xy + uGrainOffset1 * 4096.0 + vec2(17.3, 31.7));
        float tpdf = (d1 + d2 - 1.0) / 255.0;
        col = clamp(col + vec3(tpdf), 0.0, 1.0);
    }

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
