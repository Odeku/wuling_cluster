package org.wulingcluster.renderer

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.renderer.FrameSchedule.Action

class FrameScheduleTest {
    @Test
    fun identicalPatchNeverDefersPingOrSkipsRequiredFrames() {
        val s = FrameSchedule()
        s.changed()
        assertFalse(s.reuse(1, 78))
        s.delivered(1, 78, 100)
        s.changed()
        assertEquals(Action.FRAME, s.action(1, 78, 900))
        assertFalse(s.reuse(2, 78))
        assertFalse(s.reuse(1, 92))
        assertTrue(s.reuse(1, 78))
        assertEquals(Action.WAIT, s.action(1, 78, 1099))
        s.changed()
        assertTrue(s.reuse(1, 78))
        assertEquals(Action.PING, s.action(1, 78, 1100))
        s.invalidate()
        s.changed()
        assertFalse(s.reuse(1, 78))
        assertEquals(Action.FRAME, s.action(1, 78, 1200))
    }

    @Test
    fun idlePingRequiresPreviouslyDeliveredCurrentFrame() {
        val s = FrameSchedule()
        assertEquals(Action.FRAME, s.action(1, 78, 3000))
        s.delivered(1, 78, 3000)
        assertEquals(Action.WAIT, s.action(1, 78, 3999))
        assertEquals(Action.PING, s.action(1, 78, 4000))
        s.delivered(1, 78, 4000)
        assertEquals(Action.WAIT, s.action(1, 78, 4010))
        assertEquals(Action.FRAME, s.action(2, 78, 4010))
        assertEquals(Action.FRAME, s.action(1, 65, 4010))
        s.invalidate()
        assertEquals(Long.MAX_VALUE, s.pingAt)
        assertEquals(Action.FRAME, s.action(1, 78, 9000))
    }
}
