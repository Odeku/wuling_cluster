package org.wulingcluster.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 独立模块 :theme-visual-nav-fullbleed 的注册契约。 */
class NavFullBleedVisualTest {
    @Test
    fun registersUnderNavFullbleedKey() {
        try {
            NavFullBleedVisual.register()
            assertSame(NavFullBleedVisual, ThemeVisualRegistry.find("nav.fullbleed"))
            assertEquals("nav.fullbleed", NavFullBleedVisual.KEY)
            assertEquals(NavFullBleedVisual.KEY, ClusterComponent.MAP_FULLBLEED.defaultVisualKey)
            assertTrue("nav.fullbleed" in ThemeVisualRegistry.keys())
        } finally {
            ThemeVisualRegistry.clear()
        }
    }
}
