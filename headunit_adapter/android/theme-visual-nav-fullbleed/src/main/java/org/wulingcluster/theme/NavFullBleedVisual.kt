package org.wulingcluster.theme

import android.graphics.Canvas

/**
 * 「全幅自绘地图」视觉实现（key = `nav.fullbleed`），从基座 core-theme 抽出的独立模块。
 *
 * - 注册后由 `F510sAmapNavVectorRenderer` 按布局节点的 `visual` key 调用；
 * - 画布实例与渲染器持有的 style/assets 绑定缓存，热路径零额外分配；
 * - 视觉参数全部来自主题布局 `params`（缺省为 Apple 默认画面，画面与重构前一致）。
 */
object NavFullBleedVisual : ThemeVisual {
    const val KEY = "nav.fullbleed"
    /** 卡片式自绘地图（Apple 三栏仪表右侧）：复用同一视觉实现，由布局层做圆角裁剪与等比 Cover 缩放。 */
    const val KEY_CARD = "nav.card"

    private var impl: F510sNavFullBleedCanvas? = null
    private var implStyle: F510sNavVisualStyle? = null
    private var implAssets: F510sNavVectorAssets? = null

    /** app 启动时调用一次。 */
    fun register() {
        ThemeVisualRegistry.register(KEY, this)
        ThemeVisualRegistry.register(KEY_CARD, this)
    }

    override fun draw(canvas: Canvas, frame: ThemeVisualFrame) {
        var target = impl
        if (target == null || implStyle !== frame.style || implAssets !== frame.assets) {
            target = F510sNavFullBleedCanvas(frame.style, frame.assets)
            impl = target
            implStyle = frame.style
            implAssets = frame.assets
        }
        target.draw(canvas, frame)
    }
}
