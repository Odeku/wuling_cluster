package org.wulingcluster.theme

import android.graphics.Canvas
import android.graphics.Paint

/** 独立接管灯位于原工作灯上方。外框闪烁时方向盘和感叹号保持点亮。 */
internal class NavTakeoverCanvas {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }

    fun draw(
        canvas: Canvas, p: M5Tokens, level: Int, elapsedMs: Long,
        cx: Float = NavDriverAssist.CX, cy: Float = 151f,
    ) {
        if (level !in 1..3) return
        val urgent = level >= 2
        val color = when {
            urgent -> p.red
            p.day -> 0xFF1063B5.toInt()
            else -> 0xFF62C0FF.toInt()
        }
        val x = cx - 6f
        val y = cy
        PriorityRegions.mark(canvas, cx - 31f, y - 25f, cx + 31f, y + 25f)
        brush.style = Paint.Style.FILL
        brush.color = p.chip
        canvas.drawRoundRect(cx - 29f, y - 23f, cx + 29f, y + 23f, 12f, 12f, brush)
        brush.color = color
        brush.style = Paint.Style.STROKE
        // 整数中心配 4px 线宽，外框和轮辐都对齐像素，闪烁仍只作用在外框。
        brush.strokeWidth = 4f
        if (urgent && NavAssistDisplay.blinkPhaseOn(elapsedMs)) {
            canvas.drawRoundRect(cx - 29f, y - 23f, cx + 29f, y + 23f, 12f, 12f, brush)
        }
        canvas.drawCircle(x, y, 15f, brush)
        canvas.drawLine(x - 14f, y - 2f, x + 14f, y - 2f, brush)
        canvas.drawLine(x, y, x, y + 14f, brush)
        canvas.drawLine(cx + 18f, y - 10f, cx + 18f, y + 2f, brush)
        brush.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 5f, brush)
        canvas.drawCircle(cx + 18f, y + 10f, 3f, brush)
    }
}
