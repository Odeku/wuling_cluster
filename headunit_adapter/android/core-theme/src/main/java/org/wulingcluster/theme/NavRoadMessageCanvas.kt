package org.wulingcluster.theme

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import org.wulingcluster.sdk.StandardVehicleState

/** 路面上沿到车头只有 55px。按实际字宽排版，不截断原厂的操作指令。 */
internal class NavRoadMessageCanvas {
    private val state = RoadMessageState()
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val ink = Rect()
    private val first = Line()
    private val second = Line()
    private var compact = false
    private var sideBySide = false
    private var top = ROAD_TOP
    private var height = 0f
    private var halfWidth = 0f
    private var bottom = ROAD_TOP

    /** 车道标记从返回的下边界之后开始。无消息时不改变原布局。 */
    fun prepare(vehicle: StandardVehicleState, lanes: Boolean): Float {
        if (!state.update(vehicle) && lanes == compact) return bottom
        compact = lanes
        val hasVehicle = state.vehicle.isNotEmpty()
        val hasAssist = state.assist.isNotEmpty()
        if (!hasVehicle && !hasAssist) {
            bottom = ROAD_TOP
            return bottom
        }
        val both = hasVehicle && hasAssist
        val text = if (hasVehicle) state.vehicle else state.assist
        val tone = if (hasVehicle) state.vehicleTone else state.assistTone
        val split = if (both || compact) -1 else text.indexOf('\n')
        // 有真实车道时尽量并排，避免两条短提示把车模和车道箭头挤小。
        sideBySide = both && compact && fitsPair(text, state.assist)
        val twoRows = (both && !sideBySide) || split >= 0
        val size = when {
            twoRows -> if (compact) 16f else 19f
            else -> if (compact) 18f else 23f
        }
        height = when {
            twoRows -> if (compact) 19f else 23f
            else -> if (compact) 22f else 32f
        }
        top = if (compact) ROAD_TOP else if (twoRows) ROAD_TOP + 2f else ROAD_TOP + 6f
        bottom = top + if (twoRows) 2f * height else height
        first.set(if (split >= 0) text.substring(0, split) else text, tone, size)
        when {
            both -> second.set(state.assist, state.assistTone, size)
            split >= 0 -> second.set(text.substring(split + 1), tone, size)
            else -> second.clear()
        }
        val width = if (sideBySide) first.width + GAP + second.width else maxOf(first.width, second.width)
        halfWidth = width * 0.5f + 12f
        return bottom
    }

    private fun fitsPair(vehicle: String, assist: String): Boolean {
        if ('\n' in vehicle || '\n' in assist) return false
        label.textSize = 18f
        return label.measureText(vehicle) + GAP + label.measureText(assist) <= MAX_WIDTH
    }

    private inner class Line {
        var text = ""
        var width = 0f
        private var size = 0f
        private var offset = 0f
        private var tone = RoadMessageTone.VEHICLE

        fun clear() {
            text = ""
            width = 0f
        }

        fun set(raw: String, color: RoadMessageTone, preferred: Float) {
            text = raw.replace('\n', ' ')
            tone = color
            label.textSize = preferred
            val measured = label.measureText(text)
            if (measured > MAX_WIDTH) label.textSize *= MAX_WIDTH / measured
            label.getTextBounds(text, 0, text.length, ink)
            size = label.textSize
            width = label.measureText(text)
            offset = -ink.exactCenterY()
        }

        fun draw(canvas: Canvas, p: M5Tokens, cx: Float, cy: Float) {
            label.color = when (tone) {
                RoadMessageTone.VEHICLE -> p.ink
                RoadMessageTone.ASSIST -> p.ice
                RoadMessageTone.CHARGE -> p.green
                RoadMessageTone.URGENT -> if (p.day) p.red else 0xFFFF848A.toInt()
            }
            label.textSize = size
            canvas.drawText(text, cx, cy + offset, label)
        }
    }

    fun draw(canvas: Canvas, p: M5Tokens) {
        if (bottom <= ROAD_TOP) return
        // 实色衬底隔开运动虚线、前照灯光束和字形，处于同一帧的两条提示不轮播。
        brush.color = p.chip
        val x = NavCarPose.CX
        canvas.drawRoundRect(x - halfWidth, top, x + halfWidth, bottom, 8f, 8f, brush)
        val y = top + height * 0.5f
        if (sideBySide) {
            val divider = x + (first.width - second.width) * 0.5f
            brush.color = p.sub
            canvas.drawRect(divider - 0.5f, y - 7f, divider + 0.5f, y + 7f, brush)
            first.draw(canvas, p, x - (second.width + GAP) * 0.5f, y)
            second.draw(canvas, p, x + (first.width + GAP) * 0.5f, y)
        } else {
            first.draw(canvas, p, x, y)
            if (second.text.isNotEmpty()) second.draw(canvas, p, x, y + height)
        }
    }

    private companion object {
        const val MAX_WIDTH = ROAD_RIGHT - ROAD_LEFT - 26f
        const val GAP = 24f
    }
}
