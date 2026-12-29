package com.reellits.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.reellits.app.camera.CinemaCameraController
import com.reellits.app.core.AspectGate
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.core.CubeLut
import com.reellits.app.core.CurveChannel
import com.reellits.app.core.HslAdjustment
import com.reellits.app.core.HslBand
import com.reellits.app.core.LightLeakEdge
import com.reellits.app.core.LightLeakTone
import com.reellits.app.core.ReelCadence
import com.reellits.app.databinding.ActivityMainBinding
import com.reellits.app.databinding.ItemParamRowBinding
import com.reellits.app.gl.CinemaRenderer
import com.reellits.app.lut.BuiltInFilmLuts
import com.reellits.app.lut.CubeLutParser
import com.reellits.app.templates.PresetAdapter
import com.reellits.app.templates.PresetArchive
import com.reellits.app.templates.TemplateStore
import com.reellits.app.ui.views.ColorWheelView
import com.reellits.app.ui.views.ExposureScrubberView
import com.reellits.app.ui.views.ToneCurveView
import com.reellits.app.updater.GitHubUpdater
import com.reellits.app.video.FilmVideoRecorder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class DockState { CAMERA, PRESET_EDITOR }
    private enum class ScrubberMode { EV, ISO, SS }

    private enum class EditorTab(val label: String) {
        LUT("LUT"),
        LIGHT("Light"),
        CURVE("Curve"),
        COLOR("Color"),
        GRADING("Grading"),
        EFFECTS("Effects"),
        DETAIL("Detail"),
        OPTICS("Optics"),
        CALIB("Calib"),
        MOTION("Motion")
    }

    private lateinit var b: ActivityMainBinding
    private lateinit var templateStore: TemplateStore
    private lateinit var presetAdapter: PresetAdapter
    private lateinit var cameraController: CinemaCameraController
    private lateinit var renderer: CinemaRenderer
    private lateinit var recorder: FilmVideoRecorder

    private var presets: MutableList<CinemaLookParams> = mutableListOf()
    private var activePreset: CinemaLookParams = CinemaLookParams()
    private val customLuts = mutableMapOf<String, CubeLut>()

    private var dockState = DockState.CAMERA
    private var activeTab = EditorTab.LUT
    private var activeCurveChannel = CurveChannel.LUMA
    private var activeHslBand = 0
    private var activeGradeWheel = 0 // 0=Shadows, 1=Midtones, 2=Highlights, 3=Global

    private var scrubberMode = ScrubberMode.EV
    private val pillTapTimes = LongArray(4) // double-tap detectors: 0=AUTO 1=EV 2=ISO 3=SS
    private var autoPillManual: Boolean? = null
    private var lastLiveIso = 100
    private var lastLiveShutterNs = 1_000_000_000L / 48L

    private val undoStack = ArrayDeque<CinemaLookParams>()
    private val redoStack = ArrayDeque<CinemaLookParams>()

    private var isRecording = false
    private var recTimerJob: Job? = null
    private var zebraEnabled = false
    private var histogramEnabled = false
    private var audioEnabled = true
    private var compareEnabled = false
    private var afLocked = false
    private var lightLeaksExpanded = false
    private var pendingUpdate: GitHubUpdater.UpdateInfo? = null
    private var deleteConfirmDialog: android.app.Dialog? = null
    private var activeLenses: List<CinemaCameraController.PhysicalLens> = emptyList()
    private var activeLensIdx = 0

    // Viewfinder pipeline guard: prevents surfaceCreated + onResume from ever
    // double-attaching two EGL threads onto the same SurfaceView surface.
    private var viewfinderAttached = false
    private var resumed = false
    private var pendingSurfaceTexture: android.graphics.SurfaceTexture? = null

    // Viewfinder-only Before/After split wipe (double-tap toggles, drag moves handle).
    private var splitWipeOn = false
    private var splitX = 0.5f
    private var lastTapUpMs = 0L

    // Physical device orientation (0=portrait, 90=rev-landscape, 180, 270=landscape).
    // Driven by Display.getRotation() + onConfigurationChanged (no Activity restart).
    private var deviceOrientationDeg = 0
    private val portraitConstraints = ConstraintSet()
    private var portraitConstraintsCaptured = false

    @Suppress("DEPRECATION")
    private fun currentDisplayRotationDeg(): Int {
        val rot = if (Build.VERSION.SDK_INT >= 30) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            windowManager.defaultDisplay.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 270
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 90
            else -> 0
        }
    }

    private fun syncDisplayOrientation() {
        val deg = currentDisplayRotationDeg()
        deviceOrientationDeg = deg
        renderer.setDeviceOrientation(deg)
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applyOrientationLayout(isLandscape)
    }

    private fun applyOrientationLayout(isLandscape: Boolean) {
        if (!portraitConstraintsCaptured) return
        if (isLandscape) {
            val cs = ConstraintSet().apply { clone(portraitConstraints) }
            // Right rail: bottomDeck docked vertically on the right edge (248dp wide)
            cs.clear(R.id.bottomDeck, ConstraintSet.START)
            cs.connect(R.id.bottomDeck, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            cs.connect(R.id.bottomDeck, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            cs.connect(R.id.bottomDeck, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            cs.constrainWidth(R.id.bottomDeck, dp(248))
            cs.constrainHeight(R.id.bottomDeck, ConstraintSet.MATCH_CONSTRAINT)

            // Top bar spans left of the right rail
            cs.connect(R.id.topTelemetryBar, ConstraintSet.END, R.id.bottomDeck, ConstraintSet.START)

            // Scrubber stack sits cleanly below the 16:9 viewport on the left (lensCapsule floats inside viewfinder)
            cs.connect(R.id.scrubberStack, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, dp(6))
            cs.connect(R.id.scrubberStack, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            cs.connect(R.id.scrubberStack, ConstraintSet.END, R.id.bottomDeck, ConstraintSet.START)

            // 16:9 flex viewport between top bar and scrubber, left of right rail
            cs.connect(R.id.viewfinderContainer, ConstraintSet.TOP, R.id.topTelemetryBar, ConstraintSet.BOTTOM, dp(6))
            cs.connect(R.id.viewfinderContainer, ConstraintSet.BOTTOM, R.id.scrubberStack, ConstraintSet.TOP, dp(6))
            cs.connect(R.id.viewfinderContainer, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            cs.connect(R.id.viewfinderContainer, ConstraintSet.END, R.id.bottomDeck, ConstraintSet.START)

            cs.connect(R.id.formatPopover, ConstraintSet.END, R.id.bottomDeck, ConstraintSet.START)
            cs.connect(R.id.overflowDrawer, ConstraintSet.END, R.id.bottomDeck, ConstraintSet.START)
            cs.applyTo(b.rootContainer)
        } else {
            portraitConstraints.applyTo(b.rootContainer)
        }

        // Update viewfinderSurface aspect ratio inside viewfinderContainer (16:9 landscape / 9:16 upright)
        val vfCs = ConstraintSet().apply { clone(b.viewfinderContainer) }
        vfCs.setDimensionRatio(R.id.viewfinderSurface, if (isLandscape) "16:9" else "9:16")
        vfCs.applyTo(b.viewfinderContainer)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camOk = grants[Manifest.permission.CAMERA] == true || hasPermission(Manifest.permission.CAMERA)
        if (camOk) {
            attachPipelineIfReady()
        } else {
            Toast.makeText(this, getString(R.string.permission_rationale), Toast.LENGTH_LONG).show()
        }
    }

    private val lutPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val stream = contentResolver.openInputStream(uri) ?: return@launch
            val result = CubeLutParser.parse(stream, fallbackTitle = "Custom .cube")
            result.onSuccess { lut ->
                customLuts[lut.id] = lut
                renderer.uploadLut(lut)
                updateActivePreset(pushUndo = true) { it.copy(lutId = lut.id, intensity = 1f) }
                Toast.makeText(this@MainActivity, "Loaded ${lut.title} (${lut.size}³)", Toast.LENGTH_SHORT).show()
                if (dockState == DockState.PRESET_EDITOR && activeTab == EditorTab.LUT) renderTabContent()
            }.onFailure {
                Toast.makeText(this@MainActivity, "LUT error: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val presetImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val stream = contentResolver.openInputStream(uri) ?: return@launch
            val result = stream.use { PresetArchive.importFrom(this@MainActivity, it) }
            result.onSuccess { imported ->
                imported.customLut?.let { lut ->
                    customLuts[lut.id] = lut
                    renderer.uploadLut(lut)
                }
                presets.add(imported.params)
                templateStore.saveAll(presets)
                activePreset = imported.params
                uploadCurrentLut()
                renderer.setParams(activePreset)
                updateFormatPill()
                presetAdapter.submit(presets, activePreset.id)
                b.overflowDrawer.visibility = View.GONE
                Toast.makeText(this@MainActivity, "Imported ${imported.params.name}", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(this@MainActivity, "Import failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val presetExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    PresetArchive.exportTo(out, activePreset)
                } ?: error("Could not open output stream")
            }.onSuccess {
                Toast.makeText(this@MainActivity, "Exported ${activePreset.name}.phoslit", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(this@MainActivity, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val topBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            b.topTelemetryBar.updatePadding(
                top = topBars.top + dp(6),
                left = topBars.left + dp(12),
                right = topBars.right + dp(12)
            )
            b.bottomDeck.updatePadding(
                bottom = navBars.bottom,
                left = navBars.left,
                right = navBars.right
            )
            insets
        }
        ViewCompat.requestApplyInsets(b.root)

        templateStore = TemplateStore(this)
        presets = templateStore.loadAll().toMutableList()
        activePreset = presets.firstOrNull() ?: CinemaLookParams()
        recorder = FilmVideoRecorder(this)

        renderer = CinemaRenderer(
            onSurfaceTextureReady = { st ->
                runOnUiThread {
                    if (hasPermission(Manifest.permission.CAMERA)) {
                        if (!resumed) {
                            // Paired with onResume(): never open a capture session
                            // while paused (the system would silently disconnect it,
                            // leaving a frozen preview).
                            pendingSurfaceTexture = st
                        } else {
                            cameraController.start(st, cameraController.currentConfig())
                            uploadCurrentLut()
                            renderer.setParams(activePreset)
                        }
                    }
                }
            },
            onHistogramSample = { l, r, g, bl ->
                if (histogramEnabled) {
                    b.liveHistogram.updateBins(l, r, g, bl)
                }
            },
            onRawSceneLuma = { luma ->
                cameraController.updateSceneLuma(luma)
            }
        )

        cameraController = CinemaCameraController(this, object : CinemaCameraController.Listener {
            override fun onLensesReady(lenses: List<CinemaCameraController.PhysicalLens>, activeIndex: Int) {
                runOnUiThread {
                    activeLenses = lenses
                    activeLensIdx = activeIndex
                    rebuildLensCapsule()
                    b.lensCapsule.visibility = if (dockState == DockState.CAMERA && activeLenses.size > 1) View.VISIBLE else View.GONE
                    b.btnFlipCamera.visibility = if (dockState == DockState.CAMERA && cameraController.hasFrontCamera()) View.VISIBLE else View.GONE
                    updateFormatPill()
                    rebuildFormatPopover()
                    // Real HAL ranges are known now: rebuild the stop tables
                    // so they are clamped to this sensor's true capabilities.
                    configureScrubberForMode()
                }
            }

            override fun onFacingChanged(isFront: Boolean) {
                runOnUiThread {
                    renderer.setMirrorX(isFront)
                    afLocked = false
                    b.afLockBadge.visibility = View.GONE
                    b.focusReticle.dismiss()
                    updateFormatPill()
                    rebuildFormatPopover()
                    configureScrubberForMode()
                    updateScrubberReadout()
                }
            }

            override fun onStabilizationChanged(effectiveMode: CinemaCameraController.StabilizationMode) {
                runOnUiThread { updateStabilizationPill(effectiveMode) }
            }

            override fun onTelemetry(iso: Int, shutterNs: Long, actualFps: Int) {
                runOnUiThread {
                    lastLiveIso = iso
                    lastLiveShutterNs = shutterNs
                    when (scrubberMode) {
                        ScrubberMode.ISO -> b.exposureScrubber.setAutoHandoffValue(iso.toLong())
                        ScrubberMode.SS -> b.exposureScrubber.setAutoHandoffValue(shutterDenom(shutterNs))
                        ScrubberMode.EV -> Unit
                    }
                    renderer.setTargetFps(actualFps)
                    updateFormatPill(actualFps)
                    updateScrubberReadout()
                }
            }

            override fun onAfStateChanged(isFocused: Boolean, isScanning: Boolean) {
                runOnUiThread {
                    b.focusReticle.onAfStateChanged(isFocused, isScanning)
                }
            }

            override fun onError(message: String) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
        })

        setupTopBar()
        setupScrubber()
        setupViewfinderGestures()
        setupBottomDeck()
        setupBackNavigation()
        portraitConstraints.clone(b.rootContainer)
        portraitConstraintsCaptured = true
        syncDisplayOrientation()
        checkForUpdates()
        ensurePermissionsAndStart()
        handleIncomingPresetIntent(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isRecording) {
            syncDisplayOrientation()
        }
    }

    override fun onResume() {
        resumed = true
        super.onResume()
        pendingSurfaceTexture?.let { st ->
            pendingSurfaceTexture = null
            if (hasPermission(Manifest.permission.CAMERA)) {
                cameraController.start(st, cameraController.currentConfig())
                uploadCurrentLut()
                renderer.setParams(activePreset)
            }
        }
        if (!hasPermission(Manifest.permission.CAMERA)) {
            ensurePermissionsAndStart()
            return
        }
        // If the SurfaceView surface survived the pause but the pipeline was
        // torn down (or was never started because the surface wasn't valid),
        // reopen Camera2 → SurfaceTexture → EGL cleanly. When the surface was
        // destroyed, surfaceCreated() handles re-attachment instead.
        if (!viewfinderAttached && b.viewfinderSurface.holder.surface.isValid) {
            attachPipelineIfReady()
        }
        if (!isRecording) {
            syncDisplayOrientation()
        }
    }

    override fun onPause() {
        resumed = false
        pendingSurfaceTexture = null
        exitDeleteMode()
        deleteConfirmDialog?.dismiss()
        deleteConfirmDialog = null
        if (dockState == DockState.PRESET_EDITOR) persistActivePreset()
        // Never keep the Camera2 HAL or the EGL viewfinder thread alive in
        // the background: the system silently disconnects the device there,
        // which is the classic frozen/black preview on return.
        if (isRecording) stopRecording()
        splitWipeOn = false
        renderer.setCompareSplitX(-1f)
        viewfinderAttached = false
        cameraController.stop()
        renderer.detachViewfinder()
        super.onPause()
    }

    override fun onDestroy() {
        deleteConfirmDialog?.dismiss()
        deleteConfirmDialog = null
        recTimerJob?.cancel()
        if (isRecording) {
            // Mirror stopRecording(): latch the encoder EGLSurface off the codec
            // Surface BEFORE the recorder releases it, or an in-flight GL swap
            // hits a released native window (EGL-driver SIGSEGV).
            renderer.detachEncoderSurface()
            runCatching { recorder.stop() }
        }
        cameraController.stop()
        renderer.detachViewfinder()
        super.onDestroy()
    }

    private fun handleIncomingPresetIntent(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        lifecycleScope.launch {
            val stream = contentResolver.openInputStream(uri) ?: return@launch
            val result = stream.use { PresetArchive.importFrom(this@MainActivity, it) }
            result.onSuccess { imported ->
                imported.customLut?.let { lut ->
                    customLuts[lut.id] = lut
                    renderer.uploadLut(lut)
                }
                presets.add(imported.params)
                templateStore.saveAll(presets)
                activePreset = imported.params
                uploadCurrentLut()
                renderer.setParams(activePreset)
                updateFormatPill()
                presetAdapter.submit(presets, activePreset.id)
                Toast.makeText(this@MainActivity, "Imported ${imported.params.name}", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(this@MainActivity, "Preset import failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateStabilizationPill(mode: CinemaCameraController.StabilizationMode) {
        b.btnStabilization.text = mode.label
        b.btnStabilization.setTextColor(
            if (mode == CinemaCameraController.StabilizationMode.OFF) PILL_MUTED else AMBER
        )
    }

    private fun setupTopBar() {
        updateFormatPill()
        updateStabilizationPill(cameraController.effectiveStabilizationMode())
        b.btnStabilization.setOnClickListener { view ->
            if (isRecording) return@setOnClickListener
            haptic(view)
            val next = cameraController.cycleStabilizationMode()
            updateStabilizationPill(next)
        }
        b.pillFormat.setOnClickListener { view ->
            haptic(view)
            val show = b.formatPopover.visibility != View.VISIBLE
            b.overflowDrawer.visibility = View.GONE
            if (show) rebuildFormatPopover()
            b.formatPopover.visibility = if (show) View.VISIBLE else View.GONE
        }

        b.btnOverflow.setOnClickListener { view ->
            haptic(view)
            val show = b.overflowDrawer.visibility != View.VISIBLE
            b.formatPopover.visibility = View.GONE
            b.overflowDrawer.visibility = if (show) View.VISIBLE else View.GONE
        }

        val toggleZebra = { view: View ->
            haptic(view)
            zebraEnabled = !zebraEnabled
            renderer.setShowZebra(zebraEnabled)
            b.drawerZebra.setTextColor(if (zebraEnabled) AMBER else WHITE)
            b.drawerZebra.text = if (zebraEnabled) "Zebra: ON" else "Zebra"
        }
        b.drawerZebra.setOnClickListener(toggleZebra)
        b.liveHistogram.onClippingTriangleTapped = { toggleZebra(b.liveHistogram) }

        b.drawerHistogram.setOnClickListener { view ->
            haptic(view)
            histogramEnabled = !histogramEnabled
            renderer.setHistogramEnabled(histogramEnabled)
            b.liveHistogram.visibility = if (histogramEnabled) View.VISIBLE else View.GONE
            b.drawerHistogram.setTextColor(if (histogramEnabled) AMBER else WHITE)
            b.drawerHistogram.text = if (histogramEnabled) "Histogram: ON" else "Histogram"
        }

        b.drawerAudio.setOnClickListener { view ->
            haptic(view)
            audioEnabled = !audioEnabled
            b.drawerAudio.setTextColor(if (audioEnabled) AMBER else WHITE)
            b.drawerAudio.text = if (audioEnabled) "Audio: ON" else "Audio: OFF"
        }

        b.drawerCompare.setOnClickListener { view ->
            haptic(view)
            compareEnabled = !compareEnabled
            renderer.setBeforeAfter(compareEnabled)
            b.originalBadge.visibility = if (compareEnabled) View.VISIBLE else View.GONE
            b.drawerCompare.setTextColor(if (compareEnabled) AMBER else WHITE)
            b.drawerCompare.text = if (compareEnabled) "RAW Compare: ON" else "Before / After"
        }

        b.btnCloseSettings.setOnClickListener {
            haptic(it)
            b.overflowDrawer.visibility = View.GONE
        }

        b.btnSettingsNewPreset.setOnClickListener { view ->
            haptic(view)
            createNewPresetAndEdit()
        }

        b.btnSettingsDuplicatePreset.setOnClickListener { view ->
            haptic(view)
            duplicateActivePreset()
        }

        b.btnSettingsImportPreset.setOnClickListener { view ->
            haptic(view)
            presetImportLauncher.launch(arrayOf("*/*"))
        }

        b.btnSettingsExportPreset.setOnClickListener { view ->
            haptic(view)
            val safeName = activePreset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            presetExportLauncher.launch("$safeName.phoslit")
        }

        b.btnSettingsImportLut.setOnClickListener { view ->
            b.overflowDrawer.visibility = View.GONE
            launchLutPicker(view)
        }

        b.settingsUpdateStatus.text = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA})"
        b.btnSettingsCheckUpdate.setOnClickListener { view ->
            haptic(view)
            checkForUpdates(manual = true)
        }

        val installPending = View.OnClickListener { view ->
            haptic(view)
            val info = pendingUpdate ?: return@OnClickListener
            Toast.makeText(this, "Downloading build ${info.remoteVersionCode}...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                GitHubUpdater.downloadAndInstall(this@MainActivity, info)
                    .onFailure { Toast.makeText(this@MainActivity, "Update failed: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
        b.btnSettingsInstallUpdate.setOnClickListener(installPending)
        b.btnUpdateBadge.setOnClickListener(installPending)

        b.btnDockLut.setOnClickListener {
            exitDeleteMode()
            launchLutPicker(it)
        }
    }

    private fun updateFormatPill(fpsOverride: Int? = null) {
        val cfg = cameraController.currentConfig()
        val fps = fpsOverride ?: cfg.targetFps
        val res = if (cfg.use4k) "4K" else "1080P"
        val gate = activePreset.aspectGate
        b.pillFormat.text = if (gate == AspectGate.FULL_16_9) {
            "$fps FPS · $res"
        } else {
            "$fps FPS · $res · ${gate.label}"
        }
        b.pillFormat.setTextColor(if (gate != AspectGate.FULL_16_9) AMBER else WHITE)
    }

    private fun rebuildFormatPopover() {
        val cfg = cameraController.currentConfig()
        val lens = activeLenses.getOrNull(activeLensIdx)
        val fpsChoices = lens?.supportedFps ?: listOf(24, 30, 60)

        b.popoverFpsRow.removeAllViews()
        fpsChoices.forEach { fps ->
            b.popoverFpsRow.addView(makePopoverChip("$fps FPS", cfg.targetFps == fps) {
                cameraController.updateConfig { it.copy(targetFps = fps) }
                updateFormatPill(fps)
                updateScrubberReadout()
                rebuildFormatPopover()
            })
        }

        b.popoverResRow.removeAllViews()
        listOf(false to "1080P", true to "4K").forEach { (use4k, label) ->
            b.popoverResRow.addView(makePopoverChip(label, cfg.use4k == use4k) {
                if (isRecording && cfg.use4k != use4k) {
                    // Session recreation mid-encode starves the shared stream.
                    Toast.makeText(this, "Stop recording to change resolution", Toast.LENGTH_SHORT).show()
                    return@makePopoverChip
                }
                cameraController.updateConfig { it.copy(use4k = use4k) }
                updateFormatPill()
                rebuildFormatPopover()
            })
        }

        b.popoverAspectRow.removeAllViews()
        AspectGate.entries.forEach { gate ->
            b.popoverAspectRow.addView(makePopoverChip(gate.label, activePreset.aspectGate == gate) {
                updateActivePreset(pushUndo = true) { it.copy(aspectGate = gate) }
                persistActivePreset()
                rebuildFormatPopover()
                if (dockState == DockState.PRESET_EDITOR && activeTab == EditorTab.MOTION) {
                    renderTabContent()
                }
            })
        }
    }

    private fun makePopoverChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            gravity = Gravity.CENTER
            minHeight = dp(44)
            fontFeatureSettings = "tnum"
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextColor(if (active) Color.BLACK else WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (active) AMBER else 0xFF2C2C2E.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                haptic(it)
                onClick()
            }
        }
    }

    private fun setupScrubber() {
        b.pillAuto.setOnClickListener {
            pillTap(0, it, single = { enterFullAuto() }, double = { enterFullAuto() })
        }
        b.pillEv.setOnClickListener {
            pillTap(1, it,
                single = { selectMode(ScrubberMode.EV) },
                double = {
                    // Double-tap snaps EV straight back to 0.0.
                    cameraController.updateConfig { it.copy(evCompSteps = 0) }
                    configureScrubberForMode()
                })
        }
        b.pillIso.setOnClickListener {
            pillTap(2, it,
                single = { selectMode(ScrubberMode.ISO) },
                double = {
                    selectMode(ScrubberMode.ISO)
                    setManualIso(100)
                })
        }
        b.pillSs.setOnClickListener {
            pillTap(3, it,
                single = { selectMode(ScrubberMode.SS) },
                double = {
                    selectMode(ScrubberMode.SS)
                    // Double-tap snaps directly onto the 180-degree shutter
                    // angle (1 / (2 x fps)) for the active frame rate.
                    setManualShutter(1_000_000_000L / (2L * cameraController.currentConfig().targetFps))
                })
        }

        b.exposureScrubber.onValueScrub = { value, _ -> applyScrubValue(value) }
        b.exposureScrubber.onScrubSettled = { value, _ -> applyScrubValue(value) }

        configureScrubberForMode()
    }

    /** Single-tap acts instantly; a second tap inside the slop layers the double-tap snap on top. */
    private fun pillTap(index: Int, view: View, single: () -> Unit, double: () -> Unit) {
        haptic(view)
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = pillTapTimes[index]
        if (prev != 0L && now - prev < DOUBLE_TAP_SLOP_MS) {
            pillTapTimes[index] = 0L
            double()
        } else {
            pillTapTimes[index] = now
            single()
        }
    }

    private fun enterFullAuto() {
        cameraController.updateConfig {
            it.copy(shutter180Lock = false, manualIso = null, manualShutterNs = null)
        }
        scrubberMode = ScrubberMode.EV
        configureScrubberForMode()
    }

    private fun selectMode(mode: ScrubberMode) {
        if (mode == ScrubberMode.EV) {
            if (isFullManualExposure()) {
                // In Full Manual (both ISO and SS locked), EV is dimmed; tapping it
                // restores Full Auto as a quick escape hatch.
                enterFullAuto()
            } else {
                // Active in Full Auto (P), Shutter Priority (S), and ISO Priority.
                scrubberMode = ScrubberMode.EV
                configureScrubberForMode()
            }
            return
        }
        // Switching to ISO or SS preserves the other dial's current A or manual state.
        scrubberMode = mode
        configureScrubberForMode()
    }

    private fun setManualIso(iso: Int) {
        cameraController.updateConfig {
            it.copy(
                shutter180Lock = false,
                manualIso = iso
            )
        }
        b.exposureScrubber.syncTo(iso.toLong())
        updateScrubberReadout()
    }

    private fun setManualShutter(expNs: Long) {
        cameraController.updateConfig {
            it.copy(
                shutter180Lock = false,
                manualShutterNs = expNs
            )
        }
        b.exposureScrubber.syncTo(shutterDenom(expNs))
        updateScrubberReadout()
    }

    /** Live ruler application: the magnetic snap stage fires this per drag frame. */
    private fun applyScrubValue(value: Long) {
        when (scrubberMode) {
            ScrubberMode.EV -> {
                val range = cameraController.getEvRange()
                cameraController.updateConfig {
                    it.copy(evCompSteps = value.toInt().coerceIn(range.lower, range.upper))
                }
            }
            ScrubberMode.ISO -> {
                if (value == ExposureScrubberView.AUTO_STOP_VALUE) {
                    cameraController.updateConfig { it.copy(manualIso = null) }
                } else {
                    cameraController.updateConfig {
                        it.copy(
                            shutter180Lock = false,
                            manualIso = value.coerceAtLeast(1L).toInt()
                        )
                    }
                }
            }
            ScrubberMode.SS -> {
                if (value == ExposureScrubberView.AUTO_STOP_VALUE) {
                    cameraController.updateConfig {
                        it.copy(shutter180Lock = false, manualShutterNs = null)
                    }
                } else {
                    val expNs = (1_000_000_000L / value.coerceAtLeast(1L)).coerceAtLeast(1L)
                    cameraController.updateConfig {
                        it.copy(
                            shutter180Lock = false,
                            manualShutterNs = expNs
                        )
                    }
                }
            }
        }
        updateScrubberReadout()
    }

    private fun isFullAutoExposure(): Boolean {
        val cfg = cameraController.currentConfig()
        return cfg.manualIso == null && cfg.manualShutterNs == null && !cfg.shutter180Lock
    }

    private fun isFullManualExposure(): Boolean {
        val cfg = cameraController.currentConfig()
        return cfg.manualIso != null && (cfg.manualShutterNs != null || cfg.shutter180Lock)
    }

    private fun configureScrubberForMode() {
        val cfg = cameraController.currentConfig()
        when (scrubberMode) {
            ScrubberMode.EV -> {
                val range = cameraController.getEvRange()
                val step = cameraController.getEvStepSize().coerceAtLeast(0.1f)
                // Absolute third-stop table (-2.0..+2.0), clamped to the HAL EV range.
                val cap = (2f / step).roundToInt().coerceAtLeast(1)
                val lo = maxOf(range.lower, -cap)
                val hi = minOf(range.upper, cap)
                b.exposureScrubber.setStops(
                    values = LongArray(hi - lo + 1) { (lo + it).toLong() },
                    logSpaced = false,
                    current = cfg.evCompSteps.coerceIn(lo, hi).toLong(),
                    default = 0L,
                    amber = null,
                    autoDetent = false,
                    tickLabelFor = { evTickLabel(it, step) }
                )
            }
            ScrubberMode.ISO -> {
                val isoRange = cameraController.getIsoRange()
                val table = ISO_STOPS
                    .filter { it in isoRange.lower..isoRange.upper }
                    .ifEmpty { listOf(100, 200, 400) }
                val curIso = cfg.manualIso?.toLong() ?: ExposureScrubberView.AUTO_STOP_VALUE
                b.exposureScrubber.setAutoHandoffValue(lastLiveIso.toLong())
                b.exposureScrubber.setStops(
                    values = table.map { it.toLong() }.toLongArray(),
                    logSpaced = true,
                    current = curIso,
                    default = 100L,
                    amber = cfg.manualIso?.toLong(),
                    autoDetent = true,
                    tickLabelFor = { it.toString() }
                )
            }
            ScrubberMode.SS -> {
                val expRange = cameraController.getExposureRange()
                // 1/24 .. 1/2000 absolute stops, filtered by SENSOR_INFO_EXPOSURE_TIME_RANGE.
                val table = SHUTTER_DENOMS
                    .filter {
                        val ns = 1_000_000_000L / it
                        ns in expRange.lower..expRange.upper
                    }
                    .ifEmpty { listOf(48L, 60L, 120L) }
                val isSsAuto = cfg.manualShutterNs == null && !cfg.shutter180Lock
                val curSs = if (isSsAuto) {
                    ExposureScrubberView.AUTO_STOP_VALUE
                } else {
                    shutterDenom(currentShutterNs(cfg))
                }
                b.exposureScrubber.setAutoHandoffValue(shutterDenom(lastLiveShutterNs))
                b.exposureScrubber.setStops(
                    values = table.toLongArray(),
                    logSpaced = true,
                    current = curSs,
                    default = 2L * cfg.targetFps,
                    amber = 2L * cfg.targetFps,
                    autoDetent = true,
                    tickLabelFor = { it.toString() }
                )
            }
        }
        styleExposurePills()
        updateScrubberReadout()
    }

    private fun currentShutterNs(cfg: CinemaCameraController.Config): Long =
        cfg.manualShutterNs
            ?: if (cfg.shutter180Lock) 1_000_000_000L / (2L * cfg.targetFps) else lastLiveShutterNs

    private fun shutterDenom(expNs: Long): Long =
        kotlin.math.round(1_000_000_000.0 / expNs.coerceAtLeast(1L)).toLong().coerceAtLeast(1L)

    private fun evTickLabel(steps: Long, step: Float): String {
        val v = steps * step
        return when {
            kotlin.math.abs(v) < 0.05f -> "0"
            kotlin.math.abs(v - kotlin.math.round(v)) < 0.05f -> kotlin.math.round(v).toInt().toString()
            v > 0 -> String.format(Locale.US, "+%.1f", v)
            else -> String.format(Locale.US, "%.1f", v)
        }
    }

    private fun styleExposurePills() {
        val cfg = cameraController.currentConfig()
        val fullAuto = isFullAutoExposure()
        val fullManual = isFullManualExposure()
        val isoManual = cfg.manualIso != null
        val ssManual = cfg.manualShutterNs != null || cfg.shutter180Lock
        val evActive = !fullManual
        renderer.setRawMeteringEnabled(isoManual xor ssManual)

        if (autoPillManual != !fullAuto) {
            autoPillManual = !fullAuto
            // AUTO master pill: solid amber ONLY when both ISO and SS are on A.
            b.pillAuto.background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(if (fullAuto) AMBER else SURFACE)
            }
            b.pillAuto.setTextColor(if (fullAuto) Color.BLACK else PILL_MUTED)
        }
        b.pillEv.alpha = if (evActive) 1f else 0.38f
        b.pillEv.setTextColor(
            when {
                !evActive -> PILL_MUTED
                scrubberMode == ScrubberMode.EV -> AMBER
                else -> WHITE
            }
        )
        b.pillIso.setTextColor(
            when {
                scrubberMode == ScrubberMode.ISO -> AMBER
                isoManual -> WHITE
                else -> PILL_MUTED // Auto ISO (A), showing live metered ISO
            }
        )
        b.pillSs.setTextColor(
            when {
                scrubberMode == ScrubberMode.SS -> AMBER
                ssManual -> WHITE
                else -> PILL_MUTED // Auto Shutter (A), showing live metered SS
            }
        )
    }

    private fun updateScrubberReadout() {
        val cfg = cameraController.currentConfig()
        val evVal = cfg.evCompSteps * cameraController.getEvStepSize()
        val evLabel = String.format(Locale.US, "EV %+.1f", evVal)
        val isoLabel = if (cfg.manualIso == null) "ISO A · $lastLiveIso" else "ISO ${cfg.manualIso}"
        val ssDenom = shutterDenom(currentShutterNs(cfg))
        val ssManual = cfg.manualShutterNs != null || cfg.shutter180Lock
        val ssLabel = if (ssManual) "1/${ssDenom}s" else "SS A · 1/${ssDenom}s"

        b.pillEv.text = evLabel
        b.pillIso.text = isoLabel
        b.pillSs.text = ssLabel
        b.scrubberReadout.text = when (scrubberMode) {
            ScrubberMode.EV -> evLabel
            ScrubberMode.ISO -> isoLabel
            ScrubberMode.SS -> ssLabel
        }
        b.scrubberReadout.setTextColor(AMBER)
        if (scrubberMode == ScrubberMode.SS) {
            // Keep the 180-degree marker glued to the FPS the user picks.
            b.exposureScrubber.setAmber(2L * cfg.targetFps)
        }
        styleExposurePills()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinderGestures() {
        var downTime = 0L
        var downX = 0f
        var downY = 0f
        var longPressTriggered = false
        var splitDragged = false
        val lockRunnable = Runnable {
            longPressTriggered = true
            afLocked = true
            val nx = (downX / b.viewfinderSurface.width.coerceAtLeast(1)).coerceIn(0f, 1f)
            val ny = (downY / b.viewfinderSurface.height.coerceAtLeast(1)).coerceIn(0f, 1f)
            b.afLockBadge.visibility = View.VISIBLE
            showFocusReticle(downX, downY, doublePulse = true)
            cameraController.setAeAfLocked(true, nx, ny)
            b.viewfinderSurface.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }

        b.viewfinderSurface.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Dismiss open popovers on viewfinder tap
                    b.formatPopover.visibility = View.GONE
                    b.overflowDrawer.visibility = View.GONE
                    longPressTriggered = false
                    splitDragged = false
                    downTime = SystemClock.elapsedRealtime()
                    downX = ev.x
                    downY = ev.y
                    if (!splitWipeOn && !(::presetAdapter.isInitialized && presetAdapter.isDeleteMode)) {
                        v.postDelayed(lockRunnable, 500L)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (splitWipeOn) {
                        splitDragged = true
                        splitX = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0.04f, 0.96f)
                        renderer.setCompareSplitX(splitX)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(lockRunnable)
                    if (!longPressTriggered && ev.actionMasked == MotionEvent.ACTION_UP &&
                        SystemClock.elapsedRealtime() - downTime < 500L
                    ) {
                        val now = SystemClock.elapsedRealtime()
                        when {
                            ::presetAdapter.isInitialized && presetAdapter.isDeleteMode -> {
                                exitDeleteMode()
                                lastTapUpMs = 0L
                            }
                            splitWipeOn && !splitDragged -> {
                                // Tap while in split-wipe mode: exit it.
                                splitWipeOn = false
                                renderer.setCompareSplitX(-1f)
                                lastTapUpMs = 0L
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            !splitWipeOn && now - lastTapUpMs < 300L -> {
                                // Double-tap: enter split-wipe with the handle under the finger.
                                splitWipeOn = true
                                splitX = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0.04f, 0.96f)
                                renderer.setCompareSplitX(splitX)
                                lastTapUpMs = 0L
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            !splitWipeOn -> {
                                lastTapUpMs = now
                                val nx = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val ny = (ev.y / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                if (afLocked) {
                                    afLocked = false
                                    b.afLockBadge.visibility = View.GONE
                                    showFocusReticle(ev.x, ev.y, doublePulse = false)
                                    cameraController.triggerFocusAndMeter(nx, ny)
                                } else {
                                    showFocusReticle(ev.x, ev.y, doublePulse = false)
                                    cameraController.triggerFocusAndMeter(nx, ny)
                                }
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                    }
                    true
                }
                else -> true
            }
        }

        b.viewfinderSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (viewfinderAttached) return
                viewfinderAttached = true
                val frame = holder.surfaceFrame
                renderer.attachViewfinder(holder.surface, frame.width(), frame.height())
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                renderer.updateViewfinderSize(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                viewfinderAttached = false
                if (isRecording) stopRecording()
                cameraController.stop()
                renderer.detachViewfinder()
            }
        })
    }

    private fun exitDeleteMode() {
        if (::presetAdapter.isInitialized && presetAdapter.isDeleteMode) {
            presetAdapter.isDeleteMode = false
        }
    }

    private fun setupBottomDeck() {
        presetAdapter = PresetAdapter(
            onTapInactive = { preset ->
                haptic(b.presetRecycler)
                activePreset = preset
                undoStack.clear()
                redoStack.clear()
                uploadCurrentLut()
                renderer.setParams(activePreset)
                updateFormatPill()
                presetAdapter.submit(presets, activePreset.id)
            },
            onTapActive = {
                haptic(b.presetRecycler)
                setDockState(DockState.PRESET_EDITOR)
            },
            onTapAdd = {
                haptic(b.presetRecycler)
                createNewPresetAndEdit()
            },
            isBuiltIn = { templateStore.isBuiltInId(it) },
            onEnterDeleteMode = { presetAdapter.isDeleteMode = true },
            onExitDeleteMode = { exitDeleteMode() },
            onBlockedBuiltInLongPress = {
                Toast.makeText(this, "Built-in film stocks cannot be deleted", Toast.LENGTH_SHORT).show()
            },
            onRequestDeletePreset = { showDeletePresetConfirmDialog(it) }
        )
        b.presetRecycler.setHasFixedSize(true)
        b.presetRecycler.itemAnimator = null
        b.presetRecycler.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        b.presetRecycler.adapter = presetAdapter
        presetAdapter.submit(presets, activePreset.id)

        styleShutterButton(recording = false)
        b.shutterButton.setOnClickListener { view ->
            haptic(view)
            if (isRecording) stopRecording() else startRecording()
        }

        b.btnDockEdit.setOnClickListener {
            haptic(it)
            setDockState(DockState.PRESET_EDITOR)
        }

        b.btnFlipCamera.setOnClickListener { view ->
            if (isRecording) return@setOnClickListener
            exitDeleteMode()
            haptic(view)
            view.animate().rotationBy(180f).setDuration(240L).start()
            afLocked = false
            b.afLockBadge.visibility = View.GONE
            b.focusReticle.dismiss()
            cameraController.toggleCameraFacing()
        }

        b.btnEditorDone.setOnClickListener {
            haptic(it)
            clearKeyboard()
            persistActivePreset()
            setDockState(DockState.CAMERA)
        }

        b.editorPresetName.setOnEditorActionListener { tv, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                val nextName = tv.text.toString().trim().ifBlank { activePreset.name }
                updateActivePreset(pushUndo = true) { it.copy(name = nextName) }
                clearKeyboard()
                true
            } else false
        }

        b.btnEditorDuplicate.setOnClickListener { view ->
            haptic(view)
            duplicateActivePreset()
        }

        b.btnUndo.setOnClickListener {
            haptic(it)
            if (undoStack.isNotEmpty()) {
                redoStack.addLast(activePreset)
                activePreset = undoStack.removeLast()
                syncAfterPresetChange()
            }
        }
        b.btnRedo.setOnClickListener {
            haptic(it)
            if (redoStack.isNotEmpty()) {
                undoStack.addLast(activePreset)
                activePreset = redoStack.removeLast()
                syncAfterPresetChange()
            }
        }

        b.btnResetTab.setOnClickListener {
            haptic(it)
            resetCurrentTab()
        }
        b.btnResetTab.setOnLongClickListener {
            haptic(it)
            updateActivePreset(pushUndo = true) {
                CinemaLookParams(id = it.id, name = it.name, iconKey = it.iconKey, accentHex = it.accentHex)
            }
            syncAfterPresetChange()
            Toast.makeText(this, "Reset all parameters", Toast.LENGTH_SHORT).show()
            true
        }

        buildEditorTabBar()
    }

    private fun buildEditorTabBar() {
        b.editorTabBar.removeAllViews()
        EditorTab.entries.forEach { tab ->
            val tv = TextView(this).apply {
                text = tab.label
                textSize = 12f
                minHeight = dp(44)
                gravity = Gravity.CENTER
                isAllCaps = false
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setTextColor(if (tab == activeTab) AMBER else SECONDARY)
                setTypeface(typeface, if (tab == activeTab) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setOnClickListener {
                    haptic(it)
                    activeTab = tab
                    buildEditorTabBar()
                    renderTabContent()
                }
            }
            b.editorTabBar.addView(tv)
        }
    }

    private fun renderTabContent() {
        b.editorContent.removeAllViews()
        val p = activePreset
        when (activeTab) {
            EditorTab.LUT -> {
                addLutSelectorStrip()
                addParamRow("Intensity", p.intensity, 0f, 1f, 1f) { v ->
                    updateActivePreset(false) { it.copy(intensity = v) }
                }
                b.editorContent.addView(TextView(this).apply {
                    text = getString(R.string.lut_tab_description)
                    setTextColor(SECONDARY)
                    textSize = 11.5f
                    maxLines = 2
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(dp(4), 0, dp(4), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                })
            }
            EditorTab.LIGHT -> {
                addParamRow("Exposure EV", p.exposureEv, -3f, 3f, 0f) { v -> updateActivePreset(false) { it.copy(exposureEv = v) } }
                addParamRow("Warmth", p.warmth, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(warmth = v) } }
                addParamRow("Tint", p.tint, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(tint = v) } }
                addParamRow("Brightness", p.brightness, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(brightness = v) } }
                addParamRow("Contrast", p.contrast, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(contrast = v) } }
                addParamRow("Whites", p.whites, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(whites = v) } }
                addParamRow("Blacks", p.blacks, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(blacks = v) } }
                addParamRow("Shadows", p.shadows, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(shadows = v) } }
                addParamRow("Highlights", p.highlights, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(highlights = v) } }
                addParamRow("Dehaze", p.dehaze, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(dehaze = v) } }
                addParamRow("Clarity", p.clarity, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(clarity = v) } }
                addParamRow("Highlight Roll-Off", p.highlightRolloff, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(highlightRolloff = v) } }
            }
            EditorTab.CURVE -> {
                addSegmentedRow(
                    labels = CurveChannel.entries.map { it.label },
                    selectedIndex = activeCurveChannel.ordinal
                ) { idx ->
                    activeCurveChannel = CurveChannel.entries[idx]
                    renderTabContent()
                }
                val curveView = ToneCurveView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(190)
                    ).apply { bottomMargin = dp(12) }
                    setCurve(activeCurveChannel, activePreset.curveFor(activeCurveChannel))
                    onCurveChanged = { ch, pts ->
                        updateActivePreset(false) { it.withCurve(ch, pts) }
                    }
                }
                b.editorContent.addView(curveView)
            }
            EditorTab.COLOR -> {
                addParamRow("Vibrance", p.vibrance, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(vibrance = v) } }
                addParamRow("Saturation", p.saturation, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(saturation = v) } }
                addParamRow("Color Density", p.colorDensity, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(colorDensity = v) } }
                addSegmentedRow(HslBand.entries.map { it.label }, activeHslBand) { idx ->
                    activeHslBand = idx
                    renderTabContent()
                }
                val adj = p.hslBands.getOrNull(activeHslBand) ?: HslAdjustment()
                addParamRow("${HslBand.entries[activeHslBand].label} Hue", adj.hue, -1f, 1f, 0f) { v ->
                    updateActivePreset(false) { it.withHslBand(activeHslBand, (it.hslBands.getOrNull(activeHslBand) ?: HslAdjustment()).copy(hue = v)) }
                }
                addParamRow("${HslBand.entries[activeHslBand].label} Sat", adj.saturation, -1f, 1f, 0f) { v ->
                    updateActivePreset(false) { it.withHslBand(activeHslBand, (it.hslBands.getOrNull(activeHslBand) ?: HslAdjustment()).copy(saturation = v)) }
                }
                addParamRow("${HslBand.entries[activeHslBand].label} Lum", adj.luminance, -1f, 1f, 0f) { v ->
                    updateActivePreset(false) { it.withHslBand(activeHslBand, (it.hslBands.getOrNull(activeHslBand) ?: HslAdjustment()).copy(luminance = v)) }
                }
            }
            EditorTab.GRADING -> {
                addSegmentedRow(listOf("Shadows", "Midtones", "Highlights", "Global"), activeGradeWheel) { idx ->
                    activeGradeWheel = idx
                    renderTabContent()
                }
                val (hue, sat) = when (activeGradeWheel) {
                    0 -> p.shadowHue to p.shadowSat
                    1 -> p.midtoneHue to p.midtoneSat
                    2 -> p.highlightHue to p.highlightSat
                    else -> p.globalHue to p.globalSat
                }
                val wheel = ColorWheelView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(160), dp(160)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        bottomMargin = dp(12)
                    }
                    setHueSat(hue, sat)
                    onColorChanged = { h, s ->
                        updateActivePreset(false) {
                            when (activeGradeWheel) {
                                0 -> it.copy(shadowHue = h, shadowSat = s)
                                1 -> it.copy(midtoneHue = h, midtoneSat = s)
                                2 -> it.copy(highlightHue = h, highlightSat = s)
                                else -> it.copy(globalHue = h, globalSat = s)
                            }
                        }
                    }
                }
                b.editorContent.addView(wheel)
                addParamRow("Blending", p.splitBlending, 0f, 1f, 0.5f) { v -> updateActivePreset(false) { it.copy(splitBlending = v) } }
                addParamRow("Balance", p.splitBalance, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(splitBalance = v) } }
            }
            EditorTab.EFFECTS -> {
                addParamRow("Halation", p.halation, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(halation = v) } }
                addParamRow("Bloom", p.bloom, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(bloom = v) } }
                addParamRow("Grain", p.grain, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(grain = v) } }
                addParamRow("Grain Size", p.grainSize, 0f, 1f, 0.5f) { v -> updateActivePreset(false) { it.copy(grainSize = v) } }
                addParamRow("Grain Softness", p.grainSoftness, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(grainSoftness = v) } }
                addParamRow("Grain Color", p.grainColor, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(grainColor = v) } }
                addParamRow("Color Grain", p.colorGrain, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(colorGrain = v) } }
                addParamRow("Light Leak", p.lightLeak, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(lightLeak = v) } }
                addParamRow("Fade", p.fade, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(fade = v) } }
                addParamRow("Vignette", p.vignette, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(vignette = v) } }
            }
            EditorTab.DETAIL -> {
                addParamRow("Sharpen", p.sharpen, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(sharpen = v) } }
                addParamRow("Clarity", p.clarity, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(clarity = v) } }
            }
            EditorTab.OPTICS -> {
                addParamRow("Chroma Aberration", p.chromaAberration, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(chromaAberration = v) } }
                addParamRow("Lens Softness", p.lensSoftness, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(lensSoftness = v) } }
                addParamRow("Vignette", p.vignette, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(vignette = v) } }
            }
            EditorTab.CALIB -> {
                addParamRow("Red Hue", p.calibRedHue, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(calibRedHue = v) } }
                addParamRow("Red Sat", p.calibRedSat, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(calibRedSat = v) } }
                addParamRow("Green Hue", p.calibGreenHue, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(calibGreenHue = v) } }
                addParamRow("Green Sat", p.calibGreenSat, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(calibGreenSat = v) } }
                addParamRow("Blue Hue", p.calibBlueHue, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(calibBlueHue = v) } }
                addParamRow("Blue Sat", p.calibBlueSat, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(calibBlueSat = v) } }
            }
            EditorTab.MOTION -> {
                addSegmentedRow(ReelCadence.entries.map { it.label }, p.reelCadence.ordinal) { idx ->
                    updateActivePreset(true) { it.copy(reelCadence = ReelCadence.entries[idx]) }
                    renderTabContent()
                }
                addParamRow("Frame Jitter", p.frameOffsetJitter, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(frameOffsetJitter = v) } }
                addParamRow("Frame-Line Slip", p.frameLineSlip, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(frameLineSlip = v) } }
                addParamRow("Gate Weave", p.gateWeave, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(gateWeave = v) } }
                addParamRow("Imperfection Shake", p.imperfectionShake, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(imperfectionShake = v) } }
                addParamRow("Rolling Shake", p.rollingShake, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(rollingShake = v) } }
                addParamRow("Light Flicker", p.flicker, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(flicker = v) } }
                addSegmentedRow(AspectGate.entries.map { it.label }, p.aspectGate.ordinal) { idx ->
                    updateActivePreset(true) { it.copy(aspectGate = AspectGate.entries[idx]) }
                    renderTabContent()
                }
                addSuper8LightLeaksCard(p)
            }
        }
    }

    private fun addSuper8LightLeaksCard(p: CinemaLookParams) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(16)
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(36)
        }
        val title = TextView(this).apply {
            text = "Super 8mm Light Leaks"
            textSize = 13f
            setTextColor(WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val pct = (p.lightLeakIntensity * 100f).roundToInt()
        val statusPill = TextView(this).apply {
            text = if (pct > 0) "$pct%" else "OFF"
            textSize = 11f
            fontFeatureSettings = "tnum"
            setTextColor(if (pct > 0) AMBER else SECONDARY)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setBackgroundResource(R.drawable.bg_pill_control)
        }
        val chevron = TextView(this).apply {
            text = if (lightLeaksExpanded) "▾" else "▸"
            textSize = 14f
            setTextColor(SECONDARY)
            setPadding(dp(8), 0, dp(2), 0)
        }
        header.addView(title)
        header.addView(statusPill)
        header.addView(chevron)
        header.setOnClickListener {
            haptic(it)
            lightLeaksExpanded = !lightLeaksExpanded
            renderTabContent()
        }
        card.addView(header)

        if (lightLeaksExpanded) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            addParamRowInto(container, "Intensity", p.lightLeakIntensity, 0f, 1f, 0f) { v ->
                updateActivePreset(false) { it.copy(lightLeakIntensity = v) }
                val np = (v * 100f).roundToInt()
                statusPill.text = if (np > 0) "$np%" else "OFF"
                statusPill.setTextColor(if (np > 0) AMBER else SECONDARY)
            }
            addParamRowInto(container, "Frequency", p.lightLeakFrequency, 0f, 1f, 0.35f) { v ->
                updateActivePreset(false) { it.copy(lightLeakFrequency = v) }
            }
            addParamRowInto(container, "Speed", p.lightLeakSpeed, 0f, 1f, 0.4f) { v ->
                updateActivePreset(false) { it.copy(lightLeakSpeed = v) }
            }
            addSegmentedRowInto(container, LightLeakEdge.entries.map { it.label }, p.lightLeakEdge.ordinal) { idx ->
                updateActivePreset(true) { it.copy(lightLeakEdge = LightLeakEdge.entries[idx]) }
                renderTabContent()
            }
            addSegmentedRowInto(container, LightLeakTone.entries.map { it.label }, p.lightLeakTone.ordinal) { idx ->
                updateActivePreset(true) { it.copy(lightLeakTone = LightLeakTone.entries[idx]) }
                renderTabContent()
            }
            card.addView(container)
        }
        b.editorContent.addView(card)
    }

    private fun addSegmentedRowInto(target: LinearLayout, labels: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        labels.forEachIndexed { idx, label ->
            val active = idx == selectedIndex
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setTextColor(if (active) 0xFF000000.toInt() else WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(if (active) AMBER else 0xFF2C2C2E.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < labels.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    haptic(it)
                    onSelect(idx)
                }
            }
            row.addView(chip)
        }
        target.addView(row)
    }

    private fun addParamRowInto(
        target: LinearLayout,
        label: String,
        initial: Float,
        min: Float,
        max: Float,
        neutral: Float,
        onChange: (Float) -> Unit
    ) {
        val row = ItemParamRowBinding.inflate(layoutInflater, target, false)
        row.paramLabel.text = label
        row.paramSlider.valueFrom = min
        row.paramSlider.valueTo = max
        row.paramSlider.value = initial.coerceIn(min, max)
        row.paramValue.setText(formatValue(initial))

        var suppressTextWatcher = false
        row.paramSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                suppressTextWatcher = true
                row.paramValue.setText(formatValue(value))
                suppressTextWatcher = false
                onChange(value)
            }
        }
        row.paramSlider.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {
                pushUndoSnapshot()
            }
            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) = Unit
        })
        row.paramLabel.setOnClickListener {
            haptic(it)
            pushUndoSnapshot()
            row.paramSlider.value = neutral
            row.paramValue.setText(formatValue(neutral))
            onChange(neutral)
        }
        val commitPill = {
            if (!suppressTextWatcher) {
                val parsed = row.paramValue.text.toString().toFloatOrNull()
                if (parsed != null && parsed.isFinite()) {
                    val clamped = parsed.coerceIn(min, max)
                    pushUndoSnapshot()
                    row.paramSlider.value = clamped
                    row.paramValue.setText(formatValue(clamped))
                    onChange(clamped)
                } else {
                    row.paramValue.setText(formatValue(row.paramSlider.value))
                }
                row.paramValue.clearFocus()
            }
        }
        row.paramValue.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                haptic(row.paramValue)
                commitPill()
                clearKeyboard()
                true
            } else false
        }
        row.paramValue.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitPill()
        }
        target.addView(row.root)
    }

    private fun addLutSelectorStrip() {
        val scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val allIds = BuiltInFilmLuts.catalog.map { it.id to it.title } +
            customLuts.values.map { it.id to it.title }

        allIds.forEach { (id, title) ->
            val selected = activePreset.lutId == id
            val chip = TextView(this).apply {
                text = title
                textSize = 12f
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setTextColor(if (selected) AMBER else WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(0xFF2C2C2E.toInt())
                    setStroke(dp(1), if (selected) AMBER else 0x26FFFFFF)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    haptic(it)
                    updateActivePreset(true) { p -> p.copy(lutId = id) }
                    uploadCurrentLut()
                    renderTabContent()
                }
            }
            row.addView(chip)
        }
        scroll.addView(row)
        b.editorContent.addView(scroll)
    }

    private fun addSegmentedRow(labels: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        labels.forEachIndexed { idx, label ->
            val active = idx == selectedIndex
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setTextColor(if (active) 0xFF000000.toInt() else WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(if (active) AMBER else 0xFF2C2C2E.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < labels.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    haptic(it)
                    onSelect(idx)
                }
            }
            row.addView(chip)
        }
        b.editorContent.addView(row)
    }

    private fun addParamRow(
        label: String,
        initial: Float,
        min: Float,
        max: Float,
        neutral: Float,
        onChange: (Float) -> Unit
    ) {
        val row = ItemParamRowBinding.inflate(layoutInflater, b.editorContent, false)
        row.paramLabel.text = label
        row.paramSlider.valueFrom = min
        row.paramSlider.valueTo = max
        row.paramSlider.value = initial.coerceIn(min, max)
        row.paramValue.setText(formatValue(initial))

        var suppressTextWatcher = false
        row.paramSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                suppressTextWatcher = true
                row.paramValue.setText(formatValue(value))
                suppressTextWatcher = false
                onChange(value)
            }
        }
        row.paramSlider.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {
                pushUndoSnapshot()
            }
            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) = Unit
        })

        // Tap label to reset to neutral default with CLOCK_TICK haptic
        row.paramLabel.setOnClickListener {
            haptic(it)
            pushUndoSnapshot()
            row.paramSlider.value = neutral
            row.paramValue.setText(formatValue(neutral))
            onChange(neutral)
        }

        val commitPill = {
            if (!suppressTextWatcher) {
                val parsed = row.paramValue.text.toString().toFloatOrNull()
                if (parsed != null && parsed.isFinite()) {
                    val clamped = parsed.coerceIn(min, max)
                    pushUndoSnapshot()
                    row.paramSlider.value = clamped
                    row.paramValue.setText(formatValue(clamped))
                    onChange(clamped)
                } else {
                    row.paramValue.setText(formatValue(row.paramSlider.value))
                }
                row.paramValue.clearFocus()
            }
        }
        row.paramValue.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                haptic(row.paramValue)
                commitPill()
                clearKeyboard()
                true
            } else false
        }
        row.paramValue.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitPill()
        }

        b.editorContent.addView(row.root)
    }

    private fun resetCurrentTab() {
        updateActivePreset(pushUndo = true) { p ->
            when (activeTab) {
                EditorTab.LUT -> p.copy(intensity = 1f)
                EditorTab.LIGHT -> p.copy(
                    exposureEv = 0f, warmth = 0f, tint = 0f, brightness = 0f, contrast = 0f,
                    whites = 0f, blacks = 0f, shadows = 0f, highlights = 0f, dehaze = 0f, clarity = 0f,
                    highlightRolloff = 0f
                )
                EditorTab.CURVE -> p.copy(
                    lumaCurve = CinemaLookParams.DEFAULT_CURVE,
                    redCurve = CinemaLookParams.DEFAULT_CURVE,
                    greenCurve = CinemaLookParams.DEFAULT_CURVE,
                    blueCurve = CinemaLookParams.DEFAULT_CURVE
                )
                EditorTab.COLOR -> p.copy(vibrance = 0f, saturation = 0f, colorDensity = 0f, hslBands = CinemaLookParams.DEFAULT_HSL_BANDS)
                EditorTab.GRADING -> p.copy(
                    shadowHue = 0f, shadowSat = 0f, midtoneHue = 0f, midtoneSat = 0f,
                    highlightHue = 0f, highlightSat = 0f, globalHue = 0f, globalSat = 0f,
                    splitBlending = 0.5f, splitBalance = 0f
                )
                EditorTab.EFFECTS -> p.copy(
                    halation = 0f, bloom = 0f,
                    grain = 0f, grainSize = 0.5f, grainSoftness = 0f, grainColor = 0f,
                    colorGrain = 0f, lightLeak = 0f,
                    fade = 0f, vignette = 0f
                )
                EditorTab.DETAIL -> p.copy(sharpen = 0f, clarity = 0f)
                EditorTab.OPTICS -> p.copy(chromaAberration = 0f, lensSoftness = 0f, vignette = 0f)
                EditorTab.CALIB -> p.copy(
                    calibRedHue = 0f, calibRedSat = 0f, calibGreenHue = 0f,
                    calibGreenSat = 0f, calibBlueHue = 0f, calibBlueSat = 0f
                )
                EditorTab.MOTION -> p.copy(
                    gateWeave = 0f, imperfectionShake = 0f, rollingShake = 0f,
                    flicker = 0f, aspectGate = AspectGate.FULL_16_9,
                    reelCadence = ReelCadence.NATIVE,
                    frameOffsetJitter = 0f,
                    frameLineSlip = 0f,
                    lightLeakIntensity = 0f,
                    lightLeakFrequency = 0.35f,
                    lightLeakSpeed = 0.4f,
                    lightLeakEdge = LightLeakEdge.LEFT,
                    lightLeakTone = LightLeakTone.AMBER_BURN
                )
            }
        }
        renderTabContent()
    }

    private fun setDockState(state: DockState) {
        dockState = state
        b.formatPopover.visibility = View.GONE
        b.overflowDrawer.visibility = View.GONE
        if (state == DockState.CAMERA) {
            b.editorDeck.visibility = View.GONE
            b.cameraDeck.visibility = View.VISIBLE
            b.lensCapsule.visibility = if (activeLenses.size > 1) View.VISIBLE else View.GONE
            b.btnFlipCamera.visibility = if (cameraController.hasFrontCamera()) View.VISIBLE else View.GONE
            b.scrubberStack.visibility = View.VISIBLE
            presetAdapter.submit(presets, activePreset.id)
        } else {
            exitDeleteMode()
            b.editorPresetName.setText(activePreset.name)
            b.cameraDeck.visibility = View.GONE
            b.lensCapsule.visibility = View.GONE
            b.btnFlipCamera.visibility = View.GONE
            b.scrubberStack.visibility = View.GONE
            b.editorDeck.visibility = View.VISIBLE
            renderTabContent()
        }
    }

    private fun rebuildLensCapsule() {
        b.lensCapsule.removeAllViews()
        activeLenses.forEachIndexed { idx, lens ->
            val selected = idx == activeLensIdx
            val tv = TextView(this).apply {
                text = lens.label
                textSize = 12f
                minWidth = dp(44)
                minHeight = dp(44)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setTextColor(if (selected) AMBER else WHITE)
                setTypeface(typeface, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setOnClickListener {
                    haptic(it)
                    if (isRecording) {
                        // Reopening the HAL / resizing the stream mid-encode
                        // stalls the shared SurfaceTexture and can corrupt the
                        // in-flight MediaCodec input surface.
                        Toast.makeText(this@MainActivity, "Stop recording to switch lens", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    activeLensIdx = idx
                    cameraController.selectLens(idx)
                    // Lens switch clears the AF/AE lock contract (controller
                    // drops aeAfLocked); mirror it so the badge can't strand.
                    if (afLocked) {
                        afLocked = false
                        b.afLockBadge.visibility = View.GONE
                    }
                    rebuildLensCapsule()
                }
            }
            b.lensCapsule.addView(tv)
        }
    }

    private fun startRecording() {
        exitDeleteMode()
        b.formatPopover.visibility = View.GONE
        b.overflowDrawer.visibility = View.GONE
        val rawSize = cameraController.activeSize()
        val sensorDeg = cameraController.sensorOrientationDeg()
        val isSensorRotated = sensorDeg == 90 || sensorDeg == 270
        val isLandscape = deviceOrientationDeg == 90 || deviceOrientationDeg == 270
        val encodePortrait = if (isLandscape) !isSensorRotated else isSensorRotated
        val recWidth = if (encodePortrait) minOf(rawSize.width, rawSize.height) else maxOf(rawSize.width, rawSize.height)
        val recHeight = if (encodePortrait) maxOf(rawSize.width, rawSize.height) else minOf(rawSize.width, rawSize.height)
        val fps = cameraController.currentConfig().targetFps
        val hasAudio = audioEnabled && hasPermission(Manifest.permission.RECORD_AUDIO)
        val orientSnap = deviceOrientationDeg
        val session = recorder.start(
            width = recWidth,
            height = recHeight,
            fps = fps,
            preset = activePreset,
            recordAudio = hasAudio,
            orientationHint = 0
        )
        if (session == null) {
            Toast.makeText(this, "Could not start recording", Toast.LENGTH_SHORT).show()
            return
        }
        isRecording = true
        b.btnFlipCamera.isEnabled = false
        b.btnFlipCamera.alpha = 0.35f
        b.btnStabilization.isEnabled = false
        b.btnStabilization.alpha = 0.35f
        renderer.attachEncoderSurface(session.inputSurface, session.width, session.height, orientSnap)
        styleShutterButton(recording = true)
        b.recTimer.visibility = View.VISIBLE
        val startMs = SystemClock.elapsedRealtime()
        recTimerJob = lifecycleScope.launch {
            while (isActive && isRecording) {
                val sec = ((SystemClock.elapsedRealtime() - startMs) / 1000L).toInt()
                b.recTimer.text = String.format(Locale.US, "● %02d:%02d", sec / 60, sec % 60)
                delay(250L)
            }
        }
    }

    private fun stopRecording() {
        isRecording = false
        b.btnFlipCamera.isEnabled = true
        b.btnFlipCamera.alpha = 1f
        b.btnStabilization.isEnabled = true
        b.btnStabilization.alpha = 1f
        recTimerJob?.cancel()
        recTimerJob = null
        renderer.detachEncoderSurface()
        val uri = recorder.stop()
        styleShutterButton(recording = false)
        b.recTimer.visibility = View.GONE
        if (uri != null) {
            Toast.makeText(this, "Saved to DCIM/reelLits", Toast.LENGTH_SHORT).show()
        }
    }

    private fun styleShutterButton(recording: Boolean) {
        b.shutterOuterRing.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(3), if (recording) RECORD_RED else WHITE)
        }
        val size = if (recording) dp(30) else dp(58)
        b.shutterInner.layoutParams = b.shutterInner.layoutParams.apply {
            width = size
            height = size
        }
        b.shutterInner.background = GradientDrawable().apply {
            shape = if (recording) GradientDrawable.RECTANGLE else GradientDrawable.OVAL
            if (recording) cornerRadius = dp(6).toFloat()
            setColor(if (recording) RECORD_RED else WHITE)
        }
    }

    private fun showFocusReticle(x: Float, y: Float, doublePulse: Boolean) {
        b.focusReticle.showSeekingAt(
            b.viewfinderSurface.x + x,
            b.viewfinderSurface.y + y,
            locked = doublePulse
        )
    }

    private fun showDeletePresetConfirmDialog(preset: CinemaLookParams) {
        deleteConfirmDialog?.dismiss()
        val dialog = android.app.Dialog(this)
        deleteConfirmDialog = dialog
        dialog.setOnDismissListener { if (deleteConfirmDialog === dialog) deleteConfirmDialog = null }
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#1C1C1E"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                dp(290),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val textPadH = dp(20)
        val titleView = TextView(this).apply {
            text = "Delete \"${preset.name}\"?"
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(WHITE)
            gravity = Gravity.CENTER
            setPadding(textPadH, dp(20), textPadH, dp(8))
        }
        val bodyView = TextView(this).apply {
            text = "This preset will be deleted forever. This action cannot be undone."
            textSize = 13f
            setTextColor(SECONDARY)
            gravity = Gravity.CENTER
            setPadding(textPadH, 0, textPadH, dp(18))
        }
        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#1FFFFFFF"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            )
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val btnCancel = TextView(this).apply {
            text = "Cancel"
            textSize = 14f
            setTextColor(SECONDARY)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { dialog.dismiss() }
        }
        val vDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#1FFFFFFF"))
            layoutParams = LinearLayout.LayoutParams(
                dp(1),
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        val btnDelete = TextView(this).apply {
            text = "Delete Forever"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(RECORD_RED)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                performPermanentPresetDelete(preset)
                dialog.dismiss()
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(vDivider)
        btnRow.addView(btnDelete)
        card.addView(titleView)
        card.addView(bodyView)
        card.addView(divider)
        card.addView(btnRow)
        dialog.setContentView(card)
        dialog.show()
    }

    private fun performPermanentPresetDelete(preset: CinemaLookParams) {
        val deletedIndex = presets.indexOfFirst { it.id == preset.id }
        if (!templateStore.deletePreset(preset.id)) {
            Toast.makeText(this, "Built-in film stocks cannot be deleted", Toast.LENGTH_SHORT).show()
            return
        }
        presets.clear()
        presets.addAll(templateStore.loadAll())
        if (presets.isEmpty()) {
            exitDeleteMode()
            return
        }
        if (activePreset.id == preset.id) {
            val fallbackIndex = (deletedIndex - 1).coerceAtLeast(0).coerceAtMost(presets.lastIndex)
            activePreset = presets[fallbackIndex]
            undoStack.clear()
            redoStack.clear()
            uploadCurrentLut()
            renderer.setParams(activePreset)
            updateFormatPill()
        }
        presetAdapter.submit(presets, activePreset.id)
        if (!presetAdapter.hasDeletablePresets()) {
            exitDeleteMode()
        }
        Toast.makeText(this, "Deleted ${preset.name}", Toast.LENGTH_SHORT).show()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    ::presetAdapter.isInitialized && presetAdapter.isDeleteMode -> {
                        exitDeleteMode()
                    }
                    b.formatPopover.visibility == View.VISIBLE || b.overflowDrawer.visibility == View.VISIBLE -> {
                        b.formatPopover.visibility = View.GONE
                        b.overflowDrawer.visibility = View.GONE
                    }
                    dockState == DockState.PRESET_EDITOR -> {
                        clearKeyboard()
                        persistActivePreset()
                        setDockState(DockState.CAMERA)
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun pushUndoSnapshot() {
        // Deduplicate: touching a slider/label without actually changing the
        // look must not eat one of the 30 undo slots nor wipe the redo stack.
        if (undoStack.lastOrNull() == activePreset) return
        if (undoStack.size >= 30) undoStack.removeFirst()
        undoStack.addLast(activePreset)
        redoStack.clear()
    }

    private fun updateActivePreset(pushUndo: Boolean, transform: (CinemaLookParams) -> CinemaLookParams) {
        if (pushUndo) pushUndoSnapshot()
        activePreset = transform(activePreset)
        renderer.setParams(activePreset)
        updateFormatPill()
    }

    private fun syncAfterPresetChange() {
        uploadCurrentLut()
        renderer.setParams(activePreset)
        updateFormatPill()
        b.editorPresetName.setText(activePreset.name)
        renderTabContent()
    }

    private fun createNewPresetAndEdit() {
        val newId = "custom_${java.util.UUID.randomUUID().toString().take(8)}"
        val created = CinemaLookParams(
            id = newId,
            name = "New Look ${presets.size + 1}",
            iconKey = "cinema",
            accentHex = "#FF9F0A"
        )
        presets.add(created)
        templateStore.saveAll(presets)
        activePreset = created
        undoStack.clear()
        redoStack.clear()
        uploadCurrentLut()
        renderer.setParams(activePreset)
        updateFormatPill()
        presetAdapter.submit(presets, activePreset.id)
        b.presetRecycler.scrollToPosition(presets.size)
        b.overflowDrawer.visibility = View.GONE
        setDockState(DockState.PRESET_EDITOR)
    }

    private fun duplicateActivePreset() {
        exitDeleteMode()
        val sourceName = if (dockState == DockState.PRESET_EDITOR) {
            b.editorPresetName.text?.toString()?.trim().orEmpty().ifBlank { activePreset.name }
        } else {
            activePreset.name
        }
        val existingIds = presets.map { it.id }.toSet()
        var dupId = "custom_${java.util.UUID.randomUUID().toString().take(8)}"
        while (dupId in existingIds) {
            dupId = "custom_${java.util.UUID.randomUUID().toString().take(8)}"
        }
        val dupName = TemplateStore.nextDuplicateName(sourceName, presets.map { it.name })
        val cloned = activePreset.deepCopy(id = dupId, name = dupName)
        presets.add(cloned)
        templateStore.saveAll(presets)
        activePreset = cloned
        undoStack.clear()
        redoStack.clear()
        uploadCurrentLut()
        renderer.setParams(activePreset)
        updateFormatPill()
        presetAdapter.submit(presets, activePreset.id)
        b.presetRecycler.scrollToPosition(presets.lastIndex.coerceAtLeast(0))
        b.overflowDrawer.visibility = View.GONE
        setDockState(DockState.PRESET_EDITOR)
        Toast.makeText(this, "Duplicated to ${cloned.name}", Toast.LENGTH_SHORT).show()
    }

    private fun persistActivePreset() {
        if (dockState == DockState.PRESET_EDITOR) {
            val typed = b.editorPresetName.text?.toString()?.trim().orEmpty()
            if (typed.isNotBlank() && typed != activePreset.name) {
                activePreset = activePreset.copy(name = typed)
            }
        }
        val idx = presets.indexOfFirst { it.id == activePreset.id }
        if (idx >= 0) presets[idx] = activePreset else presets.add(activePreset)
        templateStore.saveAll(presets)
    }

    private fun uploadCurrentLut() {
        val lut = customLuts[activePreset.lutId] ?: BuiltInFilmLuts.getOrCreate(activePreset.lutId)
        renderer.uploadLut(lut)
    }

    private fun launchLutPicker(view: View) {
        haptic(view)
        lutPickerLauncher.launch(arrayOf("*/*"))
    }

    private fun checkForUpdates(manual: Boolean = false) {
        if (manual) {
            b.settingsUpdateStatus.text = "Checking for updates…"
            b.settingsUpdateStatus.setTextColor(SECONDARY)
        }
        lifecycleScope.launch {
            val info = GitHubUpdater.checkForUpdate()
            if (info != null) {
                pendingUpdate = info
                b.btnUpdateBadge.visibility = View.VISIBLE
                b.btnUpdateBadge.text = "↑${info.remoteVersionCode}"
                b.btnSettingsInstallUpdate.visibility = View.VISIBLE
                b.btnSettingsInstallUpdate.text = "Install #${info.remoteVersionCode}"
                b.settingsUpdateStatus.text = "Update available: build #${info.remoteVersionCode} (${info.remoteSha})"
                b.settingsUpdateStatus.setTextColor(AMBER)
            } else if (manual) {
                b.btnSettingsInstallUpdate.visibility = View.GONE
                b.settingsUpdateStatus.text = "Up to date — ${BuildConfig.VERSION_NAME}"
                b.settingsUpdateStatus.setTextColor(WHITE)
            }
        }
    }

    private fun ensurePermissionsAndStart() {
        val missing = buildList {
            if (!hasPermission(Manifest.permission.CAMERA)) add(Manifest.permission.CAMERA)
            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun attachPipelineIfReady() {
        if (!hasPermission(Manifest.permission.CAMERA)) return
        if (b.viewfinderSurface.holder.surface.isValid) {
            viewfinderAttached = true
            val f = b.viewfinderSurface.holder.surfaceFrame
            renderer.detachViewfinder()
            renderer.attachViewfinder(b.viewfinderSurface.holder.surface, f.width(), f.height())
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun clearKeyboard() {
        currentFocus?.let { v ->
            v.clearFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(v.windowToken, 0)
        }
    }

    private fun haptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun formatValue(v: Float): String = String.format(Locale.US, "%.2f", v)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val AMBER = 0xFFFF9F0A.toInt()
        private const val RECORD_RED = 0xFFFF3B30.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val SECONDARY = 0xFFA1A1A6.toInt()
        private const val SURFACE = 0xFF1C1C1E.toInt()
        private const val PILL_MUTED = 0xFF8E8E93.toInt()
        private const val DOUBLE_TAP_SLOP_MS = 340L

        // Absolute shutter denominators (1/N s); the 180-degree stop is
        // re-highlighted dynamically per FPS and the table is filtered by
        // SENSOR_INFO_EXPOSURE_TIME_RANGE at configuration time.
        private val SHUTTER_DENOMS = listOf(24L, 30L, 48L, 50L, 60L, 100L, 120L, 250L, 500L, 1000L, 2000L)

        private val ISO_STOPS = listOf(
            50, 64, 80, 100, 125, 160, 200, 250, 320, 400,
            500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 6400
        )
    }
}
