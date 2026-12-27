package org.wulingcluster.theme

import org.wulingcluster.sdk.DriverAssistState
import org.wulingcluster.sdk.StandardVehicleState

/**
 * 官方导航只比较可见的辅助驾驶信号。各值沿用仪表编码，类型为 0 时颜色归零。
 * 与高德路线、道路动画和转向灯无关，避免用导航路径推断车辆的控制状态。
 */
data class NavAssistDisplay(
    val followingGap: Int = 0,
    val targetType: Int = 0,
    val targetColor: Int = 0,
    val leftLineType: Int = 0,
    val leftLineColor: Int = 0,
    val rightLineType: Int = 0,
    val rightLineColor: Int = 0,
    val laneChange: Int = 0,
    val laneDeparture: Int = 0,
    val rearCollision: Boolean = false,
    val takeover: Int = 0,
    val memoryDriving: Int = 0,
) {
    val hasRoadGraphics: Boolean
        get() = followingGap != 0 || targetType != 0 || leftLineType != 0 || rightLineType != 0 ||
            laneChange != 0 || laneDeparture != 0 || rearCollision

    val hasWarning: Boolean get() = takeover != 0 || laneDeparture != 0 || rearCollision

    /** 与巡航灯共用单调时钟。接管时只闪外框，提醒主体不能随灭相消失。 */
    fun blinkOn(elapsedMs: Long): Boolean = blinkPhaseOn(elapsedMs)

    fun nextBlinkDeadlineMs(elapsedMs: Long): Long? {
        if (laneChange == 0 && takeover !in 2..3) return null
        val now = elapsedMs.coerceAtLeast(0L)
        val remaining = HALF_PERIOD_MS - now % HALF_PERIOD_MS
        return if (now <= Long.MAX_VALUE - remaining) now + remaining else null
    }

    companion object {
        internal const val HALF_PERIOD_MS = 500L
        internal fun blinkPhaseOn(elapsedMs: Long): Boolean =
            elapsedMs.coerceAtLeast(0L) / HALF_PERIOD_MS % 2L == 0L

        val NONE = NavAssistDisplay()
        private val TAKEOVER_ONLY = NavAssistDisplay(takeover = 2)

        fun takeoverFor(state: StandardVehicleState): Int {
            if (!DriverAssistState.supports(state.modelId)) return 0
            // 原车明确要求接管时，不能让空白或蓝色图标弱化紧急提示。原始报文保持不变。
            val raw = state.driverAssist?.takeover ?: 0
            return if (raw < 2 && NavRoadMessages.requiresTakeover(state)) 2 else raw
        }

        fun resolve(state: StandardVehicleState): NavAssistDisplay {
            val request = takeoverFor(state)
            val a = NavDriverAssist.forVehicle(state) ?: return if (request != 0) TAKEOVER_ONLY else NONE
            val gap = a.followingGap ?: 0
            // 只展示明确的小车、货车、客车。行人、骑行者、锥桶和未分类目标不能画成车。
            val target = when {
                a.accState !in 1..2 || a.targetColor !in 0..4 -> 0
                a.targetType == 1 || a.targetType == 2 || a.targetType == 6 -> a.targetType
                else -> 0
            }

            // 13 是明确的记忆领航退出弹窗。无信号时直接清空，不根据颜色变化推断退出。
            val memory = if (state.adasPopupId != 13 && a.memoryDriving in 1..2) a.memoryDriving else 0
            val showLines = (a.workingIndicator in 3..5 || memory == 2) && !state.hasLamp("lam_off")
            val left = if (showLines && a.leftLineType in 1..2 && a.leftLineColor in 0..3) a.leftLineType else 0
            val right = if (showLines && a.rightLineType in 1..2 && a.rightLineColor in 0..3) a.rightLineType else 0
            // 变道和告警都有独立信号。即使车道线不显示也不能丢弃。
            val change = if (a.laneChange in 1..2) a.laneChange else 0
            val departure = if (a.laneDeparture in 1..2) a.laneDeparture else 0
            if (gap == 0 && target == 0 && left == 0 && right == 0 && memory == 0 &&
                change == 0 && departure == 0 && !a.rearCollision && request == 0
            ) return NONE

            return NavAssistDisplay(
                followingGap = gap,
                targetType = target,
                targetColor = if (target != 0) a.targetColor else 0,
                leftLineType = left,
                leftLineColor = if (left != 0) a.leftLineColor else 0,
                rightLineType = right,
                rightLineColor = if (right != 0) a.rightLineColor else 0,
                laneChange = change,
                laneDeparture = departure,
                rearCollision = a.rearCollision,
                takeover = request,
                memoryDriving = memory,
            )
        }
    }
}
