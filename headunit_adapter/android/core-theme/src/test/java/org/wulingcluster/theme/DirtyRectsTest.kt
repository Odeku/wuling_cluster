package org.wulingcluster.theme

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.DriverAssistState
import org.wulingcluster.sdk.StandardVehicleState

class DirtyRectsTest {
    @Test
    fun boundsAlignMergeAndClip() {
        val rects = DirtyRects(1280, 480)
        rects.reset(false)
        rects.add(35, 15, 65, 41)
        rects.add(0, -5, 10, 18)
        assertEquals(2, rects.count)
        rects.add(12, 15, 34, 23)
        assertEquals(1, rects.count)
        assertArrayEquals(intArrayOf(0, 0, 80, 42), rects.coordinates.copyOf(4))
        rects.add(1279, 479, 1500, 500)
        assertArrayEquals(intArrayOf(1264, 478, 1280, 480), rects.coordinates.copyOfRange(4, 8))
        rects.add(0, 0, 1200, 400)
        assertTrue(rects.full)
        assertEquals(0, rects.count)
        rects.reset(false)
        repeat(9) { rects.add(it * 40, 0, it * 40 + 10, 8) }
        assertTrue(rects.full)
    }

    private fun node(id: String, binding: String) =
        ThemeWidget(id, id, WidgetType.TEXT, 0, 0, 160, 42, binding = binding)

    private fun changed(view: LiveScene) = buildList { view.dirtyWidgets { w, _, _ -> add(w.id) } }

    @Test
    fun signalIndexTracksNestedThresholdsAndCompositeValues() {
        val parent =
            node("group", "").copy(type = WidgetType.GROUP, condition = "gt:vehicle.speed:10")
        val scene =
            LiveScene(
                BuiltInPresets.f510sOemClean()
                    .copy(
                        widgets =
                            listOf(
                                parent,
                                node("child", "gear").copy(parentId = "group"),
                                node("soc", "soc_range"),
                                node("odo", "odo_trip"),
                                node("kw", "power_kw"),
                            )
                    )
            )
        var s = StandardVehicleState()
        assertTrue(scene.update(s, 0))
        assertFalse(scene.normal.any { it.id == "child" })
        s = s.copy(speedKmh = 11)
        assertTrue(scene.update(s, 100))
        assertFalse(scene.repaintAll)
        assertEquals(listOf("child"), changed(scene))
        scene.dirtyWidgets { _, visible, toggled -> assertTrue(visible && toggled) }
        assertTrue(scene.normal.any { it.id == "child" })
        s = s.copy(powerKw = 12, evRangeKm = 50, tripKm = 20.5)
        assertTrue(scene.update(s, 200))
        assertFalse(scene.repaintAll)
        assertEquals(setOf("kw", "soc", "odo"), changed(scene).toSet())
        assertFalse(scene.update(s.copy(uptimeMs = 400), 400))
        assertTrue(changed(scene).isEmpty())
        s = s.copy(speedKmh = 5)
        assertTrue(scene.update(s, 500))
        assertFalse(scene.repaintAll)
        assertEquals(listOf("child"), changed(scene))
        scene.dirtyWidgets { _, visible, toggled -> assertTrue(!visible && toggled) }
        assertFalse(scene.normal.any { it.id == "child" })
    }

    @Test
    fun everySupportedBindingIsIndexed() {
        val s = StandardVehicleState()
        val t =
            s.copy(
                gear = "D",
                speedKmh = 40,
                powerKw = 20,
                powerPct = 30,
                soc = 4,
                evRangeKm = 14,
                fuelRangeKm = 25,
                fuelBars = 1,
                odoKm = 900,
                tripKm = 20.5,
                driveMode = "S",
                powertrain = "EV",
                hevOdoKm = 1234,
                modelId = "F510C",
                swVersion = "1.0.0",
                driverAssist = DriverAssistState(
                    word60 = (1L shl 5) or (80L shl 8) or (2L shl 16) or (8L shl 24),
                    word64 = 0L,
                    chargingPage = 1,
                ),
                carBodyWord = 0x1001,
                powertrainCode = 1,
                activeLamps = listOf("hv_ready", "hv", "high_beam"),
                brakeRedActive = true,
                autoHighBeamMode = 2,
                lampWord2 = 0x120000,
                adasPopupId = 30,
                faultPopupId = 1,
                soundWord = 1L,
                clockText = "11:12",
                lampWord1 = 0x5, // bit2 故障位图（fault_codes/fault_active）+ bit0 hv_ready（power_state）
                tireKpa = IntArray(4) { 180 },
                tireTempC = IntArray(4) { 15 },
            )
        for (key in Signals.names.keys) {
            val view =
                LiveScene(BuiltInPresets.f510sOemClean().copy(widgets = listOf(node("value", key))))
            view.update(s, 0)
            if (key == "page_label") assertTrue(view.update(t.copy(curPage = 1), 120))
            else {
                assertTrue(key, view.update(t, 120))
                assertEquals(key, listOf("value"), changed(view))
            }
        }
    }
}
