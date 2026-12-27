package org.wulingcluster.theme

import kotlin.math.abs
import org.wulingcluster.sdk.NavGuideData
import org.wulingcluster.sdk.NavManeuverVectorData

data class NavVisualGuidance(
    val glyph: NavTurnGlyph?,
    val vector: NormalizedManeuverSet?,
    val arrowRoad: Int,
    val turn: Float,
) {
    /** 仅当通过新旧图标与矢量冲突裁决并产出可信转向语义时为 true。 */
    val trusted: Boolean
        get() = glyph != null
}

internal object F510sNavVisualGeometry {
    private val neutral = NavVisualGuidance(null, null, -1, 0f)
    private val straightOnly = NavVisualGuidance(NavTurnGlyph.STRAIGHT, null, -1, 0f)
    private const val MIN_TRAVEL = 0.08f

    /** 两个 ID 必须来自同一份引导。未知编码不是反向证据，也不能用路名或出口名猜方向。 */
    fun guideGlyph(guide: NavGuideData?): NavTurnGlyph? {
        if (guide == null) return null
        val modern = knownGlyph(guide.newTurnIcon)
        val legacy = knownGlyph(guide.turnIcon)
        if (modern != null && legacy != null && modern != legacy &&
            lateralSide(modern) * lateralSide(legacy) <= 0
        ) return null
        val glyph = modern ?: legacy
        if (guide.roundAboutNum <= 0) return glyph
        if (guide.turnIcon <= 0 && guide.newTurnIcon <= 0) return NavTurnGlyph.ROUNDABOUT
        return glyph?.takeIf { it == NavTurnGlyph.ROUNDABOUT }
    }

    fun resolveVisualGuidance(guide: NavGuideData?, vector: NormalizedManeuverSet?): NavVisualGuidance {
        val glyph = guideGlyph(guide) ?: return neutral
        val straight = glyph == NavTurnGlyph.STRAIGHT
        val uTurnSide = targetUTurnSideFor(glyph)
        val turn = turnDirection(glyph)
        val iconOnly = if (straight) straightOnly else NavVisualGuidance(glyph, null, -1, turn)
        if (vector == null) return iconOnly

        // 明确掉头图标且无反向冲突时，忽略无法表达掉头的普通折线矢量并保留合法掉头引导。
        if (uTurnSide != 0) {
            for (i in vector.roads.indices) {
                val road = vector.roads[i]
                if (!road.isMain) continue
                if (road.pointCount !in 2..F510sAmapNavVectorLogic.MAX_MANEUVER_POINTS_PER_ROAD ||
                    road.coords.size != road.pointCount * 2 || road.coords.any { !it.isFinite() || it !in 0f..1f }
                ) continue
                if (pointsToOppositeSide(road.coords, uTurnSide)) return neutral
            }
            return iconOnly
        }

        // 普通折线不能确认环岛或到达，不能替换成普通方向箭头。
        if (turn == 0f && !straight) return neutral

        var main = -1
        var usable = true
        for (i in vector.roads.indices) {
            val road = vector.roads[i]
            if (road.pointCount !in 2..F510sAmapNavVectorLogic.MAX_MANEUVER_POINTS_PER_ROAD ||
                road.coords.size != road.pointCount * 2 || road.coords.any { it !in 0f..1f }
            ) {
                usable = false
                continue
            }
            if (!road.isMain) continue
            // 入口偏斜、重复端点、多主路只影响绘制质量；继续检查每条有效主路是否明确反向。
            if (!agrees(road.coords, turn)) {
                val conflict = if (straight) conflictsWithStraight(road.coords)
                    else pointsToOppositeSide(road.coords, lateralSide(glyph))
                if (conflict) return neutral
                usable = false
            }
            if (main != -1) usable = false
            main = i
        }
        if (!usable || main < 0) return iconOnly
        return NavVisualGuidance(glyph, vector, main, turn)
    }

    /** 校验两份 30426 原始矢量缓存是否一致：除哈希/代次/路数外，核对每条路首中末拓扑坐标防哈希碰撞。 */
    fun isSameManeuverCache(old: NavManeuverVectorData?, current: NavManeuverVectorData?): Boolean {
        if (old === current) return true
        if (old == null || current == null) return false
        if (current.contentHash == 0) return false
        if (old.contentHash != current.contentHash ||
            old.routeEpoch != current.routeEpoch ||
            old.iconId != current.iconId ||
            old.aroundNum != current.aroundNum ||
            old.roads.size != current.roads.size
        ) return false
        for (i in old.roads.indices) {
            val a = old.roads[i]
            val b = current.roads[i]
            if (a.roadType != b.roadType || a.roadUsage != b.roadUsage) return false
            val pa = a.vectorPoints
            val pb = b.vectorPoints
            val n = pa.size
            if (n != pb.size) return false
            if (n >= 2) {
                if (pa[0] != pb[0] || pa[1] != pb[1]) return false
                if (pa[n - 2] != pb[n - 2] || pa[n - 1] != pb[n - 1]) return false
                if (n >= 6) {
                    val mid = (n / 4) * 2
                    if (pa[mid] != pb[mid] || pa[mid + 1] != pb[mid + 1]) return false
                }
            } else if (n == 1 && pa[0] != pb[0]) {
                return false
            }
        }
        return true
    }

    /** 转向只参与指令与灯向裁决，不改变道路投影。 */
    @Suppress("UNUSED_PARAMETER")
    fun targetBendFor(glyph: NavTurnGlyph?, progressPercent: Int): Float = 0f

    /** 返回掉头侧向：-1 左掉头，+1 右掉头，0 非掉头（环岛与普通转向恒为 0）。 */
    fun targetUTurnSideFor(glyph: NavTurnGlyph?): Int = when (glyph) {
        NavTurnGlyph.U_TURN_LEFT -> -1
        NavTurnGlyph.U_TURN_RIGHT -> 1
        else -> 0
    }

    private fun pointsToOppositeSide(p: FloatArray, side: Int): Boolean {
        val opposite = -side.toFloat()
        if (agrees(p, opposite)) return true
        val end = p.size - 2
        val x0 = p[0]
        val netOpp = (p[end] - x0) * opposite
        if (netOpp < MIN_TRAVEL) return false
        var maxSame = 0f
        for (i in 2..end step 2) {
            val same = (p[i] - x0) * side.toFloat()
            if (same > maxSame) maxSame = same
        }
        return maxSame < MIN_TRAVEL * 0.5f
    }

    private fun conflictsWithStraight(p: FloatArray): Boolean {
        // 不能用严格的绘制校验替代冲突检测：重复端点或入口偏斜仍可能是明确的横向转弯。
        val end = p.size - 2
        if (p[1] - p[end + 1] >= MIN_TRAVEL && abs(p[end] - p[0]) >= MIN_TRAVEL) {
            var prev = end - 2
            while (prev > 0 && p[prev] == p[end] && p[prev + 1] == p[end + 1]) prev -= 2
            val dx = p[end] - p[prev]
            val dy = p[end + 1] - p[prev + 1]
            if (abs(dx) > abs(dy) * 0.35f && dx * (p[end] - p[0]) > 0f) return true
        }
        // 反向或掉头：相对最远前进点明显回退，即使终点仍在起点上方。
        var highest = p[1]
        for (i in 3..p.lastIndex step 2) {
            if (p[i] - highest >= MIN_TRAVEL) return true
            highest = minOf(highest, p[i])
        }
        return false
    }

    fun knownGlyph(id: Int): NavTurnGlyph? =
        F510sAmapNavVectorLogic.resolveKnownTurnGlyphById(id)

    fun lateralSide(glyph: NavTurnGlyph): Int = when (glyph) {
        NavTurnGlyph.LEFT, NavTurnGlyph.SHARP_LEFT, NavTurnGlyph.SLIGHT_LEFT,
        NavTurnGlyph.KEEP_LEFT, NavTurnGlyph.EXIT_LEFT, NavTurnGlyph.U_TURN_LEFT -> -1
        NavTurnGlyph.RIGHT, NavTurnGlyph.SHARP_RIGHT, NavTurnGlyph.SLIGHT_RIGHT,
        NavTurnGlyph.KEEP_RIGHT, NavTurnGlyph.EXIT_RIGHT, NavTurnGlyph.U_TURN_RIGHT -> 1
        else -> 0
    }

    private fun turnDirection(glyph: NavTurnGlyph): Float = when (glyph) {
        NavTurnGlyph.LEFT, NavTurnGlyph.SHARP_LEFT -> -1f
        NavTurnGlyph.RIGHT, NavTurnGlyph.SHARP_RIGHT -> 1f
        NavTurnGlyph.SLIGHT_LEFT, NavTurnGlyph.KEEP_LEFT -> -0.6f
        NavTurnGlyph.SLIGHT_RIGHT, NavTurnGlyph.KEEP_RIGHT -> 0.6f
        else -> 0f
    }

    // 屏幕 y 向下。入口须从下半区朝上，出口切线和整条主路的横移必须一致。
    private fun agrees(p: FloatArray, turn: Float): Boolean {
        val rise = p[1] - p[3]
        if (p[1] < 0.5f || rise <= 0f || abs(p[2] - p[0]) > rise * 0.25f) return false
        val last = p.size - 2
        val dx = p[last] - p[last - 2]
        val dy = p[last + 1] - p[last - 1]
        val advance = p[1] - p[last + 1]
        if (advance < MIN_TRAVEL) return false
        if (turn == 0f) {
            if (dy >= 0f || abs(dx) > -dy * 0.25f) return false
            for (i in 2..last step 2) {
                if (p[i + 1] > p[i - 1] || abs(p[i] - p[0]) > advance * 0.15f) return false
            }
            return true
        }
        val side = if (turn > 0f) 1f else -1f
        if (last < 4 || (p[last] - p[0]) * side < MIN_TRAVEL || dx * side <= abs(dy) * 0.35f) return false
        for (i in 2..last step 2) {
            if ((p[i] - p[i - 2]) * side < -0.01f || p[i + 1] > p[i - 1] + 0.01f) return false
        }
        return true
    }

    fun routeNodes(streets: List<String>, current: String, end: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val start = current.trim()
        val destination = end.trim()
        val result = mutableListOf<String>()
        for (street in streets) {
            val name = street.trim()
            if (name.isEmpty() || name == start || name == destination || name in result) continue
            result.add(name)
            if (result.size == limit) break
        }
        return result
    }
}

internal object NavCarPose {
    // 三态共用车轮接地点。车身按高度等比放大，底部另留两车型原图的 12px 阴影。
    const val CX = 640f
    const val GROUND_Y = 367f
    const val WIDTH = 50f
    const val HEIGHT = 56f
    const val NOSE_Y = GROUND_Y - HEIGHT
    const val SHADOW_DEPTH = 12f / 84f

    // 近远光按同一比例缩短前伸距离，仅调整光束顶边，灯根跟随原厂车身坐标。
    fun beamScale(groundY: Float, height: Float, scale: Float, reach: Int): Float {
        if (reach <= 0) return scale
        val room = (groundY - height - NavRoadGeometry.DEFAULT_TOP - 1f).coerceAtLeast(0f)
        return minOf(scale, room / reach)
    }
}

internal class NavRoadGeometry {
    val y = FloatArray(SAMPLES)
    val center = FloatArray(SAMPLES)
    val half = FloatArray(SAMPLES)

    val left = DEFAULT_LEFT
    val top = DEFAULT_TOP
    val right = DEFAULT_RIGHT
    val bottom = DEFAULT_BOTTOM
    val cx = NavCarPose.CX
    val noseY = NavCarPose.NOSE_Y
    val bend = 0f
    val nearW = NEAR_W
    var laneCount = 4
        private set
    var farW = adaptiveFarWidth(laneCount)
        private set
    private var perspectiveK = nearW / farW - 1f
    private var sampled = false

    fun adaptiveFarWidth(laneCount: Int): Float = Companion.adaptiveFarWidth(laneCount)

    /** M5 固定原生坐标。保留旧调用签名，但只有车道数能改变等腰梯形。 */
    @Suppress("UNUSED_PARAMETER")
    fun sample(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        noseY: Float,
        bend: Float,
        laneCount: Int = 4,
    ) {
        val count = laneCount.coerceIn(1, MAX_LANE_COUNT)
        if (sampled && count == this.laneCount) return
        this.laneCount = count
        farW = adaptiveFarWidth(count)
        perspectiveK = nearW / farW - 1f
        for (i in 0 until SAMPLES) {
            val sy = this.top + (this.bottom - this.top) * i / (SAMPLES - 1)
            y[i] = sy
            center[i] = cx
            half[i] = halfAtY(sy)
        }
        sampled = true
    }

    fun centerAtY(@Suppress("UNUSED_PARAMETER") screenY: Float): Float = cx

    fun halfAtDepth(depth: Float): Float {
        val s = if (depth.isFinite()) depth.coerceIn(0f, 1f) else 0f
        return (nearW * 0.5f) / (1f + perspectiveK * s)
    }

    fun halfAtY(screenY: Float): Float {
        val height = bottom - top
        if (height <= 0f || !screenY.isFinite()) return nearW * 0.5f
        val t = ((screenY - top) / height).coerceIn(0f, 1f)
        return (farW + (nearW - farW) * t) * 0.5f
    }

    /** 含路肩外扩的半宽包络，恒收纳在 [left + 2f, right - 2f] 以内。 */
    fun outerHalfAtY(screenY: Float): Float {
        val maxEnvelopeHalf = maxOf(0f, (right - left) * 0.5f - ENVELOPE_MARGIN)
        return minOf(halfAtY(screenY) * SHOULDER_FACTOR, maxEnvelopeHalf)
    }

    /** 计算指定屏幕高度下单条车道的物理铺装宽度（像素）。 */
    fun laneWidthAtY(screenY: Float, count: Int = laneCount): Float {
        if (count <= 0) return 0f
        return (halfAtY(screenY) * 2f) / count.toFloat()
    }

    fun projectY(depth: Float): Float {
        val s = if (depth.isFinite()) depth.coerceIn(0f, 1f) else 0f
        val t = (1f - s) / (1f + perspectiveK * s)
        return top + (bottom - top) * t
    }

    fun projectX(u: Float, depth: Float): Float {
        val s = if (depth.isFinite()) depth.coerceIn(0f, 1f) else 0f
        val safeU = if (u.isFinite()) u else 0f
        return cx + safeU * halfAtDepth(s)
    }

    fun projectXAtY(u: Float, screenY: Float): Float {
        val safeU = if (u.isFinite()) u else 0f
        return centerAtY(screenY) + safeU * halfAtY(screenY)
    }

    fun depthAt(screenY: Float): Float {
        val height = bottom - top
        if (height <= 0f || !screenY.isFinite()) return 0f
        val t = ((screenY - top) / height).coerceIn(0f, 1f)
        return (1f - t) / (1f + perspectiveK * t)
    }

    companion object {
        const val SAMPLES: Int = 61
        const val DEFAULT_LEFT: Float = 392f
        const val DEFAULT_TOP: Float = 256f
        const val DEFAULT_RIGHT: Float = 888f
        const val DEFAULT_BOTTOM: Float = 376f
        const val DEFAULT_VIEWPORT_WIDTH: Float = DEFAULT_RIGHT - DEFAULT_LEFT
        const val NEAR_W: Float = 480f
        const val SHOULDER_FACTOR: Float = 1.025f
        const val ENVELOPE_MARGIN: Float = 2f
        const val BEND_SHIFT_RATIO: Float = 0f
        const val MAX_LANE_COUNT: Int = 16

        /** 按 1..16 车道数计算远端铺装宽度（严格单调不减且恒小于 NEAR_W = 480f）。 */
        fun adaptiveFarWidth(laneCount: Int): Float {
            val n = laneCount.coerceIn(1, MAX_LANE_COUNT)
            return when {
                n <= 4 -> 312f
                n <= 8 -> 312f + (n - 4) * 10f
                else -> 352f + (n - 8) * 12f
            }
        }
    }
}
