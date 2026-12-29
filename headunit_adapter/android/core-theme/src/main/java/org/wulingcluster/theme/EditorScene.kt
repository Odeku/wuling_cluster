package org.wulingcluster.theme

import org.wulingcluster.sdk.StandardVehicleState

/** Presentation only. Never stored in a theme or sent to the vehicle. */
enum class LampView(val title: String) {
    DIM("淡显灯位"),
    ON("全部常亮"),
    SIMULATED("跟随模拟"),
}

val ThemeWidget.isLampNode: Boolean
    get() =
        type == WidgetType.LAMP || component == ClusterComponent.INDICATOR ||
            (type == WidgetType.IMAGE &&
                (lampKey.isNotBlank() ||
                    condition.startsWith("on:") ||
                    condition.startsWith("off:")))

/**
 * The editor uses the same ordered items for painting and hit testing. A lit preview of one node
 * must not switch on other widgets bound to the same vehicle signal.
 */
class EditorScene(
    val scene: Scene,
    val state: StandardVehicleState,
    selected: Set<String>,
    mode: LampView,
    stripKeys: Collection<String>,
    showAllSlotGuides: Boolean = false,
    nav: org.wulingcluster.sdk.ClusterNavSnapshot? = null,
    music: org.wulingcluster.sdk.L31MusicRenderState? = null,
    now: Long = 0L,
) {
    data class Item(val widget: ThemeWidget, val sample: StandardVehicleState)

    val items: List<Item>
    val slotGuides: List<ThemeWidget>
    private val visible: Set<String>

    init {
        BindingFrame.preview(scene.theme, nav, now, music)
        val normal = mutableListOf<Item>()
        val foreground = mutableListOf<Item>()
        for (w in scene.ordered) {
            if (!w.isLampNode || mode == LampView.SIMULATED) {
                if (scene.shown(w, state)) normal += Item(w, state)
                continue
            }
            // Respect deliberate hiding, including an invisible parent. Selection alone
            // may reveal a conditional lamp on another page, without changing the page.
            if (!w.visible || w.opacity == 0) continue
            val focus = w.id in selected
            if (!focus && !(scene.ancestors(w.id) + w).all { it.editorMatches(state) }) continue

            val strip = w.type == WidgetType.LAMP && w.lampKey == "ALL_STRIP"
            val lit =
                scene.shown(w, state) &&
                    when {
                        strip -> state.activeLamps.any { it != "turn_left" && it != "turn_right" }
                        w.lampKey.isNotBlank() -> state.hasLamp(w.lampKey)
                        else -> w.type == WidgetType.IMAGE
                    }
            val alpha =
                if (!focus && !lit && mode == LampView.DIM) (w.opacity * 45 / 100).coerceAtLeast(1)
                else w.opacity
            val keys =
                when {
                    strip && (!lit || mode == LampView.ON) -> stripKeys.toList()
                    !strip && !state.hasLamp(w.lampKey) && w.lampKey.isNotBlank() ->
                        state.activeLamps + w.lampKey
                    else -> state.activeLamps
                }
            val sample = if (keys === state.activeLamps) state else state.copy(activeLamps = keys)
            val item =
                Item(w.copy(blinkMs = 0, opacity = alpha, topSafety = focus || w.topSafety), sample)
            if (focus) foreground += item else normal += item
        }
        items = normal + foreground
        visible = items.mapTo(mutableSetOf()) { it.widget.id }
        // Guides are editor overlays. Never change the slot itself or its hit area.
        slotGuides =
            items.mapNotNull { item ->
                item.widget.takeIf {
                    it.type == WidgetType.VIDEO_SLOT && (showAllSlotGuides || it.id in selected)
                }
            }
    }

    private fun ThemeWidget.editorMatches(state: StandardVehicleState): Boolean =
        if (condition.startsWith("on:") || condition.startsWith("off:"))
            visible && (pageFilter < 0 || pageFilter == state.curPage)
        else matches(state)

    fun shown(id: String) = id in visible

    fun hits(x: Float, y: Float): List<ThemeWidget> =
        items.asReversed().mapNotNull { item -> item.widget.takeIf { it.pickableAt(x, y) } }
}
