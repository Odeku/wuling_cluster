package org.wulingcluster.renderer

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.theme.DirtyRects

class VideoDamageTest {
    private val a = LayerStamp(Any(), LayerSpec("a", x = 20, y = 42, width = 96, height = 64), 1L)
    private val b =
        LayerStamp(Any(), LayerSpec("b", x = 832, y = 280, width = 160, height = 128), 1L)
    private val d = DirtyRects(1280, 480).apply { reset(false) }

    @Test
    fun movesEraseOldAndPaintNewWithoutDirtyingStaticLayers() {
        d.includeLayers(listOf(a, b), listOf(a.copy(spec = a.spec.copy(x = 404)), b))
        assertEquals(2, d.count)
        assertArrayEquals(intArrayOf(16, 42, 128, 106, 400, 42, 512, 106), d.coordinates.copyOf(8))
    }

    @Test
    fun revisionChangesAndRemovalsJoinExistingThemeDamage() {
        d.add(70, 51, 100, 92)
        d.includeLayers(listOf(a, b), listOf(a.copy(frame = 2L)))
        assertEquals(2, d.count)
        assertFalse(d.full)
        assertTrue((0 until d.count).any { d.coordinates[it * 4] == 832 })
        assertTrue((0 until d.count).any { d.coordinates[it * 4] == 16 })
    }

    @Test
    fun geometryAndAlphaChangeAndLargeFootprintFallsBack() {
        d.includeLayers(listOf(a), listOf(a.copy(spec = a.spec.copy(alpha = .2f))))
        assertEquals(1, d.count)
        d.includeLayers(
            emptyList(),
            listOf(b.copy(spec = b.spec.copy(x = 0, y = 0, width = 1280, height = 480))),
        )
        assertTrue(d.full)
    }
}
