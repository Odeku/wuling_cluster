package org.wulingcluster.theme

import org.wulingcluster.sdk.DriverAssistState
import org.wulingcluster.sdk.StandardVehicleState

/** 同一份字典供车况页、V2 绑定、条件选择器和独立组件使用。未知值不参与数值比较。 */
object InstrumentSignals {
    private const val UNAVAILABLE = "—"
    private class Field<T>(val key: String, val title: String, val read: T.() -> String?)
    private class Measure(val key: String, val title: String, val read: StandardVehicleState.() -> Number?)
    private class Body(val key: String, val title: String, val mask: Int, val door: Boolean = false)

    private val StandardVehicleState.assist: DriverAssistState?
        get() = if (DriverAssistState.supports(modelId)) driverAssist else null

    private fun Int.code(vararg labels: String) = labels.getOrNull(this) ?: "未知码 $this"

    fun indicatorLabel(a: DriverAssistState) =
        a.workingIndicator.code("未亮", "绿灯闪烁", "绿灯常亮", "紫灰方向盘", "蓝色方向盘", "灰色方向盘")

    fun speedLabel(a: DriverAssistState) = when {
        a.setSpeedStyle == 0 -> "未显示"
        a.setSpeedKmh == null -> "原值 ${a.rawSetSpeed}"
        else -> "${a.setSpeedKmh} km/h"
    }

    fun gapLabel(a: DriverAssistState) = when {
        a.followingGap != null -> "第 ${a.followingGap} 档"
        a.timeGap > 4 -> "未知码 ${a.timeGap}"
        else -> "未显示"
    }

    fun speedSignLabel(a: DriverAssistState): String {
        val sign = when (a.speedLimitCode) {
            0 -> return "无标志"
            1 -> "解除"
            else -> "${a.speedLimitKmh} km/h"
        }
        return if (a.speedLimitFlash) "$sign 闪烁" else sign
    }

    private fun line(type: Int, color: Int): String {
        val shape = type.code("未显示", "实线", "虚线")
        if (type !in 1..2) return shape
        return color.code("灰色", "蓝色", "黄色", "红色") + shape
    }

    fun targetLabel(a: DriverAssistState): String {
        val target = a.targetType.code("无图标", "小车", "货车", "骑行者", "行人", "锥桶", "客车", "未分类")
        if (a.targetType !in 1..7 || a.targetType == 5) return target
        return a.targetColor.code("灰色", "蓝色", "黄色", "橙色", "红色") + target
    }

    private fun message(id: Int, text: String?): String = when {
        id <= 0 -> ""
        text.isNullOrBlank() -> "#$id  未收录"
        else -> text.replace('\n', ' ')
    }

    private val assistDetails = listOf(
        Field<DriverAssistState>("front_collision", "前碰撞预警") {
            frontCollision.code("未亮", "黄灯常亮", "黄闪 4 Hz", "黄闪 2 Hz", "黄闪 1 Hz", "灰色 OFF", "红闪 4 Hz")
        },
        Field<DriverAssistState>("rear_collision", "后碰撞预警") { if (rearCollision) "亮起" else "未亮" },
        Field<DriverAssistState>("takeover", "接管提醒") { takeover.code("未亮", "蓝色方向盘", "红闪 · 2", "红闪 · 3") },
        Field<DriverAssistState>("lane_departure", "车道偏离") { laneDeparture.code("未亮", "红色", "黄色") },
        Field<DriverAssistState>("left_line", "左车道线") { line(leftLineType, leftLineColor) },
        Field<DriverAssistState>("right_line", "右车道线") { line(rightLineType, rightLineColor) },
        Field<DriverAssistState>("lane_change", "变道指示") { laneChange.code("未亮", "左闪", "右闪") },
        Field<DriverAssistState>("front_target", "前方目标") { targetLabel(this) },
        Field<DriverAssistState>("speed_sign", "仪表限速") { speedSignLabel(this) },
        Field<DriverAssistState>("traffic_light", "交通信号灯") { trafficLight.code("未亮", "红灯", "黄灯", "绿灯") },
        Field<DriverAssistState>("memory_driving", "记忆领航") { memoryDriving.code("未亮", "灰色", "蓝色") },
        Field<DriverAssistState>("charging_page", "下电充电画面") {
            chargingPage?.code("原值 0", "灰色", "已接线", "充电中", "已充满")
        },
    )

    private val instrumentDetails = listOf(
        Field<StandardVehicleState>("brake_system", "制动系统") {
            when {
                brakeRedActive -> "红灯"
                brakeYellowActive -> "黄灯"
                else -> "未亮"
            }
        },
        Field<StandardVehicleState>("auto_high_beam", "自动远光") {
            if (autoHighBeamMode == 2 && hasLamp("high_beam")) "蓝灯" else "模式码 $autoHighBeamMode"
        },
        Field<StandardVehicleState>("hdc", "陡坡缓降") {
            if (modelId == "F510C") "原值 ${(lampWord2 ushr 22) and 3}"
            else hdcState.code("未亮", "绿灯", "绿闪 1 Hz", "红灯")
        },
        Field<StandardVehicleState>("fuel_indicator", "燃油图标") {
            fuelIndicator.code("未显示", "普通", "黄色")
        },
        Field<StandardVehicleState>("hybrid_mode", "混动模式") {
            hybridMode.code("未显示", "绿色 EV", "绿色 HEV", "蓝色 EV")
        },
        Field<StandardVehicleState>("hv", "HV 指示") { if (hasLamp("hv")) "亮起" else "未亮" },
        Field<StandardVehicleState>("rear_sound", "后方音效请求") {
            when (rearSoundRequested) {
                true -> "有请求"
                false -> "无请求"
                null -> null
            }
        },
        Field<StandardVehicleState>("parking_assist", "泊车辅助") {
            when (adasPopupId) {
                30 -> "功能提示 #30"
                35 -> "检查雷达 #35"
                else -> "未收到提示"
            }
        },
    )

    fun assistReadings(a: DriverAssistState) = assistDetails.map { it.title to (it.read(a) ?: UNAVAILABLE) }
    fun instrumentReadings(s: StandardVehicleState) = instrumentDetails.map { it.title to (it.read(s) ?: UNAVAILABLE) }

    // 车身字、告警灯字与挡位是互相独立的信号，不能从制动故障或 R 挡反推刹车灯、倒车灯。
    private val body = with(NavCarSignals) {
        listOf(
            Body("front_left", "左前门", LEFT_FRONT, true),
            Body("front_right", "右前门", RIGHT_FRONT, true),
            Body("rear_left", "左后门", LEFT_REAR, true),
            Body("rear_right", "右后门", RIGHT_REAR, true),
            Body("tail", "尾门", TAIL, true),
            Body("low_beam", "近光灯", LOW_BEAM),
            Body("high_beam", "远光灯", HIGH_BEAM),
            Body("turn_left", "左转向", TURN_LEFT),
            Body("turn_right", "右转向", TURN_RIGHT),
            Body("position", "示宽灯", POSITION),
            Body("rear_fog", "后雾灯", REAR_FOG),
            Body("brake", "刹车灯", BRAKE),
            Body("reverse", "倒车灯", REVERSE),
        )
    }

    val bodyBits = body.map { it.mask.countTrailingZeroBits() to it.title }

    private fun StandardVehicleState.bodyActive(mask: Int): Boolean? {
        if (!DriverAssistState.supports(modelId)) return null
        // 连接失效时运行时会同时清空车身字、辅助快照和动力码。此时不能显示“全部关闭”。
        if (carBodyWord == 0 && driverAssist == null && powertrainCode == null) return null
        return NavCarSignals.visibleWord(modelId, carBodyWord) and mask != 0
    }

    private val wheels = listOf("左前", "右前", "左后", "右后")

    private val measures = listOf(
        Measure("combined_range", "综合续航") {
            when {
                evRangeKm < 0 -> null
                powertrain == "EV" -> evRangeKm
                powertrain == "PHEV" && fuelRangeKm >= 0 -> evRangeKm.toLong() + fuelRangeKm
                else -> null
            }
        },
        Measure("hev_odo_km", "混动累计里程") { hevOdoKm.takeIf { powertrain == "PHEV" && it >= 0 } },
        Measure("cruise_speed", "巡航设定速度") { assist?.setSpeedKmh },
        Measure("following_gap", "跟车间距档位") { assist?.followingGap },
        Measure("speed_limit", "仪表限速值") { assist?.speedLimitKmh },
    ).associateBy { it.key }

    private val fields = buildList<Field<StandardVehicleState>> {
        add(Field<StandardVehicleState>("model_id", "车型标识") { modelId.ifBlank { UNAVAILABLE } })
        add(Field<StandardVehicleState>("sw_version", "仪表软件版本") { swVersion.ifBlank { UNAVAILABLE } })
        add(Field<StandardVehicleState>("powertrain", "动力类型") { powertrain.ifBlank { UNAVAILABLE } })
        add(Field<StandardVehicleState>("drive_mode", "驾驶模式名称") { driveModeDisplay.label })
        add(Field<StandardVehicleState>("power_state", "行驶就绪状态") { driveStatusText() })
        add(Field<StandardVehicleState>("hv_ready", "READY 就绪") { if (hasLamp("hv_ready")) "已点亮" else "未亮" })
        add(Field<StandardVehicleState>("fault_popup", "车辆提示文字") { message(faultPopupId, faultPopupText) })
        add(Field<StandardVehicleState>("adas_popup", "驾驶辅助提示文字") { message(adasPopupId, adasPopupText) })
        add(Field<StandardVehicleState>("cruise_indicator", "巡航工作灯") { assist?.let(::indicatorLabel) })
        add(Field<StandardVehicleState>("speed_ring", "巡航速度环") { assist?.setSpeedStyle?.code("无", "蓝色", "灰色", "深蓝色") })
        addAll(instrumentDetails)
        for (field in assistDetails) {
            add(Field<StandardVehicleState>(field.key, field.title) { assist?.let(field.read) })
        }
        for ((i, title) in wheels.withIndex()) {
            add(Field<StandardVehicleState>("tire_alert_$i", "${title}轮胎告警") {
                when {
                    L31AuroraWingLogic.isTireAbnormal(this, i) -> "异常"
                    tireKpa.getOrElse(i) { 0 } <= 0 -> null
                    else -> "正常"
                }
            })
        }
        for (part in body) {
            add(Field<StandardVehicleState>("body_${part.key}", "车模 · ${part.title}") {
                when (bodyActive(part.mask)) {
                    true -> if (part.door) "已打开" else "亮起"
                    false -> if (part.door) "已关闭" else "未亮"
                    null -> null
                }
            })
        }
    }.associateBy { it.key }

    val names: Map<String, String> = measures.mapValues { it.value.title } + fields.mapValues { it.value.title }
    val numeric: List<String> = measures.keys.toList()

    fun number(key: String, s: StandardVehicleState): Float? = measures[key]?.read?.invoke(s)?.toFloat()

    fun text(key: String, s: StandardVehicleState): String? {
        measures[key]?.let { return it.read(s)?.toString() ?: UNAVAILABLE }
        val field = fields[key] ?: return null
        return field.read(s) ?: UNAVAILABLE
    }

    private class Rule(val label: String, val test: StandardVehicleState.() -> Boolean)

    private val rules = buildMap<String, Rule> {
        fun rule(key: String, label: String, matches: StandardVehicleState.() -> Boolean) {
            put(key, Rule(label, matches))
        }
        fun driver(key: String, label: String, matches: DriverAssistState.() -> Boolean) {
            rule("state:$key", label) { assist?.let(matches) == true }
        }

        for (model in listOf("F510C", "F510S")) rule("model:$model", "车型 · $model") { modelId == model }
        val modes = mapOf(
            "N" to DriveModeDisplay.STANDARD, "E" to DriveModeDisplay.ECO, "e" to DriveModeDisplay.ECO_PLUS,
            "S" to DriveModeDisplay.SPORT, "P" to DriveModeDisplay.PERSONAL,
        )
        for ((key, mode) in modes) rule("drive:$key", "驾驶模式 · ${mode.label}") { driveModeDisplay == mode }

        rule("state:hv", "HV 高压指示亮") { hasLamp("hv") }
        rule("state:hv_only", "HV 上电且未就绪") { hasLamp("hv") && !hasLamp("hv_ready") }
        rule("state:hybrid_ev", "混动指示 · EV") { hybridMode == 1 || hybridMode == 3 }
        rule("state:hybrid_hev", "混动指示 · HEV") { hybridMode == 2 }
        rule("state:hybrid_ev_blue", "混动指示 · 蓝色 EV") { hybridMode == 3 }
        rule("state:fuel_amber", "燃油图标 · 黄色") { fuelIndicator == 2 }
        rule("state:fault_popup", "有车辆提示") { faultPopupId > 0 }
        rule("state:adas_popup", "有驾驶辅助提示") { adasPopupId > 0 }
        rule("state:parking_assist", "有泊车辅助提示") { adasPopupId == 30 || adasPopupId == 35 }
        rule("state:rear_sound", "后方音效请求") { rearSoundRequested == true }
        rule("state:critical", "紧急整车故障") { L31AuroraWingLogic.isCritical(this) }
        rule("state:alert", "紧急故障或胎压告警") { L31AuroraWingLogic.hasAlert(this) }
        rule("state:brake_red", "制动系统 · 红灯") { brakeRedActive }
        rule("state:brake_yellow", "制动系统 · 黄灯") { brakeYellowActive && !brakeRedActive }
        rule("state:auto_high_beam", "自动远光 · 蓝灯") { autoHighBeamMode == 2 && hasLamp("high_beam") }
        rule("state:hdc_red", "陡坡缓降 · 红灯") { modelId == "F510S" && hdcState == 3 }
        rule("state:hdc_green", "陡坡缓降 · 绿灯") { modelId == "F510S" && hdcState in 1..2 }
        rule("state:collision_red", "前碰撞预警 · 红灯") { adasCollisionState == 6 }
        rule("state:collision_yellow", "前碰撞预警 · 黄灯") { adasCollisionState in 1..4 }
        rule("state:collision_off", "前碰撞预警 · 灰色 OFF") { adasCollisionState == 5 }

        driver("cruise_indicator", "巡航工作灯显示") { workingIndicator in 1..5 }
        driver("cruise_speed", "巡航设定速度有效") { setSpeedKmh != null }
        driver("following_gap", "跟车间距档位有效") { followingGap != null }
        driver("speed_limit", "仪表限速值有效") { speedLimitKmh != null }
        driver("speed_limit_flash", "仪表限速闪烁") { speedLimitCode > 0 && speedLimitFlash }
        driver("rear_collision", "后碰撞预警亮") { rearCollision }
        driver("takeover", "接管提醒亮") { takeover in 1..3 }
        driver("lane_departure", "车道偏离提醒亮") { laneDeparture in 1..2 }
        driver("lane_left", "变道指示 · 左") { laneChange == 1 }
        driver("lane_right", "变道指示 · 右") { laneChange == 2 }
        driver("left_line", "左车道线显示") { leftLineType in 1..2 }
        driver("right_line", "右车道线显示") { rightLineType in 1..2 }
        driver("front_target", "有前方目标图标") { targetType in 1..7 }
        driver("memory_driving", "记忆领航图标显示") { memoryDriving in 1..2 }
        driver("traffic_red", "仪表信号灯 · 红") { trafficLight == 1 }
        driver("traffic_yellow", "仪表信号灯 · 黄") { trafficLight == 2 }
        driver("traffic_green", "仪表信号灯 · 绿") { trafficLight == 3 }
        driver("charge_plugged", "下电充电画面 · 已接线") { chargingPage == 2 }
        driver("charging", "下电充电画面 · 充电中") { chargingPage == 3 }
        driver("charge_full", "下电充电画面 · 已充满") { chargingPage == 4 }

        for ((i, title) in wheels.withIndex()) {
            rule("state:tire_alert_$i", "${title}轮胎异常") { L31AuroraWingLogic.isTireAbnormal(this, i) }
            rule("state:tire_flag_$i", "${title}轮原车告警位有效") { tireAlert.getOrElse(i) { 0 } > 0 }
        }
        for (part in body) {
            val label = "车模 · ${part.title}"
            rule("body:${part.key}", label + if (part.door) "打开" else "亮") { bodyActive(part.mask) == true }
            rule("body_off:${part.key}", label + if (part.door) "关闭" else "灭") { bodyActive(part.mask) == false }
        }
    }

    val conditions: Map<String, String> = rules.mapValues { it.value.label }

    fun matches(condition: String, s: StandardVehicleState): Boolean = rules[condition]?.test?.invoke(s) == true

    /** 其余字段由 Input 的 MODE、FUEL、RANGE、TIRES、LAMPS 和 CARD 检测；无需按报文时间重绘。 */
    fun changed(a: StandardVehicleState, b: StandardVehicleState): Boolean =
        a.carBodyWord != b.carBodyWord || a.driverAssist != b.driverAssist ||
            a.soundWord != b.soundWord || a.powertrainCode != b.powertrainCode ||
            a.autoHighBeamMode != b.autoHighBeamMode || a.brakeYellowActive != b.brakeYellowActive ||
            a.gearValid != b.gearValid || a.unknownLampState != b.unknownLampState
}
