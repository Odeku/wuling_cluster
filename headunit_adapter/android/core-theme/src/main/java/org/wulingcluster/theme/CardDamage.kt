package org.wulingcluster.theme

import org.wulingcluster.sdk.StandardVehicleState

internal fun StandardVehicleState.driveStatusText(): String = when {
    hasLamp("hv_ready") -> "READY 可行驶"
    hasLamp("hv") -> "HV 高压上电"
    else -> "待机中"
}

/** The card backdrop and page title stay fixed until the page or theme changes. */
internal fun DirtyRects.card(w: ThemeWidget, a: StandardVehicleState, b: StandardVehicleState) {
    val cx = w.x + w.width / 2
    val cy = w.y + w.height / 2
    val bottom = w.y + w.height
    if (a.faultPopupId != b.faultPopupId) {
        val half = maxOf(200, w.width / 2)
        add(cx - half, bottom - 56, cx + half, bottom - 8)
    }
    when (b.curPage) {
        0 -> {
            if (a.driveStatusText() != b.driveStatusText())
                add(cx - 112, cy - 24, cx + 112, cy + 18)
            if (a.hasLamp("door_open") != b.hasLamp("door_open"))
                add(cx - 150, bottom - 50, cx + 150, bottom - 12)
        }
        1 -> {
            val dx = (w.width * .22f).toInt()
            if (a.evRangeKm != b.evRangeKm) add(cx - dx - 176, cy - 56, cx - dx + 176, cy + 16)
            if (a.fuelRangeKm != b.fuelRangeKm || a.powertrain != b.powertrain)
                add(cx + dx - 176, cy - 56, cx + dx + 176, cy + 16)
            if (a.tripKm != b.tripKm || a.powerKw != b.powerKw)
                add(cx - 256, bottom - 56, cx + 256, bottom - 14)
        }
        2 -> {
            for (i in 0..3) {
                if (
                    a.tireKpa[i] == b.tireKpa[i] &&
                        a.tireTempC[i] == b.tireTempC[i] &&
                        a.tireAlert[i] == b.tireAlert[i]
                )
                    continue
                val x = cx + (w.width * if (i % 2 == 0) -.24f else .24f).toInt()
                val y = cy + (w.height * if (i < 2) -.19f else .19f).toInt()
                add(x - 104, y - 38, x + 104, y + 36)
            }
        }
        4 -> if (a.adasPopupId != b.adasPopupId) add(cx - 200, cy - 30, cx + 200, cy + 24)
        else -> {
            // Version and model strings are supplied by the adapter and can overflow the card.
            fun row(y: Int) = add(w.x + 20, w.y + y - 26, Int.MAX_VALUE, w.y + y + 12)
            if (a.modelId != b.modelId || a.powertrain != b.powertrain) row(96)
            if (a.odoKm != b.odoKm || a.hevOdoKm != b.hevOdoKm) row(136)
            if (a.lampWord1 != b.lampWord1 || a.lampWord2 != b.lampWord2) row(176)
            if (a.swVersion != b.swVersion) row(216)
        }
    }
}

internal fun StandardVehicleState.badgeKeys() =
    activeLamps.filter { it != "turn_left" && it != "turn_right" }.take(12)

// Drawing and erasing use identical positions, including the gap around the clock.
internal inline fun ThemeWidget.badgeSlots(count: Int, visit: (Int, Int) -> Unit) {
    var left = x
    for (i in 0 until count) {
        if (left in 551..719) left = 720
        if (left + 56 > x + width) break
        visit(i, left)
        left += 60
    }
}

internal fun DirtyRects.badges(w: ThemeWidget, a: StandardVehicleState, b: StandardVehicleState) {
    val old = a.badgeKeys()
    val new = b.badgeKeys()
    val cy = w.y + w.height / 2
    w.badgeSlots(maxOf(old.size, new.size)) { i, x ->
        if (old.getOrNull(i) != new.getOrNull(i))
            add(x - 12, minOf(w.y - 2, cy - 16), x + 66, maxOf(w.y + w.height + 2, cy + 18))
    }
}
