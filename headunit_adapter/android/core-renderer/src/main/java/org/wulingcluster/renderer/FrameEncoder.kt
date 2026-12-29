package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.protocol.Xg10Protocol
import org.wulingcluster.theme.DirtyRects
import org.wulingcluster.theme.PriorityRegions

/** Worker-owned encoder. One NV21 buffer holds the last complete converted frame. */
internal class FrameEncoder(private val bitmap: Bitmap) {
    private class JpegBuffer : ByteArrayOutputStream(96 * 1024) {
        val bytes
            get() = buf
    }

    private val jpegMode = NativeYuvConverter.jpegMode()
    val restartAvailable = jpegMode == 3
    var restart = false
        private set

    var duplicate = false
        private set

    /** Positive = Q100 MCU count, zero = no priority request, -1 = frame-size fallback. */
    var protectedBlocks = 0
        private set

    private val metrics = IntArray(3)
    private val stripFlags = ByteArray(120)
    private var restartBase = false
    private var previousQuality = 0
    private var turbo: ByteArray? = null
    private var jpeg: JpegBuffer? = null
    private var nv21 = ByteArray(0)
    private var nvCurrent = false
    private var cachedWindow: VideoWindow? = null
    private val damage = IntArray(8 * 4)
    private var rectCount = 0
    private var partial = false
    var bytes: ByteArray = ByteArray(0)
        private set

    var length = 0
        private set

    /** Only a complete full-theme conversion can back a scratch-only RGBA canvas. */
    val canUseScratch: Boolean
        get() =
            nvCurrent &&
                jpegMode != 2 &&
                cachedWindow?.let {
                    it.mode == ClusterOutputMode.FULL_THEME &&
                        it.x == 0 &&
                        it.y == 0 &&
                        it.width == bitmap.width &&
                        it.height == bitmap.height
                } == true

    fun invalidate(next: DirtyRects) {
        // Keep a private copy until encoded. A no-op scene update may reuse DirtyRects
        // while the previous frame is still waiting for START or an active source.
        rectCount = if (next.full) 0 else next.count
        if (rectCount > 0) next.coordinates.copyInto(damage, endIndex = rectCount * 4)
        partial = nvCurrent && rectCount > 0
        if (!partial) restartBase = false
        nvCurrent = false
    }

    /** Called only on the owning worker. Do not drop the canonical pixels while projecting. */
    fun releaseCompression() {
        if (restartAvailable && turbo != null) NativeYuvConverter.releaseRestart()
        restartBase = false
        turbo = null
        jpeg = null
        bytes = ByteArray(0)
        length = 0
    }

    private fun convert(window: VideoWindow, track: Boolean): Boolean {
        if (nvCurrent && cachedWindow == window) return true
        val incremental =
            partial &&
                cachedWindow == window &&
                window.x == 0 &&
                window.y == 0 &&
                window.width == bitmap.width &&
                window.height == bitmap.height
        val size = window.width * window.height * 3 / 2
        if (nv21.size != size) nv21 = ByteArray(size)
        nvCurrent =
            NativeYuvConverter.bitmapRgbaToNv21(
                bitmap,
                window.x,
                window.y,
                window.width,
                window.height,
                nv21,
                damage,
                if (incremental) rectCount else 0,
                if (track) stripFlags else null,
                protectColorEdges = window.mode == ClusterOutputMode.FULL_THEME,
            )
        cachedWindow = if (nvCurrent) window else null
        return nvCurrent
    }

    /** Returned bytes remain owned by this encoder and must be consumed synchronously. */
    fun encode(
        window: VideoWindow,
        quality: Int,
        stats: Performance,
        allowRestart: Boolean,
        probe: Boolean,
        priority: PriorityRegions = PriorityRegions(),
        maxBytesExclusive: Int = JpegBudgetController.DEFAULT_MAX_BYTES_EXCLUSIVE,
    ): Boolean {
        val start = System.nanoTime()
        restart = false
        duplicate = false
        protectedBlocks = 0
        val mask = if (window.mode == ClusterOutputMode.FULL_THEME &&
            window.x == 0 && window.y == 0 && window.width == 1280 && window.height == 480
        ) priority.mask else null
        val useRestart =
            mask == null && restartAvailable &&
                allowRestart &&
                window.mode == ClusterOutputMode.FULL_THEME &&
                window.width == 1280 &&
                window.height == 480 &&
                window.x == 0 &&
                window.y == 0 &&
                (probe || rectCount > 0)
        val patch =
            useRestart &&
                !probe &&
                restartBase &&
                previousQuality == quality &&
                cachedWindow == window &&
                partial &&
                !nvCurrent
        restartBase = false
        previousQuality = quality
        if ((mask != null || jpegMode != 2) && !convert(window, patch)) return false
        val converted = System.nanoTime()
        length = 0
        if (mask != null) {
            // All regions must share one JPEG header. Never splice restart segments
            // from a previous, differently quantized picture into this frame.
            val output = turbo ?: ByteArray(Xg10Protocol.MAX_JPEG_BYTES).also { turbo = it }
            length = NativeYuvConverter.encodePriority(nv21, mask, quality, output,
                minOf(output.size, maxBytesExclusive - 1))
            if (length > 0) {
                bytes = output
                protectedBlocks = priority.count
            } else protectedBlocks = -1
            // On overflow keep the ordinary, budget-controlled full-frame path below.
            // A partial JPEG must never be sent, even for a critical lamp update.
        } else if (useRestart || jpegMode == 1 || jpegMode == 2) {
            val output = turbo ?: ByteArray(Xg10Protocol.MAX_JPEG_BYTES).also { turbo = it }
            if (useRestart) {
                length =
                    NativeYuvConverter.encodeRestart(
                        nv21,
                        quality,
                        if (patch) stripFlags else null,
                        output,
                        metrics,
                    )
                restart = length > 0
                restartBase = restart
                if (restart) {
                    duplicate = patch && metrics[2] != 0
                    stats.restart(patch, metrics[0], metrics[1])
                }
            } else {
                length =
                    NativeYuvConverter.encodeTurbo(
                        bitmap,
                        nv21,
                        window.x,
                        window.y,
                        window.width,
                        window.height,
                        quality,
                        output,
                    )
            }
            if (length > 0) bytes = output
        }
        if (length <= 0) {
            if (!convert(window, false)) return false
            val buffer = jpeg ?: JpegBuffer().also { jpeg = it }
            buffer.reset()
            val image = YuvImage(nv21, ImageFormat.NV21, window.width, window.height, null)
            if (!image.compressToJpeg(Rect(0, 0, window.width, window.height), quality, buffer))
                return false
            bytes = buffer.bytes
            length = buffer.size()
        }
        stats.encode(converted - start, System.nanoTime() - converted)
        return true
    }
}
