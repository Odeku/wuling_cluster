package org.wulingcluster.theme

import android.graphics.Canvas
import android.graphics.Paint

/** 独立接管灯位于原工作灯上方。外框闪烁时方向盘和感叹号保持点亮。 */
internal class NavTakeoverCanvas {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }

    fun draw(canvas: Canvas, p: M5Tokens, level: Int, elapsedMs: Long) {
        if (level !in 1..3) return
        val urgent = level >= 2
        val color = when {
            urgent -> p.red
            p.day -> 0xFF1063B5.toInt()
            else -> 0xFF62C0FF.toInt()
        }
        val x = NavDriverAssist.CX - 6f
        val y = 151f
        brush.style = Paint.Style.FILL
        brush.color = p.chip
        canvas.drawRoundRect(313f, 128f, 371f, 174f, 12f, 12f, brush)
        brush.color = color
        brush.style = Paint.Style.STROKE
        if (urgent && NavAssistDisplay.blinkPhaseOn(elapsedMs)) {
            brush.strokeWidth = 3f
            canvas.drawRoundRect(313f, 128f, 371f, 174f, 12f, 12f, brush)
        }
        brush.strokeWidth = 3.2f
        canvas.drawCircle(x, y, 15f, brush)
        canvas.drawLine(x - 14f, y - 2f, x + 14f, y - 2f, brush)
        canvas.drawLine(x, y, x, y + 14f, brush)
        brush.strokeWidth = 4f
        canvas.drawLine(360f, y - 10f, 360f, y + 2f, brush)
        brush.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 5f, brush)
        canvas.drawCircle(360f, y + 10f, 2.4f, brush)
    }
}
