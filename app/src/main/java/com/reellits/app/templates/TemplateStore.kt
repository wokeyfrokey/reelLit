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

    fun loadAll(): List<CinemaLookParams> {
        if (!storeFile.exists()) return defaultPresets()
        return runCatching {
            val arr = JSONArray(storeFile.readText())
            val list = ArrayList<CinemaLookParams>(arr.length())
            for (i in 0 until arr.length()) {
                list.add(fromJson(arr.getJSONObject(i)))
            }
            if (list.isEmpty()) defaultPresets() else list
        }.getOrElse { defaultPresets() }
    }

    fun saveAll(presets: List<CinemaLookParams>) {
        val arr = JSONArray()
        presets.forEach { arr.put(toJson(it)) }
        val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
        tmp.writeText(arr.toString(2))
        tmp.renameTo(storeFile)
    }

    fun defaultPresets(): List<CinemaLookParams> = BuiltInFilmLuts.catalog.map { meta ->
        when (meta.id) {
            "8mm_home_reel" -> CinemaLookParams(
                id = meta.id, name = meta.title, iconKey = meta.iconKey, accentHex = meta.accentHex,
                lutId = meta.id, halation = 0.25f, grain = 0.38f, grainSize = 0.65f,
                fade = 0.14f, vignette = 0.28f, gateWeave = 0.30f, flicker = 0.22f,
                aspectGate = AspectGate.REEL_4_3,
                reelCadence = com.reellits.app.core.ReelCadence.SUPER_8,
                frameOffsetJitter = 0.35f,
                frameLineSlip = 0.25f
            )
            "matinee_35" -> CinemaLookParams(
                id = meta.id, name = meta.title, iconKey = meta.iconKey, accentHex = meta.accentHex,
                lutId = meta.id, halation = 0.18f, bloom = 0.12f, grain = 0.20f,
                vignette = 0.18f, gateWeave = 0.12f, aspectGate = AspectGate.SCOPE_2_39
            )
            "tungsten_800" -> CinemaLookParams(
                id = meta.id, name = meta.title, iconKey = meta.iconKey, accentHex = meta.accentHex,
                lutId = meta.id, halation = 0.42f, bloom = 0.22f, grain = 0.32f,
                aspectGate = AspectGate.ACADEMY_1_85
            )
            else -> CinemaLookParams(
                id = meta.id, name = meta.title, iconKey = meta.iconKey, accentHex = meta.accentHex,
                lutId = meta.id
            )
        }
    }

    companion object {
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
            val hslArr = o.optJSONArray("hslBands")
            val hsl = List(HslBand.entries.size) { i ->
                val item = hslArr?.optJSONObject(i)
                if (item == null) HslAdjustment() else HslAdjustment(
                    hue = item.optDouble("h", 0.0).toFloat(),
                    saturation = item.optDouble("s", 0.0).toFloat(),
                    luminance = item.optDouble("l", 0.0).toFloat()
                )
            }
            return CinemaLookParams(
                id = o.optString("id", "raw_clean"),
                name = o.optString("name", "Preset"),
                iconKey = o.optString("iconKey", "cinema"),
                accentHex = o.optString("accentHex", "#FF9F0A"),
                lutId = o.optString("lutId", "raw_clean"),
                intensity = o.optDouble("intensity", 1.0).toFloat(),
                exposureEv = o.optDouble("exposureEv", 0.0).toFloat(),
                warmth = o.optDouble("warmth", 0.0).toFloat(),
                tint = o.optDouble("tint", 0.0).toFloat(),
                brightness = o.optDouble("brightness", 0.0).toFloat(),
                contrast = o.optDouble("contrast", 0.0).toFloat(),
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
                saturation = o.optDouble("saturation", 0.0).toFloat(),
                hslBands = hsl,
                shadowHue = o.optDouble("shadowHue", 0.0).toFloat(),
                shadowSat = o.optDouble("shadowSat", 0.0).toFloat(),
                midtoneHue = o.optDouble("midtoneHue", 0.0).toFloat(),
                midtoneSat = o.optDouble("midtoneSat", 0.0).toFloat(),
                highlightHue = o.optDouble("highlightHue", 0.0).toFloat(),
                highlightSat = o.optDouble("highlightSat", 0.0).toFloat(),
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
                highlightRolloff = o.optDouble("highlightRolloff", 0.0).toFloat(),
                grain = o.optDouble("grain", 0.0).toFloat(),
                grainSize = o.optDouble("grainSize", 0.5).toFloat(),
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
            )
        }

        private fun curveToJson(points: List<CurvePoint>): JSONArray = JSONArray().apply {
            points.forEach { pt ->
                put(JSONArray().put(pt.x.toDouble()).put(pt.y.toDouble()))
            }
        }

        private fun curveFromJson(arr: JSONArray?): List<CurvePoint> {
            if (arr == null || arr.length() < 2) return CinemaLookParams.DEFAULT_CURVE
            val list = ArrayList<CurvePoint>(arr.length())
            for (i in 0 until arr.length()) {
                val p = arr.optJSONArray(i) ?: continue
                if (p.length() >= 2) {
                    list.add(CurvePoint(p.optDouble(0).toFloat(), p.optDouble(1).toFloat()))
                }
            }
            return if (list.size >= 2) list else CinemaLookParams.DEFAULT_CURVE
        }
    }
}
