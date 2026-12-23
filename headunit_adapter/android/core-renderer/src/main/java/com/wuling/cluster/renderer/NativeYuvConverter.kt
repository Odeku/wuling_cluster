package com.wuling.cluster.renderer

import android.graphics.Bitmap

object NativeYuvConverter {
    init {
        System.loadLibrary("cluster_yuv")
    }

    external fun bitmapRgbaToNv21(
        bitmap: Bitmap,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        outNv21: ByteArray,
    ): Boolean
}
