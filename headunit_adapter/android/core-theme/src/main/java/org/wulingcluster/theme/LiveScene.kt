package org.wulingcluster.theme

import java.util.BitSet
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import org.wulingcluster.sdk.StandardVehicleState

/**
 * Worker-owned projection of the live scene. Uptime, link state and inactive pages are
 * intentionally not render keys. Visibility includes all ancestor conditions.
 */
class LiveScene(val theme: ThemePackage) {
    private val nodes = theme.scene.ordered
    private val index = SignalIndex(theme.scene)
    private val candidates = BitSet()
    internal val dirty = BitSet()
    internal var repaintAll = true
        private set

    private val visible = BooleanArray(nodes.size)
    internal val base = ArrayList<ThemeWidget>()
    internal val normal = ArrayList<ThemeWidget>()
    internal val safety = ArrayList<ThemeWidget>()
    internal var baseDirty = true
    internal var speed = 0f
    internal var power = 0f
    internal var frameTime = 0L
    private var last: StandardVehicleState? = null
    private var speedVisible = false
    private var powerVisible = false
    private var speedContinuous = false
    private var powerContinuous = false
    private val blinking = ArrayList<Int>()
    var moving = false
        private set

    var nextBlink = Long.MAX_VALUE
        private set

    private fun project(s: StandardVehicleState) {
        base.clear()
        normal.clear()
        safety.clear()
        blinking.clear()
        speedVisible = false
        powerVisible = false
        speedContinuous = false
        powerContinuous = false
        for ((i, w) in nodes.withIndex()) {
            if (!visible[i]) continue
            // Cache only the contiguous, opaque-backed prefix. Never reorder a static
            // decoration above or below a dynamic node or the external video layer.
            when {
                w.topSafety -> safety.add(w)
                normal.isEmpty() &&
                    (w.type == WidgetType.BACKGROUND ||
                        w.type == WidgetType.IMAGE ||
                        (w.type == WidgetType.TEXT && w.binding.isEmpty())) -> base.add(w)
                else -> normal.add(w)
            }
            if (w.type == WidgetType.LAMP && w.blinkMs > 0 && s.hasLamp(w.lampKey)) blinking.add(i)
            if (w.binding == "speed_kmh") {
                speedVisible = true
                speedContinuous = speedContinuous || w.type != WidgetType.TEXT || w.precision > 0
            }
            if (w.binding == "power_pct") {
                powerVisible = true
                powerContinuous = powerContinuous || w.type != WidgetType.TEXT || w.precision > 0
            }
        }
    }

    /**
     * True only when a visual input changed. The caller also wakes at nextBlink and while moving.
     */
    fun update(s: StandardVehicleState, now: Long, reset: Boolean = false): Boolean {
        val old = last
        var changed =
            reset || old == null || s.themeDark != old.themeDark || s.curPage != old.curPage
        repaintAll = changed
        dirty.clear()
        if (old !== s || reset) {
            var rebuild = changed
            var prefixChanged = changed
            index.select(candidates, old, s, changed)
            var cursor = candidates.nextSetBit(0)
            while (cursor >= 0) {
                val i = cursor
                cursor = candidates.nextSetBit(i + 1)
                val w = nodes[i]
                val shown = theme.scene.shown(w, s)
                if (visible[i] != shown) {
                    visible[i] = shown
                    repaintAll = true
                    changed = true
                    rebuild = true
                    if (!w.topSafety) prefixChanged = true
                }
                if (shown && old != null && contentChanged(w, old, s)) {
                    dirty.set(i)
                    if (w.type == WidgetType.IMAGE && !w.topSafety) prefixChanged = true
                    changed = true
                    if (w.type == WidgetType.LAMP && w.blinkMs > 0) rebuild = true
                }
            }
            if (rebuild) project(s)
            if (prefixChanged) baseDirty = true
        }

        val beforeSpeed = speed
        val beforePower = power
        // Preserve the 30 fps smoothing constant at variable frame intervals. Waiting
        // for a new sample while stationary must not count as time in the animation.
        val dt = (now - frameTime).coerceIn(0L, if (moving) 250L else 33L)
        val factor = if (reset || old == null) 1f else 1f - 0.72f.pow(dt / 33.333f)
        speed = approach(speed, s.speedKmh.toFloat(), if (speedVisible) factor else 1f)
        power = approach(power, s.powerPct.toFloat(), if (powerVisible) factor else 1f)
        moving = speed != s.speedKmh.toFloat() || power != s.powerPct.toFloat()
        if (speedVisible && differs(beforeSpeed, speed, speedContinuous)) dirty.or(index.speed)
        if (powerVisible && differs(beforePower, power, powerContinuous)) dirty.or(index.power)

        nextBlink = Long.MAX_VALUE
        for (i in blinking) {
            val w = nodes[i]
            val phase = now / w.blinkMs
            if ((phase xor (frameTime / w.blinkMs)) and 1L != 0L) dirty.set(i)
            nextBlink = min(nextBlink, (phase + 1) * w.blinkMs)
        }
        frameTime = now
        last = s
        return changed || !dirty.isEmpty
    }

    internal fun dirtyWidgets(visit: (ThemeWidget) -> Unit) {
        var i = dirty.nextSetBit(0)
        while (i >= 0) {
            if (visible[i]) visit(nodes[i])
            i = dirty.nextSetBit(i + 1)
        }
    }

    private fun differs(a: Float, b: Float, continuous: Boolean) =
        if (continuous) a != b else a.roundToInt() != b.roundToInt()

    private fun approach(from: Float, target: Float, factor: Float): Float {
        val value = from + (target - from) * factor
        return if (abs(value - target) < 0.25f) target else value
    }

    private fun contentChanged(
        w: ThemeWidget,
        a: StandardVehicleState,
        b: StandardVehicleState,
    ): Boolean {
        if (w.type == WidgetType.PAGE_CARD) return pageChanged(a, b)
        if (w.lampKey == "ALL_STRIP") return a.activeLamps != b.activeLamps
        if (w.lampKey.isNotEmpty() && a.hasLamp(w.lampKey) != b.hasLamp(w.lampKey)) return true
        return when (w.binding) {
            "",
            "page_label",
            "speed_kmh",
            "power_pct" -> false
            "gear",
            "gear_strip" -> a.gear != b.gear
            "clock" -> a.clockText != b.clockText
            "odo_km",
            "odo_short" -> a.odoKm != b.odoKm
            "trip_km" -> a.tripKm != b.tripKm
            "odo_trip" -> a.odoKm != b.odoKm || a.tripKm != b.tripKm
            "powertrain_mode" -> a.powertrain != b.powertrain || a.driveMode != b.driveMode
            "soc_range" -> a.soc != b.soc || a.evRangeKm != b.evRangeKm
            else -> Signals.number(w.binding, a) != Signals.number(w.binding, b)
        }
    }

    private fun pageChanged(a: StandardVehicleState, b: StandardVehicleState): Boolean =
        a.faultPopupId != b.faultPopupId ||
            when (b.curPage) {
                0 ->
                    a.hasLamp("door_open") != b.hasLamp("door_open") ||
                        a.hasLamp("hv_ready") != b.hasLamp("hv_ready")
                1 ->
                    a.evRangeKm != b.evRangeKm ||
                        a.fuelRangeKm != b.fuelRangeKm ||
                        a.powertrain != b.powertrain ||
                        a.powerKw != b.powerKw ||
                        a.tripKm != b.tripKm
                2 ->
                    !a.tireKpa.contentEquals(b.tireKpa) ||
                        !a.tireTempC.contentEquals(b.tireTempC) ||
                        !a.tireAlert.contentEquals(b.tireAlert)
                4 -> a.adasPopupId != b.adasPopupId
                else ->
                    a.modelId != b.modelId ||
                        a.powertrain != b.powertrain ||
                        a.odoKm != b.odoKm ||
                        a.hevOdoKm != b.hevOdoKm ||
                        a.lampWord1 != b.lampWord1 ||
                        a.lampWord2 != b.lampWord2 ||
                        a.swVersion != b.swVersion
            }
}
