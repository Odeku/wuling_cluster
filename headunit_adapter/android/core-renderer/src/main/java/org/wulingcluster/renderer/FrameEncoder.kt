package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.protocol.Xg10Protocol
import org.wulingcluster.theme.DirtyRects

/**
 * Worker-owned encoder. JPEGs are always complete. Only the input pixel conversion is incremental.
 */
internal class FrameEncoder(private val bitmap: Bitmap) {
    private class JpegBuffer : ByteArrayOutputStream(96 * 1024) {
        val bytes
            get() = buf
    }

    private val jpegMode = NativeYuvConverter.jpegMode()
    private val turbo = if (jpegMode != 0) ByteArray(Xg10Protocol.MAX_JPEG_BYTES) else null
    private val jpeg = JpegBuffer()
    private val nv21 = ByteArray(bitmap.width * bitmap.height * 3 / 2)
    private var nvCurrent = false
    private var partialConversion = false
    private var cachedWindow: VideoWindow? = null
    var bytes: ByteArray = jpeg.bytes
        private set

    var length = 0
        private set

    fun invalidate(damage: DirtyRects) {
        // Damage is relative to the immediately preceding canvas. It may have been
        // preview-only, or rendered while START was still awaiting its ACK.
        partialConversion = nvCurrent && !damage.full
        nvCurrent = false
    }

    private fun convert(window: VideoWindow, damage: DirtyRects): Boolean {
        if (nvCurrent && cachedWindow == window) return true
        val partial =
            partialConversion &&
                cachedWindow == window &&
                window.x == 0 &&
                window.y == 0 &&
                window.width == bitmap.width &&
                window.height == bitmap.height
        nvCurrent =
            NativeYuvConverter.bitmapRgbaToNv21(
                bitmap,
                window.x,
                window.y,
                window.width,
                window.height,
                nv21,
                damage.coordinates,
                if (partial) damage.count else 0,
            )
        cachedWindow = if (nvCurrent) window else null
        return nvCurrent
    }

    /** The returned bytes remain owned by this encoder and must be consumed synchronously. */
    fun encode(window: VideoWindow, quality: Int, damage: DirtyRects, stats: Performance): Boolean {
        val start = System.nanoTime()
        if (jpegMode != 2 && !convert(window, damage)) return false
        val converted = System.nanoTime()
        length =
            if (turbo != null)
                NativeYuvConverter.encodeTurbo(
                    bitmap,
                    nv21,
                    window.x,
                    window.y,
                    window.width,
                    window.height,
                    quality,
                    turbo,
                )
            else 0
        if (length > 0 && turbo != null) {
            bytes = turbo
        } else {
            if (!convert(window, damage)) return false
            jpeg.reset()
            val image = YuvImage(nv21, ImageFormat.NV21, window.width, window.height, null)
            if (!image.compressToJpeg(Rect(0, 0, window.width, window.height), quality, jpeg))
                return false
            bytes = jpeg.bytes
            length = jpeg.size()
        }
        stats.encode(converted - start, System.nanoTime() - converted)
        return true
    }
}
