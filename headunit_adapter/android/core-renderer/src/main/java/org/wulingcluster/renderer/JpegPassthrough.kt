package org.wulingcluster.renderer

import org.wulingcluster.protocol.Xg10Protocol
import org.wulingcluster.sdk.LayerSpec

/** Only the simple single-scan JFIF subset used by the cluster may bypass re-encoding. */
internal object JpegPassthrough {
    fun matchesLayer(spec: LayerSpec, width: Int, height: Int) =
        spec.visible &&
            spec.alpha == 1f &&
            spec.cornerRadius == 0f &&
            spec.x >= 0 &&
            spec.y >= 0 &&
            spec.x % 2 == 0 &&
            spec.y % 2 == 0 &&
            spec.width in 32..width &&
            spec.height in 32..height &&
            spec.width % 16 == 0 &&
            spec.height % 16 == 0 &&
            spec.x <= width - spec.width &&
            spec.y <= height - spec.height

    fun compatible(data: ByteArray, width: Int, height: Int): Boolean {
        fun u(i: Int) = data[i].toInt() and 255
        fun word(i: Int) = (u(i) shl 8) or u(i + 1)
        if (
            data.size !in 16..Xg10Protocol.MAX_JPEG_BYTES ||
                word(0) != 0xffd8 ||
                word(data.size - 2) != 0xffd9
        )
            return false
        var p = 2
        var frame = false
        var quant = 0
        var huffman = 0
        while (p + 4 <= data.size - 2) {
            if (u(p) != 255) return false
            val marker = u(p + 1)
            val len = word(p + 2)
            val end = p + 2 + len
            if (len < 2 || end > data.size - 2) return false
            p += 4
            when (marker) {
                0xe0 ->
                    if (len != 16 || word(p) != 0x4a46 || word(p + 2) != 0x4946 || u(p + 4) != 0)
                        return false
                0xdb ->
                    while (p < end) {
                        if (end - p < 65 || u(p) > 1) return false
                        quant = quant or (1 shl u(p))
                        p += 65
                    }
                0xc4 ->
                    while (p < end) {
                        if (end - p < 17 || u(p) and 0xee != 0) return false
                        val id = u(p++)
                        huffman = huffman or (1 shl ((id shr 3) or (id and 1)))
                        var values = 0
                        var space = 1
                        repeat(16) {
                            val n = u(p++)
                            space = 2 * space - n
                            if (space <= 0) return false
                            values += n
                        }
                        if (values !in 1..256 || values > end - p) return false
                        p += values
                    }
                0xc0 -> {
                    if (
                        frame ||
                            len != 17 ||
                            u(p) != 8 ||
                            word(p + 1) != height ||
                            word(p + 3) != width ||
                            u(p + 5) != 3 ||
                            word(p + 6) != 0x0122 ||
                            u(p + 8) != 0 ||
                            word(p + 9) != 0x0211 ||
                            u(p + 11) != 1 ||
                            word(p + 12) != 0x0311 ||
                            u(p + 14) != 1
                    )
                        return false
                    frame = true
                }
                0xda -> {
                    if (
                        !frame ||
                            quant != 3 ||
                            huffman != 15 ||
                            len != 12 ||
                            end >= data.size - 2 ||
                            u(p) != 3 ||
                            word(p + 1) != 0x0100 ||
                            word(p + 3) != 0x0211 ||
                            word(p + 5) != 0x0311 ||
                            u(p + 7) != 0 ||
                            u(p + 8) != 63 ||
                            u(p + 9) != 0
                    )
                        return false
                    // Reject another scan, embedded EOI, or unexpected marker in the entropy
                    // stream.
                    p = end
                    while (p < data.size - 2) if (u(p++) == 255 && u(p++) != 0) return false
                    return p == data.size - 2
                }
                else -> return false
            }
            p = end
        }
        return false
    }
}
