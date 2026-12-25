package org.wulingcluster.demo.staticcard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StaticCardLayoutTest {

    @Test
    fun publicWindowSizesChooseTheIntendedReadingOrder() {
        assertEquals(StaticCardMode.STANDARD, layout(640, 384).mode)
        assertEquals(StaticCardMode.WIDE, layout(840, 424).mode)
        assertEquals(StaticCardMode.WIDE, layout(840, 420).mode)
        assertEquals(StaticCardMode.COMPACT, layout(460, 200).mode)
        assertEquals(StaticCardMode.COMPACT, layout(460, 208).mode)
    }

    @Test
    fun publicWindowSizesAllHaveTwoUsableRegions() {
        listOf(
            640 to 384,
            840 to 424,
            840 to 420,
            460 to 200,
            460 to 208,
        ).forEach { (width, height) ->
            val result = layout(width, height)
            assertUsable(result)
            assertEquals(width.toFloat(), result.width)
            assertEquals(height.toFloat(), result.height)
        }
    }

    @Test
    fun wideArrangesMusicAndNavigationSideBySide() {
        val result = layout(840, 424)
        assertEquals(24f, result.music.left, EPSILON)
        assertEquals(24f, result.music.top, EPSILON)
        assertEquals(400f, result.music.bottom, EPSILON)
        assertEquals(400f, result.navigation.bottom, EPSILON)
        assertEquals(840f - 24f, result.navigation.right, EPSILON)
        assertEquals(24f, result.navigation.left - result.music.right, EPSILON)
        assertEquals(result.music.top, result.navigation.top, EPSILON)
    }

    @Test
    fun standardStacksMusicAboveNavigation() {
        val result = layout(640, 384)
        assertEquals(22f, result.music.left, EPSILON)
        assertEquals(22f, result.music.top, EPSILON)
        assertEquals(result.music.left, result.navigation.left, EPSILON)
        assertEquals(result.music.right, result.navigation.right, EPSILON)
        assertEquals(16f, result.navigation.top - result.music.bottom, EPSILON)
        assertEquals(384f - 22f, result.navigation.bottom, EPSILON)
    }

    @Test
    fun compactKeepsBothRegionsInsideTheMiniSurface() {
        val result = layout(460, 208)
        assertEquals(StaticCardMode.COMPACT, result.mode)
        assertTrue(result.navigation.top > result.music.bottom)
        assertEquals(208f - 16f, result.navigation.bottom, EPSILON)
        assertEquals(16f, result.music.left, EPSILON)
        assertTrue(result.navigation.height > layout(460, 200).navigation.height)
    }

    @Test
    fun unexpectedSizesStillProduceFiniteNonOverlappingRegions() {
        val sizes = listOf(
            1 to 1,
            32 to 32,
            120 to 40,
            320 to 180,
            480 to 320,
            500 to 480,
            559 to 1000,
            560 to 260,
            759 to 400,
            760 to 434,
            840 to 480,
            1280 to 480,
            1920 to 1080,
            2000 to 100,
            240 to 900,
        )
        sizes.forEach { (width, height) ->
            val result = layout(width, height)
            assertUsable(result)
            if (result.mode == StaticCardMode.WIDE) {
                assertTrue(result.music.right <= result.navigation.left + EPSILON)
            } else {
                assertTrue(result.music.bottom <= result.navigation.top + EPSILON)
            }
        }
    }

    @Test
    fun zeroAndNegativeInputsAreClampedInsteadOfCrashingTheRenderer() {
        listOf(0 to 0, -1 to 200, 200 to -1).forEach { (width, height) ->
            val result = layout(width, height)
            assertUsable(result)
            assertEquals(width.coerceAtLeast(1).toFloat(), result.width, EPSILON)
            assertEquals(height.coerceAtLeast(1).toFloat(), result.height, EPSILON)
        }
    }

    private fun layout(width: Int, height: Int): StaticCardLayout =
        StaticCardLayout.fromSurface(width, height)

    private fun assertUsable(layout: StaticCardLayout) {
        val areas = listOf(layout.music, layout.navigation)
        assertTrue("unit must be positive", layout.unit > 0f && layout.unit.isFinite())
        areas.forEach { area ->
            assertTrue("width", area.width > 0f && area.width.isFinite())
            assertTrue("height", area.height > 0f && area.height.isFinite())
            assertTrue("left", area.left >= -EPSILON)
            assertTrue("top", area.top >= -EPSILON)
            assertTrue("right", area.right <= layout.width + EPSILON)
            assertTrue("bottom", area.bottom <= layout.height + EPSILON)
        }
        val overlapX = layout.music.left < layout.navigation.right &&
            layout.navigation.left < layout.music.right
        val overlapY = layout.music.top < layout.navigation.bottom &&
            layout.navigation.top < layout.music.bottom
        assertTrue("regions must not overlap", !(overlapX && overlapY))
    }

    private companion object {
        const val EPSILON = 0.02f
    }
}
