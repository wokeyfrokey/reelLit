package com.reellits.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated Camera2 HAL controller for clean TEMPLATE_RECORD video streaming.
 * All CameraDevice, CameraCaptureSession, and CaptureRequest operations run
 * strictly on a dedicated HandlerThread.
 */
class CinemaCameraController(
    context: Context,
    private val listener: Listener
) {
    enum class StabilizationMode(val label: String) {
        OIS("OIS"),
        OFF("OFF"),
        EIS("EIS");

        fun next(): StabilizationMode = when (this) {
            OIS -> OFF
            OFF -> EIS
            EIS -> OIS
        }

        fun videoStabilizationKey(
            supportsEis: Boolean,
            supportsPreviewEis: Boolean,
            sdkInt: Int
        ): Int = when (this) {
            OIS, OFF -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            EIS -> when {
                sdkInt >= 33 && supportsPreviewEis ->
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                supportsEis -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
        }

        companion object {
            fun requiresSessionRebuild(from: StabilizationMode, to: StabilizationMode): Boolean =
                (from == EIS) != (to == EIS)

            fun effectiveFor(
                preferred: StabilizationMode,
                supportsOis: Boolean,
                supportsEis: Boolean
            ): StabilizationMode = when (preferred) {
                OIS -> if (supportsOis) OIS else OFF
                OFF -> OFF
                EIS -> when {
                    supportsEis -> EIS
                    supportsOis -> OIS
                    else -> OFF
                }
            }
        }
    }

    interface Listener {
        fun onLensesReady(lenses: List<PhysicalLens>, activeIndex: Int)
        fun onTelemetry(iso: Int, shutterNs: Long, actualFps: Int)
        fun onAfStateChanged(isFocused: Boolean, isScanning: Boolean) {}
        fun onFacingChanged(isFront: Boolean) {}
        fun onStabilizationChanged(effectiveMode: StabilizationMode) {}
        fun onError(message: String)
    }

    data class PhysicalLens(
        val logicalCameraId: String,
        val physicalCameraId: String?,
        val label: String,         // "0.6x", "1x", "3x", "5x"
        val focalLengthMm: Float,
        val zoomRatio: Float,
        val supportedFps: List<Int>,
        val supports4k: Boolean
    )

    data class Config(
        val targetFps: Int = 24,
        val use4k: Boolean = false,
        val shutter180Lock: Boolean = false,
        val manualIso: Int? = null,
        val manualShutterNs: Long? = null,
        val evCompSteps: Int = 0
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camPrefs = context.getSharedPreferences("reellits_camera_prefs", Context.MODE_PRIVATE)
    @Volatile private var preferredStabilizationMode: StabilizationMode =
        camPrefs.getString("stabilization_mode", StabilizationMode.OIS.name)
            ?.let { saved -> StabilizationMode.entries.firstOrNull { it.name == saved } }
            ?: StabilizationMode.OIS
    @Volatile private var supportsOis: Boolean = false
    @Volatile private var supportsEis: Boolean = false
    @Volatile private var supportsPreviewEis: Boolean = false
    @Volatile private var availableStreamSizes: List<Size> = emptyList()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null

    // @Volatile + AtomicReference: updateConfig()/selectLens() mutate config
    // synchronously on the CALLER (UI) thread via CAS so readouts refreshed in
    // the same click never observe stale fps/shutter, while the camera handler
    // thread reads them for every request build.
    @Volatile private var lenses: List<PhysicalLens> = emptyList()
    @Volatile private var rearLenses: List<PhysicalLens> = emptyList()
    @Volatile private var frontLenses: List<PhysicalLens> = emptyList()
    @Volatile private var frontCameraId: String? = null
    @Volatile private var frontCameraActive: Boolean = false
    @Volatile private var lastRearLensIndex: Int = 0
    @Volatile private var supportsAfRegions: Boolean = true
    @Volatile private var supportsAeRegions: Boolean = true
    @Volatile private var isFixedFocus: Boolean = false
    @Volatile private var activeLensIndex: Int = 0

    val isFrontCamera: Boolean get() = frontCameraActive
    fun hasFrontCamera(): Boolean = frontCameraId != null
    private val configRef = AtomicReference(Config())
    private var config: Config
        get() = configRef.get()
        private set(value) { configRef.set(value) }
    @Volatile private var lastReportedIso: Int = 100
    @Volatile private var lastReportedShutterNs: Long = 1_000_000_000L / 48L
    @Volatile private var lastAutoIso: Int = 100
    @Volatile private var lastAutoExposureNs: Long = 1_000_000_000L / 48L
    @Volatile private var semiAutoIso: Int = 100
    @Volatile private var semiAutoExposureNs: Long = 1_000_000_000L / 48L
    @Volatile private var lastSceneLuma: Float = -1f
    @Volatile private var sceneLumaSeq: Long = 0L
    private var lastConsumedSceneLumaSeq: Long = 0L
    @Volatile private var aeFrameCounter: Int = 0

    private var logicalCameraId: String = "0"
    @Volatile private var preferredNrMode: Int = CaptureRequest.NOISE_REDUCTION_MODE_OFF
    @Volatile private var availableFpsRanges: List<Range<Int>> = emptyList()
    private var evStepSize: Float = 1f / 3f
    private var evRange: Range<Int> = Range(-6, 6)
    private var isoRange: Range<Int> = Range(50, 3200)
    private var exposureRange: Range<Long> = Range(100_000L, 1_000_000_000L / 10L)
    private var sensorOrientation: Int = 90
    @Volatile private var aeAfLocked: Boolean = false
    private var lastAfFocused: Boolean? = null
    private var lastAfScanning: Boolean? = null
    private var afTriggerMinFrame: Long = 0L
    private var isSwitchingFacing: Boolean = false
    // Monotonic open-generation counter: invalidates stale StateCallback /
    // onConfigured results when lenses are switched rapidly, preventing a
    // leaked second CameraDevice or a dead session being adopted.
    @Volatile private var openGeneration: Int = 0

    /**
     * Maps a normalized portrait-display touch point into sensor active-array
     * space by the camera's reported SENSOR_ORIENTATION. Without this, a tap in
     * the upper-right focuses a region rotated 90deg away on every phone.
     */
    private fun displayNormToSensor(normX: Float, normY: Float): Pair<Float, Float> {
        val x = normX.coerceIn(0f, 1f)
        val y = normY.coerceIn(0f, 1f)
        return when (sensorOrientation) {
            90 -> y to (1f - x)
            180 -> (1f - x) to (1f - y)
            270 -> (1f - y) to x
            else -> x to y
        }
    }

    /** Builds an in-bounds metering rect around a normalized DISPLAY point. */
    private fun meteringRectFor(
        activeArray: android.graphics.Rect,
        normX: Float,
        normY: Float
    ): MeteringRectangle {
        val effX = if (frontCameraActive) 1f - normX.coerceIn(0f, 1f) else normX.coerceIn(0f, 1f)
        val zoom = lenses.getOrNull(activeLensIndex)?.zoomRatio?.coerceAtLeast(1f) ?: 1f
        val du = 0.5f + (effX - 0.5f) / zoom
        val dv = 0.5f + (normY.coerceIn(0f, 1f) - 0.5f) / zoom
        val (sx, sy) = displayNormToSensor(du, dv)
        val cx = (sx * activeArray.width()).roundToInt()
        val cy = (sy * activeArray.height()).roundToInt()
        val half = (minOf(activeArray.width(), activeArray.height()) * 0.08f).roundToInt()
        val rx = (cx - half).coerceIn(0, activeArray.width() - 1)
        val ry = (cy - half).coerceIn(0, activeArray.height() - 1)
        // Width/height must keep the rect fully inside the active array;
        // out-of-bounds rectangles are silently dropped by the HAL.
        val rw = (half * 2).coerceIn(1, activeArray.width() - rx)
        val rh = (half * 2).coerceIn(1, activeArray.height() - ry)
        return MeteringRectangle(rx, ry, rw, rh, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    fun getEvRange(): Range<Int> = evRange
    fun getEvStepSize(): Float = evStepSize
    fun getIsoRange(): Range<Int> = isoRange
    fun getExposureRange(): Range<Long> = exposureRange
    fun isAeAfLocked(): Boolean = aeAfLocked

    /**
     * Live AE telemetry caches (continuously refreshed from TotalCaptureResult
     * while CONTROL_AE_MODE_ON). Manual entry seeds the untouched parameter
     * from these so AUTO -> ISO/SS handoff is bumpless (no exposure flash).
     */
    fun cachedAutoIso(): Int = lastAutoIso
    fun cachedAutoExposureNs(): Long = lastAutoExposureNs

    /** Feeds normalized Rec.709 scene luminance [0, 1] for semi-auto software AE. */
    fun updateSceneLuma(luma: Float) {
        if (luma.isFinite()) {
            lastSceneLuma = luma.coerceIn(0f, 1f)
            sceneLumaSeq++
        }
    }

    fun start(texture: SurfaceTexture, initialConfig: Config = config) {
        stop()
        config = initialConfig
        surfaceTexture = texture
        val t = HandlerThread("reelLits-camera", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h

        h.post {
            enumerateLenses()
            if (lenses.isEmpty()) {
                listener.onError("No back camera found")
                return@post
            }
            listener.onLensesReady(lenses, activeLensIndex)
            listener.onStabilizationChanged(effectiveStabilizationMode())
            openCameraInternal(lenses[activeLensIndex].logicalCameraId)
        }
    }

    fun stop() {
        openGeneration++ // invalidate any in-flight open/session callbacks
        val h = handler
        val t = thread
        if (h != null && t != null) {
            h.post {
                closeSessionAndDevice()
            }
            t.quitSafely()
            runCatching { t.join(1000) }
        }
        handler = null
        thread = null
    }

    fun selectLens(index: Int) {
        if (index !in lenses.indices) return
        activeLensIndex = index
        // A lock captured on the old lens belongs to that sensor's photometry:
        // clear it so the new stream never starts with stale AE_LOCK/AUTO-AF.
        aeAfLocked = false
        val lens = lenses[index]
        // Validate FPS against the newly selected lens (CAS: races with any
        // concurrent updateConfig() can never lose an update).
        if (config.targetFps !in lens.supportedFps) {
            configRef.updateAndGet { prev ->
                if (prev.targetFps in lens.supportedFps) prev
                else {
                    val fallback = lens.supportedFps.minByOrNull { abs(it - prev.targetFps) } ?: 30
                    resnapShutter180(prev, prev.copy(targetFps = fallback))
                }
            }
        }
        var rebuildFor4k = false
        if (config.use4k && !lens.supports4k) {
            configRef.updateAndGet { prev ->
                if (prev.use4k && !lens.supports4k) {
                    rebuildFor4k = true
                    prev.copy(use4k = false)
                } else prev
            }
        }
        handler?.post {
            val prevEffective = effectiveStabilizationMode()
            loadStabilizationCapabilities(lens.physicalCameraId ?: lens.logicalCameraId)
            val nextEffective = effectiveStabilizationMode()
            listener.onStabilizationChanged(nextEffective)
            val rebuildForStab = StabilizationMode.requiresSessionRebuild(prevEffective, nextEffective)
            if (lens.logicalCameraId != logicalCameraId) {
                openCameraInternal(lens.logicalCameraId)
            } else if (rebuildFor4k || rebuildForStab) {
                recreateSession()
            } else {
                updateRepeatingRequest()
            }
        }
    }

    fun effectiveStabilizationMode(): StabilizationMode =
        StabilizationMode.effectiveFor(preferredStabilizationMode, supportsOis, supportsEis)

    fun cycleStabilizationMode(): StabilizationMode {
        val prevEffective = effectiveStabilizationMode()
        preferredStabilizationMode = preferredStabilizationMode.next()
        camPrefs.edit().putString("stabilization_mode", preferredStabilizationMode.name).apply()
        val nextEffective = effectiveStabilizationMode()
        val needsSessionRebuild =
            (prevEffective == StabilizationMode.EIS) != (nextEffective == StabilizationMode.EIS)
        handler?.post {
            if (needsSessionRebuild) {
                recreateSession()
            } else {
                updateRepeatingRequest()
            }
        }
        listener.onStabilizationChanged(nextEffective)
        return nextEffective
    }

    /**
     * Keeps a 180-degree shutter meaningful across frame-rate changes: if the
     * live manual shutter equals the OLD fps's 1/(2*fps) stop (within 2%),
     * re-snap it to the NEW fps's stop (e.g. 1/48s -> 1/60s on 24->30) and
     * re-clamp under the new frame duration. Values the user placed anywhere
     * else are left untouched.
     */
    private fun resnapShutter180(prev: Config, next: Config): Config {
        if (prev.targetFps == next.targetFps) return next
        val prev180 = 1_000_000_000L / (2L * prev.targetFps)
        val current = next.manualShutterNs ?: (if (next.shutter180Lock) prev180 else return next)
        if (kotlin.math.abs(current - prev180) > prev180 * 0.02) return next
        val new180 = 1_000_000_000L / (2L * next.targetFps)
        return next.copy(manualShutterNs = new180.coerceAtMost(1_000_000_000L / next.targetFps - 1L))
    }

    fun updateConfig(transform: (Config) -> Config) {
        // Mutate immediately via CAS on the caller thread: MainActivity's
        // updateFormatPill()/updateScrubberReadout() run inside the same click
        // and must observe the new fps (plus 180-degree resnap) right away.
        var recreateSessionNeeded = false
        var prevSnap: Config? = null
        val nextSnap = configRef.updateAndGet { prev ->
            prevSnap = prev
            var next = transform(prev)
            val lens = lenses.getOrNull(activeLensIndex)
            if (lens != null && next.targetFps !in lens.supportedFps) {
                val fallback = lens.supportedFps.minByOrNull { abs(it - next.targetFps) } ?: 30
                next = next.copy(targetFps = fallback)
            }
            next = resnapShutter180(prev, next)
            recreateSessionNeeded = prev.use4k != next.use4k
            next
        }
        val prev = prevSnap
        if (prev != null) {
            val prevManualIso = prev.manualIso != null
            val prevManualSs = prev.manualShutterNs != null || prev.shutter180Lock
            val nextManualIso = nextSnap.manualIso != null
            val nextManualSs = nextSnap.manualShutterNs != null || nextSnap.shutter180Lock
            if (!nextManualIso && nextManualSs && (prevManualIso || !prevManualSs)) {
                // Entering Shutter Priority (S): start floating ISO from current live value.
                semiAutoIso = lastReportedIso.coerceIn(isoRange.lower, isoRange.upper)
                aeFrameCounter = 0
                lastConsumedSceneLumaSeq = sceneLumaSeq
            }
            if (nextManualIso && !nextManualSs && (!prevManualIso || prevManualSs)) {
                // Entering ISO Priority: start floating shutter from current live value.
                val frameDur = 1_000_000_000L / nextSnap.targetFps.coerceIn(24, 60)
                semiAutoExposureNs = lastReportedShutterNs
                    .coerceIn(exposureRange.lower, minOf(exposureRange.upper, frameDur - 1L))
                aeFrameCounter = 0
                lastConsumedSceneLumaSeq = sceneLumaSeq
            }
        }
        handler?.post {
            if (recreateSessionNeeded) {
                recreateSession()
            } else {
                updateRepeatingRequest()
            }
        }
    }

    fun triggerFocusAndMeter(normX: Float, normY: Float) {
        handler?.post {
            aeAfLocked = false
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post
            val chars = runCatching { cameraManager.getCameraCharacteristics(device.id) }.getOrNull() ?: return@post
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val rect = meteringRectFor(activeArray, normX, normY)

            runCatching {
                val useAf = supportsAfRegions && !isFixedFocus
                val useAe = supportsAeRegions
                if (!useAf && !useAe) {
                    listener.onAfStateChanged(true, false)
                    return@post
                }
                afTriggerMinFrame = Long.MAX_VALUE
                lastAfFocused = null
                lastAfScanning = null
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    applyBaseSettings(this)
                    if (useAf) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    if (useAe) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                }
                session.capture(req.build(), triggerCaptureCallback, handler)
                updateRepeatingRequest()
                if (!useAf) listener.onAfStateChanged(true, false)
            }.onFailure { afTriggerMinFrame = 0L }
        }
    }

    fun setAeAfLocked(locked: Boolean, normX: Float = 0.5f, normY: Float = 0.5f) {
        handler?.post {
            aeAfLocked = locked
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post
            if (!locked) {
                runCatching {
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        applyBaseSettings(this)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                    }
                    session.capture(req.build(), captureCallback, handler)
                }
                updateRepeatingRequest()
                return@post
            }
            val chars = runCatching { cameraManager.getCameraCharacteristics(device.id) }.getOrNull() ?: return@post
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val rect = meteringRectFor(activeArray, normX, normY)
            runCatching {
                val useAf = supportsAfRegions && !isFixedFocus
                val useAe = supportsAeRegions
                if (!useAf && !useAe) {
                    listener.onAfStateChanged(true, false)
                    return@post
                }
                afTriggerMinFrame = Long.MAX_VALUE
                lastAfFocused = null
                lastAfScanning = null
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    applyBaseSettings(this)
                    if (useAf) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    if (useAe) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                }
                session.capture(req.build(), triggerCaptureCallback, handler)
                updateRepeatingRequest()
                if (!useAf) listener.onAfStateChanged(true, false)
            }.onFailure { afTriggerMinFrame = 0L }
        }
    }

    fun activeSize(): Size = selectStreamSize(config.use4k, availableStreamSizes)
    fun currentConfig(): Config = config
    fun sensorOrientationDeg(): Int = sensorOrientation

    private fun loadStabilizationCapabilities(cameraId: String) {
        val chars = runCatching { cameraManager.getCameraCharacteristics(cameraId) }.getOrNull() ?: return
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        supportsOis = oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val vsModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        supportsPreviewEis = android.os.Build.VERSION.SDK_INT >= 33 &&
            vsModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) == true
        supportsEis = supportsPreviewEis ||
            (vsModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true)
    }

    private fun loadCharacteristicsFor(cameraId: String) {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        preferredNrMode = when {
            nrModes != null && nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) ->
                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
            else -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        availableStreamSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        availableFpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        loadStabilizationCapabilities(cameraId)
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { evStepSize = it.toFloat() }
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { evRange = it }
        chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { isoRange = it }
        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { exposureRange = it }
        supportsAfRegions = (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        supportsAeRegions = (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0
        isFixedFocus = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) == 0f
    }

    fun toggleCameraFacing() {
        handler?.post {
            if (isSwitchingFacing) return@post
            val fId = frontCameraId ?: return@post
            if (surfaceTexture == null) return@post
            isSwitchingFacing = true
            try {
                if (!frontCameraActive) {
                    lastRearLensIndex = activeLensIndex
                    frontCameraActive = true
                    lenses = frontLenses
                    activeLensIndex = 0
                } else {
                    frontCameraActive = false
                    lenses = rearLenses
                    if (lenses.isEmpty()) return@post
                    activeLensIndex = lastRearLensIndex.coerceIn(lenses.indices)
                }
                aeAfLocked = false
                lastAfFocused = null
                lastAfScanning = null
                afTriggerMinFrame = 0L
                val target = lenses.getOrNull(activeLensIndex) ?: return@post
                val targetId = if (frontCameraActive) fId else target.logicalCameraId
                loadCharacteristicsFor(targetId)
                val updated = configRef.updateAndGet { prev ->
                    val fps = if (prev.targetFps in target.supportedFps) prev.targetFps
                    else target.supportedFps.minByOrNull { abs(it - prev.targetFps) } ?: 30
                    val use4k = prev.use4k && target.supports4k
                    val iso = prev.manualIso?.takeIf { it in isoRange.lower..isoRange.upper }
                    val frameDur = 1_000_000_000L / fps.coerceIn(24, 60)
                    val maxExp = maxOf(exposureRange.lower, minOf(exposureRange.upper, frameDur - 1L))
                    val ss = prev.manualShutterNs?.takeIf { it in exposureRange.lower..maxExp }
                    val next = prev.copy(
                        targetFps = fps,
                        use4k = use4k,
                        manualIso = iso,
                        manualShutterNs = ss,
                        evCompSteps = prev.evCompSteps.coerceIn(evRange.lower, evRange.upper)
                    )
                    resnapShutter180(prev, next)
                }
                semiAutoIso = lastAutoIso.coerceIn(isoRange.lower, isoRange.upper)
                val frameDur = 1_000_000_000L / updated.targetFps.coerceIn(24, 60)
                val maxSemiExp = maxOf(exposureRange.lower, minOf(exposureRange.upper, frameDur - 1L))
                semiAutoExposureNs = lastAutoExposureNs.coerceIn(exposureRange.lower, maxSemiExp)
                openCameraInternal(targetId)
                listener.onFacingChanged(frontCameraActive)
                listener.onStabilizationChanged(effectiveStabilizationMode())
                listener.onLensesReady(lenses, activeLensIndex)
            } finally {
                isSwitchingFacing = false
            }
        }
    }

    private fun enumerateLenses() {
        val backId = cameraManager.cameraIdList.firstOrNull { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return

        frontCameraId = cameraManager.cameraIdList.firstOrNull { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        }
        frontCameraId?.let { fid ->
            val fc = cameraManager.getCameraCharacteristics(fid)
            val fRanges = fc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            val fFps = supportedTargetFps(fRanges)
            val f4k = supportsVideoSize(fc, Size(3840, 2160))
            val fFocal = fc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 3.5f
            frontLenses = listOf(PhysicalLens(fid, null, "1x", fFocal, 1f, fFps, f4k))
        }

        logicalCameraId = backId
        val chars = cameraManager.getCameraCharacteristics(backId)
        loadCharacteristicsFor(backId)

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val logicalFps = supportedTargetFps(fpsRanges)
        val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val supports4k = supportsVideoSize(chars, Size(3840, 2160))

        val physicalIds = chars.physicalCameraIds
        if (physicalIds.isEmpty()) {
            // Non-multi-camera / non-RAW fallback using runtime CONTROL_ZOOM_RATIO
            val baseFocal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5.0f
            val minZ = zoomRange?.lower ?: 1.0f
            val maxZ = zoomRange?.upper ?: 1.0f
            val candidates = listOf(
                0.6f to "0.6x",
                1.0f to "1x",
                3.0f to "3x",
                5.0f to "5x"
            ).filter { (z, _) -> z in minZ..maxZ || z == 1.0f }

            lenses = candidates.map { (z, lbl) ->
                PhysicalLens(
                    logicalCameraId = backId,
                    physicalCameraId = null,
                    label = lbl,
                    focalLengthMm = baseFocal * z,
                    zoomRatio = z,
                    supportedFps = logicalFps,
                    supports4k = supports4k
                )
            }
            activeLensIndex = lenses.indexOfFirst { it.label == "1x" }.coerceAtLeast(0)
            rearLenses = lenses
            lastRearLensIndex = activeLensIndex
            return
        }

        data class RawLens(val id: String, val focal: Float, val fps: List<Int>, val has4k: Boolean)
        val raw = physicalIds.mapNotNull { pid ->
            val pc = runCatching { cameraManager.getCameraCharacteristics(pid) }.getOrNull() ?: return@mapNotNull null
            val focal = pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return@mapNotNull null
            val pf = supportedTargetFps(
                pc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().ifEmpty { fpsRanges }
            )
            RawLens(pid, focal, pf, supportsVideoSize(pc, Size(3840, 2160)) || supports4k)
        }.sortedBy { it.focal }

        if (raw.isEmpty()) {
            lenses = listOf(PhysicalLens(backId, null, "1x", 5f, 1f, logicalFps, supports4k))
            activeLensIndex = 0
            return
        }

        // Map sorted physical focal lengths to 0.6x / 1x / 3x / 5x labels
        val mainIdx = if (raw.size >= 2) 1 else 0
        val mainFocal = raw[mainIdx].focal.coerceAtLeast(0.1f)
        lenses = raw.mapIndexed { idx, rl ->
            val ratio = (rl.focal / mainFocal).coerceIn(zoomRange?.lower ?: 0.5f, zoomRange?.upper ?: 10f)
            val label = when {
                raw.size == 1 -> "1x"
                idx == 0 && ratio < 0.85f -> "0.6x"
                idx == mainIdx -> "1x"
                ratio in 2.2f..3.8f -> "3x"
                ratio >= 4.0f -> "5x"
                else -> String.format("%.1fx", ratio)
            }
            PhysicalLens(
                logicalCameraId = backId,
                physicalCameraId = rl.id,
                label = label,
                focalLengthMm = rl.focal,
                zoomRatio = ratio,
                supportedFps = rl.fps,
                supports4k = rl.has4k
            )
        }
        activeLensIndex = mainIdx.coerceIn(lenses.indices)
        rearLenses = lenses
        lastRearLensIndex = activeLensIndex
    }

    private fun supportedTargetFps(ranges: Array<out Range<Int>>): List<Int> {
        val targets = listOf(24, 30, 60)
        val matched = targets.filter { fps ->
            ranges.any { r -> r.lower <= fps && r.upper >= fps }
        }
        return matched.ifEmpty { listOf(30) }
    }

    private fun supportsVideoSize(chars: CameraCharacteristics, target: Size): Boolean {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        return map.getOutputSizes(SurfaceTexture::class.java)?.any {
            it.width == target.width && it.height == target.height
        } == true
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(cameraId: String) {
        closeSessionAndDevice()
        logicalCameraId = cameraId
        val gen = ++openGeneration
        runCatching {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (gen != openGeneration) {
                        // Stale open from a superseded lens switch: close, never adopt.
                        runCatching { device.close() }
                        return
                    }
                    cameraDevice = device
                    recreateSession(gen, device)
                }

                override fun onDisconnected(device: CameraDevice) {
                    runCatching { device.close() }
                    if (gen == openGeneration && cameraDevice === device) {
                        cameraDevice = null
                        captureSession = null
                        listener.onError("Camera disconnected (another app or the system took it over)")
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    runCatching { device.close() }
                    if (gen == openGeneration && cameraDevice === device) {
                        cameraDevice = null
                        captureSession = null
                        listener.onError("Camera2 error: $error")
                    }
                }
            }, handler)
        }.onFailure {
            listener.onError("Failed to open camera: ${it.message}")
        }
    }

    private fun recreateSession(gen: Int = openGeneration, owner: CameraDevice? = cameraDevice) {
        val device = owner ?: return
        val texture = surfaceTexture ?: return
        val h = handler ?: return

        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { previewSurface?.release() }

        val size = activeSize()
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)
        previewSurface = surface

        val outputConfig = OutputConfiguration(surface)
        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(outputConfig),
            { command -> h.post(command) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    // Adopt only if this session still belongs to the current
                    // generation AND the current device (rapid switches and
                    // post-disconnect callbacks must not resurrect dead state).
                    if (gen != openGeneration || cameraDevice !== device) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                    updateRepeatingRequest()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (gen != openGeneration) return
                    listener.onError("CaptureSession configuration failed")
                }
            }
        )
        runCatching {
            val sessionReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            applyBaseSettings(sessionReq)
            sessionConfig.sessionParameters = sessionReq.build()
        }
        val lens = lenses.getOrNull(activeLensIndex)
        val fps = config.targetFps.coerceIn(24, 60)
        val fpsRange = selectBestFpsRange(fps, availableFpsRanges)
        val targetVideoSize = if (config.use4k) Size(3840, 2160) else Size(1920, 1080)
        android.util.Log.i(
            "CinemaCamera",
            "Session config: lensId=${lens?.physicalCameraId ?: lens?.logicalCameraId ?: logicalCameraId} " +
                "stabilization=${effectiveStabilizationMode().label} " +
                "streamSize=${size.width}x${size.height} " +
                "targetVideoSize=${targetVideoSize.width}x${targetVideoSize.height} " +
                "zoomRatio=${lens?.zoomRatio ?: 1.0f} fpsRange=[${fpsRange.lower},${fpsRange.upper}]"
        )
        runCatching { device.createCaptureSession(sessionConfig) }
            .onFailure { listener.onError("Session error: ${it.message}") }
    }

    private fun updateRepeatingRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        runCatching {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            applyBaseSettings(builder)
            session.setRepeatingRequest(builder.build(), captureCallback, handler)
        }.onFailure {
            listener.onError("Repeating request failed: ${it.message}")
        }
    }

    private fun applyBaseSettings(builder: CaptureRequest.Builder) {
        val surface = previewSurface ?: return
        builder.addTarget(surface)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        // Clean HAL stream: EDGE_MODE stays OFF (no synthetic sharpening halos).
        // Prefer NOISE_REDUCTION_MODE_MINIMAL when supported (removes high-ISO
        // chroma blotches without FAST's luminance micro-detail smearing),
        // otherwise fall back to OFF matching phosLit.
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, preferredNrMode)
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (aeAfLocked) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        )
        builder.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)
        val effStab = effectiveStabilizationMode()
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            effStab.videoStabilizationKey(supportsEis, supportsPreviewEis, android.os.Build.VERSION.SDK_INT)
        )
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            when (effStab) {
                StabilizationMode.OFF -> CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                StabilizationMode.OIS, StabilizationMode.EIS ->
                    if (supportsOis) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            }
        )

        val lens = lenses.getOrNull(activeLensIndex)
        if (lens != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens.zoomRatio)
        }

        val fps = config.targetFps.coerceIn(24, 60)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectBestFpsRange(fps, availableFpsRanges))

        val frameDurationNs = 1_000_000_000L / fps
        val lockShutterNs = 1_000_000_000L / (2L * fps)
        val hasManualIso = config.manualIso != null
        val hasManualSs = config.manualShutterNs != null || config.shutter180Lock

        if (hasManualIso || hasManualSs) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            // Exposure can never exceed the frame duration or the HAL
            // rejects/drops the request silently (fps collapse).
            val targetExpNs = when {
                config.manualShutterNs != null -> config.manualShutterNs!!
                config.shutter180Lock -> lockShutterNs
                else -> semiAutoExposureNs // ISO Priority: software AE floats shutter
            }
            val expNs = targetExpNs
                .coerceIn(exposureRange.lower, minOf(exposureRange.upper, frameDurationNs - 1L))
            val iso = (config.manualIso ?: semiAutoIso) // Shutter Priority: software AE floats ISO
                .coerceIn(isoRange.lower, isoRange.upper)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        } else {
            // Full Auto (P): native hardware AE + exposure compensation.
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, config.evCompSteps)
        }
    }

    private fun closeSessionAndDevice() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        previewSurface?.release()
        previewSurface = null
        lastAfFocused = null
        lastAfScanning = null
        afTriggerMinFrame = 0L
    }

    private val triggerCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            afTriggerMinFrame = frameNumber
            lastAfFocused = null
            lastAfScanning = null
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure
        ) {
            afTriggerMinFrame = 0L
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastEmitMs = 0L
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val now = android.os.SystemClock.elapsedRealtime()
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastReportedIso
            val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastReportedShutterNs
            lastReportedIso = iso
            lastReportedShutterNs = shutter

            val cfg = config
            val hasManualIso = cfg.manualIso != null
            val hasManualSs = cfg.manualShutterNs != null || cfg.shutter180Lock
            if (!hasManualIso && !hasManualSs) {
                lastAutoIso = iso
                lastAutoExposureNs = shutter
                semiAutoIso = iso
                semiAutoExposureNs = shutter
            } else if (!aeAfLocked && (hasManualIso xor hasManualSs)) {
                runSemiAutoAeStep(cfg, hasManualIso, hasManualSs)
            }

            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            if (afState != null && result.frameNumber >= afTriggerMinFrame) {
                val isScanning =
                    afState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
                        afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                val isFocused =
                    afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                if (isFocused != lastAfFocused || isScanning != lastAfScanning) {
                    lastAfFocused = isFocused
                    lastAfScanning = isScanning
                    listener.onAfStateChanged(isFocused, isScanning)
                }
            }

            if (now - lastEmitMs >= 120L) {
                lastEmitMs = now
                listener.onTelemetry(iso, shutter, cfg.targetFps)
            }
        }
    }

    /**
     * Lightweight software AE feedback loop for semi-auto modes (Shutter Priority
     * and ISO Priority). Acts only on fresh raw metering samples with a 3-frame
     * cooldown so Camera2 pipeline latency cannot cause hunting/oscillation.
     */
    private fun runSemiAutoAeStep(cfg: Config, hasManualIso: Boolean, hasManualSs: Boolean) {
        aeFrameCounter++
        val seq = sceneLumaSeq
        if (seq == lastConsumedSceneLumaSeq || aeFrameCounter < 3) return
        val sceneLuma = lastSceneLuma
        if (sceneLuma < 0f) return
        lastConsumedSceneLumaSeq = seq
        aeFrameCounter = 0

        val evStops = cfg.evCompSteps * evStepSize
        // Base target ~0.44 Rec.709 encoded (~18% middle gray); shift by EV in gamma space.
        val targetLuma = (0.44 * 2.0.pow(evStops / 2.2)).coerceIn(0.08, 0.90)
        val delta = targetLuma - sceneLuma.toDouble()
        if (abs(delta) < 0.035) return

        val rawLinearRatio = (targetLuma / sceneLuma.coerceAtLeast(0.02f).toDouble()).pow(2.2)
        val dampedRatio = rawLinearRatio.pow(0.28).coerceIn(0.85, 1.18)

        if (!hasManualIso && hasManualSs) {
            // Shutter Priority (S): float ISO within hardware sensitivity range.
            val nextIso = (semiAutoIso * dampedRatio).roundToInt()
                .coerceIn(isoRange.lower, isoRange.upper)
            if (abs(nextIso - semiAutoIso) >= 1) {
                semiAutoIso = nextIso
                updateRepeatingRequest()
            }
        } else if (hasManualIso && !hasManualSs) {
            // ISO Priority: float shutter within [minExposureNs, frameDurationNs - 1].
            val fps = cfg.targetFps.coerceIn(24, 60)
            val maxExp = minOf(exposureRange.upper, (1_000_000_000L / fps) - 1L)
            val nextExp = (semiAutoExposureNs * dampedRatio).toLong()
                .coerceIn(exposureRange.lower, maxExp)
            val threshold = maxOf(50_000L, semiAutoExposureNs / 50L)
            if (abs(nextExp - semiAutoExposureNs) >= threshold) {
                semiAutoExposureNs = nextExp
                updateRepeatingRequest()
            }
        }
    }

    companion object {
        fun selectBestFpsBounds(targetFps: Int, available: List<Pair<Int, Int>>): Pair<Int, Int> {
            val clamped = targetFps.coerceIn(24, 60)
            if (available.isEmpty()) return clamped to clamped
            val exact = clamped to clamped
            if (exact in available) return exact
            available
                .filter { (_, upper) -> upper == clamped }
                .maxByOrNull { (lower, _) -> lower }
                ?.let { return it }
            available
                .filter { (lower, upper) -> lower <= clamped && upper >= clamped }
                .maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { -it.second })
                ?.let { return it }
            return exact
        }

        fun selectBestFpsRange(targetFps: Int, available: List<Range<Int>>): Range<Int> {
            val (lo, hi) = selectBestFpsBounds(targetFps, available.map { it.lower to it.upper })
            return Range(lo, hi)
        }

        fun selectStreamDimensions(use4k: Boolean, available: List<Pair<Int, Int>>): Pair<Int, Int> {
            val target = if (use4k) 3840 to 2160 else 1920 to 1080
            if (available.isEmpty()) return target
            if (target in available) return target
            if (use4k && (1920 to 1080) in available) return 1920 to 1080
            return available
                .filter { (w, h) -> h > 0 && kotlin.math.abs(w.toFloat() / h.toFloat() - 16f / 9f) < 0.05f }
                .maxByOrNull { (w, h) -> w.toLong() * h.toLong() }
                ?: target
        }

        fun selectStreamSize(use4k: Boolean, available: List<Size>): Size {
            val (w, h) = selectStreamDimensions(use4k, available.map { it.width to it.height })
            return Size(w, h)
        }
    }
}
