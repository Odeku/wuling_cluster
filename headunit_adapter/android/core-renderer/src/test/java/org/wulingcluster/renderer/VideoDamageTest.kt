package org.wulingcluster.renderer

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.sdk.VideoChannel
import org.wulingcluster.theme.DirtyRects

class VideoDamageTest {
    private val a = LayerStamp(Any(), LayerSpec("a", x = 20, y = 42, width = 96, height = 64), 1L)
    private val b =
        LayerStamp(Any(), LayerSpec("b", x = 832, y = 280, width = 160, height = 128), 1L)
    private val d = DirtyRects(1280, 480).apply { reset(false) }

    @Test
    fun protocolUsesStableChannelIdsAndRejectsUnknownValues() {
        assertEquals(VideoChannel.NORMAL, VideoChannel.fromId(0))
        assertEquals(VideoChannel.TOP, VideoChannel.fromId(1))
        assertNull(VideoChannel.fromId(2))
        assertNull(VideoChannel.fromId(-1))
        assertEquals(VideoChannel.NORMAL, a.channel)
    }

    @Test
    fun channelTakesPrecedenceOverAnyZAndZOrdersWithinEachChannel() {
        val high = VideoLayerInfo(a.spec.copy(zIndex = Int.MAX_VALUE), VideoChannel.NORMAL)
        val low = VideoLayerInfo(b.spec.copy(zIndex = Int.MIN_VALUE), VideoChannel.TOP)
        val layers = listOf(
            VideoLayerInfo(LayerSpec("caption"), VideoChannel.TOP),
            high,
            low,
            VideoLayerInfo(LayerSpec("card"), VideoChannel.NORMAL),
        ).sortedWith(VideoLayerInfo.drawOrder)
        assertEquals(listOf("card", "a", "b", "caption"), layers.map { it.spec.layerId })
        val snapshot = layers.map { LayerStamp(Any(), it.spec, 1L, it.channel) }
        assertEquals(2, snapshot.topPassStart(safety = true))
        assertEquals(4, snapshot.topPassStart(safety = false))
    }

    @Test
    fun topPassDoesNotDoubleBlendAndRetiringItRestoresTheUnderlyingTheme() {
        val top = b.copy(channel = VideoChannel.TOP, spec = b.spec.copy(alpha = 0.5f))
        val next = listOf(a, top)
        assertEquals(1, next.topPassStart(safety = true))
        assertEquals(2, next.topPassStart(safety = false))
        assertEquals(0, listOf(top).topPassStart(safety = true))
        assertEquals(1, listOf(a).topPassStart(safety = true))
        assertEquals(0, emptyList<LayerStamp>().topPassStart(safety = true))
        d.includeLayers(next, listOf(a))
        assertEquals(1, d.count)
        assertArrayEquals(intArrayOf(832, 280, 992, 408), d.coordinates.copyOf(4))
    }

    @Test
    fun topLayerIsLastAndBlendsOnceAboveEveryOverlay() {
        val normal = a.copy(spec = a.spec.copy(zIndex = Int.MAX_VALUE))
        val top = b.copy(channel = VideoChannel.TOP, spec = b.spec.copy(zIndex = Int.MIN_VALUE, alpha = .5f))
        for (widgetsAbove in listOf(false, true)) {
            for (bar in listOf(false, true)) {
                for (snapshot in listOf(listOf(top), listOf(normal, top), listOf(normal))) {
                    val painted = mutableListOf<String>()
                    val count = snapshot.composeVideoPasses(
                        separateTop = widgetsAbove || bar,
                        below = { end ->
                            if (!widgetsAbove) painted.add("widgets")
                            snapshot.take(end).forEach { painted.add(it.channel.name) }
                            if (widgetsAbove) painted.add("widgets")
                            end
                        },
                        overlay = { if (bar) painted.add("bar") },
                        top = { start, previous ->
                            assertEquals(previous, start)
                            snapshot.drop(start).forEach { painted.add(it.channel.name) }
                            previous + snapshot.size - start
                        },
                    )
                    val expected = buildList {
                        if (!widgetsAbove) add("widgets")
                        if (normal in snapshot) add("NORMAL")
                        if (widgetsAbove) add("widgets")
                        if (bar) add("bar")
                        if (top in snapshot) add("TOP")
                    }
                    assertEquals(expected, painted)
                    assertEquals(snapshot.size, count)
                }
            }
        }
    }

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
