package org.wulingcluster.hub.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class AmapProtocolVersionTest {
    @Test fun autoDetects91And95AndOtherVersions() {
        assertEquals("9.1.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.AUTO, "9.1.0.600087"))
        assertEquals("9.5.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.AUTO, "9.5.0.123456"))
        assertEquals("9.3.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.AUTO, "9.3.1.99"))
        assertEquals("9.5.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.AUTO, ""))
        assertEquals("9.5.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.AUTO, null))
    }

    @Test fun manualOverrideWinsOverInstalledVersion() {
        assertEquals("9.1.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.V9_1, "9.5.0.123456"))
        assertEquals("9.5.0", AmapProtocolVersion.resolveQueryVersionName(AmapProtocolVersion.V9_5, "9.1.0.600087"))
    }

    @Test fun fromIdFallsBackToAuto() {
        assertEquals(AmapProtocolVersion.V9_1, AmapProtocolVersion.fromId("9.1"))
        assertEquals(AmapProtocolVersion.V9_5, AmapProtocolVersion.fromId("9.5"))
        assertEquals(AmapProtocolVersion.AUTO, AmapProtocolVersion.fromId("auto"))
        assertEquals(AmapProtocolVersion.AUTO, AmapProtocolVersion.fromId("unknown"))
        assertEquals(AmapProtocolVersion.AUTO, AmapProtocolVersion.fromId(null))
    }
}
