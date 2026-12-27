package org.wulingcluster.theme

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 设计稿主题包回归：Apple 三栏仪表（/主题设计_Apple三栏仪表/apple_triple_cluster.wctheme.zip）。 */
class AppleTripleClusterThemeTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zipFile(): File =
        listOf(
            File("../../../主题设计_Apple三栏仪表/apple_triple_cluster.wctheme.zip"),
            File("../../主题设计_Apple三栏仪表/apple_triple_cluster.wctheme.zip"),
            File("../主题设计_Apple三栏仪表/apple_triple_cluster.wctheme.zip"),
            File("主题设计_Apple三栏仪表/apple_triple_cluster.wctheme.zip"),
        ).firstOrNull { it.isFile } ?: File("../../../主题设计_Apple三栏仪表/apple_triple_cluster.wctheme.zip")

    @Test
    fun importsAndPassesSceneChecks() {
        val zip = zipFile()
        assumeTrue("缺少设计稿主题包 ${zip.absolutePath}", zip.isFile)
        val pkg = zip.inputStream().use { ThemeArchive(temp.newFolder()).importZip(it) }
        assertEquals("1.0.0", pkg.manifest.version)
        assertEquals(84, pkg.widgets.size)
        assertTrue(pkg.usesMediaCover)
        assertTrue(pkg.usesMediaAmbient)

        val byId = pkg.widgets.associateBy { it.id }
        assertTrue(byId.keys.none {
            it == "soc_tag" || it.startsWith("spark_") ||
                it.startsWith("card_title_") || it.startsWith("short_") ||
                it.startsWith("map_pill_") || it.startsWith("map_foot")
        })
        assertEquals(DYNAMIC_COVER_AMBIENT, byId.getValue("bg").dynamic)
        assertEquals(DYNAMIC_COVER, byId.getValue("cover").dynamic)
        assertEquals(158f, byId.getValue("speed_val").fontSize, 0.01f)
        assertEquals("fonts/BarlowCondensed-SemiBold.ttf", byId.getValue("speed_val").fontPath)
        val powerLine = byId.getValue("power_line")
        assertEquals(-100f, powerLine.min, 0.01f)
        assertEquals(100f, powerLine.max, 0.01f)
        assertEquals("power_pct", powerLine.binding)
        val panel = byId.getValue("right_panel")
        assertEquals(394, byId.getValue("dot_0_0").y)
        assertTrue(byId.getValue("dot_0_0").y > panel.y + panel.height)
        assertEquals("总里程", byId.getValue("odo_label").format)
        val mapCard = byId.getValue("map_card")
        assertEquals("nav.card", mapCard.visual)
        assertTrue(mapCard.paramsValue.bool("showTrafficLight", false))
        assertTrue("vehicle.traffic_light" in pkg.manifest.requiredSignals)
        assertEquals(4, mapCard.pageFilter)
        assertEquals(0, byId.getValue("tpms_car").pageFilter)
        assertTrue(byId.values.any { it.pageFilter == 0 && it.id.startsWith("tile_") })
        assertTrue(byId.values.any { it.pageFilter == 1 && it.id == "ev_range_val" })
        assertTrue(byId.values.any { it.pageFilter == 2 && it.id == "trip_val" })
        assertTrue(byId.getValue("footer_rail").topSafety)

        val profile = TargetProfile("F510S", 1280, 480, listOf(0, 1, 2, 4, 5), emptyMap())
        assertEquals(emptyList<String>(), pkg.scene.problems(profile))
    }
}
