package org.wulingcluster.theme

import org.wulingcluster.sdk.NavCameraAlertData
import org.wulingcluster.theme.NavCameraKind.*

/** AutoSDK CameraType 与 BreakRuleCameraSubType 是两张独立的表，均不适用于 30425 道路设施。 */
internal enum class NavCameraNotice(
    val label: String,
    val kind: NavCameraKind = CAPTURE,
    val compact: String = label,
) {
    Speed("电子测速", SPEED, "测速"),
    Surveillance("交通监控", GENERIC, "监控"),
    Red("闯红灯拍照", RED_LIGHT, "闯红灯"),
    Violation("违法抓拍"),
    Bus("公交抓拍", BUS_LANE),
    Emergency("应急车道", EMERGENCY),
    Bicycle("非机动车道", BICYCLE_LANE),
    Interval("区间测速", INTERVAL, "区间"),
    Start("区间测速起点", INTERVAL, "区间起点"),
    End("区间测速终点", INTERVAL, "区间终点"),
    Mobile("流动测速", SPEED),
    Toll("ETC计费拍照", ETC, "ETC计费"),
    Lights("违规用灯"),
    Belt("安全带抓拍", SEAT_BELT, "安全带"),
    Lane("不按车道行驶", LANE_LINE, "违规车道"),
    Junction("违规通过路口", CAPTURE, "路口违规"),
    Handset("接打电话", PHONE),
    LaneSpeed("分车道限速", SPEED),
    OverSpeed("超高速抓拍", SPEED),
    UnderSpeed("低速抓拍", SPEED),
    Variable("可变限速", SPEED),
    Restricted("尾号限行"),
    Emissions("环保限行"),
    Prohibition("违反禁令"),
    Markings("违反禁止标线", LANE_LINE, "违反标线"),
    Yield("路口不让行", PEDESTRIAN),
    Pedestrian("礼让行人", PEDESTRIAN),
    Reverse("逆向行驶"),
    Park("违停抓拍", PARKING, "违停"),
    OtherNamed("", CAPTURE);

    companion object {
        fun byType(type: Int): NavCameraNotice = when (type) {
            0 -> Speed
            1 -> Surveillance
            2 -> Red
            4 -> Bus
            5 -> Emergency
            6 -> Bicycle
            7 -> Interval
            8 -> Start
            9 -> End
            10 -> Mobile
            11 -> Toll
            else -> Violation // 3 是违章大类。缺失和未支持的编号也不推断具体违法行为。
        }

        private fun bySubType(code: Int): NavCameraNotice? = when (code) {
            1 -> Lights
            2 -> Belt
            3 -> Lane
            4 -> Junction
            5 -> Handset
            6 -> LaneSpeed
            7 -> OverSpeed
            8 -> UnderSpeed
            9 -> Variable
            10 -> Red
            11 -> Restricted
            12 -> Emissions
            13 -> Prohibition
            14 -> Markings
            15 -> Yield
            16 -> Reverse
            17 -> Park
            18 -> Bicycle
            19 -> Bus
            20 -> Emergency
            else -> null
        }

        // 具体名称原样显示。这里只为它选择匹配的图标和短称，避免借用冲突编号的图标。
        private fun named(name: String): NavCameraNotice = when {
            "违停" in name || ("停车" in name && "让行" !in name) -> Park
            "行人" in name || "人行" in name || "斑马线" in name -> Pedestrian
            "让行" in name -> Yield
            "手机" in name || "电话" in name -> Handset
            "安全带" in name -> Belt
            "应急车道" in name -> Emergency
            "非机动" in name -> Bicycle
            "公交" in name -> Bus
            "红灯" in name -> Red
            "标线" in name || "压线" in name || "实线" in name -> Markings
            "流动测速" in name -> Mobile
            "测速" in name || "超速" in name || "限速" in name -> Speed
            name.contains("ETC", ignoreCase = true) -> Toll
            "监控" in name -> Surveillance
            else -> OtherNamed
        }

        fun resolve(camera: NavCameraAlertData): NavCameraNotice {
            if (camera.isIntervalSpeedCamera()) return when {
                camera.averageSpeed > 0 || camera.intervalDistance > 0 -> Interval
                "终点" in camera.cameraName || "结束" in camera.cameraName -> End
                "起点" in camera.cameraName || "开始" in camera.cameraName -> Start
                camera.cameraType in 7..9 -> byType(camera.cameraType)
                else -> Interval
            }
            if (camera.cameraName.isNotEmpty()) return named(camera.cameraName)
            // 独立主类（如闯红灯、公交道）不能被冲突的违章细类改成另一类抓拍。
            if (camera.cameraType == 3 || camera.cameraType !in 0..11) {
                for (code in camera.breakRuleSubTypes) bySubType(code)?.let { return it }
            }
            return byType(camera.cameraType)
        }

        fun text(camera: NavCameraAlertData, short: Boolean): String {
            val name = camera.cameraName
            if (name.isNotEmpty()) {
                if (!short || name.length <= 5) return name
                // 在窄组件上也只删冗余字，不用相似词改写高德的具体违法行为。
                return name.removePrefix("前方").removeSuffix("拍照").removeSuffix("抓拍")
            }
            val notice = resolve(camera)
            return if (short) notice.compact else notice.label
        }
    }
}
