package org.wulingcluster.theme

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

class EditorSceneTest {
    private val lamp =
        ThemeWidget(
            "abs",
            "ABS",
            WidgetType.LAMP,
            20,
            8,
            40,
            40,
            lampKey = "abs_fault",
            blinkMs = 420,
        )
    private val signalImage = lamp.copy(id = "image", x = 180, type = WidgetType.IMAGE)
    private val off = StandardVehicleState()
    private val keys = listOf("abs_fault", "airbag", "turn_left")

    private fun pkg(vararg widgets: ThemeWidget) =
        ThemePackage(ThemeManifest("test", "Test"), widgets.toList())

    private fun edit(
        p: ThemePackage,
        view: LampView = LampView.DIM,
        selected: String = "",
        state: StandardVehicleState = off,
    ) = EditorScene(p.scene, state, setOf(selected), view, keys)

    @Test
    fun dimLampCanBeSelectedWithoutSwitchingOnOtherNodes() {
        val p = pkg(lamp, signalImage)
        val original = p.toLayoutJson().toString()
        val dim = edit(p)
        assertEquals(45, dim.hits(35f, 18f).single().opacity)
        assertEquals(45, dim.hits(195f, 18f).single().opacity)
        val picked = edit(p, selected = lamp.id)
        val active = picked.hits(35f, 18f).single()
        assertEquals(100, active.opacity)
        assertEquals(0, active.blinkMs)
        assertTrue(picked.items.last().sample.hasLamp("abs_fault"))
        assertEquals(45, picked.hits(195f, 18f).single().opacity)
        assertTrue(p.scene.hits(35f, 18f, off).isEmpty())
        assertEquals(original, p.toLayoutJson().toString())
        assertTrue(off.activeLamps.isEmpty())
    }

    @Test
    fun allOnIsSteadyAndSimulatedPreservesActualConditions() {
        val p = pkg(lamp, lamp.copy(id = "turn", lampKey = "turn_left"))
        assertTrue(
            edit(p, LampView.ON).items.all { it.widget.opacity == 100 && it.widget.blinkMs == 0 }
        )
        val simulated = edit(p, LampView.SIMULATED, lamp.id)
        assertFalse(simulated.shown(lamp.id))
        val on = off.copy(activeLamps = listOf("abs_fault"))
        assertEquals(420, edit(p, LampView.SIMULATED, lamp.id, on).items.first().widget.blinkMs)
        assertEquals(100, edit(p, state = on).items.first().widget.opacity)
    }

    @Test
    fun displayRespectsVisibilityLockAndPageAndOnlyElevatesSelectedLamp() {
        val group = lamp.copy(id = "g", type = WidgetType.GROUP, lampKey = "", x = 0, y = 0)
        val child = lamp.copy(parentId = "g", pageFilter = 4)
        assertFalse(edit(pkg(group, child), LampView.ON).shown("abs"))
        assertTrue(edit(pkg(group, child), selected = "abs").shown("abs"))
        assertFalse(edit(pkg(group.copy(visible = false), child), selected = "abs").shown("abs"))
        assertFalse(edit(pkg(group.copy(opacity = 0), child), selected = "abs").shown("abs"))
        assertTrue(
            edit(pkg(group.copy(locked = true), child), selected = "abs").hits(40f, 28f).isEmpty()
        )
        val overlap = pkg(lamp, signalImage.copy(x = 20, topSafety = true))
        assertEquals(
            listOf("abs", "image"),
            edit(overlap, selected = "abs").hits(40f, 28f).map { it.id },
        )
    }

    @Test
    fun lampStripShowsExamplesOnlyInEditor() {
        val strip = lamp.copy(lampKey = "ALL_STRIP")
        assertEquals(keys, edit(pkg(strip)).items.single().sample.activeLamps)
        assertTrue(edit(pkg(strip), LampView.SIMULATED).items.single().sample.activeLamps.isEmpty())
        val gated = signalImage.copy(lampKey = "", condition = "on:airbag")
        assertEquals(45, edit(pkg(gated)).items.single().widget.opacity)
        assertFalse(edit(pkg(gated), LampView.SIMULATED).shown(gated.id))
    }

    @Test
    fun slotGuidesAreOptInAndNeverInterceptContent() {
        val slot =
            ThemeWidget("center", "中央槽", WidgetType.VIDEO_SLOT, 20, 8, 160, 80, slotName = "center")
        val other = slot.copy(id = "right", slotName = "right", x = 200)
        val hidden = slot.copy(id = "hidden", visible = false)
        val inactive = slot.copy(id = "inactive", pageFilter = 4)
        val text = ThemeWidget("text", "文字", WidgetType.TEXT, 20, 8, 100, 40)
        val p = pkg(text, slot, other, hidden, inactive)
        val original = p.toLayoutJson().toString()
        fun guides(ids: Set<String>, all: Boolean = false) =
            EditorScene(p.scene, off, ids, LampView.DIM, keys, showAllSlotGuides = all)
        assertTrue(guides(emptySet()).slotGuides.isEmpty())
        assertTrue(guides(setOf(text.id)).slotGuides.isEmpty())
        assertEquals(listOf(other), guides(setOf(other.id)).slotGuides)
        assertEquals(listOf(slot, other), guides(setOf(slot.id, other.id)).slotGuides)
        assertTrue(guides(setOf(hidden.id, inactive.id)).slotGuides.isEmpty())
        val all = guides(setOf(text.id), all = true)
        assertEquals(listOf(slot, other), all.slotGuides)
        assertEquals(text.id, all.hits(40f, 24f).single().id)
        assertEquals(slot, p.findVideoSlot("center"))
        assertEquals(original, p.toLayoutJson().toString())
    }
}
