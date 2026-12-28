package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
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
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val iconBounds = RectF()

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
                val side = if (assist.laneChange == 1) -1f else 1f
                drawChange(canvas, p, NavCarPose.CX + side * 89.5f, y, side)
            }
            if (assist.laneDeparture != 0) {
                drawDeparture(canvas, p, NavCarPose.CX - 204f, y, assist.laneDeparture)
            }
            if (assist.rearCollision) drawRearWarning(canvas, p, NavCarPose.CX - 151f, y, underCar = true)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun drawFront(c: Canvas, p: M5Tokens, a: NavAssistDisplay) {
        val target = NavFrontTarget.fromCode(a.targetType)
        val bitmap = target?.icon(a.targetColor)?.bitmap
        val gap = a.followingGap != 0
        val pair = target != null && gap
        val cx = NavCarPose.CX
        val y = layout.frontY
        val stacked = layout.front == NavAssistRoadLayout.Front.STACK
        val side = layout.front == NavAssistRoadLayout.Front.SIDE
        var gapX = cx
        var gapY = y
        if (stacked) {
            // 无车道指引时沿中轴排列。上方目标与下方四档间距之间保留间隙。
            val iconY = if (pair) y - 10.5f else y
            if (bitmap != null) {
                drawTarget(c, bitmap, cx, iconY, if (pair) 26f else 36f)
            } else if (target != null) {
                label.color = p.ink
                c.drawText(target.label, cx, iconY + 5f, label)
            }
            if (pair) gapY += 13f
        } else {
            // 普通车道上方只有 24px；有特殊车道或两行告警时改用右侧状态牌。
            // 右侧固定左边距，三字标签向右扩展，避开辅助变道箭头。
            val title = target?.label ?: "车距"
            val textWidth = title.length * label.textSize
            val width = textWidth + (if (pair) 86f else 50f)
            val left = if (side) cx + (if (pair) 109f else 127f) else cx - width * .5f
            val halfHeight = if (side) 14f else 10.5f
            brush.color = p.chip
            c.drawRoundRect(left, y - halfHeight, left + width, y + halfHeight, 7f, 7f, brush)
            label.color = p.ink
            c.drawText(title, left + 7f + textWidth * .5f, y + 5f, label)
            if (bitmap != null) {
                drawTarget(c, bitmap, left + textWidth + 30f, y, if (side) 24f else 18f)
            }
            gapX = left + width - 22f
        }
        if (gap) {
            val center = gapX
            val top = gapY + 6f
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

    /** 以组件中心为原点，单独显示时不带道路、跟车档位或自车下方的警示线。 */
    fun drawSymbol(c: Canvas, p: M5Tokens, kind: ClusterComponent, a: NavAssistDisplay, elapsedMs: Long) {
        when (kind) {
            ClusterComponent.FRONT_TARGET -> {
                val target = NavFrontTarget.fromCode(a.targetType) ?: return
                val bitmap = target.icon(a.targetColor)?.bitmap
                if (bitmap != null) drawTarget(c, bitmap, 0f, 0f, 60f, 60f) else {
                    label.color = p.ink
                    c.drawText(target.label, 0f, 5f, label)
                }
            }
            ClusterComponent.LANE_CHANGE -> if (a.laneChange != 0 && a.blinkOn(elapsedMs)) {
                drawChange(c, p, 0f, 0f, if (a.laneChange == 1) -1f else 1f)
            }
            ClusterComponent.LANE_DEPARTURE -> if (a.laneDeparture != 0) drawDeparture(c, p, 0f, 0f, a.laneDeparture)
            ClusterComponent.REAR_WARNING -> if (a.rearCollision) drawRearWarning(c, p, 0f, 0f, underCar = false)
            else -> Unit
        }
    }

    /** 目标的原始宽高比各不相同。这里只表示类别与颜色，不表示相对距离。 */
    private fun drawTarget(c: Canvas, bitmap: Bitmap, x: Float, y: Float, height: Float, width: Float = 32f) {
        val scale = minOf(width / bitmap.width, height / bitmap.height)
        val halfW = bitmap.width * scale * .5f
        val halfH = bitmap.height * scale * .5f
        iconBounds.set(x - halfW, y - halfH, x + halfW, y + halfH)
        c.drawBitmap(bitmap, null, iconBounds, iconPaint)
    }

    // 后碰撞使用独立的警示符号，不复用前向识别到的目标类别。
    private fun drawRearCar(c: Canvas, p: M5Tokens, x: Float, y: Float) {
        val half = 13f
        val roof = 9f
        brush.color = p.body
        c.drawRoundRect(x - half - 1f, y - 8.5f, x + half + 1f, y + 9f, 4f, 4f, brush)
        brush.color = p.amber
        c.drawRoundRect(x - roof, y - 8f, x + roof, y + 4f, 3f, 3f, brush)
        c.drawRoundRect(x - half, y - 2f, x + half, y + 6f, 2.5f, 2.5f, brush)
        c.drawRect(x - half + 1f, y + 4f, x - half + 5f, y + 8f, brush)
        c.drawRect(x + half - 5f, y + 4f, x + half - 1f, y + 8f, brush)
        brush.color = p.body
        c.drawRoundRect(x - roof + 2f, y - 6f, x + roof - 2f, y - 2f, 1.6f, 1.6f, brush)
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

    private fun drawChange(c: Canvas, p: M5Tokens, cx: Float, y: Float, side: Float) {
        path.rewind()
        repeat(2) { i ->
            val x = cx + side * (i * 11f - 9.5f)
            path.moveTo(x, y - 8f)
            path.lineTo(x + side * 8f, y)
            path.lineTo(x, y + 8f)
        }
        stroke(c, p.body, 7f)
        stroke(c, blue(p), 4f)
    }

    // 偏离信号只给严重度，不指明侧别。用对称车道符号，避免暗示应向哪侧打方向。
    private fun drawDeparture(c: Canvas, p: M5Tokens, x: Float, y: Float, level: Int) {
        val tone = if (level == 1) p.red else p.amber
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

    private fun drawRearWarning(c: Canvas, p: M5Tokens, x: Float, y: Float, underCar: Boolean) {
        brush.color = p.chip
        c.drawRoundRect(x - 20f, y - 15f, x + 20f, y + 15f, 8f, 8f, brush)
        drawRearCar(c, p, x, y - 4f)
        path.rewind()
        path.moveTo(x - 13f, y + 7f)
        path.quadTo(x, y + 14f, x + 13f, y + 7f)
        if (underCar) repeat(2) { i ->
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
