package org.wulingcluster.theme

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal fun ThemeWidget.fraction(value: Float): Float {
    // 默认油表与原厂采用同一刻度。自定义量程仍按原始值线性映射。
    val fraction = if (binding == "fuel_bars" && min == 0f && max == 100f) {
        FuelGauge.fraction(value.toInt())
    } else {
        ((value - min) / (max - min).coerceAtLeast(.001f)).coerceIn(0f, 1f)
    }
    return if (reverse) 1f - fraction else fraction
}

internal fun ThemeWidget.arcStroke() = stroke.coerceAtMost(min(width, height) / 3f)

internal fun ThemeWidget.powerBand(raw: Float) =
    when {
        binding != "power_pct" -> 0
        raw < -2f -> -1
        raw > 65f -> 1
        else -> 0
    }

/** Includes the old fill when it shrinks, switches color or crosses zero. */
internal fun DirtyRects.gauge(w: ThemeWidget, before: Float?, after: Float?) {
    if (full || before == after) return
    if (before == null || after == null) {
        add(w.x - 2, w.y - 2, w.x + w.width + 2, w.y + w.height + 2)
        return
    }
    val a = w.fraction(before)
    val b = w.fraction(after)
    val fuelColorChanged = w.binding == "fuel_bars" &&
        FuelGauge.low(before.toInt()) != FuelGauge.low(after.toInt())
    if (w.type == WidgetType.PROGRESS_BAR) {
        val recolor = fuelColorChanged || w.binding == "soc" && (before <= 20) != (after <= 20)
        if (a == b && !recolor) return
        val radius = min(w.cornerRadius, w.height / 2f)
        val short = w.width * min(a, b)
        // The left cap can also change with width (radius scaling and AA).
        // Keep both caps, leaving the flat middle untouched on long bars.
        if (!recolor && radius > 0 && short > 2 * radius)
            add(w.x - 2, w.y - 2, w.x + ceil(radius).toInt() + 3, w.y + w.height + 2)
        val start = if (recolor || short <= 2 * radius) 0f else short - radius
        add(
            w.x + floor(start).toInt() - 2,
            w.y - 2,
            w.x + ceil(w.width * max(a, b)).toInt() + 2,
            w.y + w.height + 2,
        )
        return
    }
    if (a == b && !fuelColorChanged && w.powerBand(before) == w.powerBand(after)) return
    val zero = w.fraction(0f)
    val start = w.arcStart + zero * w.arcSweep
    val oldSweep = (a - zero) * w.arcSweep
    val newSweep = (b - zero) * w.arcSweep
    // Skia may retessellate the entire active arc when its end moves. Include
    // both sweeps, not just the moving cap. The fixed track needs no damage.
    val lo = start + min(0f, min(oldSweep, newSweep))
    val hi = start + max(0f, max(oldSweep, newSweep))
    if (!lo.isFinite() || !hi.isFinite() || hi - lo >= 360f || lo < -3600f || hi > 3600f) {
        add(w.x - 2, w.y - 2, w.x + w.width + 2, w.y + w.height + 2)
        return
    }
    val thickness = w.arcStroke()
    val cx = w.x + w.width / 2f
    val cy = w.y + w.height / 2f
    val rx = w.width / 2f - thickness
    val ry = w.height / 2f - thickness
    val first = Math.toRadians(lo.toDouble())
    val last = Math.toRadians(hi.toDouble())
    val x1 = cx + rx * cos(first)
    val x2 = cx + rx * cos(last)
    val y1 = cy + ry * sin(first)
    val y2 = cy + ry * sin(last)
    var left = min(x1, x2)
    var right = max(x1, x2)
    var top = min(y1, y2)
    var bottom = max(y1, y2)
    for (q in ceil(lo / 90f).toInt()..floor(hi / 90f).toInt()) {
        when (q and 3) {
            0 -> right = (cx + rx).toDouble()
            1 -> bottom = (cy + ry).toDouble()
            2 -> left = (cx - rx).toDouble()
            3 -> top = (cy - ry).toDouble()
        }
    }
    val pad = thickness / 2 + 3
    add(
        floor(left - pad).toInt(),
        floor(top - pad).toInt(),
        ceil(right + pad).toInt(),
        ceil(bottom + pad).toInt(),
    )
}
