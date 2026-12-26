package org.wulingcluster.theme

import java.util.BitSet
import org.wulingcluster.sdk.StandardVehicleState

/** 红黄制动、陡坡缓降、碰撞预警等灯名不变时也可能需要重绘徽章。 */
internal fun StandardVehicleState.lampStripChanged(other: StandardVehicleState): Boolean =
    activeLamps != other.activeLamps || brakeRedActive != other.brakeRedActive ||
        hdcState != other.hdcState || adasCollisionState != other.adasCollisionState

/** A binding may depend on several fields. Pages and day/night changes force a fresh projection. */
internal enum class Input {
    SPEED,
    POWER,
    KW,
    SOC,
    RANGE,
    FUEL,
    ODO,
    TRIP,
    MODE,
    GEAR,
    CLOCK,
    TIRES,
    LAMPS,
    CARD;

    val bit = 1 shl ordinal

    companion object {
        fun forBinding(key: String): Int =
            when (key) {
                "speed_kmh" -> SPEED.bit
                "power_pct" -> POWER.bit
                "power_kw" -> KW.bit
                "soc" -> SOC.bit
                "soc_range" -> SOC.bit or RANGE.bit
                "ev_range" -> RANGE.bit
                "fuel_bars",
                "fuel_range" -> FUEL.bit or MODE.bit
                "odo_short",
                "odo_km" -> ODO.bit
                "trip_km" -> TRIP.bit
                "odo_trip" -> TRIP.bit or ODO.bit
                "gear",
                "gear_strip" -> GEAR.bit
                "powertrain_mode" -> MODE.bit
                "clock" -> CLOCK.bit
                else -> if (key.startsWith("tire_")) TIRES.bit else 0
            }

        fun changes(a: StandardVehicleState, b: StandardVehicleState): Int {
            var bits = 0
            if (a.speedKmh != b.speedKmh) bits = bits or SPEED.bit
            if (a.powerPct != b.powerPct) bits = bits or POWER.bit
            if (a.powerKw != b.powerKw) bits = bits or KW.bit
            if (a.soc != b.soc) bits = bits or SOC.bit
            if (a.evRangeKm != b.evRangeKm) bits = bits or RANGE.bit
            if (a.fuelBars != b.fuelBars || a.fuelRangeKm != b.fuelRangeKm) bits = bits or FUEL.bit
            if (a.odoKm != b.odoKm) bits = bits or ODO.bit
            if (a.tripKm != b.tripKm) bits = bits or TRIP.bit
            if (a.driveMode != b.driveMode || a.powertrain != b.powertrain) bits = bits or MODE.bit
            if (a.gear != b.gear) bits = bits or GEAR.bit
            if (a.clockText != b.clockText) bits = bits or CLOCK.bit
            if (
                !a.tireKpa.contentEquals(b.tireKpa) ||
                    !a.tireTempC.contentEquals(b.tireTempC) ||
                    !a.tireAlert.contentEquals(b.tireAlert)
            )
                bits = bits or TIRES.bit
            if (a.lampStripChanged(b)) bits = bits or LAMPS.bit
            if (
                a.faultPopupId != b.faultPopupId ||
                    a.adasPopupId != b.adasPopupId ||
                    a.lampWord1 != b.lampWord1 ||
                    a.lampWord2 != b.lampWord2 ||
                    a.modelId != b.modelId ||
                    a.swVersion != b.swVersion ||
                    a.hevOdoKm != b.hevOdoKm
            )
                bits = bits or CARD.bit
            return bits
        }
    }
}

internal class VisibilityRule(private val w: ThemeWidget) {
    val op = w.condition.substringBefore(':')
    val arg = w.condition.substringAfter(':')
    val key = if (op == "lt" || op == "gt") Signals.legacy(arg.substringBefore(':')) else ""
    val page = w.pageFilter
    val threshold = if (key.isNotEmpty()) arg.substringAfter(':').toFloatOrNull() else null
    val inputs =
        when (op) {
            "on",
            "off" -> Input.LAMPS.bit
            "gear" -> Input.GEAR.bit
            "powertrain" -> Input.MODE.bit
            else -> Input.forBinding(key)
        }

    fun matches(s: StandardVehicleState): Boolean {
        if (!w.visible || w.pageFilter >= 0 && w.pageFilter != s.curPage) return false
        return when (op) {
            "" -> true
            "on" -> s.hasLamp(arg)
            "off" -> !s.hasLamp(arg)
            "gear" -> s.gear == arg
            "powertrain" -> s.powertrain == arg
            "day" -> !s.themeDark
            "night" -> s.themeDark
            "lt",
            "gt" -> {
                val value = Signals.number(key, s) ?: return false
                val limit = threshold ?: return false
                if (op == "lt") value < limit else value > limit
            }
            else -> false
        }
    }
}

/** Precomputed reverse index. Parent visibility is part of each child's dependencies. */
internal class SignalIndex(nodes: List<BakedNode>) {
    private val all = BitSet()
    private val subscribers = Array(Input.entries.size) { BitSet() }
    val speed = BitSet()
    val power = BitSet()

    init {
        for ((i, node) in nodes.withIndex()) {
            val w = node.widget
            all.set(i)
            var bits = node.inputs
            if (w.lampKey.isNotEmpty()) bits = bits or Input.LAMPS.bit
            if (w.type == WidgetType.PAGE_CARD) bits = -1
            when (w.binding) {
                "speed_kmh" -> speed.set(i)
                "power_pct" -> power.set(i)
                else -> bits = bits or Input.forBinding(w.binding)
            }
            for (input in Input.entries) if (bits and input.bit != 0)
                subscribers[input.ordinal].set(i)
        }
    }

    fun select(
        out: BitSet,
        previous: StandardVehicleState?,
        next: StandardVehicleState,
        reset: Boolean,
    ) {
        out.clear()
        if (reset || previous == null) out.or(all)
        else if (previous !== next) {
            var bits = Input.changes(previous, next)
            while (bits != 0) {
                out.or(subscribers[Integer.numberOfTrailingZeros(bits)])
                bits = bits and (bits - 1)
            }
        }
    }
}
