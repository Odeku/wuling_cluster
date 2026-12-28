package org.wulingcluster.theme

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Offsets in screen axes. Both extremes reach an edge even after a 90° rotation. */
data class WallpaperGeometry(
    val centerX: Float, val centerY: Float,
    val scaleX: Float, val scaleY: Float,
    val travelX: Float, val travelY: Float,
) {
    companion object {
        fun calculate(style: WallpaperStyle, srcW: Int, srcH: Int, width: Int, height: Int): WallpaperGeometry {
            require(srcW > 0 && srcH > 0 && width > 0 && height > 0)
            val swap = style.rotation % 180 != 0
            val w = if (swap) srcH else srcW
            val h = if (swap) srcW else srcH
            val x = width.toFloat() / w
            val y = height.toFloat() / h
            val scale = when (style.fit) {
                "fit" -> min(x, y)
                "center" -> 1f
                else -> max(x, y)
            }
            val sx = (if (style.fit == "stretch") x else scale) * style.zoom
            val sy = (if (style.fit == "stretch") y else scale) * style.zoom
            val ax = abs(w * sx - width) * .5f
            val ay = abs(h * sy - height) * .5f
            return WallpaperGeometry(
                width * .5f + ax * style.offsetX, height * .5f + ay * style.offsetY,
                if (style.flipX) -sx else sx, if (style.flipY) -sy else sy, ax, ay,
            )
        }
    }
}
