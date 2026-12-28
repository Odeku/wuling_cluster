package org.wulingcluster.theme

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import kotlin.math.roundToInt

/** Width and height are in the display orientation. */
data class WallpaperVideoInfo(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val rotation: Int,
    val mime: String,
) {
    private val scale = minOf(1f, 1280f / maxOf(width, height), 720f / minOf(width, height))
    internal val outputWidth = (width * scale).roundToInt().coerceAtLeast(1)
    internal val outputHeight = (height * scale).roundToInt().coerceAtLeast(1)
}

/** Import and poster operations must run outside the UI and compositor threads. */
object WallpaperVideo {
    fun inspect(file: File): WallpaperVideoInfo = open(file) { _, _, info -> info }

    fun poster(file: File, atMs: Long = 0L): Bitmap {
        val info = inspect(file)
        val extractor = MediaMetadataRetriever()
        try {
            extractor.setDataSource(file.absolutePath)
            // The retriever honours the container display rotation.
            val positionUs = atMs.coerceIn(0, info.durationMs - 1) * 1000
            return requireNotNull(
                extractor.getScaledFrameAtTime(
                    positionUs, MediaMetadataRetriever.OPTION_CLOSEST, info.outputWidth, info.outputHeight,
                )
            ) { "无法读取视频封面，请更换视频或截取位置" }
        } finally {
            extractor.release()
        }
    }

    internal fun <T> open(
        file: File, read: (MediaExtractor, MediaFormat, WallpaperVideoInfo) -> T,
    ): T {
        require(file.isFile && file.length() in 12L..(16L shl 20)) { "视频文件无效或超过 16 MiB" }
        file.inputStream().use { input ->
            val header = ByteArray(12)
            require(input.read(header) == header.size && String(header, 4, 4, Charsets.US_ASCII) == "ftyp" &&
                String(header, 8, 4, Charsets.US_ASCII) !in listOf("qt  ", "3gp4", "3gp5", "3gp6")) {
                "请选择 MP4 格式的视频"
            }
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                val type = extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                type == MediaFormat.MIMETYPE_VIDEO_AVC || type == MediaFormat.MIMETYPE_VIDEO_HEVC ||
                    type == MediaFormat.MIMETYPE_VIDEO_MPEG4
            }
            require(track != null) { "找不到支持的视频轨，请使用 H.264 MP4" }
            val format = extractor.getTrackFormat(track)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            require(minOf(width, height) in 1..1088 && maxOf(width, height) <= 1920) {
                "壁纸视频长边不能超过 1920，短边不能超过 1088"
            }
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION))
                format.getInteger(MediaFormat.KEY_ROTATION) else 0
            require(rotation in setOf(0, 90, 180, 270)) { "视频旋转角度无效" }
            val swap = rotation == 90 || rotation == 270
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else 0L
            require(durationUs in 1..Long.MAX_VALUE / 1000) { "视频时长无效" }
            val info = WallpaperVideoInfo(
                if (swap) height else width, if (swap) width else height,
                (durationUs + 999) / 1000, rotation, requireNotNull(format.getString(MediaFormat.KEY_MIME)),
            )
            extractor.selectTrack(track) // Never select, decode or request focus for the audio track.
            require(extractor.sampleTime >= 0 && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) {
                "视频轨为空或不支持播放"
            }
            return read(extractor, format, info)
        } finally {
            extractor.release()
        }
    }
}
