package org.wulingcluster.renderer

import android.graphics.Bitmap

object NativeYuvConverter {
    init {
        System.loadLibrary("cluster_yuv")
    }

    /**
     * 0 = Android, 1 = experimental YUV, 2 = experimental direct RGBA, 3 = cached restart segments.
     */
    external fun jpegMode(): Int

    /** Baseline 4:2:0, Q100 for nonzero MCUs and the scheduled quality elsewhere. */
    external fun encodePriority(
        nv21: ByteArray,
        mask: ByteArray,
        quality: Int,
        output: ByteArray,
        capacity: Int,
    ): Int

    /** metrics receives the candidate count, recompressed count and identical JPEG flag. */
    external fun encodeRestart(
        nv21: ByteArray,
        quality: Int,
        stripFlags: ByteArray?,
        output: ByteArray,
        metrics: IntArray,
    ): Int

    external fun releaseRestart()

    external fun encodeTurbo(
        bitmap: Bitmap,
        nv21: ByteArray,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        quality: Int,
        output: ByteArray,
    ): Int

    external fun bitmapRgbaToNv21(
        bitmap: Bitmap,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        outNv21: ByteArray,
        damage: IntArray? = null,
        rectCount: Int = 0,
        stripFlags: ByteArray? = null,
        protectColorEdges: Boolean = false,
    ): Boolean
}
