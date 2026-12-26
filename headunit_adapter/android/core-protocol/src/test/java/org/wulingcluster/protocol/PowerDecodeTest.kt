package org.wulingcluster.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class PowerDecodeTest {
    @Test
    fun rawPowerIsTenthsOfAKilowattBiasedAt1020() {
        // 原始值以 0.1 kW 为单位，1020 对应 0 kW；不能直接减 1020 当整数 kW。
        assertEquals(0, decodeF510sPowerKw(1020))
        assertEquals(1, decodeF510sPowerKw(1020 + 10))
        assertEquals(48, decodeF510sPowerKw(1020 + 480))
        assertEquals(100, decodeF510sPowerKw(1020 + 1000))
        assertEquals(-3, decodeF510sPowerKw(1020 - 30))
        assertEquals(-48, decodeF510sPowerKw(1020 - 480))
    }

    @Test
    fun decodesReservedHighBitAndRoundsFractionalPowerSymmetrically() {
        assertEquals(0, decodeF510sPowerKw(0x8000 or 1020))
        assertEquals(0, decodeF510sPowerKw(1020 + 4))
        assertEquals(1, decodeF510sPowerKw(1020 + 5))
        assertEquals(0, decodeF510sPowerKw(1020 - 4))
        assertEquals(-1, decodeF510sPowerKw(1020 - 5))
        assertEquals(-102, decodeF510sPowerKw(0))
        assertEquals(3175, decodeF510sPowerKw(0x7FFF))
    }
}
