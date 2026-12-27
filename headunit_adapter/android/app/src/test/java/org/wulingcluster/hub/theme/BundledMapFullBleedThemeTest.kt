package org.wulingcluster.hub.theme

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.theme.ClusterComponent
import org.wulingcluster.theme.TargetProfile
import org.wulingcluster.theme.ThemeManifest
import org.wulingcluster.theme.ThemePackage
import org.wulingcluster.theme.ThemeVisualRegistry

/** 全屏地图 HUD 随 APK 打包（assets/builtin_themes/nav_fullbleed_hud），校验资源完整且可独立解析。 */
class BundledMapFullBleedThemeTest {
    private fun assetDir(): File =
        listOf(
                File("src/main/assets/builtin_themes/nav_fullbleed_hud"),
                File("app/src/main/assets/builtin_themes/nav_fullbleed_hud"),
            )
            .firstOrNull { it.isDirectory }
            ?: error("找不到内置全屏地图主题资源目录")

    @Test
    fun bundledFullBleedThemeParsesAndPassesSceneChecks() {
        val dir = assetDir()
        val manifest = ThemeManifest.fromJson(JSONObject(File(dir, "manifest.json").readText()))
        assertEquals("nav_fullbleed_hud", manifest.id)
        assertEquals("F510C", manifest.modelId)
        assertEquals(1280, manifest.width)
        assertEquals(480, manifest.height)
        assertEquals(2, manifest.schemaVersion)

        val widgets = ThemePackage.parseWidgets(JSONObject(File(dir, "layout.json").readText()), manifest.schemaVersion)
        assertEquals(36, widgets.size)
        val map = widgets.single { it.component == ClusterComponent.MAP_FULLBLEED }
        assertEquals("nav.fullbleed", map.visual)
        assertEquals("nav.fullbleed", ThemeVisualRegistry.keyOf(map))
        assertTrue(map.paramsValue.bool("showLimit", false))
        assertTrue(map.paramsValue.bool("showTrafficLight", false))
        assertTrue(map.paramsValue.bool("showCamera", false))
        assertTrue(map.paramsValue.bool("showFooter", false))
        assertTrue(map.paramsValue.bool("showCruiseHud", false))
        assertEquals(92f, map.paramsValue.float("carWidth", 0f))
        assertEquals(98f, map.paramsValue.float("carHeight", 0f))
        assertEquals(428f, map.paramsValue.float("carGround", 0f))

        val imageAssets =
            widgets
                .flatMap { listOf(it.assetDark, it.assetLight) }
                .filter { it.isNotBlank() }
                .distinct()
        assertTrue(imageAssets.isNotEmpty())
        imageAssets.forEach { path -> assertTrue("缺少内置素材 $path", File(dir, path).isFile) }

        val profile =
            TargetProfile(
                "nav_fullbleed_hud_check",
                1280,
                480,
                listOf(0, 1, 2, 4, 5),
                mapOf("turn_left" to "左", "turn_right" to "右", "low_beam" to "近光"),
            )
        val pkg = ThemePackage(manifest, widgets, dir.absolutePath)
        assertTrue(pkg.scene.problems(profile).toString(), pkg.scene.problems(profile).isEmpty())
    }
}
