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
    CARD,
    EXTRA;

    val bit = 1 shl ordinal

    companion object {
        // The extended vehicle fields are independent of speed, instantaneous power and time.
        // Keep those frequent changes out of the text-formatting and condition checks.
        val instrumentFields = EXTRA.bit or CARD.bit or MODE.bit or LAMPS.bit or TIRES.bit or
            RANGE.bit or FUEL.bit

        fun forComponent(kind: ClusterComponent): Int = when (kind) {
            ClusterComponent.NAVIGATION, ClusterComponent.NAV_LANES, ClusterComponent.ASSIST_ROAD,
            ClusterComponent.ROAD_MESSAGES -> EXTRA.bit or MODE.bit or CARD.bit or LAMPS.bit or SPEED.bit or GEAR.bit
            ClusterComponent.NAV_LEFT_WING -> EXTRA.bit or CARD.bit or MODE.bit or SPEED.bit or POWER.bit or KW.bit
            ClusterComponent.NAV_RIGHT_WING -> MODE.bit or EXTRA.bit or CARD.bit or SOC.bit or RANGE.bit or FUEL.bit
            ClusterComponent.NAV_BAY -> instrumentFields or TRIP.bit or ODO.bit
            ClusterComponent.NAV_ODO -> TRIP.bit or ODO.bit or MODE.bit or CARD.bit
            else -> forGroup(kind)
        }

        private fun forGroup(kind: ClusterComponent): Int = when (kind.group) {
            ComponentGroup.SAFETY -> instrumentFields or CLOCK.bit or GEAR.bit
            ComponentGroup.VEHICLE -> instrumentFields or SOC.bit
            ComponentGroup.NAV -> MODE.bit or CARD.bit or
                if (kind.usesRoad) EXTRA.bit or SPEED.bit or GEAR.bit else 0
            ComponentGroup.MEDIA -> 0
            ComponentGroup.INFO -> if (kind == ClusterComponent.TRIP)
                TRIP.bit or ODO.bit or MODE.bit or CARD.bit else 0
            ComponentGroup.GAUGE -> if (kind == ClusterComponent.POWER_RAIL) KW.bit or POWER.bit else 0
        }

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
                "powertrain_mode",
                "drive_mode" -> MODE.bit
                "lamp_primary" -> LAMPS.bit or MODE.bit
                "fault_codes", "fault_active" -> LAMPS.bit
                "clock" -> CLOCK.bit
                else -> when {
                    key in InstrumentSignals.names -> instrumentFields
                    key.startsWith("tire_") -> TIRES.bit
                    else -> 0
                }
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
            if (a.lampWord1 != b.lampWord1 || a.lampWord2 != b.lampWord2) bits = bits or LAMPS.bit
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
            if (InstrumentSignals.changed(a, b)) bits = bits or EXTRA.bit
            return bits
        }
    }
}

internal val String.isTimedMediaSignal: Boolean
    get() = when (this) {
        "media_progress", "media_position_ms", "media_position_text", "media_remaining_text",
        "media_lyric_prev", "media_lyric_current", "media_lyric_next" -> true
        else -> false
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
            else -> if (w.condition in InstrumentSignals.conditions) Input.instrumentFields else Input.forBinding(key)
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
                val value =
                    if (key.startsWith("media_")) ThemeMediaState.number(key) ?: return false
                    else Signals.number(key, s) ?: return false
                val limit = threshold ?: return false
                if (op == "lt") value < limit else value > limit
            }
            else -> InstrumentSignals.matches(w.condition, s)
        }
    }
}

/** Precomputed reverse index. Parent visibility is part of each child's dependencies. */
internal class SignalIndex(nodes: List<BakedNode>) {
    private val all = BitSet()
    private val subscribers = Array(Input.entries.size) { BitSet() }
    val speed = BitSet()
    val power = BitSet()
    // Include inherited conditions even for hidden children. A bridge event can reveal them.
    val media = BitSet()
    val timedMediaRules = BitSet()
    val ambient = BitSet()
    val covers = BitSet()

    init {
        for ((i, node) in nodes.withIndex()) {
            val w = node.widget
            all.set(i)
            if (w.dynamic == DYNAMIC_COVER_AMBIENT) ambient.set(i)
            if (w.dynamic == DYNAMIC_COVER || ambient[i]) covers.set(i)
            if (w.binding.startsWith("media_") || covers[i] || node.rules.any { it.key.startsWith("media_") })
                media.set(i)
            if (node.rules.any { it.key.isTimedMediaSignal }) timedMediaRules.set(i)
            var bits = node.inputs
            if (w.lampKey.isNotEmpty()) bits = bits or Input.LAMPS.bit
            if (w.modeTint || w.binding == "powertrain_mode") bits = bits or Input.MODE.bit or Input.CARD.bit
            if (w.type == WidgetType.PAGE_CARD) bits = -1
            if (w.component != null) bits = bits or Input.forComponent(w.component)
            // Gauge ticks invalidate only interpolated visuals. Text subscribes to the raw signal.
            when {
                w.binding == "speed_kmh" && w.usesGaugeMotion -> speed.set(i)
                w.binding == "power_pct" && w.usesGaugeMotion -> power.set(i)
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
