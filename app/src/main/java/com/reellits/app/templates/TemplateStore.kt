package com.reellits.app.templates

import android.content.Context
import com.reellits.app.core.AspectGate
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.core.CurvePoint
import com.reellits.app.core.HslAdjustment
import com.reellits.app.core.HslBand
import com.reellits.app.lut.BuiltInFilmLuts
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Pure org.json persistence for presets and video sidecars, extending the phosLit
 * schema with reelLits motion & aspect-gate fields.
 */
class TemplateStore(context: Context) {

    private val storeFile = File(context.filesDir, "templates_v1.json")
    private val prefs = context.getSharedPreferences("template_store", Context.MODE_PRIVATE)

    fun loadAll(): List<CinemaLookParams> {
        val stored = if (storeFile.exists()) runCatching {
            val arr = JSONArray(storeFile.readText())
            val list = ArrayList<CinemaLookParams>(arr.length())
            for (i in 0 until arr.length()) {
                list.add(fromJson(arr.getJSONObject(i)))
            }
            if (list.isEmpty()) null else list
        }.getOrNull() else null

        if (stored == null) {
            val fresh = defaultPresets()
            saveAll(fresh)
            prefs.edit().putInt(KEY_SEED_VERSION, CURRENT_SEED_VERSION).apply()
            return fresh
        }

        // Re-seed only built-in stocks on recipe upgrades; user customs are
        // preserved untouched. (Edits made to a built-in stock are intentionally
        // reverted here so existing installs receive the corrected recipes.)
        if (prefs.getInt(KEY_SEED_VERSION, 0) < CURRENT_SEED_VERSION) {
            val fresh = defaultPresets()
            val builtInIds = fresh.map { it.id }.toSet()
            val merged = fresh + stored.filterNot { it.id in builtInIds }
            saveAll(merged)
            prefs.edit().putInt(KEY_SEED_VERSION, CURRENT_SEED_VERSION).apply()
            return merged
        }
        return stored
    }

    private val builtInIds: Set<String> by lazy {
        defaultPresets().map { it.id }.toSet()
    }

    fun isBuiltInId(presetId: String): Boolean = presetId in builtInIds

    fun deletePreset(presetId: String): Boolean {
        if (isBuiltInId(presetId)) return false
        val list = loadAll().toMutableList()
        if (list.size <= 1) return false
        val removed = list.removeAll { it.id == presetId }
        if (!removed) return false
        saveAll(list)
        return true
    }

    fun saveAll(presets: List<CinemaLookParams>) {
        val arr = JSONArray()
        presets.forEach { arr.put(toJson(it)) }
        val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
        tmp.writeText(arr.toString(2))
        tmp.renameTo(storeFile)
    }

    /**
     * Full editable recipes for the 13 built-in stocks. The 33³ LUT cubes in
     * BuiltInFilmLuts handle color science only (hue-vs-hue shifts, stock tint,
     * skin rolloff, shoulder color); every tonal/organic value (exposure, warmth,
     * contrast, fade, grain, halation, vignette, Motion) lives here so the
     * PRESET_EDITOR sliders hydrate to the real recipe and stay dial-back-able.
     */
    fun defaultPresets(): List<CinemaLookParams> = BuiltInFilmLuts.catalog.map { meta ->
        val base = CinemaLookParams(
            id = meta.id, name = meta.title, iconKey = meta.iconKey,
            accentHex = meta.accentHex, lutId = meta.id
        )
        when (meta.id) {
            "raw_clean" -> base.copy(intensity = 0f)
            "8mm_home_reel" -> base.copy(
                intensity = 0.85f, warmth = 0.22f, contrast = 0.15f, shadows = 0.12f,
                fade = 0.17f, grain = 0.30f, grainSize = 0.72f, halation = 0.22f,
                vignette = 0.32f, gateWeave = 0.35f, flicker = 0.30f,
                reelCadence = com.reellits.app.core.ReelCadence.SUPER_8,
                frameOffsetJitter = 0.40f, frameLineSlip = 0.20f,
                lightLeakIntensity = 0.25f, lightLeakFrequency = 0.30f,
                aspectGate = AspectGate.REEL_4_3
            )
            "matinee_35" -> base.copy(
                intensity = 0.90f, contrast = 0.18f, highlights = -0.15f, shadows = 0.10f,
                warmth = 0.08f, grain = 0.14f, grainSize = 0.35f, halation = 0.15f,
                vignette = 0.18f, gateWeave = 0.12f, aspectGate = AspectGate.ACADEMY_1_85
            )
            "tungsten_800" -> base.copy(
                intensity = 0.95f, warmth = -0.28f, tint = 0.08f, contrast = 0.20f,
                blacks = -0.10f, halation = 0.38f, bloom = 0.22f, grain = 0.22f,
                grainSize = 0.45f, vignette = 0.22f, aspectGate = AspectGate.SCOPE_2_39
            )
            "shoebox_94" -> base.copy(
                intensity = 0.85f, warmth = 0.26f, tint = 0.06f, contrast = -0.08f,
                fade = 0.20f, saturation = -0.10f, grain = 0.18f, grainSize = 0.50f,
                vignette = 0.25f
            )
            "instant_matte" -> base.copy(
                intensity = 0.80f, contrast = -0.15f, blacks = 0.18f, fade = 0.26f,
                warmth = 0.10f, tint = -0.08f, grain = 0.12f, bloom = 0.16f,
                vignette = 0.28f, aspectGate = AspectGate.SQUARE_1_1
            )
            "sunlit_400" -> base.copy(
                intensity = 0.88f, exposureEv = 0.15f, warmth = 0.18f, highlights = -0.12f,
                shadows = 0.16f, vibrance = 0.18f, grain = 0.14f, grainSize = 0.38f,
                halation = 0.14f, bloom = 0.14f
            )
            "jade_transit" -> base.copy(
                intensity = 0.90f, warmth = -0.12f, tint = -0.18f, contrast = 0.22f,
                highlights = -0.10f, halation = 0.24f, grain = 0.16f, vignette = 0.20f,
                aspectGate = AspectGate.SCOPE_2_39
            )
            "neon_fluor" -> base.copy(
                intensity = 0.92f, warmth = -0.15f, tint = -0.14f, contrast = 0.25f,
                vibrance = 0.24f, halation = 0.36f, bloom = 0.30f, grain = 0.18f
            )
            "cobalt_98" -> base.copy(
                intensity = 0.85f, warmth = -0.22f, contrast = 0.14f, shadows = -0.08f,
                fade = 0.10f, grain = 0.15f, vignette = 0.16f
            )
            "overpass_bleach" -> base.copy(
                intensity = 0.90f, contrast = 0.38f, saturation = -0.45f, clarity = 0.25f,
                blacks = -0.18f, grain = 0.20f, vignette = 0.25f
            )
            "rust_coast" -> base.copy(
                intensity = 0.88f, warmth = 0.24f, contrast = 0.16f, shadows = 0.08f,
                vibrance = 0.12f, halation = 0.19f, grain = 0.16f, vignette = 0.19f
            )
            "seaside_air" -> base.copy(
                intensity = 0.80f, exposureEv = 0.20f, warmth = -0.06f, contrast = -0.10f,
                highlights = 0.12f, shadows = 0.20f, fade = 0.12f, bloom = 0.20f,
                grain = 0.10f
            )
            else -> base
        }
    } + listOf(
        // Film-print tangibility preset (HK 1986 Print): print-paper shoulder,
        // subtractive CMY dye density, soft CMY dye-cloud grain.
        CinemaLookParams(
            id = "hk_1986_print",
            name = "HK 1986 Print",
            iconKey = "cinema",
            accentHex = "#FF6B35",
            lutId = "matinee_35",
            intensity = 0.78f,
            warmth = -0.03f,
            contrast = 0.14f,
            clarity = 0.12f,
            blacks = -0.08f,
            highlightRolloff = 0.44f,
            colorDensity = 0.45f,
            vibrance = 0.08f,
            lensSoftness = 0.16f,
            chromaAberration = 0.10f,
            halation = 0.34f,
            bloom = 0.14f,
            // 1986 HK print temperature contrast: cool cyan-teal shadow toe
            // against gently warm amber highlights (no warm-chocolate shadows,
            // no buttery-yellow cloud cores).
            shadowHue = 200f,
            shadowSat = 0.19f,
            highlightHue = 42f,
            highlightSat = 0.10f,
            grain = 0.32f,
            grainSize = 0.18f,
            grainSoftness = 0.55f,
            grainColor = 0.35f,
            fade = 0.10f,
            vignette = 0.24f,
            gateWeave = 0.08f,
            flicker = 0.06f,
            aspectGate = AspectGate.ACADEMY_1_85
        ),
        CinemaLookParams(
            id = "35mm_pierce",
            name = "35mm Pierce",
            iconKey = "cinema",
            accentHex = "#E85D2A",
            lutId = "matinee_35",
            intensity = 0.58f,
            exposureEv = 0.0f,
            warmth = 0.06f,
            tint = 0.01f,
            contrast = 0.16f,
            highlights = -0.08f,
            shadows = -0.04f,
            whites = 0.04f,
            blacks = -0.10f,
            clarity = 0.14f,
            dehaze = 0.05f,
            highlightRolloff = 0.48f,
            lumaCurve = listOf(
                CurvePoint(0.00f, 0.02f),
                CurvePoint(0.22f, 0.19f),
                CurvePoint(0.52f, 0.52f),
                CurvePoint(0.80f, 0.83f),
                CurvePoint(1.00f, 0.97f)
            ),
            colorDensity = 0.52f,
            vibrance = 0.10f,
            saturation = 0.04f,
            shadowHue = 192f,
            shadowSat = 0.14f,
            highlightHue = 38f,
            highlightSat = 0.12f,
            splitBalance = 0.08f,
            hslBands = listOf(
                HslAdjustment(hue = -4f / 30f, saturation = 0.08f, luminance = -0.10f),
                HslAdjustment(hue = -2f / 30f, saturation = 0.04f, luminance = -0.04f),
                HslAdjustment(hue = -6f / 30f, saturation = 0.06f, luminance = -0.02f),
                HslAdjustment(hue = 8f / 30f, saturation = -0.06f, luminance = -0.08f),
                HslAdjustment(hue = 4f / 30f, saturation = 0.06f, luminance = -0.08f),
                HslAdjustment(hue = -6f / 30f, saturation = -0.08f, luminance = -0.10f),
                HslAdjustment(),
                HslAdjustment()
            ),
            halation = 0.36f,
            bloom = 0.16f,
            grain = 0.28f,
            grainSize = 0.18f,
            grainSoftness = 0.50f,
            grainColor = 0.32f,
            fade = 0.05f,
            vignette = 0.22f,
            sharpen = 0.08f,
            lensSoftness = 0.12f,
            chromaAberration = 0.08f,
            gateWeave = 0.06f,
            flicker = 0.04f,
            aspectGate = AspectGate.ACADEMY_1_85
        )
    )

    companion object {
        private const val KEY_SEED_VERSION = "preset_seed_version"
        private const val CURRENT_SEED_VERSION = 7
        private val COPY_SUFFIX_REGEX = Regex("\\s+Copy(?:\\s+\\d+)?$", RegexOption.IGNORE_CASE)

        fun nextDuplicateName(baseName: String, existingNames: Collection<String>): String {
            val trimmed = baseName.trim().ifBlank { "Preset" }
            val root = trimmed.replace(COPY_SUFFIX_REGEX, "").ifBlank { trimmed }
            val taken = existingNames.map { it.trim().lowercase() }.toSet()
            val first = "$root Copy"
            if (first.lowercase() !in taken) return first
            var n = 2
            while (true) {
                val candidate = "$root Copy $n"
                if (candidate.lowercase() !in taken) return candidate
                n++
            }
        }

        fun toJson(p: CinemaLookParams): JSONObject = JSONObject().apply {
            put("schema", 2)
            put("id", p.id)
            put("name", p.name)
            put("iconKey", p.iconKey)
            put("accentHex", p.accentHex)
            put("lutId", p.lutId)
            put("intensity", p.intensity.toDouble())
            put("exposureEv", p.exposureEv.toDouble())
            put("warmth", p.warmth.toDouble())
            put("tint", p.tint.toDouble())
            put("brightness", p.brightness.toDouble())
            put("contrast", p.contrast.toDouble())
            put("whites", p.whites.toDouble())
            put("blacks", p.blacks.toDouble())
            put("shadows", p.shadows.toDouble())
            put("highlights", p.highlights.toDouble())
            put("dehaze", p.dehaze.toDouble())
            put("clarity", p.clarity.toDouble())
            put("chromaAberration", p.chromaAberration.toDouble())
            put("sharpen", p.sharpen.toDouble())
            put("lensSoftness", p.lensSoftness.toDouble())
            put("lumaCurve", curveToJson(p.lumaCurve))
            put("redCurve", curveToJson(p.redCurve))
            put("greenCurve", curveToJson(p.greenCurve))
            put("blueCurve", curveToJson(p.blueCurve))
            put("vibrance", p.vibrance.toDouble())
            put("saturation", p.saturation.toDouble())
            put("colorDensity", p.colorDensity.toDouble())
            put("hslBands", JSONArray().apply {
                p.hslBands.forEach { adj ->
                    put(JSONObject().apply {
                        put("h", adj.hue.toDouble())
                        put("s", adj.saturation.toDouble())
                        put("l", adj.luminance.toDouble())
                    })
                }
            })
            put("shadowHue", p.shadowHue.toDouble())
            put("shadowSat", p.shadowSat.toDouble())
            put("midtoneHue", p.midtoneHue.toDouble())
            put("midtoneSat", p.midtoneSat.toDouble())
            put("highlightHue", p.highlightHue.toDouble())
            put("highlightSat", p.highlightSat.toDouble())
            put("globalHue", p.globalHue.toDouble())
            put("globalSat", p.globalSat.toDouble())
            put("splitBlending", p.splitBlending.toDouble())
            put("splitBalance", p.splitBalance.toDouble())
            put("calibRedHue", p.calibRedHue.toDouble())
            put("calibRedSat", p.calibRedSat.toDouble())
            put("calibGreenHue", p.calibGreenHue.toDouble())
            put("calibGreenSat", p.calibGreenSat.toDouble())
            put("calibBlueHue", p.calibBlueHue.toDouble())
            put("calibBlueSat", p.calibBlueSat.toDouble())
            put("halation", p.halation.toDouble())
            put("bloom", p.bloom.toDouble())
            put("highlightRolloff", p.highlightRolloff.toDouble())
            put("grain", p.grain.toDouble())
            put("grainSize", p.grainSize.toDouble())
            put("grainSoftness", p.grainSoftness.toDouble())
            put("grainColor", p.grainColor.toDouble())
            put("colorGrain", p.colorGrain.toDouble())
            put("lightLeak", p.lightLeak.toDouble())
            put("fade", p.fade.toDouble())
            put("vignette", p.vignette.toDouble())
            // reelLits motion additions
            put("gateWeave", p.gateWeave.toDouble())
            put("imperfectionShake", p.imperfectionShake.toDouble())
            put("rollingShake", p.rollingShake.toDouble())
            put("flicker", p.flicker.toDouble())
            put("aspectGate", p.aspectGate.name)
            put("aspectRatio", p.aspectGate.name)
            put("reelCadence", p.reelCadence.name)
            put("frameOffsetJitter", p.frameOffsetJitter.toDouble())
            put("frameLineSlip", p.frameLineSlip.toDouble())
            put("lightLeakIntensity", p.lightLeakIntensity.toDouble())
            put("lightLeakFrequency", p.lightLeakFrequency.toDouble())
            put("lightLeakSpeed", p.lightLeakSpeed.toDouble())
            put("lightLeakEdge", p.lightLeakEdge.name)
            put("lightLeakTone", p.lightLeakTone.name)
            // §5.2 nested motion block (ignored by phosLit)
            put("motion", JSONObject().apply {
                put("gateWeave", p.gateWeave.toDouble())
                put("imperfectionShake", p.imperfectionShake.toDouble())
                put("rollingShake", p.rollingShake.toDouble())
                put("flicker", p.flicker.toDouble())
                put("aspectGate", p.aspectGate.name)
                put("reelCadence", p.reelCadence.name)
                put("frameOffsetJitter", p.frameOffsetJitter.toDouble())
                put("frameLineSlip", p.frameLineSlip.toDouble())
                put("lightLeakIntensity", p.lightLeakIntensity.toDouble())
                put("lightLeakFrequency", p.lightLeakFrequency.toDouble())
                put("lightLeakSpeed", p.lightLeakSpeed.toDouble())
                put("lightLeakEdge", p.lightLeakEdge.name)
                put("lightLeakTone", p.lightLeakTone.name)
            })
        }

        fun fromJson(o: JSONObject): CinemaLookParams {
            val m = o.optJSONObject("motion")
            val gateName = m?.optString("aspectGate", "")?.ifBlank { null }
                ?: o.optString("aspectGate", o.optString("aspectRatio", AspectGate.FULL_16_9.name))
            val gate = AspectGate.entries.find { it.name == gateName || it.label == gateName } ?: AspectGate.FULL_16_9
            val cadenceName = m?.optString("reelCadence", "")?.ifBlank { null }
                ?: o.optString("reelCadence", com.reellits.app.core.ReelCadence.NATIVE.name)
            val cadence = com.reellits.app.core.ReelCadence.entries.find { it.name == cadenceName }
                ?: com.reellits.app.core.ReelCadence.NATIVE
            val leakEdgeName = m?.optString("lightLeakEdge", "")?.ifBlank { null }
                ?: o.optString("lightLeakEdge", com.reellits.app.core.LightLeakEdge.LEFT.name)
            val leakEdge = com.reellits.app.core.LightLeakEdge.entries.find { it.name == leakEdgeName }
                ?: com.reellits.app.core.LightLeakEdge.LEFT
            val leakToneName = m?.optString("lightLeakTone", "")?.ifBlank { null }
                ?: o.optString("lightLeakTone", com.reellits.app.core.LightLeakTone.AMBER_BURN.name)
            val leakTone = com.reellits.app.core.LightLeakTone.entries.find { it.name == leakToneName }
                ?: com.reellits.app.core.LightLeakTone.AMBER_BURN
            val fromPhosLit = o.optString("app").equals("phosLit", ignoreCase = true) ||
                (o.has("lutFileName") && !o.has("lutId"))
            val resolvedLutId = o.optString("lutId", "").ifBlank {
                val rawFile = if (o.isNull("lutFileName")) "" else o.optString("lutFileName", "")
                rawFile.removePrefix("builtin:").removeSuffix(".cube").ifBlank { "raw_clean" }
            }
            val rawContrast = o.optDouble("contrast", if (fromPhosLit) 1.0 else 0.0).toFloat()
            val rawSat = o.optDouble("saturation", if (fromPhosLit) 1.0 else 0.0).toFloat()
            val rawGrainSize = o.optDouble("grainSize", if (fromPhosLit) 1.0 else 0.5).toFloat()
            val effContrast = if (fromPhosLit) (rawContrast - 1.0f).coerceIn(-1f, 1f) else rawContrast
            val effSat = if (fromPhosLit) (rawSat - 1.0f).coerceIn(-1f, 1f) else rawSat
            val effGrainSize = if (fromPhosLit) ((rawGrainSize - 0.5f) / 2.0f).coerceIn(0f, 1f) else rawGrainSize

            val hslArr = o.optJSONArray("hslBands")
            val flatHue = o.optJSONArray("hslHue")
            val flatSat = o.optJSONArray("hslSat")
            val flatLum = o.optJSONArray("hslLum")
            val hsl = List(HslBand.entries.size) { i ->
                val item = hslArr?.optJSONObject(i)
                if (item != null) {
                    HslAdjustment(
                        hue = item.optDouble("h", 0.0).toFloat(),
                        saturation = item.optDouble("s", 0.0).toFloat(),
                        luminance = item.optDouble("l", 0.0).toFloat()
                    )
                } else {
                    HslAdjustment(
                        hue = flatHue?.optDouble(i, 0.0)?.toFloat() ?: 0f,
                        saturation = flatSat?.optDouble(i, 0.0)?.toFloat() ?: 0f,
                        luminance = flatLum?.optDouble(i, 0.0)?.toFloat() ?: 0f
                    )
                }
            }
            return CinemaLookParams(
                id = o.optString("id", "raw_clean"),
                name = o.optString("name", "Preset"),
                iconKey = o.optString("iconKey", "cinema"),
                accentHex = o.optString("accentHex", "#FF9F0A"),
                lutId = resolvedLutId,
                intensity = o.optDouble("intensity", 1.0).toFloat(),
                exposureEv = o.optDouble("exposureEv", 0.0).toFloat(),
                warmth = o.optDouble("warmth", 0.0).toFloat(),
                tint = o.optDouble("tint", 0.0).toFloat(),
                brightness = o.optDouble("brightness", 0.0).toFloat(),
                contrast = effContrast,
                whites = o.optDouble("whites", 0.0).toFloat(),
                blacks = o.optDouble("blacks", 0.0).toFloat(),
                shadows = o.optDouble("shadows", 0.0).toFloat(),
                highlights = o.optDouble("highlights", 0.0).toFloat(),
                dehaze = o.optDouble("dehaze", 0.0).toFloat(),
                clarity = o.optDouble("clarity", 0.0).toFloat(),
                chromaAberration = o.optDouble("chromaAberration", 0.0).toFloat(),
                sharpen = o.optDouble("sharpen", 0.0).toFloat(),
                lensSoftness = o.optDouble("lensSoftness", 0.0).toFloat(),
                lumaCurve = curveFromJson(o.optJSONArray("lumaCurve") ?: o.optJSONArray("curveLuma")),
                redCurve = curveFromJson(o.optJSONArray("redCurve") ?: o.optJSONArray("curveRed")),
                greenCurve = curveFromJson(o.optJSONArray("greenCurve") ?: o.optJSONArray("curveGreen")),
                blueCurve = curveFromJson(o.optJSONArray("blueCurve") ?: o.optJSONArray("curveBlue")),
                vibrance = o.optDouble("vibrance", 0.0).toFloat(),
                saturation = effSat,
                colorDensity = o.optDouble("colorDensity", 0.0).toFloat().coerceIn(0f, 1f),
                hslBands = hsl,
                shadowHue = o.optDouble("shadowHue", o.optDouble("splitShadowHue", 0.0)).toFloat(),
                shadowSat = o.optDouble("shadowSat", o.optDouble("splitShadowSat", 0.0)).toFloat(),
                midtoneHue = o.optDouble("midtoneHue", 0.0).toFloat(),
                midtoneSat = o.optDouble("midtoneSat", 0.0).toFloat(),
                highlightHue = o.optDouble("highlightHue", o.optDouble("splitHighlightHue", 0.0)).toFloat(),
                highlightSat = o.optDouble("highlightSat", o.optDouble("splitHighlightSat", 0.0)).toFloat(),
                globalHue = o.optDouble("globalHue", 0.0).toFloat(),
                globalSat = o.optDouble("globalSat", 0.0).toFloat(),
                splitBlending = o.optDouble("splitBlending", 0.5).toFloat(),
                splitBalance = o.optDouble("splitBalance", 0.0).toFloat(),
                calibRedHue = o.optDouble("calibRedHue", 0.0).toFloat(),
                calibRedSat = o.optDouble("calibRedSat", 0.0).toFloat(),
                calibGreenHue = o.optDouble("calibGreenHue", 0.0).toFloat(),
                calibGreenSat = o.optDouble("calibGreenSat", 0.0).toFloat(),
                calibBlueHue = o.optDouble("calibBlueHue", 0.0).toFloat(),
                calibBlueSat = o.optDouble("calibBlueSat", 0.0).toFloat(),
                halation = o.optDouble("halation", 0.0).toFloat(),
                bloom = o.optDouble("bloom", 0.0).toFloat(),
                highlightRolloff = o.optDouble("highlightRolloff", 0.0).toFloat().coerceIn(0f, 1f),
                grain = o.optDouble("grain", 0.0).toFloat(),
                grainSize = effGrainSize,
                grainSoftness = o.optDouble("grainSoftness", 0.0).toFloat().coerceIn(0f, 1f),
                grainColor = o.optDouble("grainColor", 0.0).toFloat().coerceIn(0f, 1f),
                colorGrain = o.optDouble("colorGrain", 0.0).toFloat(),
                lightLeak = o.optDouble("lightLeak", 0.0).toFloat(),
                fade = o.optDouble("fade", 0.0).toFloat(),
                vignette = o.optDouble("vignette", 0.0).toFloat(),
                gateWeave = o.optDouble("gateWeave", 0.0).toFloat(),
                imperfectionShake = o.optDouble("imperfectionShake", 0.0).toFloat(),
                rollingShake = o.optDouble("rollingShake", 0.0).toFloat(),
                flicker = o.optDouble("flicker", 0.0).toFloat(),
                aspectGate = gate,
                reelCadence = cadence,
                frameOffsetJitter = o.optDouble("frameOffsetJitter", 0.0).toFloat(),
                frameLineSlip = o.optDouble("frameLineSlip", 0.0).toFloat(),
                lightLeakIntensity = o.optDouble("lightLeakIntensity", 0.0).toFloat(),
                lightLeakFrequency = o.optDouble("lightLeakFrequency", 0.35).toFloat(),
                lightLeakSpeed = o.optDouble("lightLeakSpeed", 0.4).toFloat(),
                lightLeakEdge = leakEdge,
                lightLeakTone = leakTone
            ).sanitized()
        }

        private fun curveToJson(points: List<CurvePoint>): JSONArray = JSONArray().apply {
            points.forEach { pt ->
                put(JSONArray().put(pt.x.toDouble()).put(pt.y.toDouble()))
            }
        }

        private fun curveFromJson(arr: JSONArray?): List<CurvePoint> {
            if (arr == null || arr.length() < 2) return CinemaLookParams.DEFAULT_CURVE
            val list = ArrayList<CurvePoint>(arr.length())
            if (arr.optJSONArray(0) != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONArray(i) ?: continue
                    if (p.length() >= 2) {
                        val x = p.optDouble(0).toFloat()
                        val y = p.optDouble(1).toFloat()
                        if (x.isFinite() && y.isFinite()) list.add(CurvePoint(x, y))
                    }
                }
            } else if (arr.length() >= 4 && arr.length() % 2 == 0) {
                var i = 0
                while (i + 1 < arr.length()) {
                    val x = arr.optDouble(i).toFloat()
                    val y = arr.optDouble(i + 1).toFloat()
                    if (x.isFinite() && y.isFinite()) list.add(CurvePoint(x, y))
                    i += 2
                }
            }
            return if (list.size >= 2) CinemaLookParams.sanitizeCurve(list) else CinemaLookParams.DEFAULT_CURVE
        }
    }
}
