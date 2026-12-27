package org.wulingcluster.theme

import java.util.BitSet
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import org.wulingcluster.sdk.StandardVehicleState

/** Turn indicators follow the vehicle bit. Other custom lamps retain their authored period. */
internal val ThemeWidget.blinksLocally: Boolean
    get() = type == WidgetType.LAMP && blinkMs > 0 &&
        lampKey != "turn_left" && lampKey != "turn_right"

/**
 * Worker-owned projection of the live scene. Uptime, link state and inactive pages are
 * intentionally not render keys. Visibility includes all ancestor conditions.
 */
class LiveScene(val theme: ThemePackage) {
    internal val compiled = theme.baked ?: ThemeCompiler.compile(theme)
    private val nodes = compiled.nodes
    private val index = compiled.index
    private val eligible = BitSet()
    private val drawable = BitSet()
    private val hits = BitSet()
    private val candidates = BitSet()
    internal val dirty = BitSet()
    internal var repaintAll = true
        private set

    private val visible = BitSet()
    private val visibilityChanges = BitSet()
    internal val base = ArrayList<ThemeWidget>()
    internal val tracks = ArrayList<ThemeWidget>()
    private val baked = BitSet()
    internal val normal = ArrayList<ThemeWidget>()
    internal val safety = ArrayList<ThemeWidget>()
    /** Fullscreen external video (e.g. CarPlay Ultra): keep only lamp language on top of the video. */
    internal val ultraSafety = ArrayList<ThemeWidget>()
    internal var baseDirty = true
    internal var speed = 0f
    internal var power = 0f
    internal var frameTime = 0L
    private var last: StandardVehicleState? = null
    internal var previous: StandardVehicleState? = null
        private set

    internal var previousSpeed = 0f
        private set

    internal var previousPower = 0f
        private set

    private var speedVisible = false
    private var powerVisible = false
    private var speedContinuous = false
    private var powerContinuous = false
    private val blinking = ArrayList<Int>()
    private val instruments = ArrayList<Int>()
    internal var navSnapshot = ClusterNavSnapshot.EMPTY
        private set
    internal var media: L31MusicRenderState? = null
        private set
    internal var roadAdvance = false
        private set
    internal var allowNavRoadSimSpeed = false
        private set
    internal var allowNavRoadOfflineFallback = false
        private set
    internal var dateText = ""
        private set
    private var nextDateCheck = 0L
    private var nextMediaCheck = 0L
    var moving = false
        private set

    var nextBlink = Long.MAX_VALUE
        private set

    private fun selectLayout(s: StandardVehicleState) {
        val layout = compiled.layout(s.curPage, s.themeDark)
        eligible.clear()
        visible.clear()
        base.clear()
        tracks.clear()
        baked.clear()
        for (i in nodes.indices) {
            when (layout[i]) {
                Layer.ABSENT,
                Layer.COVERED -> continue
                Layer.BASE -> {
                    base.add(nodes[i].widget)
                    baked.set(i)
                }
                Layer.TRACK -> tracks.add(nodes[i].widget)
                Layer.DRAW -> Unit
            }
            eligible.set(i)
        }
        baseDirty = true
    }

    internal fun intersecting(damage: DirtyRects): BitSet {
        compiled.grid.query(damage, hits)
        hits.and(drawable)
        return hits
    }

    private fun project(s: StandardVehicleState) {
        normal.clear()
        safety.clear()
        ultraSafety.clear()
        blinking.clear()
        instruments.clear()
        speedVisible = false
        powerVisible = false
        speedContinuous = false
        powerContinuous = false
        drawable.clear()
        drawable.or(visible)
        drawable.andNot(baked)
        var cursor = drawable.nextSetBit(0)
        while (cursor >= 0) {
            val i = cursor
            cursor = drawable.nextSetBit(i + 1)
            val w = nodes[i].widget
            if (w.topSafety) {
                safety.add(w)
                if (w.isSafetyLamp) ultraSafety.add(w)
            } else normal.add(w)
            if (w.component != null) instruments.add(i)
            if (w.blinksLocally && s.hasLamp(w.lampKey)) blinking.add(i)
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
    fun update(
        s: StandardVehicleState, now: Long, reset: Boolean = false,
        nav: ClusterNavSnapshot = ClusterNavSnapshot.EMPTY,
        music: L31MusicRenderState? = null,
        advanceRoad: Boolean = false,
        navDue: Boolean = false,
        allowSimSpeed: Boolean = false,
        allowOfflineFallback: Boolean = false,
    ): Boolean {
        allowNavRoadSimSpeed = allowSimSpeed
        allowNavRoadOfflineFallback = allowOfflineFallback
        val old = last
        var changed =
            reset || old == null || s.themeDark != old.themeDark || s.curPage != old.curPage
        repaintAll = changed
        previous = old
        previousSpeed = speed
        previousPower = power
        dirty.clear()
        visibilityChanges.clear()
        if (changed) selectLayout(s)
        if (old !== s || reset) {
            var rebuild = changed
            index.select(candidates, old, s, changed)
            candidates.and(eligible)
            var cursor = candidates.nextSetBit(0)
            while (cursor >= 0) {
                val i = cursor
                cursor = candidates.nextSetBit(i + 1)
                val w = nodes[i].widget
                val shown = nodes[i].enabled(s)
                if (visible[i] != shown) {
                    visible[i] = shown
                    visibilityChanges.set(i)
                    dirty.set(i)
                    changed = true
                    rebuild = true
                }
                if (shown && old != null && contentChanged(w, old, s)) {
                    dirty.set(i)
                    changed = true
                    if (w.blinksLocally) rebuild = true
                }
            }
            if (rebuild) project(s)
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
            val w = nodes[i].widget
            val phase = now / w.blinkMs
            if ((phase xor (frameTime / w.blinkMs)) and 1L != 0L) dirty.set(i)
            nextBlink = min(nextBlink, (phase + 1) * w.blinkMs)
        }
        if (instruments.isNotEmpty()) {
            updateInstruments(s, now, nav, music, advanceRoad, navDue, changed)
        }
        frameTime = now
        last = s
        return changed || !dirty.isEmpty
    }

    // Timed events share the same monotonic clock as the built-in renderer. Hidden pages
    // do not subscribe to a ticker. Only the affected component rectangle is invalidated.
    private fun updateInstruments(
        s: StandardVehicleState, now: Long, nav: ClusterNavSnapshot,
        music: L31MusicRenderState?, advance: Boolean, navDue: Boolean, reset: Boolean,
    ) {
        val oldNav = navSnapshot
        val oldMedia = media
        navSnapshot = nav
        media = music
        roadAdvance = advance
        val navChanged = oldNav !== nav && (oldNav.visibleVersion != nav.visibleVersion ||
            oldNav.routeEpoch != nav.routeEpoch || oldNav.sourceEpoch != nav.sourceEpoch ||
            oldNav.mode != nav.mode || oldNav.trafficLight != nav.trafficLight ||
            oldNav.camera != nav.camera || oldNav.safetyAlert != nav.safetyAlert ||
            oldNav.guide != nav.guide || oldNav.tmc != nav.tmc || oldNav.lanes != nav.lanes ||
            oldNav.maneuverVector != nav.maneuverVector || oldNav.location != nav.location)
        val mediaChanged = oldMedia?.stateVersion != music?.stateVersion ||
            oldMedia?.snapshot != music?.snapshot || oldMedia?.coverRevision != music?.coverRevision ||
            oldMedia?.lyrics != music?.lyrics
        val playing = music?.snapshot?.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING
        val progressDue = now >= nextMediaCheck
        if (progressDue || mediaChanged) nextMediaCheck = now + if (playing) 200L else 1000L
        fun blink(index: Int, half: Long?) {
            if (half == null) return
            if (now / half != frameTime / half) dirty.set(index)
            nextBlink = min(nextBlink, now + half - now % half)
        }
        val checkDate = (reset || now >= nextDateCheck) && ClusterComponent.DATE in theme.components
        val oldDate = dateText
        if (checkDate) {
            dateText = instrumentDate()
            nextDateCheck = now + 1000L
        }
        for (i in instruments) {
            val w = nodes[i].widget
            val type = w.component ?: continue
            when (type.group) {
                ComponentGroup.NAV -> {
                    if (navChanged || navDue || advance && type.usesRoad) dirty.set(i)
                }
                ComponentGroup.MEDIA -> {
                    // The music bridge may publish asynchronously without a vehicle packet.
                    nextBlink = min(nextBlink, nextMediaCheck)
                    if (mediaChanged || playing && progressDue && type != ClusterComponent.COVER) dirty.set(i)
                }
                else -> when (type) {
                    ClusterComponent.DATE -> {
                        if (oldDate != dateText) dirty.set(i)
                        nextBlink = min(nextBlink, nextDateCheck)
                    }
                    ClusterComponent.CRUISE -> if (NavDriverAssist.visibleIndicator(NavDriverAssist.forVehicle(s)) == 1)
                        blink(i, 500L)
                    ClusterComponent.INDICATOR -> blink(i, F510sSafetyOverlayRenderer.blinkHalfPeriodMs(w.lampKey, s))
                    ClusterComponent.SAFETY_BAR -> {
                        blink(i, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("hdc", s))
                        blink(i, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("adas_collision", s))
                    }
                    else -> Unit
                }
            }
        }
    }

    /** A disappearing node still owns pixels on the previous canvas. */
    internal fun dirtyWidgets(
        visit: (widget: ThemeWidget, shown: Boolean, toggled: Boolean) -> Unit
    ) {
        var i = dirty.nextSetBit(0)
        while (i >= 0) {
            if (visible[i] || visibilityChanges[i])
                visit(nodes[i].widget, visible[i], visibilityChanges[i])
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
        if (w.modeTint && a.driveModeDisplay != b.driveModeDisplay) return true
        if (w.type == WidgetType.PAGE_CARD) return pageChanged(a, b)
        if (w.component != null && !w.component.isMeter) return w.component.changed(a, b)
        if (w.binding in InstrumentSignals.names) {
            return if (w.type == WidgetType.TEXT) {
                InstrumentSignals.text(w.binding, a) != InstrumentSignals.text(w.binding, b)
            } else Signals.number(w.binding, a) != Signals.number(w.binding, b)
        }
        if (w.lampKey == "ALL_STRIP") return a.lampStripChanged(b)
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
            "powertrain_mode" -> a.powertrain != b.powertrain || a.driveModeDisplay != b.driveModeDisplay
            "drive_mode" -> a.driveMode != b.driveMode || a.powertrain != b.powertrain
            "lamp_primary" -> a.activeLamps != b.activeLamps || a.driveMode != b.driveMode
            "fault_codes", "fault_active" -> a.lampWord1 != b.lampWord1 || a.lampWord2 != b.lampWord2
            "soc_range" -> a.soc != b.soc || a.evRangeKm != b.evRangeKm
            // 媒体内容由音乐版本号触发整帧重建（LiveScene.update reset），这里不重复比较
            "media_title", "media_artist", "media_state", "media_playing", "media_has_track",
            "media_position_ms", "media_duration_ms", "media_progress", "media_position_text",
            "media_remaining_text", "media_duration_text", "media_lyric_prev",
            "media_lyric_current", "media_lyric_next" -> a.clockText != b.clockText
            else -> Signals.number(w.binding, a) != Signals.number(w.binding, b)
        }
    }

    private fun pageChanged(a: StandardVehicleState, b: StandardVehicleState): Boolean =
        a.faultPopupId != b.faultPopupId || a.modelId != b.modelId ||
            when (b.curPage) {
                0 ->
                    a.pageDoors() != b.pageDoors() ||
                        a.driveStatusText() != b.driveStatusText()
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
