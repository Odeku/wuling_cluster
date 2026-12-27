package org.wulingcluster.theme

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** B+ 主题视觉扩展点契约：字符串 key 注册表、默认 key 回退、params 解析与布局往返。 */
class ThemeVisualRegistryTest {
    @Test
    fun registryRegistersResolvesAndClears() {
        val visual = ThemeVisual { _, _ -> }
        try {
            ThemeVisualRegistry.register("test.visual", visual)
            assertSame(visual, ThemeVisualRegistry.find("test.visual"))
            assertTrue("test.visual" in ThemeVisualRegistry.keys())
            ThemeVisualRegistry.unregister("test.visual")
            assertNull(ThemeVisualRegistry.find("test.visual"))
        } finally {
            ThemeVisualRegistry.clear()
        }
    }

    @Test
    fun keyOfFallsBackToComponentDefaultForLegacyPackages() {
        val legacy = ThemeWidget("map", "地图", WidgetType.INSTRUMENT, 0, 0, 1280, 480,
            component = ClusterComponent.MAP_FULLBLEED)
        assertEquals("", legacy.visual)
        assertEquals("nav.fullbleed", ThemeVisualRegistry.keyOf(legacy))

        val explicit = legacy.copy(visual = "custom.map")
        assertEquals("custom.map", ThemeVisualRegistry.keyOf(explicit))

        val plain = ThemeWidget("t", "文字", WidgetType.TEXT, 0, 0, 100, 30)
        assertEquals("", ThemeVisualRegistry.keyOf(plain))
    }

    @Test
    fun paramsParseWithDefaultsAndInvalidValues() {
        val empty = ThemeVisualParams("")
        assertTrue(empty.isEmpty)
        assertEquals(92f, empty.float("carWidth", 92f), 0f)
        assertTrue(empty.bool("showLimit", true))
        assertEquals("apple", empty.string("variant", "apple"))

        val p = ThemeVisualParams("""{"carWidth":120,"carHeight":"bad","showLimit":false,"variant":"","showFooter":true}""")
        assertFalse(p.isEmpty)
        assertEquals(120f, p.float("carWidth", 92f), 0f)
        assertEquals(98f, p.float("carHeight", 98f), 0f) // 非数字回退默认值
        assertFalse(p.bool("showLimit", true))
        assertEquals("apple", p.string("variant", "apple")) // 空串回退默认值
        assertTrue(p.bool("showFooter", false))
        assertTrue(ThemeVisualParams("{not json").isEmpty)
    }

    @Test
    fun sceneFormatRoundTripKeepsVisualAndParams() {
        val widget = ThemeWidget(
            "map_fullbleed", "全幅地图", WidgetType.INSTRUMENT, 0, 0, 1280, 480,
            component = ClusterComponent.MAP_FULLBLEED,
            visual = "nav.fullbleed",
            params = """{"carWidth":92,"showLimit":true}""",
        )
        val node = SceneFormat.encode(widget)
        val back = SceneFormat.decode(node)
        assertEquals("nav.fullbleed", back.visual)
        assertEquals(92f, back.paramsValue.float("carWidth", 0f), 0f)
        assertTrue(back.paramsValue.bool("showLimit", false))
        assertEquals(ClusterComponent.MAP_FULLBLEED, back.component)

        // 原始组件对象里确实写出 params 为 JSON 对象（不是转义字符串）
        val comp = node.getJSONArray("components").getJSONObject(0)
        assertEquals("nav.fullbleed", comp.getString("visual"))
        assertTrue(comp.get("params") is JSONObject)
    }
}
