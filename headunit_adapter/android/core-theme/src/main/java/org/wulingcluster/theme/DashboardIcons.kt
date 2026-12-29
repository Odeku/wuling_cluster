package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import kotlin.math.roundToInt
import org.wulingcluster.theme.F510sSafetyOverlayRenderer as Bar

/** 实例跟随各自的画布缓存。用完整源图和整数目标矩形，避免资源密度和半像素平移引入二次采样。 */
internal class DashboardIcons {
    private val dst = Rect()
    private val original = Paint(Paint.FILTER_BITMAP_FLAG)

    // 原车单色灯保留原图 alpha。日间压低亮度，夜间补足纯红、纯蓝在深底上的亮度反差。
    private fun tint(rgb: Int) = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = PorterDuffColorFilter(rgb, PorterDuff.Mode.SRC_IN)
    }

    private val greenDay = tint(0xFF00793C.toInt())
    private val greenNight = tint(0xFF39E65E.toInt())
    private val redDay = tint(0xFFCE1020.toInt())
    private val redNight = tint(0xFFFF4B45.toInt())
    private val amberDay = tint(0xFFA95A00.toInt())
    private val amberNight = tint(0xFFFFAF25.toInt())
    private val blueNight = tint(0xFF488DFF.toInt())
    private val blueDay = tint(0xFF0068B6.toInt())
    private val grayDay = tint(0xFF656A72.toInt())

    private fun activePaint(accent: Int, day: Boolean) = when (accent) {
        Bar.COLOR_SEMANTIC_GREEN -> if (day) greenDay else greenNight
        Bar.COLOR_M_RED -> if (day) redDay else redNight
        Bar.COLOR_SEMANTIC_AMBER -> if (day) amberDay else amberNight
        Bar.COLOR_M_BLUE -> if (day) original else blueNight
        Bar.COLOR_SEMANTIC_GRAY -> if (day) grayDay else original
        else -> original
    }

    fun lamp(
        c: Canvas, b: Bitmap, x: Int, y: Int, w: Int, h: Int, accent: Int?, day: Boolean,
        dim: Paint? = null,
    ) {
        val paint = dim ?: if (accent == null) original else activePaint(accent, day)
        fit(c, b, x, y, w, h, paint, allowUpscale = true, protect = true)
    }

    /** 白底上压暗浅色样式，保留灰色待机和蓝色工作的区别。 */
    fun assist(c: Canvas, art: AssistArtwork, cx: Int, cy: Int, day: Boolean): Boolean {
        val bitmap = art.bitmap ?: return false
        if (bitmap.isRecycled) return false
        val paint = when (art) {
            AssistArtwork.CRUISE -> if (day) greenDay else greenNight
            AssistArtwork.SET_LV01 -> if (day) original else blueNight
            AssistArtwork.WHEEL_B, AssistArtwork.SET_BLUE -> if (day) blueDay else original
            AssistArtwork.WHEEL_G, AssistArtwork.SET_GRAY -> if (day) grayDay else original
            AssistArtwork.WHEEL_P -> original
        }
        val size = NavDriverAssist.SIZE.toInt()
        fit(c, bitmap, cx - size / 2, cy - size / 2, size, size, paint, protect = true)
        return true
    }

    fun fit(
        c: Canvas, b: Bitmap, x: Int, y: Int, w: Int, h: Int,
        paint: Paint = original, allowUpscale: Boolean = false, protect: Boolean = false,
    ) {
        if (w <= 0 || h <= 0) return
        val fit = minOf(w.toFloat() / b.width, h.toFloat() / b.height)
        val scale = if (allowUpscale) fit else minOf(1f, fit)
        val width = (b.width * scale).roundToInt().coerceAtLeast(1)
        val height = (b.height * scale).roundToInt().coerceAtLeast(1)
        val left = x + (w - width) / 2
        val top = y + (h - height) / 2
        dst.set(left, top, left + width, top + height)
        // 顶栏、独立灯、巡航和设定环均取最终等比缩放后的范围，不包含组件留白。
        if (protect) PriorityRegions.mark(c, left.toFloat(), top.toFloat(), dst.right.toFloat(), dst.bottom.toFloat())
        c.drawBitmap(b, null, dst, paint)
    }
}
