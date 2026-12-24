package com.reellits.app.templates

import android.content.Context
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.core.CubeLut
import com.reellits.app.lut.CubeLutParser
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Universal `.phoslit` ZIP preset archive (zero third-party dependencies).
 * Implements PHOSLIT_REELLIT_AGREEMENT §5:
 *  - Strict allowlist: only `preset.json` and `lut.cube` are read.
 *  - Path-traversal rejection before any disk write.
 *  - Size caps: `preset.json` <= 256 KB, `lut.cube` <= 16 MB.
 *  - Sanitized, collision-safe `.cube` filename in `filesDir/luts/`.
 *  - Fresh UUID on every import so existing presets are never overwritten.
 *  - Falls back to raw JSON when leading byte != 0x50 ('P' of ZIP magic `PK`).
 */
object PresetArchive {

    private const val ENTRY_PRESET_JSON = "preset.json"
    private const val ENTRY_LUT_CUBE = "lut.cube"
    private const val MAX_JSON_BYTES = 256 * 1024
    private const val MAX_CUBE_BYTES = 16 * 1024 * 1024

    data class ImportedPreset(
        val params: CinemaLookParams,
        val customLut: CubeLut?
    )

    fun exportTo(
        out: OutputStream,
        params: CinemaLookParams,
        customLutBytes: ByteArray? = null
    ) {
        val json = TemplateStore.toJson(params).apply {
            put("schemaVersion", 1)
            put("app", "reelLit")
        }
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(ENTRY_PRESET_JSON))
            zip.write(json.toString(2).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            if (customLutBytes != null && customLutBytes.size <= MAX_CUBE_BYTES) {
                zip.putNextEntry(ZipEntry(ENTRY_LUT_CUBE))
                zip.write(customLutBytes)
                zip.closeEntry()
            }
        }
    }

    suspend fun importFrom(
        context: Context,
        inputStream: InputStream
    ): Result<ImportedPreset> = runCatching {
        val allBytes = readCapped(inputStream, MAX_CUBE_BYTES + MAX_JSON_BYTES + 64 * 1024)
        require(allBytes.isNotEmpty()) { "Empty preset file" }

        var jsonBytes: ByteArray? = null
        var cubeBytes: ByteArray? = null

        val isZip = allBytes.size >= 2 && allBytes[0] == 0x50.toByte() && allBytes[1] == 0x4B.toByte()
        if (!isZip) {
            // Fallback: legacy loose raw JSON preset
            require(allBytes.size <= MAX_JSON_BYTES) { "Preset JSON exceeds 256 KB limit" }
            jsonBytes = allBytes
        } else {
            ZipInputStream(ByteArrayInputStream(allBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (isUnsafePath(name)) {
                        throw SecurityException("Rejected unsafe archive entry path: $name")
                    }
                    when (name) {
                        ENTRY_PRESET_JSON -> {
                            jsonBytes = readCapped(zis, MAX_JSON_BYTES)
                        }
                        ENTRY_LUT_CUBE -> {
                            cubeBytes = readCapped(zis, MAX_CUBE_BYTES)
                        }
                        else -> {
                            // Strict allowlist: ignore unknown entries
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }

        val finalJsonBytes = jsonBytes ?: throw IllegalArgumentException("Missing preset.json")
        val json = JSONObject(finalJsonBytes.toString(Charsets.UTF_8))
        val parsed = TemplateStore.fromJson(json)
        val freshId = "imp_${UUID.randomUUID().toString().take(8)}"

        var importedLut: CubeLut? = null
        var finalLutId = parsed.lutId

        val rawCube = cubeBytes
        if (rawCube != null) {
            val lutsDir = File(context.filesDir, "luts").apply { mkdirs() }
            val safeName = sanitizeFilename("imported_${System.currentTimeMillis()}_${freshId}.cube")
            val dest = File(lutsDir, safeName)
            dest.writeBytes(rawCube)
            val lutResult = CubeLutParser.parse(
                ByteArrayInputStream(rawCube),
                fallbackTitle = parsed.name,
                id = freshId
            )
            importedLut = lutResult.getOrNull()
            if (importedLut != null) {
                finalLutId = importedLut.id
            }
        }

        ImportedPreset(
            params = parsed.copy(id = freshId, lutId = finalLutId),
            customLut = importedLut
        )
    }

    private fun isUnsafePath(entryName: String): Boolean {
        return entryName.contains("..") ||
            entryName.startsWith("/") ||
            entryName.startsWith("\\") ||
            entryName.contains(":/")
    }

    private fun sanitizeFilename(name: String): String {
        return name.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private fun readCapped(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("Archive entry exceeds maximum size ($maxBytes bytes)")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
