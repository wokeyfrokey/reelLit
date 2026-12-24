package com.reellits.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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
import com.reellits.app.databinding.ActivityMainBinding
import com.reellits.app.databinding.ItemParamRowBinding
import com.reellits.app.gl.CinemaRenderer
import com.reellits.app.lut.BuiltInFilmLuts
import com.reellits.app.lut.CubeLutParser
import com.reellits.app.templates.PresetAdapter
import com.reellits.app.templates.TemplateStore
import com.reellits.app.ui.views.ColorWheelView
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

    private val undoStack = ArrayDeque<CinemaLookParams>()
    private val redoStack = ArrayDeque<CinemaLookParams>()

    private var isRecording = false
    private var recTimerJob: Job? = null
    private var zebraEnabled = false
    private var pendingUpdate: GitHubUpdater.UpdateInfo? = null
    private var activeLenses: List<CinemaCameraController.PhysicalLens> = emptyList()
    private var activeLensIdx = 0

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

    override fun onCreate(savedInstanceState: Bundle?) {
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
                left = topBars.left + dp(10),
                right = topBars.right + dp(10)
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
                        cameraController.start(st, cameraController.currentConfig())
                        uploadCurrentLut()
                        renderer.setParams(activePreset)
                    }
                }
            },
            onHistogramSample = { l, r, g, bl ->
                b.liveHistogram.updateBins(l, r, g, bl)
            }
        )

        cameraController = CinemaCameraController(this, object : CinemaCameraController.Listener {
            override fun onLensesReady(lenses: List<CinemaCameraController.PhysicalLens>, activeIndex: Int) {
                runOnUiThread {
                    activeLenses = lenses
                    activeLensIdx = activeIndex
                    rebuildLensCapsule()
                }
            }

            override fun onTelemetry(iso: Int, shutterNs: Long, actualFps: Int) {
                runOnUiThread {
                    val denom = (1_000_000_000.0 / shutterNs.coerceAtLeast(1L)).roundToInt().coerceAtLeast(1)
                    b.telemetryReadout.text = "ISO $iso · 1/${denom}s"
                    b.pillFps.text = "$actualFps FPS"
                }
            }

            override fun onError(message: String) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
        })

        setupTopBar()
        setupViewfinderGestures()
        setupBottomDeck()
        setupBackNavigation()
        checkForUpdates()
        ensurePermissionsAndStart()
    }

    private fun setupTopBar() {
        b.pillFps.setOnClickListener { view ->
            haptic(view)
            val lens = activeLenses.getOrNull(activeLensIdx)
            val choices = lens?.supportedFps ?: listOf(24, 30, 60)
            val cur = cameraController.currentConfig().targetFps
            val next = choices[(choices.indexOf(cur) + 1) % choices.size]
            cameraController.updateConfig { it.copy(targetFps = next) }
            b.pillFps.text = "$next FPS"
        }

        b.pillRes.setOnClickListener { view ->
            haptic(view)
            val next4k = !cameraController.currentConfig().use4k
            cameraController.updateConfig { it.copy(use4k = next4k) }
            b.pillRes.text = if (next4k) "4K" else "1080P"
        }

        updateAspectPill()
        b.pillAspect.setOnClickListener { view ->
            haptic(view)
            val gates = AspectGate.entries
            val next = gates[(activePreset.aspectGate.ordinal + 1) % gates.size]
            updateActivePreset(pushUndo = true) { it.copy(aspectGate = next) }
            persistActivePreset()
            updateAspectPill()
            if (dockState == DockState.PRESET_EDITOR && activeTab == EditorTab.MOTION) {
                renderTabContent()
            }
        }

        b.pillShutterLock.setOnClickListener { view ->
            haptic(view)
            val next = !cameraController.currentConfig().shutter180Lock
            cameraController.updateConfig { it.copy(shutter180Lock = next, manualShutterNs = null, manualIso = null) }
            b.pillShutterLock.text = if (next) getString(R.string.badge_180) else getString(R.string.badge_auto)
            b.pillShutterLock.setTextColor(if (next) AMBER else WHITE)
        }

        val toggleZebra = { view: View ->
            haptic(view)
            zebraEnabled = !zebraEnabled
            renderer.setShowZebra(zebraEnabled)
            b.pillZebra.setTextColor(if (zebraEnabled) AMBER else WHITE)
        }
        b.pillZebra.setOnClickListener(toggleZebra)
        b.liveHistogram.onClippingTriangleTapped = { toggleZebra(b.liveHistogram) }

        b.btnTopLut.setOnClickListener { launchLutPicker(it) }
        b.btnDockLut.setOnClickListener { launchLutPicker(it) }

        b.btnUpdateBadge.setOnClickListener { view ->
            haptic(view)
            val info = pendingUpdate
            if (info == null) {
                Toast.makeText(this, "Up to date (${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Downloading build ${info.remoteVersionCode}...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    GitHubUpdater.downloadAndInstall(this@MainActivity, info)
                        .onFailure { Toast.makeText(this@MainActivity, "Update failed: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinderGestures() {
        var downTime = 0L
        var holdTriggered = false
        val holdRunnable = Runnable {
            holdTriggered = true
            renderer.setBeforeAfter(true)
            b.originalBadge.visibility = View.VISIBLE
            b.viewfinderSurface.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }

        b.viewfinderSurface.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdTriggered = false
                    downTime = SystemClock.elapsedRealtime()
                    v.postDelayed(holdRunnable, 280L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(holdRunnable)
                    if (holdTriggered) {
                        renderer.setBeforeAfter(false)
                        b.originalBadge.visibility = View.GONE
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP &&
                        SystemClock.elapsedRealtime() - downTime < 280L
                    ) {
                        val nx = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val ny = (ev.y / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        showFocusReticle(ev.x, ev.y)
                        cameraController.triggerFocusAndMeter(nx, ny)
                    }
                    true
                }
                else -> true
            }
        }

        b.viewfinderSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val frame = holder.surfaceFrame
                renderer.attachViewfinder(holder.surface, frame.width(), frame.height())
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                renderer.updateViewfinderSize(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (isRecording) stopRecording()
                cameraController.stop()
                renderer.detachViewfinder()
            }
        })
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
                updateAspectPill()
                presetAdapter.submit(presets, activePreset.id)
            },
            onTapActive = {
                haptic(b.presetRecycler)
                setDockState(DockState.PRESET_EDITOR)
            }
        )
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
            renderTabContent()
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
                addParamRow("Fade", p.fade, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(fade = v) } }
                addParamRow("Vignette", p.vignette, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(vignette = v) } }
            }
            EditorTab.DETAIL -> {
                addParamRow("Sharpen", p.sharpen, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(sharpen = v) } }
                addParamRow("Clarity", p.clarity, -1f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(clarity = v) } }
            }
            EditorTab.OPTICS -> {
                addParamRow("Chroma Aberration", p.chromaAberration, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(chromaAberration = v) } }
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
                addParamRow("Gate Weave", p.gateWeave, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(gateWeave = v) } }
                addParamRow("Imperfection Shake", p.imperfectionShake, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(imperfectionShake = v) } }
                addParamRow("Rolling Shake", p.rollingShake, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(rollingShake = v) } }
                addParamRow("Light Flicker", p.flicker, 0f, 1f, 0f) { v -> updateActivePreset(false) { it.copy(flicker = v) } }
                addSegmentedRow(AspectGate.entries.map { it.label }, p.aspectGate.ordinal) { idx ->
                    updateActivePreset(true) { it.copy(aspectGate = AspectGate.entries[idx]) }
                    renderTabContent()
                }
            }
        }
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
                minHeight = dp(34)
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
                if (parsed != null) {
                    val clamped = parsed.coerceIn(min, max)
                    pushUndoSnapshot()
                    row.paramSlider.value = clamped
                    row.paramValue.setText(formatValue(clamped))
                    onChange(clamped)
                } else {
                    row.paramValue.setText(formatValue(row.paramSlider.value))
                }
            }
        }
        row.paramValue.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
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
                    whites = 0f, blacks = 0f, shadows = 0f, highlights = 0f, dehaze = 0f, clarity = 0f
                )
                EditorTab.CURVE -> p.copy(
                    lumaCurve = CinemaLookParams.DEFAULT_CURVE,
                    redCurve = CinemaLookParams.DEFAULT_CURVE,
                    greenCurve = CinemaLookParams.DEFAULT_CURVE,
                    blueCurve = CinemaLookParams.DEFAULT_CURVE
                )
                EditorTab.COLOR -> p.copy(vibrance = 0f, saturation = 0f, hslBands = CinemaLookParams.DEFAULT_HSL_BANDS)
                EditorTab.GRADING -> p.copy(
                    shadowHue = 0f, shadowSat = 0f, midtoneHue = 0f, midtoneSat = 0f,
                    highlightHue = 0f, highlightSat = 0f, globalHue = 0f, globalSat = 0f,
                    splitBlending = 0.5f, splitBalance = 0f
                )
                EditorTab.EFFECTS -> p.copy(
                    halation = 0f, bloom = 0f, highlightRolloff = 0f,
                    grain = 0f, grainSize = 0.5f, colorGrain = 0f, lightLeak = 0f,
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
                    flicker = 0f, aspectGate = AspectGate.FULL_16_9
                )
            }
        }
        renderTabContent()
    }

    private fun setDockState(state: DockState) {
        dockState = state
        if (state == DockState.CAMERA) {
            b.editorDeck.visibility = View.GONE
            b.cameraDeck.visibility = View.VISIBLE
            b.lensCapsule.visibility = View.VISIBLE
            presetAdapter.submit(presets, activePreset.id)
        } else {
            b.editorPresetName.setText(activePreset.name)
            b.cameraDeck.visibility = View.GONE
            b.lensCapsule.visibility = View.GONE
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
                minWidth = dp(42)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setTextColor(if (selected) AMBER else WHITE)
                setTypeface(typeface, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setOnClickListener {
                    haptic(it)
                    activeLensIdx = idx
                    cameraController.selectLens(idx)
                    rebuildLensCapsule()
                }
            }
            b.lensCapsule.addView(tv)
        }
    }

    private fun startRecording() {
        val rawSize = cameraController.activeSize()
        val sensorDeg = cameraController.sensorOrientationDeg()
        val isRotated = sensorDeg == 90 || sensorDeg == 270
        val recWidth = if (isRotated) minOf(rawSize.width, rawSize.height) else maxOf(rawSize.width, rawSize.height)
        val recHeight = if (isRotated) maxOf(rawSize.width, rawSize.height) else minOf(rawSize.width, rawSize.height)
        val fps = cameraController.currentConfig().targetFps
        val hasAudio = hasPermission(Manifest.permission.RECORD_AUDIO)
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
        renderer.attachEncoderSurface(session.inputSurface, session.width, session.height)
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
        b.shutterInner.layoutParams = (b.shutterInner.layoutParams).apply {
            width = size
            height = size
        }
        b.shutterInner.background = GradientDrawable().apply {
            shape = if (recording) GradientDrawable.RECTANGLE else GradientDrawable.OVAL
            if (recording) cornerRadius = dp(6).toFloat()
            setColor(if (recording) RECORD_RED else WHITE)
        }
    }

    private fun showFocusReticle(x: Float, y: Float) {
        val size = dp(64)
        b.focusReticle.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setStroke(dp(2), AMBER)
            cornerRadius = dp(4).toFloat()
        }
        b.focusReticle.x = x - size / 2f
        b.focusReticle.y = y - size / 2f
        b.focusReticle.alpha = 1f
        b.focusReticle.visibility = View.VISIBLE
        b.focusReticle.animate().alpha(0f).setStartDelay(650L).setDuration(250L)
            .withEndAction { b.focusReticle.visibility = View.GONE }.start()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (dockState == DockState.PRESET_EDITOR) {
                    clearKeyboard()
                    persistActivePreset()
                    setDockState(DockState.CAMERA)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun pushUndoSnapshot() {
        if (undoStack.size >= 30) undoStack.removeFirst()
        undoStack.addLast(activePreset)
        redoStack.clear()
    }

    private fun updateAspectPill() {
        val gate = activePreset.aspectGate
        b.pillAspect.text = gate.label
        b.pillAspect.setTextColor(if (gate != AspectGate.FULL_16_9) AMBER else WHITE)
    }

    private fun updateActivePreset(pushUndo: Boolean, transform: (CinemaLookParams) -> CinemaLookParams) {
        if (pushUndo) pushUndoSnapshot()
        activePreset = transform(activePreset)
        renderer.setParams(activePreset)
        updateAspectPill()
    }

    private fun syncAfterPresetChange() {
        uploadCurrentLut()
        renderer.setParams(activePreset)
        updateAspectPill()
        b.editorPresetName.setText(activePreset.name)
        renderTabContent()
    }

    private fun persistActivePreset() {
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

    private fun checkForUpdates() {
        lifecycleScope.launch {
            val info = GitHubUpdater.checkForUpdate()
            if (info != null) {
                pendingUpdate = info
                b.btnUpdateBadge.setTextColor(AMBER)
                b.btnUpdateBadge.text = "↑${info.remoteVersionCode}"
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
        if (b.viewfinderSurface.holder.surface.isValid) {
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
    }
}
