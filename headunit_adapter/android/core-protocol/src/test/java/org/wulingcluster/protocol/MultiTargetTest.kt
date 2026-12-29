package org.wulingcluster.protocol

import org.junit.Assert.*
import org.junit.Test

class MultiTargetTest {
    @Test fun swDetectionCoversSupportedFirmwares() {
        assertEquals(InstrumentTarget.F510S, TargetRegistry.detectBySw("F510S-SIM-V1"))
        assertEquals(InstrumentTarget.F510C, TargetRegistry.detectBySw("F510C-V226"))
        assertEquals(InstrumentTarget.F510C, TargetRegistry.detectBySw("510C00600HA0520006"))
        assertEquals(InstrumentTarget.F410S, TargetRegistry.detectBySw("F410S-SIM-V1"))
        assertEquals(InstrumentTarget.F410S, TargetRegistry.detectBySw("410S00600HA0140002"))
        assertEquals(InstrumentTarget.ICV224_XG10, TargetRegistry.detectBySw("ic_V2.24"))
        assertNull(TargetRegistry.detectBySw(""))
        assertNull(TargetRegistry.detectBySw("SOME-UNKNOWN"))
    }

    @Test fun autoModeNeverMisLabelsUnknownFirmwareAsF510s() {
        val r = TargetRegistry.resolve("UNKNOWN-1.0", TargetRegistry.AUTO)
        assertNull(r.target)
        assertTrue(r.displayName.contains("未知 XG10 仪表"))
        assertFalse(r.conflict)
    }

    @Test fun manualTargetAppliesWhenSwDoesNotIdentify() {
        val r = TargetRegistry.resolve("", InstrumentTarget.F510C.id)
        assertEquals(InstrumentTarget.F510C, r.target)
        assertTrue(r.detectedBy.contains("F510C"))
        assertEquals("五菱星光 F510C", r.displayName)
    }

    @Test fun observedSoftwareWinsOverContradictingManualChoice() {
        val r = TargetRegistry.resolve("F510S-SIM-V1", InstrumentTarget.F510C.id)
        assertEquals(InstrumentTarget.F510S, r.target)
        assertTrue(r.conflict)
        assertTrue(r.displayName.contains("不符"))
    }

    @Test fun matchingManualChoiceIsNotAConflict() {
        val r = TargetRegistry.resolve("F510C-V226", InstrumentTarget.F510C.id)
        assertEquals(InstrumentTarget.F510C, r.target)
        assertFalse(r.conflict)
    }

    @Test fun allTargetsShareXg10GeometryPagesAndLampTable() {
        assertEquals(Xg10Protocol.F510S_LAMP_TABLE.size, TargetRegistry.lampLabels().size)
        assertEquals(45, TargetRegistry.lampLabels().size)
        for (t in InstrumentTarget.entries) {
            assertEquals(listOf(0, 1, 2, 4, 5), TargetRegistry.pages(t))
            assertTrue(t.swTokens.isNotEmpty())
        }
        assertEquals(TargetRegistry.byId("f510c"), InstrumentTarget.F510C)
        assertEquals(TargetRegistry.byId("f410s"), InstrumentTarget.F410S)
    }

    @Test fun f410sMatchesManualAndConflictsWithOtherModels() {
        val ok = TargetRegistry.resolve("410S00600HA0140002", InstrumentTarget.F410S.id)
        assertEquals(InstrumentTarget.F410S, ok.target)
        assertFalse(ok.conflict)
        val conflict = TargetRegistry.resolve("410S00600HA0140002", InstrumentTarget.F510S.id)
        assertEquals(InstrumentTarget.F410S, conflict.target)
        assertTrue(conflict.conflict)
    }
}
