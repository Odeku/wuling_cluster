package org.wulingcluster.theme

// 旧版布局仅供场景、画布和编辑器回归测试，正式应用不打包这些预设。
internal fun BuiltInPresets.f510sAllIconsPreview(): ThemePackage = ThemePackage(
    manifest = ThemeManifest(
        id = F510S_ALL_ICONS_PREVIEW_ID,
        name = "F510S 全图标精密预览（bmw-m）",
        description = "全屏定制预览：45 灯顶栏 + 深黑精密三栏座舱（POWER / SPEED / BATTERY·TPMS）",
        modelId = "F510S",
        builtIn = true,
    ),
    widgets = listOf(
        ThemeWidget(F510S_PREVIEW_BODY_ID, "bmw-m 预览主体", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#000000", colorLight = "#000000"),
        ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 384, 152, 512, 168, zIndex = 12, binding = "speed_kmh", format = "%s", fontSize = 152f, bold = true, colorDark = "#FFFFFF", colorLight = "#FFFFFF", topSafety = true),
        ThemeWidget("slot_center", "居中视频合成槽", WidgetType.VIDEO_SLOT, 384, 118, 512, 268, zIndex = 20, slotName = "center", cornerRadius = 2f),
        ThemeWidget("lamp_strip", "F510S 45槽安全顶栏", WidgetType.LAMP, 0, 0, 1280, 102, zIndex = 35, lampKey = "ALL_STRIP", topSafety = true),
    ),
)

internal fun BuiltInPresets.f510sOemClean(): ThemePackage = ThemePackage(
    manifest = ThemeManifest(
        id = "preset_f510s_oem_clean",
        name = "F510S 原车布局基准（内置）",
        description = "对齐 F510S 黑/白双模式、五分页卡片、45 指示灯与居中 640×384 视频槽位",
        modelId = "F510S",
        builtIn = true,
    ),
    widgets = listOf(
        ThemeWidget("bg", "仪表背景", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#080D15", colorLight = "#EEF2F7"),
        ThemeWidget("speed_arc", "车速弧形表", WidgetType.ARC_GAUGE, 46, 114, 248, 248, zIndex = 5, binding = "speed_kmh", accentColor = "#2F7CF6"),
        ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 70, 186, 200, 90, zIndex = 12, binding = "speed_kmh", fontSize = 78f, bold = true, topSafety = true),
        ThemeWidget("speed_unit", "车速单位", WidgetType.TEXT, 110, 276, 120, 28, zIndex = 12, format = "km/h", fontSize = 18f, colorDark = "#8D9DB4", colorLight = "#475569"),
        ThemeWidget("gear", "挡位指示", WidgetType.TEXT, 70, 354, 200, 36, zIndex = 12, binding = "gear_strip", fontSize = 24f, bold = true, accentColor = "#2F7CF6"),

        ThemeWidget("center_page", "中央五分页卡片", WidgetType.PAGE_CARD, 326, 52, 628, 376, zIndex = 8, cornerRadius = 16f),
        ThemeWidget("slot_center", "居中视频合成槽", WidgetType.VIDEO_SLOT, 320, 48, 640, 384, zIndex = 20, slotName = "center", cornerRadius = 14f),

        ThemeWidget("power_arc", "功率双向弧", WidgetType.ARC_GAUGE, 986, 114, 248, 248, zIndex = 5, binding = "power_pct", accentColor = "#18A979"),
        ThemeWidget("power_val", "实时功率%", WidgetType.TEXT, 1006, 192, 208, 64, zIndex = 12, binding = "power_pct", format = "%s%%", fontSize = 52f, bold = true),
        ThemeWidget("power_kw", "实时功率kW", WidgetType.TEXT, 1030, 260, 160, 28, zIndex = 12, binding = "power_kw", format = "%s kW", fontSize = 18f, colorDark = "#8D9DB4", colorLight = "#475569"),
        ThemeWidget("soc_bar", "电量进度条", WidgetType.PROGRESS_BAR, 1018, 324, 184, 14, zIndex = 12, binding = "soc", accentColor = "#18A979"),
        ThemeWidget("soc_txt", "电量与纯电续航", WidgetType.TEXT, 996, 348, 228, 28, zIndex = 12, binding = "soc_range", fontSize = 15f, bold = true),
        ThemeWidget("fuel_txt", "燃油续航", WidgetType.TEXT, 1010, 376, 200, 24, zIndex = 12, binding = "fuel_range", format = "燃油 %s km", fontSize = 13f, colorDark = "#8D9DB4", colorLight = "#64748B"),

        ThemeWidget("clock", "顶部时钟", WidgetType.TEXT, 580, 8, 120, 30, zIndex = 30, binding = "clock", fontSize = 20f, bold = true, topSafety = true),
        ThemeWidget("lamp_turn_l", "左转向灯", WidgetType.LAMP, 22, 8, 36, 30, zIndex = 35, lampKey = "turn_left", blinkMs = 420, topSafety = true),
        ThemeWidget("lamp_turn_r", "右转向灯", WidgetType.LAMP, 1222, 8, 36, 30, zIndex = 35, lampKey = "turn_right", blinkMs = 420, topSafety = true),
        ThemeWidget("lamp_strip", "顶部状态与故障灯栏", WidgetType.LAMP, 74, 10, 1130, 26, zIndex = 34, lampKey = "ALL_STRIP", topSafety = true),

        ThemeWidget("odo_trip", "总里程与小计", WidgetType.TEXT, 26, 444, 360, 28, zIndex = 14, binding = "odo_trip", align = "left", fontSize = 15f, colorDark = "#94A3B8", colorLight = "#475569"),
        ThemeWidget("drive_mode", "动力与驾驶模式", WidgetType.TEXT, 480, 444, 320, 28, zIndex = 14, binding = "powertrain_mode", fontSize = 15f, bold = true, accentColor = "#2F7CF6"),
        ThemeWidget("page_badge", "当前分页", WidgetType.TEXT, 1040, 444, 214, 28, zIndex = 14, binding = "page_label", align = "right", fontSize = 14f, colorDark = "#94A3B8", colorLight = "#475569"),
    ),
)

internal fun BuiltInPresets.f510sNavWide(): ThemePackage = ThemePackage(
    manifest = ThemeManifest(
        id = "preset_f510s_nav_wide",
        name = "全景导航宽屏（840×420 合成槽）",
        description = "将关键行车数据收窄到左右边栏，中央 840×420 超大空间留给外部导航视频",
        modelId = "F510S",
        builtIn = true,
        requiredSignals = listOf("media.title"),
    ),
    widgets = listOf(
        ThemeWidget("bg", "极简背景", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#070B12", colorLight = "#EDF1F7"),
        ThemeWidget("slot_center", "全景导航宽屏槽", WidgetType.VIDEO_SLOT, 220, 28, 840, 424, zIndex = 20, slotName = "center", cornerRadius = 16f),
        ThemeWidget("center_page", "待命信息卡", WidgetType.PAGE_CARD, 220, 28, 840, 424, zIndex = 8, cornerRadius = 16f),
        ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 16, 118, 188, 92, zIndex = 15, binding = "speed_kmh", fontSize = 80f, bold = true, topSafety = true),
        ThemeWidget("speed_unit", "车速单位", WidgetType.TEXT, 40, 214, 140, 26, zIndex = 15, format = "km/h", fontSize = 17f, colorDark = "#94A3B8", colorLight = "#475569"),
        ThemeWidget("gear", "挡位", WidgetType.TEXT, 18, 268, 184, 38, zIndex = 15, binding = "gear_strip", fontSize = 22f, bold = true, accentColor = "#2F7CF6"),
        ThemeWidget("odo_trip", "里程", WidgetType.TEXT, 18, 370, 184, 24, zIndex = 15, binding = "odo_short", fontSize = 14f, colorDark = "#94A3B8", colorLight = "#64748B"),

        ThemeWidget("clock", "时钟", WidgetType.TEXT, 1080, 36, 120, 28, zIndex = 30, binding = "clock", align = "left", fontSize = 18f, bold = true, topSafety = true),
        ThemeWidget("power_kw", "实时功率", WidgetType.TEXT, 1076, 116, 190, 44, zIndex = 15, binding = "power_kw", format = "%s kW", fontSize = 34f, bold = true, accentColor = "#2F7CF6"),
        ThemeWidget("soc_bar", "SOC 进度", WidgetType.PROGRESS_BAR, 1084, 180, 174, 12, zIndex = 15, binding = "soc", accentColor = "#18A979"),
        ThemeWidget("soc_txt", "电量与续航", WidgetType.TEXT, 1076, 216, 190, 34, zIndex = 15, binding = "soc_range", fontSize = 16f, bold = true),
        ThemeWidget("fuel_txt", "燃油续航", WidgetType.TEXT, 1076, 258, 190, 24, zIndex = 15, binding = "fuel_range", format = "燃油 %s km", fontSize = 14f, colorDark = "#94A3B8", colorLight = "#64748B"),

        ThemeWidget("lamp_turn_l", "左转向", WidgetType.LAMP, 22, 34, 34, 30, zIndex = 35, lampKey = "turn_left", blinkMs = 420, topSafety = true),
        ThemeWidget("lamp_turn_r", "右转向", WidgetType.LAMP, 1224, 34, 34, 30, zIndex = 35, lampKey = "turn_right", blinkMs = 420, topSafety = true),
        ThemeWidget("lamp_strip", "状态告警栏", WidgetType.LAMP, 224, 4, 832, 22, zIndex = 35, lampKey = "ALL_STRIP", topSafety = true),
    ),
)

internal fun BuiltInPresets.f510sSport(): ThemePackage = ThemePackage(
    manifest = ThemeManifest(
        id = "preset_f510s_sport",
        name = "商务双环运动（460×200 迷你槽）",
        description = "高对比双环表盘，中央上方支持歌词/精简导航卡片合成，下方常驻车况",
        modelId = "F510S",
        builtIn = true,
    ),
    widgets = listOf(
        ThemeWidget("bg", "深曜背景", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#0D0B10", colorLight = "#F2F4F8"),
        ThemeWidget("speed_arc", "运动速度环", WidgetType.ARC_GAUGE, 46, 92, 316, 316, zIndex = 5, binding = "speed_kmh", accentColor = "#D94848"),
        ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 104, 186, 200, 90, zIndex = 12, binding = "speed_kmh", fontSize = 82f, bold = true, topSafety = true),
        ThemeWidget("gear", "挡位", WidgetType.TEXT, 154, 316, 100, 42, zIndex = 12, binding = "gear", fontSize = 34f, bold = true, accentColor = "#E67E22"),

        ThemeWidget("slot_center", "中上迷你视频槽", WidgetType.VIDEO_SLOT, 410, 64, 460, 208, zIndex = 20, slotName = "center", cornerRadius = 14f),
        ThemeWidget("center_page", "中央信息卡", WidgetType.PAGE_CARD, 410, 64, 460, 348, zIndex = 8, cornerRadius = 14f),

        ThemeWidget("power_arc", "运动功率环", WidgetType.ARC_GAUGE, 918, 92, 316, 316, zIndex = 5, binding = "power_pct", accentColor = "#E67E22"),
        ThemeWidget("power_val", "实时功率%", WidgetType.TEXT, 976, 188, 200, 72, zIndex = 12, binding = "power_pct", format = "%s%%", fontSize = 60f, bold = true),
        ThemeWidget("soc_txt", "电量与续航", WidgetType.TEXT, 962, 304, 228, 28, zIndex = 12, binding = "soc_range", fontSize = 16f, bold = true),

        ThemeWidget("clock", "时钟", WidgetType.TEXT, 580, 10, 120, 28, zIndex = 30, binding = "clock", fontSize = 20f, bold = true, topSafety = true),
        ThemeWidget("lamp_turn_l", "左转向", WidgetType.LAMP, 22, 10, 36, 28, zIndex = 35, lampKey = "turn_left", blinkMs = 420, topSafety = true),
        ThemeWidget("lamp_turn_r", "右转向", WidgetType.LAMP, 1222, 10, 36, 28, zIndex = 35, lampKey = "turn_right", blinkMs = 420, topSafety = true),
        ThemeWidget("lamp_strip", "指示灯栏", WidgetType.LAMP, 74, 10, 1130, 26, zIndex = 34, lampKey = "ALL_STRIP", topSafety = true),
        ThemeWidget("odo_trip", "总里程", WidgetType.TEXT, 28, 444, 420, 26, zIndex = 14, binding = "odo_trip", align = "left", fontSize = 15f, colorDark = "#94A3B8", colorLight = "#475569"),
    ),
)
