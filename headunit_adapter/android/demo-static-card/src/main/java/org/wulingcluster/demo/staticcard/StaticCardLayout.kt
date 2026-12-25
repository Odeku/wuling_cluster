package org.wulingcluster.demo.staticcard

import kotlin.math.min

/*
 * 外部窗口的三种排版形态。它们只描述卡片自己的阅读顺序，与具体应用无关。
 */
internal enum class StaticCardMode(val label: String) {
    WIDE("宽屏双栏"),
    STANDARD("标准上下"),
    COMPACT("迷你紧凑"),
}

/* 以像素为单位的绘制区域，不依赖 android.graphics，可在普通 JVM 单测中验证。 */
internal data class StaticCardArea(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/*
 * 根据 Surface 的真实像素尺寸计算绘制区域。
 *
 * 上游不同主题可以给同一个 "center" 槽位分配不同大小。示例读取实际画布后，
 * 选择横向双栏、上下分区或紧凑单列，并用一个等比单位缩放字号与间距。
 * 这里不持有画布、不读取设备参数，也不假设某个固定主题一定生效。
 */
internal data class StaticCardLayout(
    val width: Float,
    val height: Float,
    val mode: StaticCardMode,
    val unit: Float,
    val music: StaticCardArea,
    val navigation: StaticCardArea,
) {
    companion object {
        fun fromSurface(width: Int, height: Int): StaticCardLayout {
            val w = width.coerceAtLeast(1).toFloat()
            val h = height.coerceAtLeast(1).toFloat()
            return when {
                // 宽而矮的画布适合左右并排，把高度留给两行以上的音乐信息。
                w >= 760f && w / h >= 1.75f -> wide(w, h)
                // 窄窗口或高度紧张时优先保证关键信息同时可见。
                w < 560f || h < 260f -> compact(w, h)
                else -> standard(w, h)
            }
        }

        private fun wide(w: Float, h: Float): StaticCardLayout {
            // 以 840×420 左右的全景槽位为比例参考，实际宽高由调用方传入。
            val unit = min(w / 840f, h / 420f)
            val gap = 24f * unit
            val margin = 24f * unit
            val innerWidth = w - margin * 2f
            val innerHeight = h - margin * 2f
            val musicWidth = (innerWidth - gap) * 0.38f
            val music = StaticCardArea(
                left = margin,
                top = margin,
                right = margin + musicWidth,
                bottom = margin + innerHeight,
            )
            val navigation = StaticCardArea(
                left = music.right + gap,
                top = margin,
                right = w - margin,
                bottom = margin + innerHeight,
            )
            return StaticCardLayout(w, h, StaticCardMode.WIDE, unit, music, navigation)
        }

        private fun standard(w: Float, h: Float): StaticCardLayout {
            // 以 640×384 左右的居中槽位为比例参考。
            val unit = min(w / 640f, h / 384f)
            val margin = 22f * unit
            val gap = 16f * unit
            val innerHeight = h - margin * 2f
            val musicHeight = innerHeight * 0.44f
            val music = StaticCardArea(
                left = margin,
                top = margin,
                right = w - margin,
                bottom = margin + musicHeight,
            )
            val navigation = StaticCardArea(
                left = margin,
                top = music.bottom + gap,
                right = w - margin,
                bottom = h - margin,
            )
            return StaticCardLayout(w, h, StaticCardMode.STANDARD, unit, music, navigation)
        }

        private fun compact(w: Float, h: Float): StaticCardLayout {
            // 以 460×200 左右的迷你槽位为比例参考；高度多出来时导航区向下延伸。
            val unit = min(w / 460f, h / 200f)
            val margin = 16f * unit
            val music = StaticCardArea(
                left = margin,
                top = margin,
                right = w - margin,
                bottom = margin + 92f * unit,
            )
            val navigation = StaticCardArea(
                left = margin,
                top = music.bottom + 8f * unit,
                right = w - margin,
                bottom = h - margin,
            )
            return StaticCardLayout(w, h, StaticCardMode.COMPACT, unit, music, navigation)
        }
    }
}
