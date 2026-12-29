package com.reellits.app

import com.reellits.app.core.AspectGate
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.core.CurveChannel
import com.reellits.app.core.CurvePoint
import com.reellits.app.core.HslAdjustment
import com.reellits.app.core.HslBand
import com.reellits.app.templates.TemplateStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelLitStabilityReleaseTest {

    @Test
    fun deepCopyCreatesIndependentNestedCollections() {
        val original = CinemaLookParams(
            id = "src_1",
            name = "35mm Pierce",
            colorDensity = 0.52f,
            grainSoftness = 0.50f,
            grainColor = 0.32f,
            gateWeave = 0.06f,
            lightLeakIntensity = 0.25f,
            aspectGate = AspectGate.ACADEMY_1_85,
            lumaCurve = listOf(CurvePoint(0f, 0.02f), CurvePoint(0.5f, 0.52f), CurvePoint(1f, 0.97f)),
            hslBands = List(HslBand.entries.size) { HslAdjustment(hue = it * 0.05f, saturation = 0.1f, luminance = -0.1f) }
        )
        val dup = original.deepCopy(id = "dup_1", name = "35mm Pierce Copy")

        assertEquals("dup_1", dup.id)
        assertEquals("35mm Pierce Copy", dup.name)
        assertEquals(0.52f, dup.colorDensity, 1e-5f)
        assertEquals(0.50f, dup.grainSoftness, 1e-5f)
        assertEquals(0.32f, dup.grainColor, 1e-5f)
        assertEquals(0.06f, dup.gateWeave, 1e-5f)
        assertEquals(0.25f, dup.lightLeakIntensity, 1e-5f)
        assertEquals(AspectGate.ACADEMY_1_85, dup.aspectGate)
        assertNotSame(original.lumaCurve, dup.lumaCurve)
        assertNotSame(original.hslBands, dup.hslBands)
        assertNotSame(original.lumaCurve[0], dup.lumaCurve[0])
        assertNotSame(original.hslBands[0], dup.hslBands[0])
    }

    @Test
    fun nextDuplicateNameAvoidsCollisionsAndReCopyingChains() {
        val existing = mutableListOf("35mm Pierce")
        val first = TemplateStore.nextDuplicateName("35mm Pierce", existing)
        assertEquals("35mm Pierce Copy", first)
        existing.add(first)

        val second = TemplateStore.nextDuplicateName("35mm Pierce Copy", existing)
        assertEquals("35mm Pierce Copy 2", second)
        existing.add(second.lowercase())

        val third = TemplateStore.nextDuplicateName("35mm Pierce", existing)
        assertEquals("35mm Pierce Copy 3", third)
    }

    @Test
    fun jsonRoundTripAndDuplicatePreserveAllFields() {
        val src = CinemaLookParams(
            id = "rt_1",
            name = "RoundTrip",
            contrast = 0.16f,
            grainSize = 0.18f,
            colorDensity = 0.52f,
            grainSoftness = 0.50f,
            grainColor = 0.32f,
            highlightRolloff = 0.48f,
            aspectGate = AspectGate.ACADEMY_1_85
        )
        val json = TemplateStore.toJson(src)
        val reloaded = TemplateStore.fromJson(json)
        val dup = reloaded.deepCopy(id = "rt_2", name = "RoundTrip Copy")
        val dupJson = TemplateStore.toJson(dup)

        assertEquals(src.contrast, dupJson.getDouble("contrast").toFloat(), 1e-5f)
        assertEquals(src.grainSize, dupJson.getDouble("grainSize").toFloat(), 1e-5f)
        assertEquals(src.colorDensity, dupJson.getDouble("colorDensity").toFloat(), 1e-5f)
        assertEquals(src.grainSoftness, dupJson.getDouble("grainSoftness").toFloat(), 1e-5f)
        assertEquals(src.grainColor, dupJson.getDouble("grainColor").toFloat(), 1e-5f)
        assertEquals(src.highlightRolloff, dupJson.getDouble("highlightRolloff").toFloat(), 1e-5f)
        assertEquals(AspectGate.ACADEMY_1_85.name, dupJson.getString("aspectGate"))
    }

    @Test
    fun sanitizedNeutralizesNaNInfinityAndOutOfRangeValues() {
        val corrupt = CinemaLookParams(
            intensity = Float.NaN,
            exposureEv = Float.POSITIVE_INFINITY,
            contrast = Float.NEGATIVE_INFINITY,
            shadowHue = -45f,
            highlightHue = 400f,
            colorDensity = 5f,
            grainSoftness = -2f,
            grainColor = Float.NaN,
            hslBands = listOf(HslAdjustment(Float.NaN, 9f, -9f)),
            lumaCurve = listOf(
                CurvePoint(Float.NaN, 0.2f),
                CurvePoint(1f, 0.8f),
                CurvePoint(1f, 0.9f),
                CurvePoint(Float.POSITIVE_INFINITY, 0.5f)
            )
        ).sanitized()

        assertEquals(1f, corrupt.intensity, 1e-5f)
        assertEquals(0f, corrupt.exposureEv, 1e-5f)
        assertEquals(0f, corrupt.contrast, 1e-5f)
        assertEquals(315f, corrupt.shadowHue, 1e-4f)
        assertEquals(40f, corrupt.highlightHue, 1e-4f)
        assertEquals(1f, corrupt.colorDensity, 1e-5f)
        assertEquals(0f, corrupt.grainSoftness, 1e-5f)
        assertEquals(0f, corrupt.grainColor, 1e-5f)
        assertEquals(HslBand.entries.size, corrupt.hslBands.size)
        assertEquals(0f, corrupt.hslBands[0].hue, 1e-5f)
        assertEquals(1f, corrupt.hslBands[0].saturation, 1e-5f)
        assertEquals(-1f, corrupt.hslBands[0].luminance, 1e-5f)

        val lut = FloatArray(256)
        corrupt.sampleCurveLut256(CurveChannel.LUMA, lut)
        assertTrue(lut.all { it.isFinite() && it in 0f..1f })
    }

    @Test
    fun sampleCurveHandlesEmptyAndSinglePointInputs() {
        val empty = CinemaLookParams(lumaCurve = emptyList())
        val single = CinemaLookParams(lumaCurve = listOf(CurvePoint(0.5f, 0.3f)))
        val out = FloatArray(256)

        empty.sampleCurveLut256(CurveChannel.LUMA, out)
        assertTrue(out.all { it.isFinite() && it in 0f..1f })
        assertEquals(0f, out[0], 1e-5f)
        assertEquals(1f, out[255], 1e-5f)

        single.sampleCurveLut256(CurveChannel.LUMA, out)
        assertTrue(out.all { it.isFinite() && kotlin.math.abs(it - 0.3f) < 1e-5f })
    }

    @Test
    fun phosLitJsonImportMapsContrastAndGrainSizeExact() {
        val phosJson = JSONObject().apply {
            put("app", "phosLit")
            put("name", "Imported 35mm")
            put("lutFileName", "builtin:matinee_35")
            put("contrast", 1.16)
            put("saturation", 1.04)
            put("grainSize", 0.86)
            put("curveLuma", JSONArray(listOf(0.0, 0.02, 1.0, 0.97)))
            put("hslHue", JSONArray(listOf(-0.1, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)))
        }
        val parsed = TemplateStore.fromJson(phosJson)
        assertEquals("matinee_35", parsed.lutId)
        assertEquals(0.16f, parsed.contrast, 1e-4f)
        assertEquals(0.04f, parsed.saturation, 1e-4f)
        assertEquals(0.18f, parsed.grainSize, 1e-4f)
        assertEquals(-0.1f, parsed.hslBands[0].hue, 1e-4f)
    }

    @Test
    fun legacyMinimalJsonUsesSafeDefaults() {
        val legacy = JSONObject().apply {
            put("id", "old_1")
            put("name", "Legacy Look")
        }
        val parsed = TemplateStore.fromJson(legacy)
        assertEquals("old_1", parsed.id)
        assertEquals(0f, parsed.colorDensity, 1e-5f)
        assertEquals(0f, parsed.grainSoftness, 1e-5f)
        assertEquals(0f, parsed.grainColor, 1e-5f)
        assertEquals(HslBand.entries.size, parsed.hslBands.size)
        assertEquals(AspectGate.FULL_16_9, parsed.aspectGate)
    }

    @Test
    fun stabilizationModeEffectiveMappingPreservesPreference() {
        val m = com.reellits.app.camera.CinemaCameraController.StabilizationMode.OIS
        assertEquals(
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.OFF,
            m.next()
        )
        assertEquals(
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.EIS,
            m.next().next()
        )
        assertEquals(
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.OIS,
            m.next().next().next()
        )
        assertEquals(
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.OFF,
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.effectiveFor(
                preferred = com.reellits.app.camera.CinemaCameraController.StabilizationMode.OIS,
                supportsOis = false,
                supportsEis = true
            )
        )
        assertEquals(
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.OIS,
            com.reellits.app.camera.CinemaCameraController.StabilizationMode.effectiveFor(
                preferred = com.reellits.app.camera.CinemaCameraController.StabilizationMode.EIS,
                supportsOis = true,
                supportsEis = false
            )
        )
    }

    @Test
    fun videoRecorderBitrateScalesWithResolutionAndFps() {
        assertEquals(28_000_000, com.reellits.app.video.FilmVideoRecorder.computeBitrate(1920, 1080, 24))
        assertEquals(28_000_000, com.reellits.app.video.FilmVideoRecorder.computeBitrate(1080, 1920, 30))
        assertEquals(42_000_000, com.reellits.app.video.FilmVideoRecorder.computeBitrate(1920, 1080, 60))
        assertEquals(70_000_000, com.reellits.app.video.FilmVideoRecorder.computeBitrate(3840, 2160, 24))
        assertEquals(70_000_000, com.reellits.app.video.FilmVideoRecorder.computeBitrate(2160, 3840, 30))
        assertEquals(100_000_000, com.reellits.app.video.FilmVideoRecorder.computeBitrate(3840, 2160, 60))
    }

    @Test
    fun fullResUncroppedStabilizationAndStreamSizeContract() {
        val ois = com.reellits.app.camera.CinemaCameraController.StabilizationMode.OIS
        val off = com.reellits.app.camera.CinemaCameraController.StabilizationMode.OFF
        val eis = com.reellits.app.camera.CinemaCameraController.StabilizationMode.EIS
        assertEquals(
            0, // CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            ois.videoStabilizationKey(supportsEis = true, supportsPreviewEis = true, sdkInt = 34)
        )
        assertEquals(
            0, // CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            off.videoStabilizationKey(supportsEis = true, supportsPreviewEis = true, sdkInt = 34)
        )
        assertTrue(com.reellits.app.camera.CinemaCameraController.StabilizationMode.requiresSessionRebuild(eis, ois))
        assertTrue(com.reellits.app.camera.CinemaCameraController.StabilizationMode.requiresSessionRebuild(eis, off))
        assertTrue(!com.reellits.app.camera.CinemaCameraController.StabilizationMode.requiresSessionRebuild(ois, off))

        val available = listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160)
        assertEquals(
            3840 to 2160,
            com.reellits.app.camera.CinemaCameraController.selectStreamDimensions(use4k = true, available)
        )
        assertEquals(
            1920 to 1080,
            com.reellits.app.camera.CinemaCameraController.selectStreamDimensions(use4k = false, available)
        )
    }

    @Test
    fun bestFpsRangePrefersFixedOrHighestFloor() {
        assertEquals(
            24 to 24,
            com.reellits.app.camera.CinemaCameraController.selectBestFpsBounds(
                24,
                listOf(12 to 24, 15 to 24, 24 to 24, 30 to 30)
            )
        )
        assertEquals(
            15 to 24,
            com.reellits.app.camera.CinemaCameraController.selectBestFpsBounds(
                24,
                listOf(12 to 24, 15 to 24, 15 to 30, 30 to 30)
            )
        )
        assertEquals(
            24 to 30,
            com.reellits.app.camera.CinemaCameraController.selectBestFpsBounds(
                24,
                listOf(12 to 30, 15 to 30, 24 to 30)
            )
        )
        assertEquals(
            30 to 30,
            com.reellits.app.camera.CinemaCameraController.selectBestFpsBounds(30, emptyList())
        )
    }

    @Test
    fun rendererShaderGuardsExpensiveStagesAndPreservesHslCenters() {
        val candidates = listOf(
            java.io.File("src/main/java/com/reellits/app/gl/CinemaRenderer.kt"),
            java.io.File("reelLit/src/main/java/com/reellits/app/gl/CinemaRenderer.kt")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("CinemaRenderer.kt not found")
        val src = file.readText()
        assertTrue(src.contains("uHasHsl"))
        assertTrue(src.contains("if (uHasHsl > 0.5)"))
        assertTrue(src.contains("uShadowSat > 0.001"))
        assertTrue(src.contains("float[8](0.0, 30.0, 60.0, 120.0, 180.0, 240.0, 275.0, 315.0)"))
    }
}
