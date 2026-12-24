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

    /**
     * Color-science-only 33³ recipes: stock channel balance, hue-vs-luma split
     * tints, skin roll-off and saturation matrices. No baked S-curves, black
     * lifts, or contrast punch — those live in CinemaLookParams so the editor
     * sliders (contrast, fade, blacks…) do not double-apply with the cube.
     */
    private fun applyStock(id: String, r0: Float, g0: Float, b0: Float): Triple<Float, Float, Float> {
        var r = r0
        var g = g0
        var b = b0
        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b

        when (id) {
            "raw_clean" -> Unit
            "8mm_home_reel" -> {
                // Faded amber print cast + gentle desaturation
                r = r * 1.07f
                g = g * 1.01f
                b = b * 0.86f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 0.92f)
                g = lerp(l, g, 0.92f)
                b = lerp(l, b, 0.92f)
                val sh = (1f - luma).pow(2f)
                r += sh * 0.020f
                b -= sh * 0.015f
            }
            "matinee_35" -> {
                // Classic teal shadow, warm amber highlight (split only, no S-curve)
                val sh = (1f - luma).pow(2f)
                val hi = luma.pow(1.6f)
                r += hi * 0.08f - sh * 0.045f
                g += hi * 0.03f + sh * 0.015f
                b -= hi * 0.06f - sh * 0.06f
            }
            "tungsten_800" -> {
                // Daylight-balanced tungsten correction cast + warm shoulder
                r = r * 0.90f
                g = g * 0.98f
                b = b * 1.14f
                val hi = smoothstep(0.65f, 1.0f, luma)
                r += hi * 0.09f
                b -= hi * 0.04f
            }
            "shoebox_94" -> {
                // Consumer flash-warm cast
                r = r * 1.06f
                g = g * 1.02f
                b = b * 0.91f
            }
            "instant_matte" -> {
                // Cool shadows, warm highlights (matte lift lives in params fade)
                r += luma * 0.03f
                g += (1f - luma) * 0.03f
                b += (1f - luma) * 0.025f
            }
            "sunlit_400" -> {
                r = r * 1.08f
                g = g * 1.03f
                b = b * 0.92f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 1.14f)
                g = lerp(l, g, 1.12f)
                b = lerp(l, b, 1.04f)
            }
            "jade_transit" -> {
                r = r * 0.94f
                g = g * 1.05f
                b = b * 1.02f
                val sh = (1f - luma).pow(1.8f)
                g += sh * 0.045f
                r -= sh * 0.02f
            }
            "neon_fluor" -> {
                r = r * 0.96f
                g = g * 1.06f
                b = b * 1.10f
                val hi = smoothstep(0.6f, 1.0f, luma)
                r += hi * 0.07f
                b += hi * 0.05f
            }
            "cobalt_98" -> {
                r = r * 0.91f
                g = g * 0.97f
                b = b * 1.12f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 0.90f)
                g = lerp(l, g, 0.95f)
                b = lerp(l, b, 1.10f)
            }
            "overpass_bleach" -> {
                // Silver-bleach desaturation mix; punch lives in params contrast
                r = lerp(r, luma, 0.72f) * 0.98f
                g = lerp(g, luma, 0.72f)
                b = lerp(b, luma, 0.72f) * 1.03f
            }
            "rust_coast" -> {
                r = r * 1.10f
                g = g * 0.99f
                b = b * 0.88f
                val sh = (1f - luma).pow(2.0f)
                b += sh * 0.06f
                r += smoothstep(0.3f, 0.8f, luma) * 0.05f
            }
            "seaside_air" -> {
                r = r * 0.95f
                g = g * 0.98f
                b = b * 1.01f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = lerp(l, r, 0.88f)
                g = lerp(l, g, 0.93f)
                b = lerp(l, b, 1.00f)
            }
        }
        return Triple(r, g, b)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
