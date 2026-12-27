package org.wulingcluster.theme

import org.wulingcluster.sdk.DriverAssistState
import org.wulingcluster.sdk.StandardVehicleState

/** 与合成器共用同一判定，原车弹窗无需满足驻车条件。 */
object NavRoadMessages {
    fun chargingFallbackId(state: StandardVehicleState): Int {
        if (state.faultPopupId > 0 || !state.gearValid || state.gear != "P" || state.speedKmh != 0 ||
            !DriverAssistState.supports(state.modelId)
        ) return 0
        // 0x45 是下电页面。上电时可以为 0，此时仍有独立的充电灯和插枪灯。
        return when (state.driverAssist?.chargingPage) {
            4 -> 63
            3 -> 62
            2 -> 61
            else -> when {
                state.hasLamp("charging_status") -> 62
                state.hasLamp("charging_line") -> 61
                else -> 0
            }
        }
    }
}

internal enum class RoadMessageTone { VEHICLE, ASSIST, CHARGE, URGENT }

/** 只保留当前帧的两路消息。路面动画不重新查表、拼接字符串或启动独立计时器。 */
internal class RoadMessageState {
    private var model = ""
    private var vehicleId = 0
    private var assistId = 0
    var vehicle = ""
        private set
    var assist = ""
        private set
    var vehicleTone = RoadMessageTone.VEHICLE
        private set
    var assistTone = RoadMessageTone.ASSIST
        private set

    fun update(state: StandardVehicleState): Boolean {
        val id = if (state.faultPopupId > 0) state.faultPopupId else NavRoadMessages.chargingFallbackId(state)
        if (model == state.modelId && vehicleId == id && assistId == state.adasPopupId) return false
        model = state.modelId
        vehicleId = id
        assistId = state.adasPopupId
        val text = when (id) {
            0 -> null
            state.faultPopupId -> state.faultPopupText
            61 -> "充电线已连接"
            62 -> "正在充电中"
            63 -> "充电已完成"
            else -> null
        }
        vehicle = if (id == 0) "" else text ?: "未收录的车辆提示 #$id"
        val adas = state.adasPopupText
        assist = if (assistId <= 0) "" else adas ?: "未收录的驾驶辅助提示 #$assistId"
        // 颜色只强调原文里明确的停车、危险和接管指令，未知编号不套用其他车型的语义。
        vehicleTone = when {
            text == null -> RoadMessageTone.VEHICLE
            id in 61..63 -> RoadMessageTone.CHARGE
            id == 1 || id == 5 || id == 44 || id == 86 || (id == 11 && model == "F510S") ->
                RoadMessageTone.URGENT
            else -> RoadMessageTone.VEHICLE
        }
        assistTone = if (adas != null && (assistId in 1..6 || assistId == 14 ||
                assistId in 56..58 || assistId == 66)
        ) RoadMessageTone.URGENT else RoadMessageTone.ASSIST
        return true
    }
}
