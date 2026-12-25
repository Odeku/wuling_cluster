package org.wulingcluster.protocol

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

class RestartProbeTest {
    private val parked = StandardVehicleState()
    private val moving = parked.copy(gear = "D", speedKmh = 22)

    @Test
    fun onlyConfirmedHeadUnitCanUseRestartOnTheMove() {
        val p = RestartProbe()
        assertFalse(p.status.permits(moving))
        assertFalse(p.status.permits(parked.copy(gear = "D")))
        assertFalse(p.status.permits(parked.copy(speedKmh = 1)))
        assertFalse(p.status.permits(parked.copy(screenWidth = 640)))
        assertFalse(p.status.permits(parked.copy(modelId = "OTHER")))
        assertTrue(p.status.permits(parked))
        p.sent(11, 12, 0)
        assertFalse(p.status.permits(parked))
        p.acknowledge(10, 12, 0)
        p.acknowledge(11, 13, 0)
        assertEquals(RestartSupport.PROBING, p.status)
        p.acknowledge(11, 12, 0)
        assertTrue(p.status.permits(moving))
        assertFalse(p.expire(9999, 11))
        p.connected()
        assertFalse(p.status.permits(moving))
    }

    @Test
    fun timeoutAndRejectionLatchRegularJpeg() {
        for (err in
            listOf(
                Xg10Protocol.ERR_BAD_FRAME,
                Xg10Protocol.ERR_DECODE_FAIL,
                Xg10Protocol.ERR_UNSUPPORTED,
            )) {
            val p = RestartProbe()
            p.sent(8, 9, 0)
            p.acknowledge(8, 9, 0)
            p.sent(8, 10, 50)
            p.acknowledge(8, 10, err)
            assertEquals(RestartSupport.DISABLED, p.status)
            p.connected()
            assertFalse(p.status.permits(parked))
        }
        val p = RestartProbe()
        p.sent(5, 6, 100)
        assertFalse(p.expire(899, 5))
        assertTrue(p.expire(900, 5))
        p.acknowledge(5, 6, 0)
        assertEquals(RestartSupport.DISABLED, p.status)
    }

    @Test
    fun probeCannotExpireAnotherSession() {
        val p = RestartProbe()
        p.sent(3, 4, 150)
        assertFalse(p.expire(2000, 8))
        assertEquals(RestartSupport.DISABLED, p.status)
        val reconnect = RestartProbe()
        reconnect.sent(1, 5, 100)
        reconnect.connected()
        assertEquals(RestartSupport.DISABLED, reconnect.status)
    }
}
