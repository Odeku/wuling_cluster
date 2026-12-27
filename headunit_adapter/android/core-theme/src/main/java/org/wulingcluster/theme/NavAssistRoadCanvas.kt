package org.wulingcluster.theme

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface

/** 自车后轮位置不动。车头前优先保留原车文字和高德指引，不把跟车目标画进相邻车道。 */
internal class NavAssistRoadLayout {
    enum class Front { STACK, ROW, SIDE }

    var front = Front.STACK
        private set
    var frontY = 0f
        private set
    var flankTop = 0f
        private set
    val flankY get() = (flankTop + NavCarPose.GROUND_Y) / 2f

    fun update(messageBottom: Float, lanes: RoadMarkingLayout?) {
        val end = lanes?.firstMarkingTop ?: NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y
        flankTop = maxOf(NavCarPose.NOSE_Y, messageBottom + 3f, (lanes?.arrowBottom ?: ROAD_TOP) + 4f)
        front = when {
            end - messageBottom >= 46f -> Front.STACK
            end - messageBottom >= 24f -> Front.ROW
            else -> Front.SIDE
        }
        frontY = if (front == Front.SIDE) flankY else (messageBottom + end) * .5f
    }
}

/**
 * 原车辅助线只画在车身两侧，和上方高德车道箭头分区。不从高德路线推断辅助驾驶状态，
 * 不把间距档位换算成米数。所有位置固定在车身坐标系内，不随道路动画或车速滚动。
 */
internal class NavAssistRoadCanvas {
    private val layout = NavAssistRoadLayout()
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = 14f
        textAlign = Paint.Align.CENTER
    }
    private val path = Path()

    fun draw(
        canvas: Canvas, p: M5Tokens, assist: NavAssistDisplay, messageBottom: Float,
        roadWithLanes: F510sNavRoadCanvas?, nowElapsedMs: Long,
    ) {
        if (!assist.hasRoadGraphics) return
        layout.update(messageBottom, roadWithLanes?.layout)
        val save = canvas.save()
        try {
            if (!canvas.clipRect(ROAD_LEFT, ROAD_TOP, ROAD_RIGHT, ROAD_BOTTOM)) return
            val y = layout.flankY
            if (assist.targetType != 0 || assist.followingGap != 0) drawFront(canvas, p, assist)
            drawLane(canvas, p, -1f, assist.leftLineType, assist.leftLineColor)
            drawLane(canvas, p, 1f, assist.rightLineType, assist.rightLineColor)
            if (assist.laneChange != 0 && assist.blinkOn(nowElapsedMs)) {
                drawChange(canvas, p, y, if (assist.laneChange == 1) -1f else 1f)
            }
            if (assist.laneDeparture != 0) {
                drawDeparture(canvas, p, y, if (assist.laneDeparture == 1) p.red else p.amber)
            }
            if (assist.rearCollision) drawRearWarning(canvas, p, y)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun drawFront(c: Canvas, p: M5Tokens, a: NavAssistDisplay) {
        val target = a.targetType != 0
        val gap = a.followingGap != 0
        val pair = target && gap
        val cx = NavCarPose.CX
        val y = layout.frontY
        val stacked = layout.front == NavAssistRoadLayout.Front.STACK
        val side = layout.front == NavAssistRoadLayout.Front.SIDE
        val x = if (side) cx + 184f else cx
        val dy = if (pair && stacked) 10f else 0f
        val dx = if (pair && !stacked) 17f else 0f
        if (side) {
            // 空间不足时把目标及间距组合成有明确标签的状态牌，避免误读为右侧相邻车辆。
            val width = if (pair) 114f else 78f
            val left = x - width * .5f - 18f
            brush.color = p.chip
            c.drawRoundRect(left, y - 14f, left + width, y + 14f, 8f, 8f, brush)
            label.color = p.sub
            c.drawText(if (target) "前车" else "车距", left + 21f, y + 5f, label)
        } else if (!stacked) {
            val half = if (pair) 37f else 20f
            brush.color = p.chip
            c.drawRoundRect(x - half, y - 10.5f, x + half, y + 10.5f, 6f, 6f, brush)
        }
        if (target) {
            val tint = when (a.targetColor) {
                1 -> blue(p)
                2 -> p.amber
                3 -> if (p.day) 0xFFAD3D00.toInt() else 0xFFFF9550.toInt()
                4 -> p.red
                else -> p.mute
            }
            drawTarget(c, p, x - dx, y - dy, a.targetType, tint)
        }
        if (gap) {
            val center = x + dx
            val top = y + dy + 6f
            val width = if (stacked) 20f else 14f
            // 第一档贴近自车，逐级向远端点亮。空档保留暗轨。
            for (i in 0..3) {
                val half = width - i * 1.5f
                val bar = top - i * 4f
                brush.color = p.body
                c.drawRoundRect(center - half - 1f, bar - 2f, center + half + 1f, bar + 2f, 2f, 2f, brush)
                brush.color = if (i < a.followingGap) blue(p) else p.track
                c.drawRoundRect(center - half, bar - 1.3f, center + half, bar + 1.3f, 1.3f, 1.3f, brush)
            }
        }
    }

    /** 原车未给出左右偏移和实际距离。这里只画正后视识别符号，位置与大小均不表示距离。 */
    private fun drawTarget(c: Canvas, p: M5Tokens, x: Float, y: Float, type: Int, tint: Int) {
        val car = type == 1
        val half = if (car) 13f else 10f
        val roof = if (car) 9f else half
        brush.color = p.body
        c.drawRoundRect(x - half - 1f, y - 8.5f, x + half + 1f, y + 9f, 4f, 4f, brush)
        brush.color = tint
        c.drawRoundRect(x - roof, y - 8f, x + roof, y + 4f, 3f, 3f, brush)
        c.drawRoundRect(x - half, y - 2f, x + half, y + 6f, 2.5f, 2.5f, brush)
        c.drawRect(x - half + 1f, y + 4f, x - half + 5f, y + 8f, brush)
        c.drawRect(x + half - 5f, y + 4f, x + half - 1f, y + 8f, brush)
        brush.color = p.body
        if (type == 2) {
            c.drawRect(x - .7f, y - 7f, x + .7f, y + 3f, brush)
        } else {
            c.drawRoundRect(x - roof + 2f, y - 6f, x + roof - 2f, y - 2f, 1.6f, 1.6f, brush)
        }
        c.drawRect(x - half + 1.5f, y, x - half + 6f, y + 2.5f, brush)
        c.drawRect(x + half - 6f, y, x + half - 1.5f, y + 2.5f, brush)
    }

    private fun drawLane(c: Canvas, p: M5Tokens, side: Float, type: Int, color: Int) {
        if (type == 0) return
        val tone = when (color) {
            1 -> blue(p)
            2 -> p.amber
            3 -> p.red
            else -> p.mute
        }
        val top = layout.flankTop + 2f
        val height = NavCarPose.GROUND_Y - top
        // 两行文字加特殊车道时只有 30px。两根 6px 宽的圆头之间仍要留出实质空隙。
        val count = when {
            type == 1 -> 1
            height < 44f -> 2
            else -> 3
        }
        val gap = 9f
        val dash = (height - gap * (count - 1)) / count
        path.rewind()
        for (i in 0 until count) {
            val a = i * (dash + gap)
            val b = a + dash
            path.moveTo(NavCarPose.CX + side * (54f + 13f * a / height), top + a)
            path.lineTo(NavCarPose.CX + side * (54f + 13f * b / height), top + b)
        }
        stroke(c, p.body, 6f)
        stroke(c, tone, 3.5f)
    }

    private fun drawChange(c: Canvas, p: M5Tokens, y: Float, side: Float) {
        path.rewind()
        repeat(2) { i ->
            val x = NavCarPose.CX + side * (80f + i * 11f)
            path.moveTo(x, y - 8f)
            path.lineTo(x + side * 8f, y)
            path.lineTo(x, y + 8f)
        }
        stroke(c, p.body, 7f)
        stroke(c, blue(p), 4f)
    }

    // 偏离信号只给严重度，不指明侧别。用对称车道符号，避免暗示应向哪侧打方向。
    private fun drawDeparture(c: Canvas, p: M5Tokens, y: Float, tone: Int) {
        val x = NavCarPose.CX - 204f
        brush.color = p.chip
        c.drawRoundRect(x - 20f, y - 15f, x + 20f, y + 15f, 8f, 8f, brush)
        path.rewind()
        path.moveTo(x - 8f, y - 9f)
        path.lineTo(x - 14f, y + 9f)
        path.moveTo(x + 8f, y - 9f)
        path.lineTo(x + 14f, y + 9f)
        path.moveTo(x, y - 8f)
        path.lineTo(x, y + 2f)
        stroke(c, tone, 3.5f)
        brush.color = tone
        c.drawCircle(x, y + 7.5f, 2f, brush)
    }

    private fun drawRearWarning(c: Canvas, p: M5Tokens, y: Float) {
        val x = NavCarPose.CX - 151f
        brush.color = p.chip
        c.drawRoundRect(x - 20f, y - 15f, x + 20f, y + 15f, 8f, 8f, brush)
        drawTarget(c, p, x, y - 4f, 1, p.amber)
        path.rewind()
        path.moveTo(x - 13f, y + 7f)
        path.quadTo(x, y + 14f, x + 13f, y + 7f)
        repeat(2) { i ->
            val row = NavCarPose.GROUND_Y + 1f + i * 4f
            path.moveTo(NavCarPose.CX - 24f, row)
            path.quadTo(NavCarPose.CX, row + 5f, NavCarPose.CX + 24f, row)
        }
        stroke(c, p.body, 4f)
        stroke(c, p.amber, 2.5f)
    }

    private fun stroke(c: Canvas, color: Int, width: Float) {
        line.color = color
        line.strokeWidth = width
        c.drawPath(path, line)
    }

    private fun blue(p: M5Tokens) = if (p.day) 0xFF005AAA.toInt() else 0xFF50BCFF.toInt()
}
