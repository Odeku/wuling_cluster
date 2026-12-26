package org.wulingcluster.theme

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

class LiveSceneTest {
    private val s = StandardVehicleState()

    private fun node(id: String, type: WidgetType = WidgetType.TEXT) =
        ThemeWidget(id, id, type, 0, 0, 50, 50)

    private fun scene(vararg nodes: ThemeWidget) =
        LiveScene(BuiltInPresets.f510sOemClean().copy(widgets = nodes.toList()))

    @Test
    fun freshnessAndInvisibleInputsDoNotInvalidateFrame() {
        val view =
            scene(
                node("speed").copy(binding = "speed_kmh"),
                node("tire").copy(pageFilter = 2, binding = "tire_kpa_0"),
            )
        assertTrue(view.update(s, 0))
        val newer = s.copy(uptimeMs = 500, tireKpa = intArrayOf(201, 201, 201, 201), powerPct = 40)
        assertFalse(view.update(newer, 500))
        assertFalse(view.moving)
        val tires = newer.copy(curPage = 2)
        assertTrue(view.update(tires, 600))
        assertFalse(view.update(tires.copy(tireKpa = tires.tireKpa.copyOf()), 650))
        assertTrue(view.update(tires.copy(tireKpa = intArrayOf(198, 201, 201, 201)), 700))
        assertTrue(view.update(tires, 710, reset = true))
    }

    @Test
    fun conditionalParentChangesOnlyTheOverlay() {
        val view =
            scene(
                node("parent", WidgetType.GROUP).copy(condition = "gear:D"),
                node("wall", WidgetType.BACKGROUND),
                node("car", WidgetType.IMAGE).copy(parentId = "parent"),
                node("gauge").copy(binding = "power_kw"),
                node("mask", WidgetType.IMAGE),
                node("speed").copy(topSafety = true, binding = "speed_kmh"),
            )
        assertTrue(view.update(s, 100))
        assertEquals(listOf("wall"), view.base.map { it.id })
        assertEquals(listOf("gauge", "mask"), view.normal.map { it.id })
        assertEquals("speed", view.safety.single().id)
        view.baseDirty = false
        assertTrue(view.update(s.copy(powerKw = 1), 150))
        assertFalse(view.baseDirty)
        assertTrue(view.update(s.copy(gear = "D"), 200))
        assertFalse(view.baseDirty)
        assertEquals(listOf("wall"), view.base.map { it.id })
        assertEquals(listOf("car", "gauge", "mask"), view.normal.map { it.id })
        val touched = mutableListOf<String>()
        view.dirtyWidgets { w, _, _ -> touched.add(w.id) }
        assertTrue("car" in touched)
        view.baseDirty = false
        assertTrue(view.update(s.copy(gear = "D", themeDark = !s.themeDark), 230))
        assertTrue(view.baseDirty)
    }

    @Test
    fun turnIndicatorsOnlyFollowVehicleEdges() {
        for (key in listOf("turn_left", "turn_right")) {
            val view = scene(node("lamp", WidgetType.LAMP).copy(lampKey = key, blinkMs = 420))
            val turning = s.copy(activeLamps = listOf(key))
            view.update(s, 100)
            assertTrue(view.update(turning, 110))
            assertEquals(Long.MAX_VALUE, view.nextBlink)
            assertFalse(view.update(turning, 420))
            assertTrue(view.update(s, 460))
        }
    }

    @Test
    fun otherCustomLampsRetainTheirBlinkInterval() {
        val view = scene(node("lamp", WidgetType.LAMP).copy(lampKey = "low_beam", blinkMs = 420))
        val turning = s.copy(activeLamps = listOf("low_beam"))
        view.update(s, 100)
        assertEquals(Long.MAX_VALUE, view.nextBlink)
        assertTrue(view.update(turning, 110))
        assertEquals(420L, view.nextBlink)
        assertFalse(view.update(turning, 419))
        assertTrue(view.update(turning, 420))
        assertEquals(840L, view.nextBlink)
        assertTrue(view.update(s, 460))
        assertEquals(Long.MAX_VALUE, view.nextBlink)
        assertFalse(view.update(s, 900))
    }

    @Test
    fun motionContinuesBetweenSamplesThenSleepsAndResets() {
        val view = scene(node("v").copy(binding = "speed_kmh"))
        view.update(s, 0)
        val fast = s.copy(speedKmh = 80)
        assertTrue(view.update(fast, 5000))
        assertTrue(view.speed in 20f..25f)
        assertTrue(view.moving)
        for (i in 1..28) view.update(fast, 5000 + i * 33L)
        assertEquals(80f, view.speed, .001f)
        assertFalse(view.moving)
        assertFalse(view.update(fast, 6000))
        assertTrue(view.update(s, 6200, reset = true))
        assertEquals(0f, view.speed, .001f)
    }

    @Test
    fun lampImagesUpdateWithoutInvalidatingTheCachedBackground() {
        val view = scene(node("turn", WidgetType.IMAGE).copy(lampKey = "turn_left"))
        view.update(s, 0)
        view.baseDirty = false
        assertTrue(view.update(s.copy(activeLamps = listOf("turn_left")), 100))
        assertFalse(view.baseDirty)
        assertTrue(view.base.isEmpty())
        assertEquals("turn", view.normal.single().id)
        assertEquals(1, view.dirty.cardinality())
        assertTrue(view.update(s, 200))
        assertFalse(view.baseDirty)
    }

    @Test
    fun cardsAndCompositeBindingsRefreshOnTheirInputs() {
        val view =
            scene(node("page", WidgetType.PAGE_CARD), node("combined").copy(binding = "soc_range"))
        view.update(s, 0)
        assertTrue(view.update(s.copy(faultPopupId = 1), 100))
        assertTrue(view.update(s, 200))
        assertTrue(view.update(s.copy(evRangeKm = 42), 300))
        val page = s.copy(curPage = 2)
        assertTrue(view.update(page, 400))
        assertFalse(view.update(page.copy(tireAlert = page.tireAlert.clone()), 500))
        assertTrue(view.update(page.copy(tireAlert = intArrayOf(1, 0, 0, 0)), 600))
    }

    @Test
    fun fullscreenVideoSafetyKeepsOnlyLampLanguage() {
        val view =
            scene(
                node("speed").copy(topSafety = true, binding = "speed_kmh"),
                node("clock").copy(topSafety = true, binding = "clock"),
                node("lamp", WidgetType.LAMP).copy(topSafety = true, lampKey = "turn_left"),
                node("door", WidgetType.LAMP).copy(lampKey = "door_open"),
            )
        view.update(s, 0)
        assertEquals(listOf("speed", "clock", "lamp"), view.safety.map { it.id })
        assertEquals(listOf("lamp"), view.ultraSafety.map { it.id })
    }
}
