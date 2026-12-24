package com.reellits.app.lut

import com.reellits.app.core.CubeLut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.UUID

/**
 * Asynchronous parser for Adobe/Resolve .cube 3D LUT files (17^3, 33^3, 65^3).
 */
object CubeLutParser {

    suspend fun parse(
        inputStream: InputStream,
        fallbackTitle: String = "Custom LUT",
        id: String = "custom_${UUID.randomUUID().toString().take(8)}"
    ): Result<CubeLut> = withContext(Dispatchers.Default) {
        runCatching {
            var title = fallbackTitle
            var size = 0
            val domainMin = floatArrayOf(0f, 0f, 0f)
            val domainMax = floatArrayOf(1f, 1f, 1f)
            var data: FloatArray? = null
            var writeIdx = 0

            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line!!.trim()
                    if (raw.isEmpty() || raw.startsWith("#")) continue

                    when {
                        raw.startsWith("TITLE", ignoreCase = true) -> {
                            title = raw.substringAfter(' ')
                                .trim()
                                .removeSurrounding("\"")
                                .ifBlank { fallbackTitle }
                        }
                        raw.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            size = raw.substringAfterLast(' ').trim().toInt()
                            require(size in setOf(17, 33, 65)) {
                                "Unsupported LUT_3D_SIZE=$size (expected 17, 33, or 65)"
                            }
                            data = FloatArray(size * size * size * 3)
                        }
                        raw.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                            val parts = raw.split(WHITESPACE)
                            if (parts.size >= 4) {
                                domainMin[0] = parts[1].toFloat()
                                domainMin[1] = parts[2].toFloat()
                                domainMin[2] = parts[3].toFloat()
                            }
                        }
                        raw.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                            val parts = raw.split(WHITESPACE)
                            if (parts.size >= 4) {
                                domainMax[0] = parts[1].toFloat()
                                domainMax[1] = parts[2].toFloat()
                                domainMax[2] = parts[3].toFloat()
                            }
                        }
                        raw[0].isDigit() || raw[0] == '-' || raw[0] == '.' -> {
                            val target = data
                                ?: throw IllegalArgumentException("LUT_3D_SIZE must appear before data rows")
                            if (writeIdx + 3 <= target.size) {
                                val parts = raw.split(WHITESPACE)
                                if (parts.size >= 3) {
                                    target[writeIdx++] = parts[0].toFloat().coerceIn(0f, 1f)
                                    target[writeIdx++] = parts[1].toFloat().coerceIn(0f, 1f)
                                    target[writeIdx++] = parts[2].toFloat().coerceIn(0f, 1f)
                                }
                            }
                        }
                    }
                }
            }

            val finalData = data ?: throw IllegalArgumentException("Missing LUT_3D_SIZE header")
            require(writeIdx == finalData.size) {
                "Incomplete .cube data: expected ${finalData.size / 3} entries, read ${writeIdx / 3}"
            }

            CubeLut(
                id = id,
                title = title,
                size = size,
                data = finalData,
                domainMin = domainMin,
                domainMax = domainMax,
                isBuiltIn = false
            )
        }
    }

    private val WHITESPACE = Regex("\\s+")
}
