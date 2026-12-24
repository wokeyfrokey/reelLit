package com.reellits.app.lut

import com.reellits.app.core.CubeLut
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 13 procedural trademark-free 33^3 film stocks mirroring phosLit's DNA.
 */
object BuiltInFilmLuts {

    const val SIZE = 33

    data class StockMeta(
        val id: String,
        val title: String,
        val iconKey: String,
        val accentHex: String
    )

    val catalog: List<StockMeta> = listOf(
        StockMeta("raw_clean", "RAW Clean", "raw", "#FFFFFF"),
        StockMeta("8mm_home_reel", "8mm Home Reel", "reel", "#FF9F0A"),
        StockMeta("matinee_35", "Matinee 35", "cinema", "#FFD60A"),
        StockMeta("tungsten_800", "Tungsten 800", "night", "#64D2FF"),
        StockMeta("shoebox_94", "Shoebox 94", "warm", "#FF9F68"),
        StockMeta("instant_matte", "Instant Matte", "matte", "#D1D1D6"),
        StockMeta("sunlit_400", "Sunlit 400", "daylight", "#FFB340"),
        StockMeta("jade_transit", "Jade Transit", "transit", "#30D158"),
        StockMeta("neon_fluor", "Neon Fluor", "neon", "#5AC8FA"),
        StockMeta("cobalt_98", "Cobalt 98", "cool", "#0A84FF"),
        StockMeta("overpass_bleach", "Overpass Bleach", "mono", "#A1A1A6"),
        StockMeta("rust_coast", "Rust & Coast", "warm", "#FF6B35"),
        StockMeta("seaside_air", "Seaside Air", "daylight", "#70D7FF")
    )

    private val cache = mutableMapOf<String, CubeLut>()

    fun getOrCreate(id: String): CubeLut {
        cache[id]?.let { return it }
        val meta = catalog.find { it.id == id } ?: catalog.first()
        val lut = generate(meta)
        cache[meta.id] = lut
        return lut
    }

    private fun generate(meta: StockMeta): CubeLut {
        val n = SIZE
        val data = FloatArray(n * n * n * 3)
        val inv = 1f / (n - 1f)
        var idx = 0
        for (bi in 0 until n) {
            val b0 = bi * inv
            for (gi in 0 until n) {
                val g0 = gi * inv
                for (ri in 0 until n) {
                    val r0 = ri * inv
                    val (r, g, b) = applyStock(meta.id, r0, g0, b0)
                    data[idx++] = r.coerceIn(0f, 1f)
                    data[idx++] = g.coerceIn(0f, 1f)
                    data[idx++] = b.coerceIn(0f, 1f)
                }
            }
        }
        return CubeLut(
            id = meta.id,
            title = meta.title,
            size = n,
            data = data,
            isBuiltIn = true
        )
    }

    private fun applyStock(id: String, r0: Float, g0: Float, b0: Float): Triple<Float, Float, Float> {
        var r = r0
        var g = g0
        var b = b0
        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b

        when (id) {
            "raw_clean" -> Unit
            "8mm_home_reel" -> {
                r = sCurve(r, 0.22f) * 1.07f + 0.04f
                g = sCurve(g, 0.18f) * 1.01f + 0.025f
                b = sCurve(b, 0.16f) * 0.86f + 0.03f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 0.92f)
                g = lerp(l, g, 0.92f)
                b = lerp(l, b, 0.92f)
            }
            "matinee_35" -> {
                // Classic teal shadow, warm amber highlight
                r = sCurve(r, 0.26f)
                g = sCurve(g, 0.24f)
                b = sCurve(b, 0.22f)
                val sh = (1f - luma).pow(2f)
                val hi = luma.pow(1.6f)
                r += hi * 0.08f - sh * 0.045f
                g += hi * 0.03f + sh * 0.015f
                b -= hi * 0.06f - sh * 0.06f
            }
            "tungsten_800" -> {
                r = sCurve(r, 0.20f) * 0.90f
                g = sCurve(g, 0.18f) * 0.98f
                b = sCurve(b, 0.16f) * 1.14f + 0.015f
                val hi = smoothstep(0.65f, 1.0f, luma)
                r += hi * 0.09f
                b -= hi * 0.04f
            }
            "shoebox_94" -> {
                r = lerp(r, sCurve(r, 0.12f) * 1.06f + 0.045f, 0.85f)
                g = lerp(g, sCurve(g, 0.12f) * 1.02f + 0.038f, 0.85f)
                b = lerp(b, sCurve(b, 0.10f) * 0.91f + 0.055f, 0.85f)
            }
            "instant_matte" -> {
                r = 0.07f + r * 0.85f
                g = 0.075f + g * 0.85f
                b = 0.085f + b * 0.82f
                g += (1f - luma) * 0.03f
                b += (1f - luma) * 0.025f
                r += luma * 0.03f
            }
            "sunlit_400" -> {
                r = sCurve(r, 0.18f) * 1.08f + 0.015f
                g = sCurve(g, 0.18f) * 1.03f + 0.01f
                b = sCurve(b, 0.15f) * 0.92f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 1.14f)
                g = lerp(l, g, 1.12f)
                b = lerp(l, b, 1.04f)
            }
            "jade_transit" -> {
                r = sCurve(r, 0.22f) * 0.94f
                g = sCurve(g, 0.20f) * 1.05f + 0.02f
                b = sCurve(b, 0.20f) * 1.02f + 0.015f
                val sh = (1f - luma).pow(1.8f)
                g += sh * 0.045f
                r -= sh * 0.02f
            }
            "neon_fluor" -> {
                r = sCurve(r, 0.25f) * 0.96f
                g = sCurve(g, 0.24f) * 1.06f
                b = sCurve(b, 0.25f) * 1.10f
                val hi = smoothstep(0.6f, 1.0f, luma)
                r += hi * 0.07f
                b += hi * 0.05f
            }
            "cobalt_98" -> {
                r = sCurve(r, 0.20f) * 0.91f
                g = sCurve(g, 0.20f) * 0.97f
                b = sCurve(b, 0.22f) * 1.12f + 0.025f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 0.90f)
                g = lerp(l, g, 0.95f)
                b = lerp(l, b, 1.10f)
            }
            "overpass_bleach" -> {
                val c = sCurve(luma, 0.38f)
                r = lerp(r, c, 0.72f) * 0.98f + 0.01f
                g = lerp(g, c, 0.72f) * 1.00f + 0.01f
                b = lerp(b, c, 0.72f) * 1.03f + 0.015f
            }
            "rust_coast" -> {
                r = sCurve(r, 0.20f) * 1.10f + 0.02f
                g = sCurve(g, 0.18f) * 0.99f
                b = sCurve(b, 0.18f) * 0.88f + 0.025f
                val sh = (1f - luma).pow(2.0f)
                b += sh * 0.06f
                r += smoothstep(0.3f, 0.8f, luma) * 0.05f
            }
            "seaside_air" -> {
                r = 0.03f + sCurve(r, 0.08f) * 0.95f
                g = 0.04f + sCurve(g, 0.08f) * 0.98f
                b = 0.06f + sCurve(b, 0.08f) * 1.01f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 0.88f)
                g = lerp(l, g, 0.93f)
                b = lerp(l, b, 1.00f)
            }
        }
        return Triple(r, g, b)
    }

    private fun sCurve(x: Float, strength: Float): Float {
        val c = x.coerceIn(0f, 1f)
        val smooth = c * c * (3f - 2f * c)
        return lerp(c, smooth, strength)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
