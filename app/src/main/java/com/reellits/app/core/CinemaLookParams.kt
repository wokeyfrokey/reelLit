package com.reellits.app.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min

private fun Float.finiteOr(neutral: Float): Float = if (isFinite()) this else neutral
private fun Float.wrapHue(): Float {
    val v = finiteOr(0f)
    return ((v % 360f) + 360f) % 360f
}

/**
 * Aspect gate mask rendered identically in both viewfinder and exported MP4.
 */
enum class AspectGate(val label: String, val ratio: Float) {
    FULL_16_9("Full", 16f / 9f),
    ACADEMY_1_85("1.85", 1.85f),
    SCOPE_2_39("2.39", 2.39f),
    REEL_4_3("4:3", 4f / 3f),
    SQUARE_1_1("1:1", 1f),
    VERTICAL_9_16("9:16", 9f / 16f)
}

enum class ReelCadence(val label: String, val fps: Float) {
    NATIVE("Native", 0f),
    SUPER_8("18 fps", 18f),
    SILENT_16("16 fps", 16f)
}

enum class LightLeakEdge(val label: String) {
    LEFT("Left"),
    RIGHT("Right"),
    TOP_BOTTOM("Gate"),
    RANDOM("Random")
}

enum class LightLeakTone(val label: String) {
    AMBER_BURN("Amber"),
    SUN_FLARE("Solar"),
    MAGENTA_BLEED("Magenta")
}

enum class HslBand(val label: String, val centerHueDeg: Float) {
    RED("Red", 0f),
    ORANGE("Orange", 30f),
    YELLOW("Yellow", 60f),
    GREEN("Green", 120f),
    AQUA("Aqua", 180f),
    BLUE("Blue", 240f),
    PURPLE("Purple", 275f),
    MAGENTA("Magenta", 315f)
}

data class HslAdjustment(
    val hue: Float = 0f,        // -1..1
    val saturation: Float = 0f, // -1..1
    val luminance: Float = 0f   // -1..1
) {
    val isNeutral: Boolean
        get() = hue == 0f && saturation == 0f && luminance == 0f
}

data class CurvePoint(
    val x: Float,
    val y: Float
)

enum class CurveChannel(val label: String) {
    LUMA("LUMA"),
    RED("R"),
    GREEN("G"),
    BLUE("B")
}

/**
 * Immutable film-emulation recipe contract.
 * Intentionally free of Android and OpenGL imports so it can be shared
 * cleanly with future native/Rust/Vulkan pipelines.
 */
data class CinemaLookParams(
    // Identity & UI presentation
    val id: String = "raw_clean",
    val name: String = "RAW Clean",
    val iconKey: String = "cinema",
    val accentHex: String = "#FF9F0A",

    // LUT
    val lutId: String = "raw_clean",
    val intensity: Float = 1.0f,          // 0..1

    // Light & WB
    val exposureEv: Float = 0f,           // -3..3 EV
    val warmth: Float = 0f,               // -1..1
    val tint: Float = 0f,                 // -1..1
    val brightness: Float = 0f,           // -1..1
    val contrast: Float = 0f,             // -1..1
    val whites: Float = 0f,               // -1..1
    val blacks: Float = 0f,               // -1..1
    val shadows: Float = 0f,              // -1..1
    val highlights: Float = 0f,           // -1..1
    val dehaze: Float = 0f,               // -1..1
    val clarity: Float = 0f,              // -1..1

    // Optics & Detail
    val chromaAberration: Float = 0f,     // 0..1
    val sharpen: Float = 0f,              // 0..1
    val lensSoftness: Float = 0f,         // 0..1

    // Tone Curves (sorted control points in [0, 1])
    val lumaCurve: List<CurvePoint> = DEFAULT_CURVE,
    val redCurve: List<CurvePoint> = DEFAULT_CURVE,
    val greenCurve: List<CurvePoint> = DEFAULT_CURVE,
    val blueCurve: List<CurvePoint> = DEFAULT_CURVE,

    // Color & 8-Band HSL Mixer
    val vibrance: Float = 0f,             // -1..1
    val saturation: Float = 0f,           // -1..1
    val colorDensity: Float = 0f,         // 0.0..1.0 — Stage 6B subtractive CMY dye density
    val hslBands: List<HslAdjustment> = DEFAULT_HSL_BANDS,

    // Grading / Split Toning
    val shadowHue: Float = 0f,            // 0..360
    val shadowSat: Float = 0f,            // 0..1
    val midtoneHue: Float = 0f,           // 0..360
    val midtoneSat: Float = 0f,           // 0..1
    val highlightHue: Float = 0f,         // 0..360
    val highlightSat: Float = 0f,         // 0..1
    val globalHue: Float = 0f,            // 0..360
    val globalSat: Float = 0f,            // 0..1
    val splitBlending: Float = 0.5f,      // 0..1
    val splitBalance: Float = 0f,         // -1..1

    // Calibration (RGB channel hue/sat shifts)
    val calibRedHue: Float = 0f,          // -1..1
    val calibRedSat: Float = 0f,          // -1..1
    val calibGreenHue: Float = 0f,        // -1..1
    val calibGreenSat: Float = 0f,        // -1..1
    val calibBlueHue: Float = 0f,         // -1..1
    val calibBlueSat: Float = 0f,         // -1..1

    // Film Finish / Effects
    val halation: Float = 0f,             // 0..1
    val bloom: Float = 0f,                // 0..1
    val highlightRolloff: Float = 0f,     // 0..1
    val grain: Float = 0f,                // 0..1
    val grainSize: Float = 0.5f,          // 0..1
    val grainSoftness: Float = 0f,        // 0.0..1.0 — Stage 7 organic two-octave dye-cloud softness
    val grainColor: Float = 0f,           // 0.0..1.0 — Stage 7 3-layer CMY chromatic grain
    val colorGrain: Float = 0f,           // 0..1
    val lightLeak: Float = 0f,            // 0..1
    val fade: Float = 0f,                 // 0..1
    val vignette: Float = 0f,             // 0..1

    // Motion & Cinema (reelLits additions)
    val gateWeave: Float = 0f,            // 0..1
    val imperfectionShake: Float = 0f,    // 0..1
    val rollingShake: Float = 0f,         // 0..1
    val flicker: Float = 0f,              // 0..1
    val aspectGate: AspectGate = AspectGate.FULL_16_9,
    val reelCadence: ReelCadence = ReelCadence.NATIVE,
    val frameOffsetJitter: Float = 0f,    // 0..1 — Per-frame X/Y + micro-tilt snap
    val frameLineSlip: Float = 0f,        // 0..1 — Vertical pull-down slip & dark frame-line peek
    val lightLeakIntensity: Float = 0f,   // 0..1 — Master Super 8mm light leak amount
    val lightLeakFrequency: Float = 0.35f,// 0..1 — How often leaks pulse in
    val lightLeakSpeed: Float = 0.4f,     // 0..1 — Drift and flash tempo
    val lightLeakEdge: LightLeakEdge = LightLeakEdge.LEFT,
    val lightLeakTone: LightLeakTone = LightLeakTone.AMBER_BURN
) {
    /** True when the 1/4-res Gaussian ping-pong blur pass can be completely skipped. */
    val needsBlurPass: Boolean
        get() = halation > 0.001f || bloom > 0.001f || abs(clarity) > 0.001f

    fun curveFor(channel: CurveChannel): List<CurvePoint> = when (channel) {
        CurveChannel.LUMA -> lumaCurve
        CurveChannel.RED -> redCurve
        CurveChannel.GREEN -> greenCurve
        CurveChannel.BLUE -> blueCurve
    }

    fun withCurve(channel: CurveChannel, points: List<CurvePoint>): CinemaLookParams = when (channel) {
        CurveChannel.LUMA -> copy(lumaCurve = points)
        CurveChannel.RED -> copy(redCurve = points)
        CurveChannel.GREEN -> copy(greenCurve = points)
        CurveChannel.BLUE -> copy(blueCurve = points)
    }

    fun withHslBand(index: Int, adjustment: HslAdjustment): CinemaLookParams {
        val next = hslBands.toMutableList()
        while (next.size < HslBand.entries.size) next.add(HslAdjustment())
        if (index in next.indices) next[index] = adjustment
        return copy(hslBands = next)
    }

    fun deepCopy(id: String = this.id, name: String = this.name): CinemaLookParams = copy(
        id = id,
        name = name,
        lumaCurve = lumaCurve.map { it.copy() },
        redCurve = redCurve.map { it.copy() },
        greenCurve = greenCurve.map { it.copy() },
        blueCurve = blueCurve.map { it.copy() },
        hslBands = hslBands.map { it.copy() }
    ).sanitized()

    fun sanitized(): CinemaLookParams = copy(
        intensity = intensity.finiteOr(1f).coerceIn(0f, 1f),
        exposureEv = exposureEv.finiteOr(0f).coerceIn(-3f, 3f),
        warmth = warmth.finiteOr(0f).coerceIn(-1f, 1f),
        tint = tint.finiteOr(0f).coerceIn(-1f, 1f),
        brightness = brightness.finiteOr(0f).coerceIn(-1f, 1f),
        contrast = contrast.finiteOr(0f).coerceIn(-1f, 1f),
        whites = whites.finiteOr(0f).coerceIn(-1f, 1f),
        blacks = blacks.finiteOr(0f).coerceIn(-1f, 1f),
        shadows = shadows.finiteOr(0f).coerceIn(-1f, 1f),
        highlights = highlights.finiteOr(0f).coerceIn(-1f, 1f),
        dehaze = dehaze.finiteOr(0f).coerceIn(-1f, 1f),
        clarity = clarity.finiteOr(0f).coerceIn(-1f, 1f),
        chromaAberration = chromaAberration.finiteOr(0f).coerceIn(0f, 1f),
        sharpen = sharpen.finiteOr(0f).coerceIn(0f, 1f),
        lensSoftness = lensSoftness.finiteOr(0f).coerceIn(0f, 1f),
        lumaCurve = sanitizeCurve(lumaCurve),
        redCurve = sanitizeCurve(redCurve),
        greenCurve = sanitizeCurve(greenCurve),
        blueCurve = sanitizeCurve(blueCurve),
        vibrance = vibrance.finiteOr(0f).coerceIn(-1f, 1f),
        saturation = saturation.finiteOr(0f).coerceIn(-1f, 1f),
        colorDensity = colorDensity.finiteOr(0f).coerceIn(0f, 1f),
        hslBands = List(HslBand.entries.size) { i ->
            val adj = hslBands.getOrNull(i) ?: HslAdjustment()
            HslAdjustment(
                hue = adj.hue.finiteOr(0f).coerceIn(-1f, 1f),
                saturation = adj.saturation.finiteOr(0f).coerceIn(-1f, 1f),
                luminance = adj.luminance.finiteOr(0f).coerceIn(-1f, 1f)
            )
        },
        shadowHue = shadowHue.wrapHue(),
        shadowSat = shadowSat.finiteOr(0f).coerceIn(0f, 1f),
        midtoneHue = midtoneHue.wrapHue(),
        midtoneSat = midtoneSat.finiteOr(0f).coerceIn(0f, 1f),
        highlightHue = highlightHue.wrapHue(),
        highlightSat = highlightSat.finiteOr(0f).coerceIn(0f, 1f),
        globalHue = globalHue.wrapHue(),
        globalSat = globalSat.finiteOr(0f).coerceIn(0f, 1f),
        splitBlending = splitBlending.finiteOr(0.5f).coerceIn(0f, 1f),
        splitBalance = splitBalance.finiteOr(0f).coerceIn(-1f, 1f),
        calibRedHue = calibRedHue.finiteOr(0f).coerceIn(-1f, 1f),
        calibRedSat = calibRedSat.finiteOr(0f).coerceIn(-1f, 1f),
        calibGreenHue = calibGreenHue.finiteOr(0f).coerceIn(-1f, 1f),
        calibGreenSat = calibGreenSat.finiteOr(0f).coerceIn(-1f, 1f),
        calibBlueHue = calibBlueHue.finiteOr(0f).coerceIn(-1f, 1f),
        calibBlueSat = calibBlueSat.finiteOr(0f).coerceIn(-1f, 1f),
        halation = halation.finiteOr(0f).coerceIn(0f, 1f),
        bloom = bloom.finiteOr(0f).coerceIn(0f, 1f),
        highlightRolloff = highlightRolloff.finiteOr(0f).coerceIn(0f, 1f),
        grain = grain.finiteOr(0f).coerceIn(0f, 1f),
        grainSize = grainSize.finiteOr(0.5f).coerceIn(0f, 1f),
        grainSoftness = grainSoftness.finiteOr(0f).coerceIn(0f, 1f),
        grainColor = grainColor.finiteOr(0f).coerceIn(0f, 1f),
        colorGrain = colorGrain.finiteOr(0f).coerceIn(0f, 1f),
        lightLeak = lightLeak.finiteOr(0f).coerceIn(0f, 1f),
        fade = fade.finiteOr(0f).coerceIn(0f, 1f),
        vignette = vignette.finiteOr(0f).coerceIn(0f, 1f),
        gateWeave = gateWeave.finiteOr(0f).coerceIn(0f, 1f),
        imperfectionShake = imperfectionShake.finiteOr(0f).coerceIn(0f, 1f),
        rollingShake = rollingShake.finiteOr(0f).coerceIn(0f, 1f),
        flicker = flicker.finiteOr(0f).coerceIn(0f, 1f),
        frameOffsetJitter = frameOffsetJitter.finiteOr(0f).coerceIn(0f, 1f),
        frameLineSlip = frameLineSlip.finiteOr(0f).coerceIn(0f, 1f),
        lightLeakIntensity = lightLeakIntensity.finiteOr(0f).coerceIn(0f, 1f),
        lightLeakFrequency = lightLeakFrequency.finiteOr(0.35f).coerceIn(0f, 1f),
        lightLeakSpeed = lightLeakSpeed.finiteOr(0.4f).coerceIn(0f, 1f)
    )

    /**
     * Evaluates a monotone cubic Hermite spline (Fritsch-Carlson) for a channel
     * into a 256-sample lookup table in [0, 1].
     */
    fun sampleCurveLut256(channel: CurveChannel, out: FloatArray, offset: Int = 0, stride: Int = 1) {
        val finite = curveFor(channel).filter { it.x.isFinite() && it.y.isFinite() }
        if (finite.size == 1) {
            val v = finite[0].y.coerceIn(0f, 1f)
            for (i in 0 until 256) out[offset + i * stride] = v
            return
        }
        val pts = sanitizeCurve(finite)
        val n = pts.size
        val xs = FloatArray(n) { pts[it].x.coerceIn(0f, 1f) }
        val ys = FloatArray(n) { pts[it].y.coerceIn(0f, 1f) }
        val dx = FloatArray(n - 1) { (xs[it + 1] - xs[it]).coerceAtLeast(1e-5f) }
        val m = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / dx[it] }
        val t = FloatArray(n)
        t[0] = m[0]
        t[n - 1] = m[n - 2]
        for (i in 1 until n - 1) {
            t[i] = if (m[i - 1] * m[i] <= 0f) 0f else (m[i - 1] + m[i]) * 0.5f
        }
        // Fritsch-Carlson monotonicity clamp
        for (i in 0 until n - 1) {
            if (m[i] == 0f) {
                t[i] = 0f
                t[i + 1] = 0f
            } else {
                val a = t[i] / m[i]
                val b = t[i + 1] / m[i]
                val h = a * a + b * b
                if (h > 9f) {
                    val scale = 3f / kotlin.math.sqrt(h)
                    t[i] = scale * a * m[i]
                    t[i + 1] = scale * b * m[i]
                }
            }
        }
        var seg = 0
        for (i in 0 until 256) {
            val x = i / 255f
            if (x <= xs[0]) {
                out[offset + i * stride] = ys[0]
                continue
            }
            if (x >= xs[n - 1]) {
                out[offset + i * stride] = ys[n - 1]
                continue
            }
            while (seg < n - 2 && x > xs[seg + 1]) seg++
            val h = dx[seg]
            val u = ((x - xs[seg]) / h).coerceIn(0f, 1f)
            val u2 = u * u
            val u3 = u2 * u
            val h00 = 2f * u3 - 3f * u2 + 1f
            val h10 = u3 - 2f * u2 + u
            val h01 = -2f * u3 + 3f * u2
            val h11 = u3 - u2
            val y = h00 * ys[seg] + h10 * h * t[seg] + h01 * ys[seg + 1] + h11 * h * t[seg + 1]
            out[offset + i * stride] = if (y.isFinite()) y.coerceIn(0f, 1f) else x
        }
    }

    companion object {
        val DEFAULT_CURVE: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
        val DEFAULT_HSL_BANDS: List<HslAdjustment> = List(HslBand.entries.size) { HslAdjustment() }
        const val TWO_PI_F: Float = (2.0 * PI).toFloat()
        private const val MAX_CURVE_POINTS = 12
        private const val MIN_CURVE_DX = 1e-3f

        fun sanitizeCurve(points: List<CurvePoint>): List<CurvePoint> {
            val valid = points
                .filter { it.x.isFinite() && it.y.isFinite() }
                .take(MAX_CURVE_POINTS)
                .sortedBy { it.x }
                .map { CurvePoint(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f)) }
                .toMutableList()
            if (valid.size < 2) return DEFAULT_CURVE
            valid[0] = CurvePoint(0f, valid[0].y)
            valid[valid.lastIndex] = CurvePoint(1f, valid[valid.lastIndex].y)
            for (j in 1 until valid.lastIndex) {
                val minX = valid[j - 1].x + MIN_CURVE_DX
                val maxX = 1f - MIN_CURVE_DX * (valid.lastIndex - j)
                valid[j] = CurvePoint(valid[j].x.coerceIn(minX, maxX), valid[j].y)
            }
            for (j in valid.lastIndex - 1 downTo 1) {
                val maxX = valid[j + 1].x - MIN_CURVE_DX
                val x = min(valid[j].x, maxX).coerceAtLeast(MIN_CURVE_DX * j)
                valid[j] = CurvePoint(x, valid[j].y)
            }
            return valid
        }
    }
}
