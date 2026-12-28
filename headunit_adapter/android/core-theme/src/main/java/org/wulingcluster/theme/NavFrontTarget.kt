package org.wulingcluster.theme

/** F510S / F510C 共用的目标类型。按协议颜色码依次为灰、蓝、黄、橙、红。 */
internal enum class NavFrontTarget(val code: Int, val label: String, asset: String, colors: String = "GBYOR") {
    CAR(1, "小车", "Car"),
    TRUCK(2, "货车", "Truck"),
    RIDER(3, "骑行者", "Rider"),
    WALKER(4, "行人", "Walker"),
    CONE(5, "锥桶", "Cone", colors = ""),
    BUS(6, "客车", "Bus"),
    UNCLASSIFIED(7, "未分类", "Unk");

    private val icons = if (colors.isEmpty()) listOf(AssistIcon("ADAS_TgtType$asset"))
        else colors.map { AssistIcon("ADAS_TgtType$asset$it") }

    // 锥桶只有一张原图，颜色位变化不应触发重绘。
    fun colorCode(raw: Int): Int = if (this == CONE) 0 else raw
    fun icon(raw: Int): AssistIcon? = icons.getOrNull(colorCode(raw))

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): NavFrontTarget? = byCode[code]
    }
}
