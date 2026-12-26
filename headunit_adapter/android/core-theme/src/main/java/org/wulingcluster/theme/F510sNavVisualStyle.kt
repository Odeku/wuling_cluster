package org.wulingcluster.theme

import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.roundToInt
import org.wulingcluster.theme.L31AuroraWingPalette.Companion.withAlpha

/** 仅依赖色板；可在 JVM 上验证昼金、昼蓝的对比度，不实例化任何 Android 对象。 */
@Suppress("UNUSED_PARAMETER")
internal object NavMaterial {
    const val DISTANCE = 46f
    const val DISTANCE_COMPACT = 40f
    const val DISTANCE_SCALE_X = 1f
    const val STREET = 22f
    const val STREET_COMPACT = 20f
    const val UNIT = 18f
    const val SIGNAL_SEC = 50f
    const val EVENT_DIST = 16f
    const val EVENT_LABEL = 15f
    const val BOTTOM_DIST = 17f
    const val BOTTOM_META = 15f
    const val LANE_BADGE = 12f
    const val BODY = 14f
    const val NOTE = 12f

    // 驾驶模式仅用于壳体强调色，导航颜色不随模式漂移。
    fun route(p: L31AuroraWingPalette, m: L31ModeAccent): Int = p.m5.turn
    fun ambient(p: L31AuroraWingPalette): Int = p.m5.peak

    fun roadTone(p: L31AuroraWingPalette, stop: Int): Int = when (stop) {
        0 -> p.m5.far
        1 -> p.m5.mid
        else -> p.m5.near
    }

    fun roadAsphalt(p: L31AuroraWingPalette): Int = p.m5.mid
    fun advisedLaneFill(p: L31AuroraWingPalette, m: L31ModeAccent): Int = p.m5.wash
    fun advisedLaneEdge(p: L31AuroraWingPalette, m: L31ModeAccent): Int = p.m5.rail
    fun unadvisedLaneDim(p: L31AuroraWingPalette): Int = 0
    fun advisedLaneArrow(p: L31AuroraWingPalette, m: L31ModeAccent): Int = p.m5.arrow
    fun unadvisedLaneArrow(p: L31AuroraWingPalette): Int = p.m5.other
    fun specialLaneEdge(p: L31AuroraWingPalette, laneType: Int): Int =
        if (p.isDay) 0xFF956517.toInt() else 0xFFF2C775.toInt()
    fun specialLaneBadgeText(p: L31AuroraWingPalette, laneType: Int): Int =
        if (p.isDay) 0xFF704500.toInt() else 0xFFFFDB8F.toInt()

    fun eventChipFill(p: L31AuroraWingPalette, accent: Int = p.m5.amber): Int =
        withAlpha(p.m5.chip, if (p.isDay) 0.80f else 0.72f)
    fun safetyYellow(p: L31AuroraWingPalette): Int = 0xFFFFD34E.toInt()
    fun safetyInk(p: L31AuroraWingPalette): Int = 0xFF17191C.toInt()
    fun safetyBadgeFill(p: L31AuroraWingPalette): Int = eventChipFill(p)
    fun serviceAccent(p: L31AuroraWingPalette): Int =
        if (p.isDay) 0xFF006759.toInt() else 0xFF64DBCC.toInt()

    /** 纯 JVM SrcOver Alpha 合成（假定 background 为不透明色），供对比度校验复用。 */
    fun compositeOver(foreground: Int, background: Int): Int {
        val alpha = ((foreground ushr 24) and 0xFF) / 255f
        val inv = 1f - alpha
        val fr = (foreground ushr 16) and 0xFF
        val fg = (foreground ushr 8) and 0xFF
        val fb = foreground and 0xFF
        val br = (background ushr 16) and 0xFF
        val bg = (background ushr 8) and 0xFF
        val bb = background and 0xFF
        val r = (fr * alpha + br * inv).roundToInt().coerceIn(0, 255)
        val g = (fg * alpha + bg * inv).roundToInt().coerceIn(0, 255)
        val b = (fb * alpha + bb * inv).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/** 仅由一个 renderer 持有。revision 随色板或驾驶模式变化，不随快照版本变动。 */
internal class F510sNavVisualStyle {
    lateinit var p: L31AuroraWingPalette
        private set
    lateinit var m: L31ModeAccent
        private set
    var route = 0
        private set
    var revision = 0
        private set
    private var prepared = false
    private val regular = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    private val heavy = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    private val standard = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val tabularLabel = Paint(standard).apply { fontFeatureSettings = "tnum" }
    private var label = standard
    private val tabularDigits get() = label === tabularLabel
    private val distanceDigits = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
        textScaleX = NavMaterial.DISTANCE_SCALE_X
    }

    fun prepare(palette: L31AuroraWingPalette, driveMode: String) {
        val accent = palette.modeAccent(driveMode)
        if (prepared && p === palette && m === accent) return
        p = palette
        m = accent
        revision++
        route = NavMaterial.route(p, m)
        prepared = true
    }

    /** 距离数字独立测绘，不影响单位、路名的画笔及裁切缓存。 */
    fun distanceText(size: Float): Paint {
        distanceDigits.textScaleX = NavMaterial.DISTANCE_SCALE_X
        distanceDigits.textSize = size
        distanceDigits.color = p.m5.ink
        return distanceDigits
    }

    /** 返回共享文字画笔，调用方应立即绘制，不能跨组件保留。 */
    fun text(
        size: Float,
        color: Int,
        bold: Boolean = false,
        align: Paint.Align = Paint.Align.LEFT,
        tabular: Boolean = false,
    ): Paint {
        label = if (tabular) tabularLabel else standard
        label.textSize = size
        label.typeface = if (bold) heavy else regular
        label.color = color
        label.textAlign = align
        return label
    }

    private class FitSlot {
        var source: String? = null
        var width = 0f
        var size = 0f
        var face: Typeface? = null
        var tabular = false
        var result = ""
    }
    private val slots = Array(24) { FitSlot() }
    private var next = 0

    /** 缓存已测宽的结果；不能在每一帧二分截取长地名，也不能拆开代理对。 */
    fun fit(raw: String, maxWidth: Float): String {
        if (maxWidth <= 0f || raw.isEmpty()) return ""
        for (slot in slots) {
            if (slot.width == maxWidth && slot.size == label.textSize && slot.face === label.typeface &&
                slot.tabular == tabularDigits && slot.source == raw
            ) return slot.result
        }
        val slot = slots[next]
        next = (next + 1) % slots.size
        val clean = raw.trim()
        val fitted = if (label.measureText(clean) <= maxWidth) clean else {
            val available = maxWidth - label.measureText("…")
            if (available < 0f) return ""
            var count = label.breakText(clean, true, available, null)
            if (count > 0 && clean[count - 1].isHighSurrogate()) count--
            clean.substring(0, count).trimEnd() + "…"
        }
        slot.source = raw
        slot.width = maxWidth
        slot.size = label.textSize
        slot.face = label.typeface
        slot.tabular = tabularDigits
        slot.result = fitted
        return fitted
    }

    fun clearCache() {
        prepared = false
        for (slot in slots) {
            slot.source = null
            slot.result = ""
        }
        next = 0
    }
}
