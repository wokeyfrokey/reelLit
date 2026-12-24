package com.reellits.app.core

import kotlin.math.PI
import kotlin.math.abs

/**
 * Aspect gate mask rendered identically in both viewfinder and exported MP4.
 */
enum class AspectGate(val label: String, val ratio: Float) {
    FULL_16_9("16:9", 16f / 9f),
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
        get() = halation > 0.001f || bloom > 0.001f || abs(clarity) > 0.001f || lensSoftness > 0.001f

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

    /**
     * Evaluates a monotone cubic Hermite spline (Fritsch-Carlson) for a channel
     * into a 256-sample lookup table in [0, 1].
     */
    fun sampleCurveLut256(channel: CurveChannel, out: FloatArray, offset: Int = 0, stride: Int = 1) {
        val pts = curveFor(channel).sortedBy { it.x }.ifEmpty { DEFAULT_CURVE }
        if (pts.size == 1) {
            val v = pts[0].y.coerceIn(0f, 1f)
            for (i in 0 until 256) out[offset + i * stride] = v
            return
        }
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
            out[offset + i * stride] = y.coerceIn(0f, 1f)
        }
    }

    companion object {
        val DEFAULT_CURVE: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
        val DEFAULT_HSL_BANDS: List<HslAdjustment> = List(HslBand.entries.size) { HslAdjustment() }
        const val TWO_PI_F: Float = (2.0 * PI).toFloat()
    }
}
