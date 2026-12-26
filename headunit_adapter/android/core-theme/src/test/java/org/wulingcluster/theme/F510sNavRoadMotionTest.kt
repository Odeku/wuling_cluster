package org.wulingcluster.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class F510sNavRoadMotionTest {

    @Test
    fun frequencyCurveIsLinearWithSpeedAndClampsAtZeroAnd180Kmh() {
        val samples = listOf(
            -1f to 0f,
            0f to 0f,
            1f to (1000f / 43200f),
            43.2f to 1f,
            60f to (60_000f / 43200f),
            108f to 2.5f,
            120f to (120_000f / 43200f),
            180f to (180_000f / 43200f),
            220f to (180_000f / 43200f),
        )
        var prev = -1f
        for ((speed, expected) in samples) {
            val actual = NavRoadMotion.frequencyHz(speed)
            assertEquals("speed=$speed", expected, actual, 1e-5f)
            assertTrue("non-monotonic at speed=$speed", actual >= prev)
            prev = actual
        }
        assertEquals(0f, NavRoadMotion.frequencyHz(Float.NaN), 0f)
        assertEquals(0f, NavRoadMotion.frequencyHz(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(0f, NavRoadMotion.frequencyHz(Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun deltaTimeClampsAt250MsAndNonPositiveStepDoesNotAdvance() {
        fun advanceOnceWithDt(dtMs: Long, speedKmh: Float = 60f): Float {
            val m = NavRoadMotion()
            m.advance(1000L, speedKmh, 0f, 0, true)
            assertEquals(0f, m.phase, 0f)
            m.advance(1000L + dtMs, speedKmh, 0f, 0, true)
            assertEquals(m.phase, m.guideFlowPhase, 0f)
            return m.phase
        }

        val freq60 = NavRoadMotion.frequencyHz(60f)
        assertEquals(0f, advanceOnceWithDt(-100L), 0f)
        assertEquals(0f, advanceOnceWithDt(-1L), 0f)
        assertEquals(0f, advanceOnceWithDt(0L), 0f)
        assertEquals(freq60 * 0.050f, advanceOnceWithDt(50L), 1e-5f)
        assertEquals(freq60 * 0.100f, advanceOnceWithDt(100L), 1e-5f)
        assertEquals(freq60 * 0.125f, advanceOnceWithDt(125L), 1e-5f)
        assertEquals(freq60 * 0.150f, advanceOnceWithDt(150L), 1e-5f)
        assertEquals(freq60 * 0.250f, advanceOnceWithDt(NavRoadMotion.MAX_DT_MS), 1e-5f)
        // 长帧统一钳位至 250ms。
        assertEquals(freq60 * 0.250f, advanceOnceWithDt(251L), 1e-5f)
        assertEquals(freq60 * 0.250f, advanceOnceWithDt(350L), 1e-5f)
        assertEquals(freq60 * 0.250f, advanceOnceWithDt(5000L), 1e-5f)

        // 超速钳位至 MAX_SPEED_KMH (180km/h)。
        val freq180 = NavRoadMotion.frequencyHz(NavRoadMotion.MAX_SPEED_KMH)
        assertEquals(freq180 * 0.100f, advanceOnceWithDt(100L, speedKmh = 240f), 1e-5f)
    }

    @Test
    fun firstFrameAndDuplicateTimestampDoNotAdvancePhaseAndKeepZeroBendAndUTurn() {
        val m = NavRoadMotion()
        m.advance(500L, 80f, 0.8f, -1, true)
        assertEquals(NavRoadMotionMode.RUNNING, m.mode)
        assertEquals(80f, m.smoothedSpeedKmh, 0f)
        assertEquals(0f, m.phase, 0f)
        assertEquals(0f, m.guideFlowPhase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0, m.uTurnSide)

        // 相同时间戳再次调用不推进相位，且保持严格零弯曲、零掉头。
        m.advance(500L, 80f, -1f, 1, true)
        assertEquals(0f, m.phase, 0f)
        assertEquals(0f, m.guideFlowPhase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0, m.uTurnSide)
    }

    @Test
    fun rollingFalseAndZeroSpeedFreezePhaseImmediatelyAndResumeFromPreservedPhase() {
        val m = NavRoadMotion()
        m.advance(0L, 60f, 0f, 0, true)
        m.advance(100L, 60f, 0f, 0, true)
        m.advance(200L, 60f, 0f, 0, true)
        val frozenPhase = m.phase
        val frozenFlow = m.guideFlowPhase
        assertTrue(frozenPhase > 0f)
        assertEquals(frozenPhase, frozenFlow, 0f)

        // 停车立即冻结，保留当前相位不归零，速度清零。
        m.advance(300L, 60f, 0.82f, -1, false)
        assertEquals(NavRoadMotionMode.STOPPED, m.mode)
        assertEquals(0f, m.smoothedSpeedKmh, 0f)
        assertEquals(frozenPhase, m.phase, 0f)
        assertEquals(frozenFlow, m.guideFlowPhase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0, m.uTurnSide)

        // 非有限车速与零速同样安全冻结。
        m.advance(400L, Float.NaN, 1f, 1, true)
        assertEquals(NavRoadMotionMode.STOPPED, m.mode)
        assertEquals(0f, m.smoothedSpeedKmh, 0f)
        assertEquals(frozenPhase, m.phase, 0f)

        m.advance(500L, 0f, -1f, -1, true)
        assertEquals(NavRoadMotionMode.STOPPED, m.mode)
        assertEquals(frozenPhase, m.phase, 0f)

        // 再次起步：从原相位按当前车速精确推进。
        m.advance(600L, 60f, -0.82f, 1, true)
        assertEquals(NavRoadMotionMode.RUNNING, m.mode)
        assertEquals(60f, m.smoothedSpeedKmh, 0f)
        val expectedPhase = (frozenPhase + NavRoadMotion.frequencyHz(60f) * 0.100f) % 1f
        assertEquals(expectedPhase, m.phase, 1e-5f)
        assertEquals(m.phase, m.guideFlowPhase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0, m.uTurnSide)
    }

    @Test
    fun cruiseTurnAndUTurnSteppingAlwaysKeepStrictZeroBendAndNoUTurnBranch() {
        val m = NavRoadMotion()
        val scenarios = listOf(
            // 巡航直行
            0f to 0,
            // 左右普通转向与急转、正负瞬切
            0.82f to 0,
            1f to 0,
            -0.82f to 0,
            -1f to 0,
            // 左掉头、右掉头、左右掉头切换与退出
            0f to -1,
            -0.82f to -1,
            0f to 1,
            0.82f to 1,
            0f to 0,
        )
        var t = 0L
        m.advance(t, 72f, 0f, 0, true)
        for ((targetBend, targetUTurn) in scenarios) {
            repeat(6) {
                t += 120L
                m.advance(t, 72f, targetBend, targetUTurn, true)
                assertEquals(NavRoadMotionMode.RUNNING, m.mode)
                assertEquals("bend must stay 0 for targetBend=$targetBend", 0f, m.bend, 0f)
                assertEquals("uTurnAmount must stay 0 for targetUTurn=$targetUTurn", 0f, m.uTurnAmount, 0f)
                assertEquals("uTurnSide must stay 0 for targetUTurn=$targetUTurn", 0, m.uTurnSide)
                assertTrue("phase out of [0, 1): ${m.phase}", m.phase >= 0f && m.phase < 1f)
                assertEquals(m.phase, m.guideFlowPhase, 0f)
            }
        }
    }

    @Test
    fun setFrozenAndResetEnforceM5ZeroBendAndZeroUTurnInvariants() {
        val m = NavRoadMotion()
        m.setFrozen(phase = 1.35f, bend = 2.5f, uTurnSide = -3, uTurnAmount = 0.7f, guideFlowPhase = -0.25f)
        assertEquals(NavRoadMotionMode.FROZEN_PREVIEW, m.mode)
        assertEquals(0.35f, m.phase, 1e-5f)
        assertEquals(0.75f, m.guideFlowPhase, 1e-5f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0, m.uTurnSide)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0f, m.smoothedSpeedKmh, 0f)

        // 正向掉头与非有限相位同样严格零弯曲、零掉头且相位安全回退 0。
        m.setFrozen(
            phase = Float.NaN,
            bend = -1f,
            uTurnSide = 1,
            uTurnAmount = 1f,
            guideFlowPhase = Float.POSITIVE_INFINITY,
        )
        assertEquals(NavRoadMotionMode.FROZEN_PREVIEW, m.mode)
        assertEquals(0f, m.phase, 0f)
        assertEquals(0f, m.guideFlowPhase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0, m.uTurnSide)
        assertEquals(0f, m.uTurnAmount, 0f)

        // 从 FROZEN_PREVIEW 恢复 advance 时首帧重锚不跳相位。
        m.setFrozen(phase = 0.5f, bend = -0.4f, uTurnSide = 1, uTurnAmount = 0.9f)
        m.advance(9000L, 80f, -0.4f, 1, true)
        assertEquals(NavRoadMotionMode.RUNNING, m.mode)
        assertEquals(0.5f, m.phase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0, m.uTurnSide)
        assertEquals(0f, m.uTurnAmount, 0f)

        // reset 清零所有状态并锚定时间戳。
        m.reset(nowMs = 1000L)
        assertEquals(NavRoadMotionMode.STOPPED, m.mode)
        assertEquals(0f, m.phase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0, m.uTurnSide)
        assertEquals(0f, m.guideFlowPhase, 0f)
        assertEquals(0f, m.smoothedSpeedKmh, 0f)

        // reset(1000L) 后 1100L 正常以 dt=100ms 推进相位，但弯度与掉头恒为 0。
        m.advance(1100L, 60f, 0.82f, -1, true)
        assertEquals(NavRoadMotion.frequencyHz(60f) * 0.100f, m.phase, 1e-5f)
        assertEquals(m.phase, m.guideFlowPhase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0f, m.uTurnAmount, 0f)
        assertEquals(0, m.uTurnSide)

        // 默认 reset() 后首帧只锚定时间戳不跳相位。
        m.reset()
        m.advance(2000L, 60f, 0.5f, 1, true)
        assertEquals(0f, m.phase, 0f)
        assertEquals(0f, m.bend, 0f)
        assertEquals(0, m.uTurnSide)
    }
}
