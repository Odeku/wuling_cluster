package org.wulingcluster.theme

import android.graphics.Typeface
import java.io.File
import java.io.RandomAccessFile

/** Android's createFromFile may silently substitute DEFAULT for an invalid font. */
object FontAsset {
    internal fun extension(file: File): String {
        require(file.length() in 12L..16L * 1024 * 1024) { "字体文件大小无效" }
        return RandomAccessFile(file, "r").use { src ->
            val ext =
                when (src.readInt()) {
                    0x00010000,
                    0x74727565 -> "ttf"
                    0x4f54544f -> "otf"
                    else -> throw IllegalArgumentException("仅支持有效的 TTF 或 OTF 字体")
                }
            val count = src.readUnsignedShort()
            require(count in 1..4095 && 12L + 16L * count <= src.length()) { "字体目录不完整" }
            src.seek(12)
            val tables = mutableMapOf<String, Long>()
            repeat(count) {
                val name = ByteArray(4).also { src.readFully(it) }.toString(Charsets.US_ASCII)
                src.readInt()
                val start = src.readInt().toLong()
                val size = src.readInt().toLong()
                require(
                    start >= 12L + 16L * count &&
                        size >= 0 &&
                        start + size <= src.length() &&
                        tables.put(name, size) == null
                ) {
                    "字体数据损坏"
                }
            }
            require(
                (tables["head"] ?: 0) >= 54 &&
                    (tables["maxp"] ?: 0) >= 6 &&
                    (tables["cmap"] ?: 0) >= 4 &&
                    "hmtx" in tables &&
                    "hhea" in tables &&
                    (("glyf" in tables && "loca" in tables) || "CFF " in tables || "CFF2" in tables)
            ) {
                "字体缺少必要的字形或字符映射"
            }
            ext
        }
    }

    fun load(file: File): Typeface {
        extension(file)
        return requireNotNull(Typeface.Builder(file).build()) { "系统无法解析此字体" }
    }
}
