package org.wulingcluster.theme

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 设计稿主题包回归：整屏音乐 v1.4.1（/主题设计_整屏音乐/music_fullscreen_stage.wctheme.zip）。
 * 用真实 ThemeArchive.importZip + checkResources 验证能导入、素材齐全，且结构符合本轮定稿：
 * 无进度条/时间节点、无 LAMP 节点、单灯文本 lamp_primary、56px 单行底栏；
 * 路线 A 的 media.* / vehicle.drive_mode / vehicle.lamp_primary 已登记运行时，Scene.problems 为空。
 */
class MusicThemePackageTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zipFile(): File {
        val candidates =
            listOf(
                File("../../../主题设计_整屏音乐/music_fullscreen_stage.wctheme.zip"),
                File("../../主题设计_整屏音乐/music_fullscreen_stage.wctheme.zip"),
                File("../主题设计_整屏音乐/music_fullscreen_stage.wctheme.zip"),
                File("主题设计_整屏音乐/music_fullscreen_stage.wctheme.zip"),
            )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun importsAndMatchesV141Layout() {
        val zip = zipFile()
        assumeTrue("缺少设计稿主题包 ${zip.absolutePath}", zip.isFile)

        val archive = ThemeArchive(temp.newFolder())
        val pkg = zip.inputStream().use { archive.importZip(it) }

        // 与 resources.json 对照：每个素材存在、大小与 sha256 一致
        val resDir = File(pkg.rootDirPath)
        val declared =
            JSONObject(File(resDir, "resources.json").readText()).getJSONArray("resources")
                .let { arr -> (0 until arr.length()).associate { arr.getJSONObject(it).getString("path") to arr.getJSONObject(it).getString("sha256") } }
        archive.checkResources(pkg) { file ->
            val bytes = file.readBytes()
            val rel = file.relativeTo(resDir).path
            assertEquals("素材 sha256 不一致 $rel", declared.getValue(rel), sha256(bytes))
        }
        assertEquals(3, declared.size)
        assertEquals(3, pkg.assets().size)

        assertEquals("music_fullscreen_stage", pkg.manifest.id)
        assertEquals("1.4.1", pkg.manifest.version)
        assertEquals(2, pkg.manifest.schemaVersion)
        assertEquals(26, pkg.widgets.size)

        val expectedSignals =
            listOf(
                "media.title", "media.artist", "media.state", "media.lyric_prev", "media.lyric_current",
                "media.lyric_next", "vehicle.speed", "vehicle.gear_strip", "vehicle.clock",
                "vehicle.drive_mode", "vehicle.lamp_primary", "battery.soc", "battery.range",
                "fuel.bars", "fuel.range",
            )
        assertEquals(expectedSignals.toSet(), pkg.manifest.requiredSignals.toSet())

        val byId = pkg.widgets.associateBy { it.id }
        // 无进度条/时间节点，无 LAMP 组件，只有一个灯语文本
        assertTrue(pkg.widgets.none { it.id in setOf("progress", "time_pos", "time_rem") })
        assertTrue(pkg.widgets.none { it.type == WidgetType.LAMP })
        assertEquals(setOf("elec_bar", "fuel_bar"), pkg.widgets.filter { it.type == WidgetType.PROGRESS_BAR }.map { it.id }.toSet())
        val lamp = byId.getValue("lamp_primary")
        assertEquals(WidgetType.TEXT, lamp.type)
        assertEquals("lamp_primary", lamp.binding) // 导入按 Signals.legacy 归一为旧名
        assertEquals(350, lamp.x)
        assertEquals(437, lamp.y)

        // 56px 单行底栏 + 驾驶模式中文信号 + 电/油同款条
        val rail = byId.getValue("footer_rail")
        assertEquals(424, rail.y)
        assertEquals(56, rail.height)
        assertTrue(rail.topSafety)
        assertEquals("drive_mode", byId.getValue("mode_val").binding)
        assertEquals("speed_kmh", byId.getValue("speed_val").binding) // 导入时按 Signals.legacy 归一为旧名
        assertEquals(768, byId.getValue("elec_bar").x)
        assertEquals("PHEV", byId.getValue("fuel_group").condition.substringAfter(':'))

        // 歌词块下移 40px
        assertEquals(216, byId.getValue("lyric_prev").y)
        assertEquals(248, byId.getValue("lyric_cur").y)
        assertEquals(314, byId.getValue("lyric_next").y)

        // 真实 F510S 规格下：路线 A 信号已登记到 Signals/docs，全部 requiredSignals 均可解析，无任何结构告警
        val profile = TargetProfile("F510S", 1280, 480, listOf(0, 1, 2, 4, 5), emptyMap())
        val scene = pkg.scene
        assertEquals(26, scene.nodes.size)
        assertEquals(emptyList<String>(), scene.problems(profile))
    }
}
