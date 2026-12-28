package org.wulingcluster.hub.ui

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.theme.*

class CarSkinStudioTest {
    @Test
    fun setReplacementAndModeSwitchEachUndoAsOneEditAndSimulationStaysLocal() {
        val s = StudioState(ThemePackage(ThemeManifest("custom_studio", "车模"), emptyList()))
        s.create(WidgetType.INSTRUMENT, kind = ClusterComponent.CAR)
        val car = requireNotNull(s.current)
        val skin = requireNotNull(car.carSkin).withSource(true)
            .withImage("body", "assets/body.png")
            .withImage("brake", "assets/brake.png")
            .withImage("brake+tail", "assets/raised.png")
        s.setCarSkin(car.id, skin)
        val snapshot = s.doc.toLayoutJson().toString()
        s.vehicleModel = "F510C"
        s.lamps = listOf("trunk_open")
        assertEquals(0, s.preview.carBodyWord)
        s.bodyWord = 0x2020
        assertEquals(0x2020, s.preview.carBodyWord)
        assertEquals(snapshot, s.doc.toLayoutJson().toString())
        s.setCarSkin(car.id, skin.withSource(false))
        assertFalse(s.current!!.carSkin!!.custom)
        s.history(true)
        assertEquals(snapshot, s.doc.toLayoutJson().toString())
        s.history(true)
        assertEquals(car, s.current)
        s.history(false)
        assertEquals(snapshot, s.doc.toLayoutJson().toString())
    }
}
