package org.wulingcluster.theme

import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.ClusterComponent.*

enum class ComponentGroup(val label: String) {
    SAFETY("安全"), VEHICLE("车辆"), NAV("导航"), MEDIA("音乐"), INFO("日期和行程"), GAUGE("仪表")
}

/** Stable component keys are persisted in V2 layouts. Labels and editor sizes can change independently. */
enum class ClusterComponent(
    val group: ComponentGroup, val label: String, val width: Int, val height: Int,
) {
    CRUISE(ComponentGroup.SAFETY, "巡航工作灯与设定速度", 100, 160),
    ALERTS(ComponentGroup.SAFETY, "车辆及驾驶辅助中文提示", 520, 120),
    INDICATOR(ComponentGroup.SAFETY, "原厂多状态指示灯", 64, 64),
    TIRE_STATUS(ComponentGroup.SAFETY, "四轮胎压与异常告警", 352, 210),
    DRIVER_ASSIST(ComponentGroup.SAFETY, "驾驶辅助与跟车状态", 400, 200),
    SAFETY_BAR(ComponentGroup.SAFETY, "安全顶栏", 1280, 104),
    CAR(ComponentGroup.VEHICLE, "车型车模与门灯联动", 200, 272),
    POWER_STATE(ComponentGroup.VEHICLE, "行驶就绪与动力状态", 264, 76),
    ENERGY(ComponentGroup.VEHICLE, "电量与燃油信息", 320, 132),
    RANGE(ComponentGroup.VEHICLE, "综合续航", 220, 66),
    CHARGING(ComponentGroup.VEHICLE, "充电状态", 260, 76),
    NAVIGATION(ComponentGroup.NAV, "官方导航全景", 520, 314),
    MAP_FULLBLEED(ComponentGroup.NAV, "全幅自绘地图", 1280, 480),
    NAV_TURN(ComponentGroup.NAV, "路口转向与出口", 496, 100),
    NAV_LANES(ComponentGroup.NAV, "道路与车道引导", 496, 126),
    NAV_LIMIT(ComponentGroup.NAV, "导航限速牌", 56, 56),
    NAV_LIGHT(ComponentGroup.NAV, "红绿灯倒计时", 152, 96),
    NAV_EVENTS(ComponentGroup.NAV, "电子眼与安全提醒", 216, 36),
    NAV_TRIP(ComponentGroup.NAV, "剩余里程时间与预计到达", 336, 36),
    NAV_TRAFFIC(ComponentGroup.NAV, "分段路况", 228, 24),
    NAV_SERVICE(ComponentGroup.NAV, "沿途服务区", 240, 33),
    NAV_ROAD(ComponentGroup.NAV, "当前道路", 264, 44),
    MUSIC(ComponentGroup.MEDIA, "音乐播放卡片", 460, 196),
    COVER(ComponentGroup.MEDIA, "专辑封面", 144, 144),
    TRACK(ComponentGroup.MEDIA, "曲名与歌手", 296, 76),
    LYRICS(ComponentGroup.MEDIA, "同步歌词", 420, 94),
    MUSIC_PROGRESS(ComponentGroup.MEDIA, "播放进度与时长", 300, 50),
    DATE(ComponentGroup.INFO, "日期", 126, 38),
    TRIP(ComponentGroup.INFO, "行程卡片", 304, 156),
    NEEDLE(ComponentGroup.GAUGE, "动态指针", 280, 280),
    TRAIL(ComponentGroup.GAUGE, "弧形拖尾", 280, 280),
    SEGMENTS(ComponentGroup.GAUGE, "分段电量条", 300, 22),
    POWER_RAIL(ComponentGroup.GAUGE, "驱动与回收双向功率条", 280, 54);

    val isMeter get() = this == NEEDLE || this == TRAIL || this == SEGMENTS
    val usesRoad get() = this == NAVIGATION || this == NAV_LANES || this == MAP_FULLBLEED

    /** 自绘视觉默认注册 key（布局未显式写 `visual` 时回退；旧主题包兼容）。 */
    val defaultVisualKey: String
        get() = when (this) {
            MAP_FULLBLEED -> "nav.fullbleed"
            else -> ""
        }
    val usesCar get() = this == CAR || usesRoad

    fun create(id: String, canvasWidth: Int, canvasHeight: Int): ThemeWidget {
        val scale = minOf(1f, canvasWidth.toFloat() / width, canvasHeight.toFloat() / height)
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        val source = when (this) {
            SEGMENTS -> "soc"
            NEEDLE, TRAIL -> "speed_kmh"
            POWER_RAIL -> "power_pct"
            else -> ""
        }
        return ThemeWidget(
            id, label, WidgetType.INSTRUMENT, (canvasWidth - w) / 2,
            if (this == SAFETY_BAR) 0 else (canvasHeight - h) / 2, w, h,
            component = this, binding = source, modeTint = this == TRAIL || this == NEEDLE,
            topSafety = group == ComponentGroup.SAFETY,
            zIndex = when (this) { ALERTS -> 100; SAFETY_BAR -> 40; else -> 10 },
            lampKey = if (this == INDICATOR) "brake_system" else "",
        )
    }
}

internal val ThemeWidget.isSafetyLamp: Boolean
    get() = type == WidgetType.LAMP || component == ClusterComponent.INDICATOR ||
        component == ClusterComponent.SAFETY_BAR || component == ClusterComponent.CRUISE ||
        component == ClusterComponent.ALERTS

/** Each mode has a distinct tint, including the case-sensitive economy variants. */
internal fun StandardVehicleState.modeAccent(fallback: Int): Int = when (driveModeDisplay) {
    DriveModeDisplay.ECO -> if (themeDark) 0xFF42DBA1.toInt() else 0xFF08764D.toInt()
    DriveModeDisplay.ECO_PLUS -> if (themeDark) 0xFF9FDF56.toInt() else 0xFF4F7400.toInt()
    DriveModeDisplay.SPORT -> if (themeDark) 0xFFFF795E.toInt() else 0xFFBF351B.toInt()
    DriveModeDisplay.PERSONAL -> if (themeDark) 0xFFC59BFF.toInt() else 0xFF7347A9.toInt()
    else -> fallback
}

internal fun instrumentDate(): String {
    val today = java.time.LocalDate.now()
    return "%02d/%02d".format(java.util.Locale.ROOT, today.monthValue, today.dayOfMonth)
}

internal fun ClusterComponent.changed(a: StandardVehicleState, b: StandardVehicleState): Boolean {
    if (a.modelId != b.modelId) return true
    if (group == ComponentGroup.NAV && a.driveModeDisplay.paletteKey != b.driveModeDisplay.paletteKey) return true
    return when (this) {
        CAR, NAVIGATION, NAV_LANES, MAP_FULLBLEED ->
            NavCarSignals.visibleWord(a.modelId, a.carBodyWord) != NavCarSignals.visibleWord(b.modelId, b.carBodyWord) ||
                (usesRoad && (a.speedKmh != b.speedKmh || a.gear != b.gear || a.gearValid != b.gearValid))
        CRUISE -> a.driverAssist != b.driverAssist
        ALERTS -> a.faultPopupId != b.faultPopupId || a.adasPopupId != b.adasPopupId ||
            L31AuroraWingLogic.isCritical(a) != L31AuroraWingLogic.isCritical(b) ||
            L31AuroraWingLogic.hasAlert(a) != L31AuroraWingLogic.hasAlert(b)
        DRIVER_ASSIST -> a.driverAssist != b.driverAssist || a.adasPopupId != b.adasPopupId
        INDICATOR, SAFETY_BAR -> a.lampStripChanged(b) || a.autoHighBeamMode != b.autoHighBeamMode ||
            a.gear != b.gear || a.gearValid != b.gearValid || a.clockText != b.clockText ||
            a.brakeYellowActive != b.brakeYellowActive || a.unknownLampState != b.unknownLampState
        TIRE_STATUS -> !a.tireKpa.contentEquals(b.tireKpa) || !a.tireTempC.contentEquals(b.tireTempC) ||
            !a.tireAlert.contentEquals(b.tireAlert) || a.lampStripChanged(b)
        POWER_STATE -> a.driveMode != b.driveMode || a.powertrain != b.powertrain ||
            a.hybridMode != b.hybridMode || a.driveStatusText() != b.driveStatusText()
        ENERGY, RANGE -> a.evRangeKm != b.evRangeKm || a.fuelRangeKm != b.fuelRangeKm ||
            a.soc != b.soc || a.fuelBars != b.fuelBars || a.fuelIndicator != b.fuelIndicator ||
            a.powertrain != b.powertrain || a.hybridMode != b.hybridMode
        CHARGING -> a.driverAssist?.chargingPage != b.driverAssist?.chargingPage ||
            a.lampStripChanged(b) || a.soc != b.soc
        TRIP -> a.odoKm != b.odoKm || a.hevOdoKm != b.hevOdoKm || a.tripKm != b.tripKm ||
            a.powertrain != b.powertrain
        POWER_RAIL -> a.powerKw != b.powerKw || a.powerPct != b.powerPct
        else -> false
    }
}
