package org.wulingcluster.renderer

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.LayerSpec

class JpegPassthroughTest {
    private fun jpeg() = javaClass.getResourceAsStream("/solid-420.jpg")!!.use { it.readBytes() }

    @Test
    fun validateDimensionsSamplingTablesAndScan() {
        val bytes = jpeg()
        fun accepts(b: ByteArray) = JpegPassthrough.compatible(b, 32, 32)
        assertTrue(accepts(bytes))
        assertFalse(JpegPassthrough.compatible(bytes, 640, 384))
        val sof =
            bytes.indices.first { bytes[it] == (-1).toByte() && bytes[it + 1] == 0xc0.toByte() }
        assertFalse(accepts(bytes.clone().apply { this[sof + 1] = 0xc2.toByte() }))
        assertFalse(accepts(bytes.clone().apply { this[sof + 11] = 0x11 }))
        assertFalse(accepts(bytes.clone().apply { this[sof + 2] = 0x7f }))
        assertFalse(
            accepts(
                bytes.clone().apply {
                    this[size - 6] = (-1).toByte()
                    this[size - 5] = 0xd9.toByte()
                }
            )
        )
        assertFalse(accepts(bytes + byteArrayOf(1)))
        assertFalse(accepts(ByteArray(393217)))
        for (length in bytes.indices) assertFalse(accepts(bytes.copyOf(length)))
    }

    @Test
    fun exactUnblendedWindowOnly() {
        val spec = LayerSpec("map", cornerRadius = 0f)
        fun eligible(s: LayerSpec) = JpegPassthrough.matchesLayer(s, 1280, 480)
        assertTrue(eligible(spec))
        assertFalse(eligible(spec.copy(alpha = .9f)))
        assertFalse(eligible(spec.copy(cornerRadius = 12f)))
        assertFalse(eligible(spec.copy(visible = false)))
        assertFalse(eligible(spec.copy(x = 321)))
        assertFalse(eligible(spec.copy(height = 422)))
        assertFalse(eligible(spec.copy(y = 180)))
    }
}
