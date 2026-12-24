package org.wulingcluster.theme

import org.junit.*
import org.junit.Assert.*
import org.wulingcluster.sdk.StandardVehicleState

class EditingTest {
    private val pkg = BuiltInPresets.f510sOemClean()

    @Test
    fun dropChangesParentWithoutMovingOnCanvas() {
        val grouped = pkg.group(setOf("speed_val"), "speed")
        val before = grouped.scene.world.getValue("speed_unit")
        val after = grouped.dropNode("speed_unit", "speed").scene.world.getValue("speed_unit")
        assertEquals(before, after.copy(parentId = ""))
        assertThrows(IllegalArgumentException::class.java) { grouped.dropNode("bg", "speed") }
    }

    @Test
    fun thresholdsAndHiddenParents() {
        val grouped = pkg.group(setOf("speed_val"), "speed")
        val filtered =
            grouped.copy(
                widgets =
                    grouped.widgets.map {
                        if (it.id == "speed") it.copy(condition = "gt:vehicle.speed:60") else it
                    }
            )
        val child = filtered.scene.world.getValue("speed_val")
        assertTrue(filtered.scene.shown(child, StandardVehicleState(speedKmh = 80)))
        assertFalse(filtered.scene.shown(child, StandardVehicleState(speedKmh = 24)))
    }

    @Test
    fun allNodeTypesRoundTrip() {
        for (type in WidgetType.entries) {
            val n =
                ThemeWidget(
                    "test",
                    "测试",
                    type,
                    1,
                    2,
                    100,
                    40,
                    visible = false,
                    locked = true,
                    anchor = 4,
                    parentId = "g",
                    condition = "on:abs_fault",
                    opacity = 85,
                    precision = 2,
                    format = "%s",
                    binding = "trip_km",
                )
            assertEquals(n, SceneFormat.decode(SceneFormat.encode(n)))
        }
    }
}
