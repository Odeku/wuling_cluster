package org.wulingcluster.hub.ui

import org.wulingcluster.protocol.ClusterLinkSnapshot
import org.wulingcluster.sdk.DriverAssistState
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.L31AuroraWingLogic

internal fun ClusterLinkSnapshot.matches(state: StandardVehicleState) =
    vehicleFresh && deviceInfo.modelId == state.modelId

internal fun StandardVehicleState.driveModeReading(): String {
    val label = L31AuroraWingLogic.formatDriveMode(driveMode, modelId)
    return when {
        driveMode.isBlank() -> "—"
        label == "—" -> "原值 $driveMode"
        else -> "$label（$driveMode）"
    }
}

internal fun Int.displayModeName() = when (this) {
    0 -> "原车"
    1 -> "欢迎画面"
    2 -> "全屏"
    3 -> "局部开窗"
    4 -> "HUD"
    else -> "未知"
}

internal fun Int.lampCode(vararg values: String) = values.getOrNull(this) ?: "未知码 $this"

internal fun DriverAssistState.indicatorLabel() =
    workingIndicator.lampCode("未亮", "绿灯闪烁", "绿灯常亮", "紫灰方向盘", "蓝色方向盘", "灰色方向盘")

internal fun DriverAssistState.speedLabel() = when {
    setSpeedStyle == 0 -> "未显示"
    setSpeedKmh == null -> "原值 $rawSetSpeed"
    else -> "$setSpeedKmh km/h"
}

internal fun DriverAssistState.gapLabel() = when {
    followingGap != null -> "第 $followingGap 档"
    timeGap > 4 -> "未知码 $timeGap"
    else -> "未显示"
}

internal fun DriverAssistState.speedSignLabel(): String {
    val sign = when (speedLimitCode) {
        0 -> return "无标志"
        1 -> "解除"
        else -> "$speedLimitKmh km/h"
    }
    return if (speedLimitFlash) "$sign 闪烁" else sign
}

private fun line(type: Int, color: Int): String {
    val shape = type.lampCode("未显示", "实线", "虚线")
    if (type !in 1..2) return shape
    return color.lampCode("灰色", "蓝色", "黄色", "红色") + shape
}

internal fun DriverAssistState.targetLabel(): String {
    val target = targetType.lampCode("无图标", "小车", "货车", "骑行者", "行人", "锥桶", "客车", "未分类")
    if (targetType !in 1..7 || targetType == 5) return target
    return targetColor.lampCode("灰色", "蓝色", "黄色", "橙色", "红色") + target
}

internal fun popupLabel(id: Int, text: String?) = when {
    id == 0 -> "无"
    text == null -> "#$id  未收录"
    else -> "#$id  $text"
}

internal fun DriverAssistState.assistReadings() = listOf(
    "前碰撞预警" to frontCollision.lampCode("未亮", "黄灯常亮", "黄闪 4 Hz", "黄闪 2 Hz", "黄闪 1 Hz", "灰色 OFF", "红闪 4 Hz"),
    "后碰撞预警" to if (rearCollision) "亮起" else "未亮",
    "接管提醒" to takeover.lampCode("未亮", "蓝色方向盘", "红闪 · 2", "红闪 · 3"),
    "车道偏离" to laneDeparture.lampCode("未亮", "红色", "黄色"),
    "左车道线" to line(leftLineType, leftLineColor),
    "右车道线" to line(rightLineType, rightLineColor),
    "变道指示" to laneChange.lampCode("未亮", "左闪", "右闪"),
    "前方目标" to targetLabel(),
    "仪表限速" to speedSignLabel(),
    "交通信号灯" to trafficLight.lampCode("未亮", "红灯", "黄灯", "绿灯"),
    "记忆领航" to memoryDriving.lampCode("未亮", "灰色", "蓝色"),
    "下电充电画面" to (chargingPage?.lampCode("原值 0", "灰色", "已接线", "充电中", "已充满") ?: "—"),
)

internal fun StandardVehicleState.instrumentReadings() = listOf(
    "制动系统" to when {
        brakeRedActive -> "红灯"
        brakeYellowActive -> "黄灯"
        else -> "未亮"
    },
    "自动远光" to if (autoHighBeamMode == 2 && hasLamp("high_beam")) "蓝灯" else "模式码 $autoHighBeamMode",
    "陡坡缓降" to if (modelId == "F510C") "原值 ${(lampWord2 ushr 22) and 3}"
        else hdcState.lampCode("未亮", "绿灯", "绿闪 1 Hz", "红灯"),
    "燃油图标" to fuelIndicator.lampCode("未显示", "普通", "黄色"),
    "混动模式" to hybridMode.lampCode("未显示", "绿色 EV", "绿色 HEV", "蓝色 EV"),
    "HV 指示" to if (hasLamp("hv")) "亮起" else "未亮",
    "后方音效请求" to when (rearSoundRequested) {
        true -> "有请求"
        false -> "无请求"
        null -> "—"
    },
    "泊车辅助" to when (adasPopupId) {
        30 -> "功能提示 #30"
        35 -> "检查雷达 #35"
        else -> "未收到提示"
    },
)

// 未连接时保留所有项目的位置，但不用模拟车况填充数值。
internal val emptyInstrumentReadings: List<Pair<String, String>> by lazy {
    (DriverAssistState(0, 0).assistReadings() + StandardVehicleState().instrumentReadings())
        .map { it.first to "—" }
}

internal val bodyBits = listOf(
    0 to "左前门", 1 to "右前门", 2 to "左后门", 3 to "右后门", 5 to "尾门",
    6 to "近光灯", 7 to "远光灯", 8 to "左转向", 9 to "右转向", 10 to "示宽灯",
    12 to "后雾灯", 13 to "刹车灯", 15 to "倒车灯",
)
