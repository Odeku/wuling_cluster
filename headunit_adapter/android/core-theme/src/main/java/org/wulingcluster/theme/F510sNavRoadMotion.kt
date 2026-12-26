package org.wulingcluster.theme

internal enum class NavRoadMotionMode { STOPPED, RUNNING, FROZEN_PREVIEW }

/** M5 只滚动分道虚线。转向、掉头和冻结预览均不能改变路形。 */
internal class NavRoadMotion {
    var mode: NavRoadMotionMode = NavRoadMotionMode.STOPPED
        private set
    var phase: Float = 0f
        private set
    val bend: Float get() = 0f
    val uTurnAmount: Float get() = 0f
    val uTurnSide: Int get() = 0
    var guideFlowPhase: Float = 0f
        private set
    var smoothedSpeedKmh: Float = 0f
        private set

    private var lastTimestampMs = -1L

    fun reset(nowMs: Long = -1L) {
        mode = NavRoadMotionMode.STOPPED
        phase = 0f
        guideFlowPhase = 0f
        smoothedSpeedKmh = 0f
        lastTimestampMs = nowMs.coerceAtLeast(-1L)
    }

    @Suppress("UNUSED_PARAMETER")
    fun advance(
        nowMs: Long,
        speedKmh: Float,
        targetBend: Float,
        targetUTurnSide: Int,
        rolling: Boolean,
    ) {
        val last = lastTimestampMs
        lastTimestampMs = nowMs
        val speed = if (rolling && speedKmh.isFinite()) speedKmh.coerceIn(0f, MAX_SPEED_KMH) else 0f
        smoothedSpeedKmh = speed
        mode = if (speed > 0f) NavRoadMotionMode.RUNNING else NavRoadMotionMode.STOPPED
        if (speed <= 0f || last < 0L || nowMs <= last) return

        // HTML tick：按当前车速直接推进，长帧至多计入 250ms，停止时保留相位。
        val dt = (nowMs - last).coerceAtMost(MAX_DT_MS)
        phase = wrapUnit(phase + dt * speed / PERIOD_MS_KMH)
        guideFlowPhase = phase
    }

    @Suppress("UNUSED_PARAMETER")
    fun setFrozen(
        phase: Float,
        bend: Float,
        uTurnSide: Int,
        uTurnAmount: Float = if (uTurnSide != 0) 1f else 0f,
        guideFlowPhase: Float = 0f,
    ) {
        mode = NavRoadMotionMode.FROZEN_PREVIEW
        this.phase = wrapUnit(phase)
        this.guideFlowPhase = wrapUnit(guideFlowPhase)
        smoothedSpeedKmh = 0f
        lastTimestampMs = -1L
    }

    companion object {
        const val MAX_SPEED_KMH = 180f
        const val MAX_DT_MS = 250L
        private const val PERIOD_MS_KMH = 43200f

        // 兼容既有调用方；M5 不再有回中、弯道或掉头动画。
        const val REANCHOR_DT_MS = 350L
        const val BEND_TAU_MS = 220f
        const val SPEED_RISE_TAU_MS = 250f
        const val SWITCH_NEUTRAL_MS = 300f
        const val U_TURN_ENTER_MS = 600f
        const val U_TURN_EXIT_MS = 400f
        const val SNAP_EPSILON = 0.005f

        fun frequencyHz(speedKmh: Float): Float = if (speedKmh.isFinite()) {
            speedKmh.coerceIn(0f, MAX_SPEED_KMH) * 1000f / PERIOD_MS_KMH
        } else 0f

        private fun wrapUnit(value: Float): Float {
            if (!value.isFinite()) return 0f
            val r = value % 1f
            return if (r < 0f) (r + 1f) % 1f else r
        }
    }
}
