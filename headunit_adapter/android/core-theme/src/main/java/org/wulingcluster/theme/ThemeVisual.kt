package org.wulingcluster.theme

import android.graphics.Canvas
import org.json.JSONObject
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.NavMode

/**
 * 主题自绘视觉扩展点（B+ 架构）。
 *
 * - 布局节点用字符串 key（[ThemeWidget.visual]）声明要用的自绘视觉；
 * - 实现放在独立 Gradle 模块（如 `:theme-visual-nav-fullbleed`），由 app 启动时注册；
 * - `core-theme` 不依赖任何具体视觉，新主题只要写布局/参数就不需要改基座；
 * - 旧主题包未写 `visual` 时，回退到内置组件默认 key（[ClusterComponent.defaultVisualKey]），保持兼容。
 */
fun interface ThemeVisual {
    /** 每帧调用；画布为整屏 1280×480 原始坐标，实现不得跨帧保留 [frame]。 */
    fun draw(canvas: Canvas, frame: ThemeVisualFrame)
}

/**
 * 单帧绘制上下文。渲染器每帧复用同一实例并就地刷新字段（热路径零分配），
 * 因此实现方只能在 [ThemeVisual.draw] 调用期间读取。
 */
class ThemeVisualFrame {
    var width: Float = 0f
    var height: Float = 0f
    var dark: Boolean = false
    lateinit var snapshot: ClusterNavSnapshot
    var mode: NavMode = NavMode.STANDBY
    var visual: NavVisualGuidance? = null
    lateinit var lanes: NavLaneLayout
    lateinit var motion: NavRoadMotion
    var nowMs: Long = 0L
    lateinit var style: F510sNavVisualStyle
    lateinit var assets: F510sNavVectorAssets
    lateinit var displayLight: NavDisplayLight
    /** 车辆 CAN 交通信号灯码：0 未亮 / 1 红 / 2 黄 / 3 绿；导航倒计时优先于该值。 */
    var vehicleTrafficLight: Int = 0
    var params: ThemeVisualParams = ThemeVisualParams.EMPTY
}

/** 布局节点 `params` 的只读访问：全部带默认值，缺省时保持既有画面。解析一次后复用。 */
class ThemeVisualParams(raw: String = "") {
    private val json: JSONObject? = runCatching {
        raw.trim().takeIf { it.startsWith("{") }?.let { JSONObject(it) }
    }.getOrNull()

    val isEmpty: Boolean get() = json == null || json.length() == 0

    fun string(key: String, fallback: String): String {
        val o = json ?: return fallback
        if (!o.has(key) || o.isNull(key)) return fallback
        return o.optString(key, fallback).ifBlank { fallback }
    }

    fun bool(key: String, fallback: Boolean): Boolean {
        val o = json ?: return fallback
        if (!o.has(key) || o.isNull(key)) return fallback
        return o.optBoolean(key, fallback)
    }

    fun float(key: String, fallback: Float): Float {
        val o = json ?: return fallback
        if (!o.has(key) || o.isNull(key)) return fallback
        val v = o.optDouble(key, fallback.toDouble())
        return if (v.isFinite()) v.toFloat() else fallback
    }

    fun int(key: String, fallback: Int): Int {
        val o = json ?: return fallback
        if (!o.has(key) || o.isNull(key)) return fallback
        return o.optInt(key, fallback)
    }

    override fun toString(): String = json?.toString() ?: ""

    companion object {
        val EMPTY = ThemeVisualParams("")
    }
}

/** 主题视觉注册表：key → 实现；由 app 启动时装配，渲染热路径只做一次 HashMap 查找。 */
object ThemeVisualRegistry {
    private val visuals = HashMap<String, ThemeVisual>()

    @Synchronized
    fun register(key: String, visual: ThemeVisual) {
        val k = key.trim()
        require(k.isNotEmpty()) { "visual key 不能为空" }
        visuals[k] = visual
    }

    @Synchronized
    fun unregister(key: String) {
        visuals.remove(key.trim())
    }

    @Synchronized
    fun find(key: String): ThemeVisual? = visuals[key.trim()]

    @Synchronized
    fun clear() {
        visuals.clear()
    }

    @Synchronized
    fun keys(): Set<String> = visuals.keys.toSet()

    /** 布局节点显式 `visual` 优先，否则回退内置组件的默认 key（旧主题包兼容）。 */
    fun keyOf(widget: ThemeWidget): String =
        widget.visual.trim().ifEmpty { widget.component?.defaultVisualKey.orEmpty() }
}
