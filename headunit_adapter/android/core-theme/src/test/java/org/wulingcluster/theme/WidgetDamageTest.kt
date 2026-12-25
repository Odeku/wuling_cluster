package org.wulingcluster.theme

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

class WidgetDamageTest {
    private val damage = DirtyRects(1280, 480).apply { reset(false) }
    private val power =
        ThemeWidget(
            "dial",
            "dial",
            WidgetType.ARC_GAUGE,
            46,
            83,
            282,
            202,
            binding = "power_pct",
            stroke = 15f,
        )

    @Test
    fun boundsCoverBothArcsAndRoundedCapsInEitherDirection() {
        for (reverse in listOf(true, false)) {
            for (angle in listOf(-316f, -90f, 70f, 275f, 390f)) {
                val w = power.copy(reverse = reverse, arcStart = -176f, arcSweep = angle)
                for ((old, next) in listOf(-91f to 55f, -3f to 0f, 69f to 65f, 11f to 100f)) {
                    damage.reset(false)
                    damage.gauge(w, old, next)
                    assertFalse(damage.full)
                    assertEquals(1, damage.count)
                    val zero = w.fraction(0f)
                    for (value in listOf(old, next)) {
                        for (i in 0..120) {
                            val at = zero + (w.fraction(value) - zero) * i / 120
                            val theta = Math.toRadians((w.arcStart + at * w.arcSweep).toDouble())
                            val x =
                                (w.x + w.width / 2 + (w.width / 2 - w.stroke) * cos(theta)).toInt()
                            val y =
                                (w.y + w.height / 2 + (w.height / 2 - w.stroke) * sin(theta))
                                    .toInt()
                            assertTrue(damage.contains(x - 8, y - 8, x + 8, y + 8))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun clampedFillStillNeedsRecolorAndUnavailableFuelErasesOldBar() {
        val dial = power.copy(min = 0f, max = 50f)
        damage.gauge(dial, 52f, 61f)
        assertEquals(0, damage.count)
        damage.gauge(dial, 65f, 66f)
        assertEquals(1, damage.count)
        val bar =
            ThemeWidget(
                "soc",
                "soc",
                WidgetType.PROGRESS_BAR,
                100,
                120,
                600,
                22,
                binding = "soc",
                cornerRadius = 10f,
            )
        damage.reset(false)
        damage.gauge(bar, 74f, 75f)
        assertFalse(damage.intersects(200, 120, 500, 142))
        assertTrue(damage.intersects(100, 120, 110, 142))
        assertTrue(damage.intersects(544, 120, 550, 142))
        damage.reset(false)
        damage.gauge(bar, 20f, 21f)
        assertTrue(damage.contains(100, 120, 226, 142))
        damage.reset(false)
        damage.gauge(bar.copy(binding = "fuel_range"), 19f, null)
        assertTrue(damage.contains(100, 120, 700, 142))
    }

    @Test
    fun badgeStripIgnoresArrowsAndErasesShiftedLabelsPastClock() {
        val strip =
            ThemeWidget("strip", "strip", WidgetType.LAMP, 530, 12, 600, 32, lampKey = "ALL_STRIP")
        val old = StandardVehicleState(activeLamps = listOf("hv_ready", "low_beam", "epb_work"))
        damage.badges(strip, old, old.copy(activeLamps = old.activeLamps + "turn_left"))
        assertEquals(0, damage.count)
        damage.badges(strip, old, old.copy(activeLamps = listOf("hv_ready", "epb_work")))
        assertFalse(damage.intersects(530, 12, 584, 44))
        assertTrue(damage.contains(720, 12, 834, 44))
    }

    @Test
    fun cacheStopsBeforeAnOverlappingOrTranslucentTrack() {
        val second = power.copy(id = "second", x = 528)
        val third = power.copy(id = "third", x = 550)
        val translucent = power.copy(id = "fade", opacity = 40)
        for (stop in listOf(third, translucent)) {
            val scene =
                LiveScene(
                    BuiltInPresets.f510sOemClean().copy(widgets = listOf(power, second, stop))
                )
            scene.update(StandardVehicleState(), 0)
            assertEquals(listOf(power, second), scene.tracks)
            assertEquals(listOf(power, second, stop), scene.normal)
        }
    }

    @Test
    fun singleTireAndBannerChangesStayInsideTheirRows() {
        val card = ThemeWidget("tpms", "tpms", WidgetType.PAGE_CARD, 320, 50, 640, 380)
        val initial = StandardVehicleState(curPage = 2, tireKpa = intArrayOf(238, 240, 240, 242))
        damage.card(card, initial, initial.copy(tireKpa = intArrayOf(238, 190, 240, 242)))
        assertEquals(1, damage.count)
        assertTrue(damage.intersects(790, 166, 798, 180))
        assertFalse(damage.intersects(480, 166, 500, 180))
        damage.reset(false)
        damage.card(card, initial.copy(faultPopupId = 8), initial)
        assertTrue(damage.contains(380, 378, 900, 418))
        assertFalse(damage.intersects(380, 50, 900, 320))
    }
}
