package com.reellits.app.core

/**
 * Pure Kotlin contract for a 3D color lookup table.
 * Intentionally free of Android and OpenGL imports so heavy modules
 * can be swapped to Rust/Vulkan without changing the app shell.
 */
class CubeLut(
    val id: String,
    val title: String,
    val size: Int,
    /** Interleaved RGB float values in [0, 1], length == size * size * size * 3, R fastest. */
    val data: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val isBuiltIn: Boolean = false
) {
    init {
        require(size in setOf(17, 33, 65)) { "Unsupported LUT size: $size (expected 17, 33, or 65)" }
        val expected = size * size * size * 3
        require(data.size == expected) { "LUT data size mismatch: expected $expected, got ${data.size}" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CubeLut) return false
        return id == other.id && size == other.size && data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + size
        result = 31 * result + data.contentHashCode()
        return result
    }
}
