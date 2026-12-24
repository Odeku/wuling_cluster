package org.wulingcluster.renderer

import android.graphics.Bitmap

object NativeYuvConverter {
    init {
        System.loadLibrary("cluster_yuv")
    }

    /** 0 = Android, 1 = experimental YUV, 2 = experimental direct RGBA. */
    external fun jpegMode(): Int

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
    ): Boolean
}
