package org.wulingcluster.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 车辆 CAN 红绿灯码 → 自绘地图信号灯展示态。 */
class VehicleTrafficLightTest {
    @Test
    fun vehicleSignalCodesMapToPhasesWithoutCountdown() {
        val out = NavDisplayLight()
        assertFalse(F510sAmapNavVectorLogic.resolveVehicleTrafficLight(0, out))
        assertEquals(NavSignalPhase.NONE, out.phase)
        assertFalse(out.fromVehicle)

        assertTrue(F510sAmapNavVectorLogic.resolveVehicleTrafficLight(1, out))
        assertEquals(NavSignalPhase.RED, out.phase)
        assertEquals(0, out.remainingSec)
        assertTrue(out.fromVehicle)

        assertTrue(F510sAmapNavVectorLogic.resolveVehicleTrafficLight(2, out))
        assertEquals(NavSignalPhase.YELLOW, out.phase)
        assertTrue(out.fromVehicle)

        assertTrue(F510sAmapNavVectorLogic.resolveVehicleTrafficLight(3, out))
        assertEquals(NavSignalPhase.GREEN, out.phase)
        assertTrue(out.fromVehicle)

        assertFalse(F510sAmapNavVectorLogic.resolveVehicleTrafficLight(7, out))
        assertEquals(NavSignalPhase.NONE, out.phase)
        assertFalse(out.fromVehicle)
    }
}
