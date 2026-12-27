package org.wulingcluster.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

/**
 * 全幅自绘地图组件（MAP_FULLBLEED）契约：
 * - 归入 NAV 组 → ThemePackage.usesNavigationWidgets 为真 → 运行时会自动绑定高德 AIDL 导航桥；
 * - 默认矩形 1280×480 居中贴满画布；usesRoad 参与导航推进/车速刷新脏位；
 * - LiveScene 可正常投影与更新。
 */
class FullBleedMapComponentTest {
    private fun packageWith(vararg components: Pair<String, ClusterComponent>): ThemePackage {
        val widgets =
            components.map { (id, c) ->
                val view = c.create(id, 1280, 480)
                if (c == ClusterComponent.MAP_FULLBLEED) view.copy(x = 0, y = 0, width = 1280, height = 480)
                else view
            }
        return ThemePackage(
            manifest = ThemeManifest(id = "test_fullbleed", name = "全幅自绘地图测试", modelId = "F510C"),
            widgets = widgets,
        )
    }

    @Test
    fun componentContractAndNavGroupRegistration() {
        val c = ClusterComponent.MAP_FULLBLEED
        assertEquals(ComponentGroup.NAV, c.group)
        assertEquals(1280, c.width)
        assertEquals(480, c.height)
        assertTrue(c.usesRoad)
        val node = c.create("map", 1280, 480)
        assertEquals(WidgetType.INSTRUMENT, node.type)
        assertEquals(0f.coerceAtLeast(0f).toInt(), node.x)
        assertEquals(0, node.y)
        assertEquals(1280, node.width)
        assertEquals(480, node.height)
    }

    @Test
    fun fullBleedMapEnablesNavigationWidgetsAndCompiles() {
        val map = ClusterComponent.MAP_FULLBLEED.create("map_fullbleed", 1280, 480)
            .copy(x = 0, y = 0, width = 1280, height = 480)
        val speed = ThemeWidget(
            "speed_val", "车速", WidgetType.TEXT, 36, 52, 160, 78,
            zIndex = 15, binding = "speed_kmh", fontSize = 48f, topSafety = true,
        )
        val pkg = ThemePackage(
            manifest = ThemeManifest(
                id = "test_fullbleed", name = "全幅自绘地图测试", modelId = "F510C",
                requiredSignals = listOf("vehicle.speed"),
            ),
            widgets = listOf(map, speed),
        )
        assertTrue(pkg.usesNavigationWidgets)
        assertTrue(pkg.usesRoadWidgets)
        assertEquals(setOf(ClusterComponent.MAP_FULLBLEED), pkg.components)

        val lamps = listOf("turn_left", "turn_right", "low_beam").associateWith { it }
        val profile = TargetProfile("F510C", 1280, 480, listOf(0), lamps)
        assertEquals(emptyList<String>(), pkg.scene.problems(profile))
    }

    @Test
    fun liveSceneProjectsAndUpdatesFullBleedMap() {
        val pkg = packageWith("map_fullbleed" to ClusterComponent.MAP_FULLBLEED)
        val scene = LiveScene(pkg)
        val s0 = StandardVehicleState()
        assertTrue(scene.update(s0, 0L))
        assertTrue(scene.normal.any { it.id == "map_fullbleed" })
        // 非导航输入不强制整帧重建，但再次 update 不抛异常且投影稳定
        scene.update(s0.copy(speedKmh = 42), 100L)
        assertTrue(scene.normal.any { it.id == "map_fullbleed" })
    }
}
