package com.wuling.cluster.theme

import org.json.JSONArray
import org.json.JSONObject

enum class WidgetType {
    BACKGROUND,      // 全屏或区域背景（支持图片或渐变）
    IMAGE,           // 静态/主题切换图片（如原厂左右装饰弧、车模）
    TEXT,            // 动态数据文本（车速/功率/SOC/挡位/里程/时钟/胎压）
    ARC_GAUGE,       // 圆弧仪表（车速弧、功率正负双向弧）
    PROGRESS_BAR,    // 进度条（SOC 电池条、燃油条）
    LAMP,            // 指示灯/故障灯（支持原厂 PNG 或内置色块徽章、可选闪烁）
    PAGE_CARD,       // 分页内容区（随 curPage 切换 5 页内容）
    VIDEO_SLOT,      // 外部第三方视频合成槽位占位（声明默认位置/尺寸/圆角/Z序）
}

data class ThemeWidget(
    val id: String,
    val label: String,
    val type: WidgetType,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val zIndex: Int = 10,
    val visible: Boolean = true,
    val binding: String = "",        // 如 speed_kmh, power_pct, power_kw, soc, gear, odo_km, trip_km, clock, ev_range, fuel_range, tire_kpa_0..3
    val format: String = "%s",       // 显示格式化，如 "%s km/h"
    val assetDark: String = "",      // 相对主题根目录路径，如 "assets/Bg_1.png"
    val assetLight: String = "",     // 如 "assets/Bg_2.png"
    val fontPath: String = "",       // 如 "fonts/Montserrat_Semi_Bold.ttf"
    val fontSize: Float = 24f,
    val bold: Boolean = false,
    val align: String = "center",    // left / center / right
    val colorDark: String = "#E8EDF4",
    val colorLight: String = "#080D11",
    val accentColor: String = "#2F7CF6",
    val lampKey: String = "",        // 绑定故障/状态灯 key，如 abs_fault / turn_left
    val blinkMs: Int = 0,            // >0 时闪烁周期（如转向灯 420ms）
    val pageFilter: Int = -1,        // >=0 时仅在该分页号显示
    val slotName: String = "",       // VIDEO_SLOT 名称，如 "center"
    val cornerRadius: Float = 14f,
    val topSafety: Boolean = false,  // true 时渲染在外部视频层之上（安全护栏层）
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("type", type.name)
        put("x", x)
        put("y", y)
        put("width", width)
        put("height", height)
        put("zIndex", zIndex)
        put("visible", visible)
        put("binding", binding)
        put("format", format)
        put("assetDark", assetDark)
        put("assetLight", assetLight)
        put("fontPath", fontPath)
        put("fontSize", fontSize.toDouble())
        put("bold", bold)
        put("align", align)
        put("colorDark", colorDark)
        put("colorLight", colorLight)
        put("accentColor", accentColor)
        put("lampKey", lampKey)
        put("blinkMs", blinkMs)
        put("pageFilter", pageFilter)
        put("slotName", slotName)
        put("cornerRadius", cornerRadius.toDouble())
        put("topSafety", topSafety)
    }

    companion object {
        fun fromJson(o: JSONObject): ThemeWidget = ThemeWidget(
            id = o.optString("id", "w_${System.nanoTime()}"),
            label = o.optString("label", o.optString("id", "组件")),
            type = runCatching { WidgetType.valueOf(o.optString("type", "TEXT")) }.getOrDefault(WidgetType.TEXT),
            x = o.optInt("x", 0),
            y = o.optInt("y", 0),
            width = o.optInt("width", 100),
            height = o.optInt("height", 40),
            zIndex = o.optInt("zIndex", 10),
            visible = o.optBoolean("visible", true),
            binding = o.optString("binding", ""),
            format = o.optString("format", "%s"),
            assetDark = o.optString("assetDark", ""),
            assetLight = o.optString("assetLight", ""),
            fontPath = o.optString("fontPath", ""),
            fontSize = o.optDouble("fontSize", 24.0).toFloat(),
            bold = o.optBoolean("bold", false),
            align = o.optString("align", "center"),
            colorDark = o.optString("colorDark", "#E8EDF4"),
            colorLight = o.optString("colorLight", "#080D11"),
            accentColor = o.optString("accentColor", "#2F7CF6"),
            lampKey = o.optString("lampKey", ""),
            blinkMs = o.optInt("blinkMs", 0),
            pageFilter = o.optInt("pageFilter", -1),
            slotName = o.optString("slotName", ""),
            cornerRadius = o.optDouble("cornerRadius", 14.0).toFloat(),
            topSafety = o.optBoolean("topSafety", false),
        )
    }
}

data class ThemeManifest(
    val id: String,
    val name: String,
    val description: String = "",
    val modelId: String = "F510S",
    val width: Int = 1280,
    val height: Int = 480,
    val author: String = "#ccffee",
    val version: String = "1.0.0",
    val builtIn: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("description", description)
        put("modelId", modelId)
        put("width", width)
        put("height", height)
        put("author", author)
        put("version", version)
        put("builtIn", builtIn)
    }

    companion object {
        fun fromJson(o: JSONObject): ThemeManifest = ThemeManifest(
            id = o.optString("id", "custom_theme"),
            name = o.optString("name", "自定义主题"),
            description = o.optString("description", ""),
            modelId = o.optString("modelId", "F510S"),
            width = o.optInt("width", 1280),
            height = o.optInt("height", 480),
            author = o.optString("author", "user"),
            version = o.optString("version", "1.0.0"),
            builtIn = o.optBoolean("builtIn", false),
        )
    }
}

data class ThemePackage(
    val manifest: ThemeManifest,
    val widgets: List<ThemeWidget>,
    val rootDirPath: String = "", // 空表示纯内存内置主题，否则为解压目录路径
) {
    fun findVideoSlot(slotName: String = "center"): ThemeWidget? =
        widgets.firstOrNull { it.type == WidgetType.VIDEO_SLOT && it.visible && (slotName.isEmpty() || it.slotName == slotName) }
            ?: widgets.firstOrNull { it.type == WidgetType.VIDEO_SLOT && it.visible }

    fun toLayoutJson(): JSONObject = JSONObject().apply {
        put("widgets", JSONArray().apply {
            widgets.forEach { put(it.toJson()) }
        })
    }

    companion object {
        fun parseWidgets(layoutJson: JSONObject): List<ThemeWidget> {
            val arr = layoutJson.optJSONArray("widgets") ?: return emptyList()
            return List(arr.length()) { i -> ThemeWidget.fromJson(arr.getJSONObject(i)) }
        }
    }
}
