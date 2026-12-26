package org.wulingcluster.renderer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.protocol.ClusterOutputMode

class ExternalVideoIsolationTest {

    @Test
    fun fullThemeIsolatesExternalVideoOnlyForMapPoweredThemes() {
        assertTrue(ClusterCompositorEngine.shouldIsolateExternalVideo(ClusterOutputMode.FULL_THEME, true))
        assertFalse(ClusterCompositorEngine.shouldIsolateExternalVideo(ClusterOutputMode.FULL_THEME, false))
    }

    @Test
    fun oemPipKeepsExternalVideoRegardlessOfActiveTheme() {
        assertFalse(ClusterCompositorEngine.shouldIsolateExternalVideo(ClusterOutputMode.OEM_PIP, true))
        assertFalse(ClusterCompositorEngine.shouldIsolateExternalVideo(ClusterOutputMode.OEM_PIP, false))
    }

    @Test
    fun oemHudKeepsExternalVideoRegardlessOfActiveTheme() {
        assertFalse(ClusterCompositorEngine.shouldIsolateExternalVideo(ClusterOutputMode.OEM_HUD, true))
        assertFalse(ClusterCompositorEngine.shouldIsolateExternalVideo(ClusterOutputMode.OEM_HUD, false))
    }
}
