package org.wulingcluster.theme

import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.sdk.nextPage
import org.wulingcluster.sdk.resolveThemeCapabilities

/** 每次应用主题创建一个实例。Hub 处理按键，合成线程只读取当前逻辑页。 */
class ThemePages(val theme: ThemePackage, supportedPages: List<Int> = CARD_PAGES) {
    val capabilities = resolveThemeCapabilities(theme.manifest.id)
    private val layoutPages: List<Int> = when {
        capabilities.supportsL31VisualPrefs || theme.fullscreenPreview -> emptyList()
        else -> {
            // 编译结果包含父组的分页条件，并已剔除隐藏、越界和条件冲突的节点。
            val declared = mutableSetOf<Int>()
            for (node in (theme.baked ?: ThemeCompiler.compile(theme)).nodes) {
                val page = node.rules.firstOrNull { it.page >= 0 }?.page
                if (page != null) declared.add(page)
                else if (node.widget.type == WidgetType.PAGE_CARD) declared.addAll(CARD_PAGES)
            }
            supportedPages.filter { it in declared }.distinct()
        }
    }

    // 单个条件页仍按原车页筛选。它也会随按键改变可见性，不再同时翻副舱。
    val order: List<Int> = layoutPages.takeIf { it.size > 1 }.orEmpty()
    val usesNavPanels = capabilities.usesNavProtocol || theme.usesNavBay
    val pageKeysControlPanel = capabilities.supportsL31VisualPrefs ||
        (theme.usesNavBay && layoutPages.isEmpty())

    @Volatile private var selected: Int? = null

    fun reset() {
        selected = null
    }

    private fun initial(raw: Int) = raw.takeIf { it in order } ?: order.first()

    /** 首次收到的就是按键时，以按下前的原车页为起点。之后只消费方向。 */
    fun observe(anchor: Int, direction: Int? = null) {
        if (order.isEmpty() || (selected != null && direction == null)) return
        val current = selected ?: initial(anchor)
        selected = direction?.let { order.nextPage(current, it) } ?: current
    }

    /** 只给正式全屏主题生成绘制视图，原始车况继续用于协议、订阅和会话校验。 */
    fun project(state: StandardVehicleState): StandardVehicleState {
        if (order.isEmpty()) return state
        val page = selected ?: initial(state.curPage)
        return if (page == state.curPage) state else state.copy(curPage = page)
    }

    internal companion object {
        val CARD_PAGES = listOf(0, 1, 2, 4, 5)
    }
}
