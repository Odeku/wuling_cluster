package org.wulingcluster.theme

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.wulingcluster.sdk.StandardVehicleState

class ThemeCompilerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val preset = BuiltInPresets.f510sOemClean()
    private val state = StandardVehicleState()

    private fun node(id: String, x: Int = 0, type: WidgetType = WidgetType.IMAGE) =
        ThemeWidget(id, id, type, x, 0, 100, 96)

    private fun theme(vararg w: ThemeWidget) = preset.copy(widgets = w.toList())

    @Test
    fun conditionalLightDoesNotRebuildBackdropOrGainPriorityOverCar() {
        val bg = node("bg", type = WidgetType.BACKGROUND).copy(width = 1280, height = 480)
        val light = node("beam", 400).copy(lampKey = "low_beam")
        val car = node("car", 440)
        val tail = node("tail", 530)
        val decor = node("ticks", 920)
        val overlay = node("top", 1180).copy(topSafety = true)
        val view = LiveScene(theme(bg, light, car, tail, decor, overlay))
        view.update(state, 0)
        assertEquals(listOf(bg, decor), view.base)
        assertEquals(listOf(car, tail), view.normal)
        assertEquals(listOf(overlay), view.safety)
        view.baseDirty = false
        for (i in 1..40) {
            val on = i % 2 == 1
            val next = if (on) state.copy(activeLamps = listOf("low_beam")) else state
            assertTrue(view.update(next, i * 50L))
            assertFalse(view.baseDirty)
            assertFalse(view.repaintAll)
            assertEquals(if (on) listOf(light, car, tail) else listOf(car, tail), view.normal)
            assertEquals(1, view.dirty.cardinality())
            view.dirtyWidgets { w, shown, toggled ->
                assertEquals(light, w)
                assertEquals(on, shown)
                assertTrue(toggled)
            }
        }
    }

    @Test
    fun groupRulesAreFlattenedAndImpossibleBranchesStayEditable() {
        val group = node("parent", 300, WidgetType.GROUP).copy(condition = "gear:D", pageFilter = 2)
        val inner =
            node("sub", 24, WidgetType.GROUP)
                .copy(parentId = "parent", condition = "gt:vehicle.speed:30")
        val text = node("text", 20, WidgetType.TEXT).copy(parentId = "sub", binding = "gear")
        val doc =
            theme(
                group,
                inner,
                text,
                text.copy(id = "gear", condition = "gear:P"),
                text.copy(id = "threshold", condition = "lt:vehicle.speed:30"),
                text.copy(id = "page", pageFilter = 0),
                node("off", 1440),
                node("hidden").copy(visible = false),
                node("faded").copy(opacity = 0),
                node("empty", 0, WidgetType.TEXT).copy(format = ""),
                node("video", 0, WidgetType.VIDEO_SLOT).copy(slotName = "center"),
            )
        val before = doc.toLayoutJson().toString()
        val compiled = ThemeCompiler.compile(doc)
        val child = compiled.nodes.single().widget
        assertEquals(344, child.x)
        assertEquals(3, compiled.skipped.values.count { it == Skip.IMPOSSIBLE })
        assertEquals(7, compiled.skipped.size)
        assertEquals("video", doc.findVideoSlot()?.id)
        doc.baked = compiled
        val view = LiveScene(doc)
        val drive = state.copy(curPage = 2, gear = "D", speedKmh = 28)
        view.update(drive, 0)
        assertTrue(view.normal.isEmpty())
        view.update(drive.copy(speedKmh = 31), 33)
        assertEquals(child, view.normal.single())
        assertEquals(before, doc.toLayoutJson().toString())
        assertNull(doc.copy().baked)
    }

    @Test
    fun opacityCroppingAndDayNightArePartOfOcclusionProof() {
        val bottom = node("bottom", 20)
        val top = bottom.copy(id = "cover", assetDark = "dark", assetLight = "light")
        val assets = mapOf("dark" to ImageInfo(50, 50, true), "light" to ImageInfo(50, 50, false))
        fun roles(upper: ThemeWidget, dark: Boolean = true, lower: ThemeWidget = bottom) =
            ThemeCompiler.compile(theme(lower, upper), assets).layout(0, dark)
        assertEquals(Layer.COVERED, roles(top)[0])
        assertEquals(Layer.BASE, roles(top, false)[0])
        for (w in
            listOf(
                top.copy(opacity = 99),
                top.copy(imageFit = "fit"),
                top.copy(condition = "gear:P"),
                top.copy(lampKey = "turn_left"),
                top.copy(topSafety = true),
                top.copy(x = 21),
            )) {
            assertEquals(Layer.BASE, roles(w)[0])
        }
        assertEquals(Layer.DRAW, roles(top, lower = bottom.copy(lampKey = "low_beam"))[0])
        val shared = top.copy(id = "copy")
        assertEquals(Layer.COVERED, roles(top, lower = shared)[0])
        assertEquals(Layer.BASE, roles(top, dark = false, lower = shared)[0])
    }

    @Test
    fun indexedQueryIsConservativeDeduplicatedAndOrdered() {
        val widgets =
            List(900) { i ->
                node("n$i", i % 45 * 28, WidgetType.TEXT)
                    .copy(
                        binding = "gear",
                        width = 25,
                        height = 22,
                        y = i / 45 * 24,
                        topSafety = i % 4 == 0,
                        zIndex = i % 5,
                    )
            } + node("wide", 500, WidgetType.TEXT).copy(binding = "gear", overflow = "legacy")
        val view = LiveScene(preset.copy(widgets = widgets))
        view.update(state, 0)
        val rects = DirtyRects(1280, 480)
        for (x in listOf(0, 159, 320, 640, 1279)) for (y in listOf(0, 79, 240, 479)) {
            rects.reset(false)
            rects.add(x, y, x + 1, y + 1)
            rects.add(324, 241, 340, 250)
            val result = view.intersecting(rects)
            assertTrue(result.cardinality() < 160)
            for ((i, node) in view.compiled.nodes.withIndex()) {
                val r = node.area
                if (rects.intersects(r.left - 3, r.top - 3, r.right + 3, r.bottom + 3))
                    assertTrue("missing " + node.widget.id, result[i])
            }
        }
    }

    @Test
    fun cacheRejectsCorruptionNewAssetsOrDifferentProjection() {
        val root = tmp.newFolder()
        val dir = tmp.newFolder()
        val source = File(root, "logo").apply { writeText("abcd") }
        val pkg =
            theme(
                    node("stamp").copy(assetDark = "logo"),
                    node("gauge", 300, WidgetType.ARC_GAUGE).copy(binding = "speed_kmh"),
                )
                .copy(rootDirPath = root.path)
        fun bake(t: ThemePackage = pkg, model: String = "car") =
            ThemeCompiler.compile(t, cache = BakeCache.create(dir, t, model))
        assertFalse(bake().cacheHit)
        assertTrue(bake().cacheHit)
        val file = dir.listFiles()!!.single()
        val data = file.readBytes()
        data[data.lastIndex] = data.last().inc()
        file.writeBytes(data)
        assertFalse(bake().cacheHit)
        assertTrue(bake().cacheHit)
        assertFalse(bake(model = "other").cacheHit)
        assertFalse(bake(pkg.copy(manifest = pkg.manifest.copy(width = 640))).cacheHit)
        assertFalse(bake(pkg.copy(widgets = pkg.widgets.reversed())).cacheHit)
        val stamp = source.lastModified()
        source.writeText("wxyz")
        source.setLastModified(stamp)
        assertFalse(bake().cacheHit)
        assertTrue(bake().cacheHit)
        val broken = File(root, "regular").apply { writeText("file") }
        assertFalse(
            ThemeCompiler.compile(pkg, cache = BakeCache.create(broken, pkg, "car")).cacheHit
        )
    }

    @Test
    fun diagnosticsCountOnlyActiveWidgetsAndDoNotConfuseDarkLampsWithPrunedNodes() {
        val doc =
            theme(
                node("lamp", type = WidgetType.LAMP).copy(lampKey = "low_beam"),
                node("art", 200).copy(assetDark = "art"),
                node("unused", 300).copy(opacity = 0),
                node("number", 480, WidgetType.TEXT).copy(binding = "speed_kmh", topSafety = true),
            )
        val assets = mapOf("art" to ImageInfo(1024, 1024, true))
        val compiled = ThemeCompiler.compile(doc, assets)
        val r = compiled.report(doc, state, assets)
        assertEquals(2, r.visible)
        assertEquals(1, r.removed)
        assertEquals(1, r.baked)
        assertEquals(1, r.highFrequency)
        assertEquals(1, r.safety)
        assertEquals(256L * 256 * 4, r.imageBytes)
        assertTrue(r.notes.any { "1/4" in it })
        assertEquals(
            3,
            compiled.report(doc, state.copy(activeLamps = listOf("low_beam")), assets).visible,
        )
    }
}
