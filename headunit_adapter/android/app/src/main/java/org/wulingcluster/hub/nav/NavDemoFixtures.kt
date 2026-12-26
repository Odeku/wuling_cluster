package org.wulingcluster.hub.nav

import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.NavCameraAlertData
import org.wulingcluster.sdk.NavChannelSource
import org.wulingcluster.sdk.NavConnectionState
import org.wulingcluster.sdk.NavDemoScenario
import org.wulingcluster.sdk.NavDiagnostics
import org.wulingcluster.sdk.NavGuideData
import org.wulingcluster.sdk.NavLaneData
import org.wulingcluster.sdk.NavLaneItem
import org.wulingcluster.sdk.NavLocationData
import org.wulingcluster.sdk.NavManeuverRoad
import org.wulingcluster.sdk.NavManeuverVectorData
import org.wulingcluster.sdk.NavMode
import org.wulingcluster.sdk.NavRouteOverviewData
import org.wulingcluster.sdk.NavSafetyAlertData
import org.wulingcluster.sdk.NavTmcData
import org.wulingcluster.sdk.NavTmcItem
import org.wulingcluster.sdk.NavTrafficLightData
import org.wulingcluster.sdk.NavTrafficLightItem
import org.wulingcluster.sdk.NavTrailPoint
import org.wulingcluster.sdk.StandardVehicleState
import java.util.Locale

/** 应用层导航演示场景预设（不侵入 cluster-sdk 既有 4 态公共契约 NavDemoScenario）。 */
enum class NavDemoPreset {
    OFF,
    CRUISE,
    CITY_NAV,
    HIGHWAY_NAV,
    CITY_LEFT_TURN,
    U_TURN_LEFT,
    U_TURN_RIGHT,
    MULTI_LANE_8,
    SAFETY_CRUISE,
    COMPLEX_LANES_16,
    TOLL_TUNNEL_CHARGE,
    EDGE_STATES,
    ;

    fun toSdkScenario(): NavDemoScenario = when (this) {
        OFF -> NavDemoScenario.OFF
        CRUISE, SAFETY_CRUISE -> NavDemoScenario.CRUISE
        CITY_NAV, CITY_LEFT_TURN, U_TURN_LEFT, U_TURN_RIGHT, MULTI_LANE_8, COMPLEX_LANES_16, EDGE_STATES ->
            NavDemoScenario.CITY_NAV
        HIGHWAY_NAV, TOLL_TUNNEL_CHARGE -> NavDemoScenario.HIGHWAY_NAV
    }
}

fun NavDemoScenario.toPreset(): NavDemoPreset = when (this) {
    NavDemoScenario.OFF -> NavDemoPreset.OFF
    NavDemoScenario.CRUISE -> NavDemoPreset.CRUISE
    NavDemoScenario.CITY_NAV -> NavDemoPreset.CITY_NAV
    NavDemoScenario.HIGHWAY_NAV -> NavDemoPreset.HIGHWAY_NAV
}

/** 仪表导航演示快照生成器，供实机预览与主题调试使用（isDemo = true）。 */
object NavDemoFixtures {

    /** 演示快照长有效 TTL（24h），保证 8fps 隔离循环只构造一次基准快照也不因时长过期。 */
    private const val DEMO_TTL_MS = 24L * 60L * 60L * 1_000L

    /** 各演示场景唯一权威车速真源（km/h），同时驱动 demoVehicle 与 location/trail。 */
    const val SPEED_CRUISE_KMH = 62
    const val SPEED_CITY_NAV_KMH = 46
    const val SPEED_HIGHWAY_NAV_KMH = 108
    const val SPEED_CITY_LEFT_TURN_KMH = 46
    const val SPEED_U_TURN_LEFT_KMH = 32
    const val SPEED_U_TURN_RIGHT_KMH = 30
    const val SPEED_MULTI_LANE_8_KMH = 42
    const val SPEED_SAFETY_CRUISE_KMH = 54
    const val SPEED_COMPLEX_LANES_16_KMH = 0
    const val SPEED_TOLL_TUNNEL_CHARGE_KMH = 78
    const val SPEED_EDGE_STATES_KMH = 38

    fun demoSpeedKmh(scenario: NavDemoScenario, fallback: Int = 0): Int =
        demoSpeedKmh(scenario.toPreset(), fallback)

    fun demoSpeedKmh(preset: NavDemoPreset, fallback: Int = 0): Int = when (preset) {
        NavDemoPreset.CRUISE -> SPEED_CRUISE_KMH
        NavDemoPreset.CITY_NAV -> SPEED_CITY_NAV_KMH
        NavDemoPreset.HIGHWAY_NAV -> SPEED_HIGHWAY_NAV_KMH
        NavDemoPreset.CITY_LEFT_TURN -> SPEED_CITY_LEFT_TURN_KMH
        NavDemoPreset.U_TURN_LEFT -> SPEED_U_TURN_LEFT_KMH
        NavDemoPreset.U_TURN_RIGHT -> SPEED_U_TURN_RIGHT_KMH
        NavDemoPreset.MULTI_LANE_8 -> SPEED_MULTI_LANE_8_KMH
        NavDemoPreset.SAFETY_CRUISE -> SPEED_SAFETY_CRUISE_KMH
        NavDemoPreset.COMPLEX_LANES_16 -> SPEED_COMPLEX_LANES_16_KMH
        NavDemoPreset.TOLL_TUNNEL_CHARGE -> SPEED_TOLL_TUNNEL_CHARGE_KMH
        NavDemoPreset.EDGE_STATES -> SPEED_EDGE_STATES_KMH
        NavDemoPreset.OFF -> fallback
    }

    /** 构造与演示快照完全同源的演示车况状态（单一速度真源，自洽档位/功率/SOC/时钟）。 */
    fun buildDemoVehicleState(
        scenario: NavDemoScenario,
        base: StandardVehicleState,
    ): StandardVehicleState = buildDemoVehicleState(scenario.toPreset(), base)

    fun buildDemoVehicleState(
        preset: NavDemoPreset,
        base: StandardVehicleState,
    ): StandardVehicleState {
        val demoSpeed = demoSpeedKmh(preset, fallback = base.speedKmh)
        val powerPct = when (preset) {
            NavDemoPreset.HIGHWAY_NAV -> 38
            NavDemoPreset.TOLL_TUNNEL_CHARGE -> 24
            NavDemoPreset.U_TURN_LEFT, NavDemoPreset.U_TURN_RIGHT -> 12
            NavDemoPreset.COMPLEX_LANES_16 -> 0
            NavDemoPreset.SAFETY_CRUISE -> 16
            NavDemoPreset.EDGE_STATES -> 14
            NavDemoPreset.OFF -> base.powerPct
            else -> 18
        }
        return base.copy(
            speedKmh = demoSpeed,
            gear = "D",
            gearValid = true,
            powerPct = powerPct,
            soc = if (base.soc in 1..100) base.soc else 76,
            evRangeKm = if (base.evRangeKm > 0) base.evRangeKm else 312,
            clockText = if (base.clockText == "00:00" || base.clockText.isBlank()) "10:28" else base.clockText,
        )
    }

    /** 解析调试广播与自动化脚本传入的场景标识（大小写不敏感；未识别返回 null）。 */
    fun parsePreset(raw: String?): NavDemoPreset? =
        when (raw?.trim()?.lowercase(Locale.US)) {
            "off", "none", "live" -> NavDemoPreset.OFF
            "cruise" -> NavDemoPreset.CRUISE
            "city", "city_nav", "city_right" -> NavDemoPreset.CITY_NAV
            "highway", "highway_nav" -> NavDemoPreset.HIGHWAY_NAV
            "city_left", "city_left_turn" -> NavDemoPreset.CITY_LEFT_TURN
            "u_turn_left", "uturn_left" -> NavDemoPreset.U_TURN_LEFT
            "u_turn_right", "uturn_right" -> NavDemoPreset.U_TURN_RIGHT
            "multi_lane_8", "multilane_8", "lane8" -> NavDemoPreset.MULTI_LANE_8
            "safety_cruise", "safety", "cruise_safety" -> NavDemoPreset.SAFETY_CRUISE
            "complex_lanes_16", "lane16", "lanes16", "multi_lane_16", "multilane_16" -> NavDemoPreset.COMPLEX_LANES_16
            "toll_tunnel_charge", "toll_charge", "toll", "charge" -> NavDemoPreset.TOLL_TUNNEL_CHARGE
            "edge_states", "edge" -> NavDemoPreset.EDGE_STATES
            else -> null
        }

    fun buildSnapshot(scenario: NavDemoScenario, nowElapsedMs: Long): ClusterNavSnapshot =
        buildSnapshot(scenario.toPreset(), nowElapsedMs)

    fun buildSnapshot(preset: NavDemoPreset, nowElapsedMs: Long): ClusterNavSnapshot =
        when (preset) {
            NavDemoPreset.OFF -> ClusterNavSnapshot.EMPTY
            NavDemoPreset.CRUISE -> buildCruise(nowElapsedMs)
            NavDemoPreset.CITY_NAV -> buildCityNav(nowElapsedMs)
            NavDemoPreset.HIGHWAY_NAV -> buildHighwayNav(nowElapsedMs)
            NavDemoPreset.CITY_LEFT_TURN -> buildCityLeftTurn(nowElapsedMs)
            NavDemoPreset.U_TURN_LEFT -> buildUTurnLeft(nowElapsedMs)
            NavDemoPreset.U_TURN_RIGHT -> buildUTurnRight(nowElapsedMs)
            NavDemoPreset.MULTI_LANE_8 -> buildMultiLane8(nowElapsedMs)
            NavDemoPreset.SAFETY_CRUISE -> buildSafetyCruise(nowElapsedMs)
            NavDemoPreset.COMPLEX_LANES_16 -> buildComplexLanes16(nowElapsedMs)
            NavDemoPreset.TOLL_TUNNEL_CHARGE -> buildTollTunnelCharge(nowElapsedMs)
            NavDemoPreset.EDGE_STATES -> buildEdgeStates(nowElapsedMs)
        }

    private fun buildCruise(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_CRUISE_KMH.toFloat()
        val trail = buildSmoothTrail(
            baseLat = 22.81520,
            baseLon = 108.36650,
            dLat = 0.00018,
            dLon = 0.00032,
            bearingDeg = 62f,
            speedKmh = speedF,
            count = 16,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 1L,
            visibleVersion = 1L,
            mode = NavMode.CRUISE,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "民族大道",
                limitedSpeed = 60,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 2,
                status = 1,
                redCountDownSec = 18,
                greenLastSec = 0,
                waitRound = 1,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 18_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 2, status = 1, redCountDownSec = 18, greenLastSec = 0, waitRound = 1),
                ),
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 0,
                distanceMeters = 280,
                limitSpeed = 60,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 62f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    private fun buildCityNav(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        // 0..255 规范矢量空间：十字路口背景支路 + 右转高亮主引导线
        val crossRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(128, 236, 128, 28),
            ),
            NavManeuverRoad(
                roadType = 2,
                roadUsage = 0,
                vectorPoints = intArrayOf(28, 128, 228, 128),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(128, 236, 128, 144, 134, 134, 146, 128, 224, 128),
            ),
        )
        val trail = buildCityTurnTrail(nowElapsedMs)
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 2L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "民族大道",
                nextRoadName = "金湖路",
                nextNextRoadName = "双拥路",
                turnIcon = 3,
                newTurnIcon = 3,
                nextNextTurnIcon = 2,
                segRemainDis = 180,
                segRemainTime = 28,
                nextSegRemainDis = 640,
                nextRoadProgressPercent = 68,
                routeRemainDis = 4_600,
                routeRemainTime = 840,
                routeAllDis = 8_200,
                etaText = "14:28",
                routeRemainTrafficLightNum = 5,
                endPoiName = "青秀山风景区北门",
                limitedSpeed = 60,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 1, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 3, advised = true, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 3,
                aroundNum = 0,
                roads = crossRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(3, 0, crossRoads),
                routeEpoch = 2L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 2,
                status = 2,
                redCountDownSec = 0,
                greenLastSec = 18,
                waitRound = 0,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 24_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 1, status = 1, redCountDownSec = 24, greenLastSec = 0, waitRound = 1),
                    NavTrafficLightItem(dir = 2, status = 2, redCountDownSec = 0, greenLastSec = 18, waitRound = 0),
                    NavTrafficLightItem(dir = 3, status = 1, redCountDownSec = 12, greenLastSec = 0, waitRound = 1),
                ),
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 1,
                distanceMeters = 150,
                limitSpeed = 60,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 8_200,
                remainDistance = 4_600,
                finishDistance = 3_600,
                items = listOf(
                    NavTmcItem(status = 1, distance = 2_400, percent = 0.29f),
                    NavTmcItem(status = 2, distance = 1_500, percent = 0.18f),
                    NavTmcItem(status = 3, distance = 900, percent = 0.11f),
                    NavTmcItem(status = 1, distance = 3_400, percent = 0.42f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("民族大道", "金湖路", "双拥路", "青山路"),
                totalDistance = 8_200,
                totalTime = 1_320,
                trafficLights = 9,
                tolls = 0,
                endPoiName = "青秀山风景区北门",
                routeEpoch = 2L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 88f,
                speedKmh = SPEED_CITY_NAV_KMH.toFloat(),
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    private fun buildHighwayNav(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        // 高速主干道直行 + 右侧弧形出匝道高亮引导线
        val rampIcon = 5 // 右前方；引导、矢量元数据与其内容哈希使用同一演示方向。
        val rampRoads = listOf(
            NavManeuverRoad(
                roadType = 0,
                roadUsage = 0,
                vectorPoints = intArrayOf(102, 236, 102, 168, 102, 100, 102, 28),
            ),
            NavManeuverRoad(
                roadType = 0,
                roadUsage = 1,
                vectorPoints = intArrayOf(102, 236, 102, 166, 114, 136, 138, 106, 174, 78, 218, 44),
            ),
        )
        val speedF = SPEED_HIGHWAY_NAV_KMH.toFloat()
        val trail = buildSmoothTrail(
            baseLat = 22.84210,
            baseLon = 108.45100,
            dLat = 0.00045,
            dLon = 0.00080,
            bearingDeg = 60f,
            speedKmh = speedF,
            count = 24,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 3L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "G72 泉南高速",
                nextRoadName = "南宁东互通",
                nextNextRoadName = "长虹路",
                turnIcon = rampIcon,
                newTurnIcon = rampIcon,
                nextNextTurnIcon = 3,
                segRemainDis = 650,
                segRemainTime = 22,
                nextSegRemainDis = 1_850,
                nextRoadProgressPercent = 74,
                routeRemainDis = 42_800,
                routeRemainTime = 1_920,
                routeAllDis = 68_500,
                etaText = "15:06",
                routeRemainTrafficLightNum = 1,
                exitNameInfo = "B出口 / 南宁东站",
                exitDirectionInfo = "机场 / 南宁东",
                sapaName = "伶俐服务区",
                sapaDist = 3_200,
                sapaType = 0,
                endPoiName = "柳州北站",
                limitedSpeed = 120,
                roadType = 0,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 6, advised = true, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = rampIcon,
                aroundNum = 0,
                roads = rampRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(rampIcon, 0, rampRoads),
                routeEpoch = 3L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 5,
                distanceMeters = 1_200,
                limitSpeed = 120,
                averageSpeed = 105,
                intervalDistance = 8_000,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 68_500,
                remainDistance = 42_800,
                finishDistance = 25_700,
                items = listOf(
                    NavTmcItem(status = 1, distance = 18_500, percent = 0.27f),
                    NavTmcItem(status = 1, distance = 22_000, percent = 0.32f),
                    NavTmcItem(status = 2, distance = 6_800, percent = 0.10f),
                    NavTmcItem(status = 1, distance = 13_700, percent = 0.20f),
                    NavTmcItem(status = 1, distance = 7_500, percent = 0.11f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("柳南高速", "三北高速", "柳州北出口"),
                totalDistance = 68_500,
                totalTime = 2_820,
                trafficLights = 2,
                tolls = 38,
                endPoiName = "柳州北站",
                routeEpoch = 3L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 60f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + DEMO_TTL_MS,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** 城市左转验收样例：4 车道左侧推荐、46 km/h，与城市右转形成左右镜像对照。 */
    private fun buildCityLeftTurn(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_CITY_LEFT_TURN_KMH.toFloat()
        val leftCrossRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(128, 236, 128, 28),
            ),
            NavManeuverRoad(
                roadType = 2,
                roadUsage = 0,
                vectorPoints = intArrayOf(28, 128, 228, 128),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(128, 236, 128, 144, 122, 134, 110, 128, 32, 128),
            ),
        )
        val trail = buildCityLeftTurnTrail(nowElapsedMs, speedF)
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 4L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "民族大道",
                nextRoadName = "东葛路",
                nextNextRoadName = "园湖路",
                turnIcon = 2,
                newTurnIcon = 2,
                nextNextTurnIcon = 3,
                segRemainDis = 160,
                segRemainTime = 24,
                nextSegRemainDis = 520,
                nextRoadProgressPercent = 72,
                routeRemainDis = 3_900,
                routeRemainTime = 720,
                routeAllDis = 7_600,
                etaText = "14:22",
                routeRemainTrafficLightNum = 4,
                endPoiName = "南湖公园西门",
                limitedSpeed = 60,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 1, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 2, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 3, advised = false, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 2,
                aroundNum = 0,
                roads = leftCrossRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(2, 0, leftCrossRoads),
                routeEpoch = 4L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 1,
                status = 1,
                redCountDownSec = 14,
                greenLastSec = 0,
                waitRound = 1,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 14_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 1, status = 1, redCountDownSec = 14, greenLastSec = 0, waitRound = 1),
                    NavTrafficLightItem(dir = 2, status = 2, redCountDownSec = 0, greenLastSec = 11, waitRound = 0),
                ),
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 1,
                distanceMeters = 140,
                limitSpeed = 60,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 7_600,
                remainDistance = 3_900,
                finishDistance = 3_700,
                items = listOf(
                    NavTmcItem(status = 1, distance = 2_200, percent = 0.29f),
                    NavTmcItem(status = 2, distance = 1_400, percent = 0.18f),
                    NavTmcItem(status = 1, distance = 4_000, percent = 0.53f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("民族大道", "东葛路", "园湖路", "滨湖路"),
                totalDistance = 7_600,
                totalTime = 1_180,
                trafficLights = 8,
                tolls = 0,
                endPoiName = "南湖公园西门",
                routeEpoch = 4L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 272f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** 城市左掉头验收样例：turnIcon = 8、4 车道最左掉头推荐、32 km/h、带红绿灯与前方电子眼预警避让。 */
    private fun buildUTurnLeft(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_U_TURN_LEFT_KMH.toFloat()
        val uTurnRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(154, 236, 154, 28),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(96, 28, 96, 236),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(154, 236, 154, 128, 148, 98, 126, 86, 104, 98, 96, 128, 96, 212),
            ),
        )
        val trail = buildSmoothTrail(
            baseLat = 22.79240,
            baseLon = 108.34820,
            dLat = 0.00014,
            dLon = 0.00004,
            bearingDeg = 16f,
            speedKmh = speedF,
            count = 16,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 5L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "白沙大道",
                nextRoadName = "白沙大道(掉头)",
                nextNextRoadName = "亭洪路",
                turnIcon = 8,
                newTurnIcon = 8,
                nextNextTurnIcon = 3,
                segRemainDis = 110,
                segRemainTime = 18,
                nextSegRemainDis = 480,
                nextRoadProgressPercent = 78,
                routeRemainDis = 5_200,
                routeRemainTime = 960,
                routeAllDis = 6_400,
                etaText = "14:36",
                routeRemainTrafficLightNum = 6,
                endPoiName = "江南万达广场",
                limitedSpeed = 60,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 5, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 1, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 4, advised = false, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 8,
                aroundNum = 0,
                roads = uTurnRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(8, 0, uTurnRoads),
                routeEpoch = 5L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 1,
                status = 1,
                redCountDownSec = 15,
                greenLastSec = 0,
                waitRound = 1,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 15_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 1, status = 1, redCountDownSec = 15, greenLastSec = 0, waitRound = 1),
                ),
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 2,
                distanceMeters = 95,
                limitSpeed = 60,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 6_400,
                remainDistance = 5_200,
                finishDistance = 1_200,
                items = listOf(
                    NavTmcItem(status = 2, distance = 1_600, percent = 0.25f),
                    NavTmcItem(status = 3, distance = 960, percent = 0.15f),
                    NavTmcItem(status = 1, distance = 3_840, percent = 0.60f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("白沙大道", "亭洪路", "星光大道"),
                totalDistance = 6_400,
                totalTime = 1_140,
                trafficLights = 7,
                tolls = 0,
                endPoiName = "江南万达广场",
                routeEpoch = 5L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 16f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** 城市右掉头验收样例：turnIcon = 19、4 车道最右掉头推荐、30 km/h。 */
    private fun buildUTurnRight(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_U_TURN_RIGHT_KMH.toFloat()
        val uTurnRightRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(102, 236, 102, 28),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(160, 28, 160, 236),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(102, 236, 102, 128, 108, 98, 130, 86, 152, 98, 160, 128, 160, 212),
            ),
        )
        val trail = buildSmoothTrail(
            baseLat = 22.80580,
            baseLon = 108.31640,
            dLat = 0.00012,
            dLon = 0.00006,
            bearingDeg = 28f,
            speedKmh = speedF,
            count = 16,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 6L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "江北大道",
                nextRoadName = "江北大道(右掉头)",
                nextNextRoadName = "凌铁大桥",
                turnIcon = 19,
                newTurnIcon = 19,
                nextNextTurnIcon = 2,
                segRemainDis = 120,
                segRemainTime = 20,
                nextSegRemainDis = 560,
                nextRoadProgressPercent = 76,
                routeRemainDis = 4_800,
                routeRemainTime = 900,
                routeAllDis = 6_000,
                etaText = "14:40",
                routeRemainTrafficLightNum = 5,
                endPoiName = "朝阳广场",
                limitedSpeed = 50,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 1, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 3, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 8, advised = true, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 19,
                aroundNum = 0,
                roads = uTurnRightRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(19, 0, uTurnRightRoads),
                routeEpoch = 6L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 3,
                status = 1,
                redCountDownSec = 16,
                greenLastSec = 0,
                waitRound = 1,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 16_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 3, status = 1, redCountDownSec = 16, greenLastSec = 0, waitRound = 1),
                ),
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 0,
                distanceMeters = 130,
                limitSpeed = 50,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 6_000,
                remainDistance = 4_800,
                finishDistance = 1_200,
                items = listOf(
                    NavTmcItem(status = 1, distance = 2_100, percent = 0.35f),
                    NavTmcItem(status = 2, distance = 1_500, percent = 0.25f),
                    NavTmcItem(status = 1, distance = 2_400, percent = 0.40f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("江北大道", "凌铁大桥", "桃源路"),
                totalDistance = 6_000,
                totalTime = 1_080,
                trafficLights = 6,
                tolls = 0,
                endPoiName = "朝阳广场",
                routeEpoch = 6L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 28f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** 8 车道大路口验收样例：第 5~7 道推荐直右/右转，第 8 道公交车道（laneType=1），验证顶部 8 道 + 地面 5 道智能窗口与截断微标。 */
    private fun buildMultiLane8(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_MULTI_LANE_8_KMH.toFloat()
        val bigJunctionRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(128, 236, 128, 28),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(28, 128, 228, 128),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(128, 236, 128, 144, 134, 134, 146, 128, 224, 128),
            ),
        )
        val trail = buildSmoothTrail(
            baseLat = 22.81360,
            baseLon = 108.38210,
            dLat = 0.00016,
            dLon = 0.00028,
            bearingDeg = 86f,
            speedKmh = speedF,
            count = 20,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 7L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "民族大道",
                nextRoadName = "竹溪大道",
                nextNextRoadName = "厢竹大道",
                turnIcon = 3,
                newTurnIcon = 3,
                nextNextTurnIcon = 9,
                segRemainDis = 210,
                segRemainTime = 26,
                nextSegRemainDis = 880,
                nextRoadProgressPercent = 65,
                routeRemainDis = 6_400,
                routeRemainTime = 1_020,
                routeAllDis = 11_200,
                etaText = "14:45",
                routeRemainTrafficLightNum = 7,
                endPoiName = "南宁国际会展中心",
                limitedSpeed = 60,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 5, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 1, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 4, icon = 4, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 5, icon = 4, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 6, icon = 3, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 7, icon = 3, advised = false, laneType = 1),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 3,
                aroundNum = 0,
                roads = bigJunctionRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(3, 0, bigJunctionRoads),
                routeEpoch = 7L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 2,
                status = 2,
                redCountDownSec = 0,
                greenLastSec = 20,
                waitRound = 0,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 20_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 2, status = 2, redCountDownSec = 0, greenLastSec = 20, waitRound = 0),
                    NavTrafficLightItem(dir = 3, status = 1, redCountDownSec = 16, greenLastSec = 0, waitRound = 1),
                ),
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 4,
                distanceMeters = 180,
                limitSpeed = 60,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 11_200,
                remainDistance = 6_400,
                finishDistance = 4_800,
                items = listOf(
                    NavTmcItem(status = 1, distance = 3_200, percent = 0.29f),
                    NavTmcItem(status = 2, distance = 2_400, percent = 0.21f),
                    NavTmcItem(status = 3, distance = 1_400, percent = 0.13f),
                    NavTmcItem(status = 1, distance = 4_200, percent = 0.37f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("民族大道", "竹溪大道", "厢竹大道", "会展路"),
                totalDistance = 11_200,
                totalTime = 1_620,
                trafficLights = 11,
                tolls = 0,
                endPoiName = "南宁国际会展中心",
                routeEpoch = 7L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 86f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** v4 巡航急弯验收样例：巡航模式 + 独立 30425 急弯安全设施（facilityType=11）+ 电子眼并存。 */
    private fun buildSafetyCruise(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_SAFETY_CRUISE_KMH.toFloat()
        val trail = buildSmoothTrail(
            baseLat = 22.79050,
            baseLon = 108.39120,
            dLat = 0.00014,
            dLon = 0.00024,
            bearingDeg = 48f,
            speedKmh = speedF,
            count = 16,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 8L,
            visibleVersion = 1L,
            mode = NavMode.CRUISE,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "青秀山盘山公路",
                limitedSpeed = 40,
                roadType = 3,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            camera = NavCameraAlertData(
                active = true,
                cameraType = 0,
                distanceMeters = 360,
                limitSpeed = 40,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            safetyAlert = NavSafetyAlertData(
                active = true,
                facilityType = 11,
                distanceMeters = 220,
                limitSpeed = 40,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 48f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + DEMO_TTL_MS,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** v4 16 车道极限验收样例：16 道全量投影 + 公交/潮汐/可变/多乘特种车道 + 0 km/h 停车常显。 */
    private fun buildComplexLanes16(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val straightRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(28, 128, 228, 128),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(128, 236, 128, 28),
            ),
        )
        val trail = buildSmoothTrail(
            baseLat = 22.82100,
            baseLon = 108.41200,
            dLat = 0.00010,
            dLon = 0.00018,
            bearingDeg = 72f,
            speedKmh = SPEED_COMPLEX_LANES_16_KMH.toFloat(),
            count = 12,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 9L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "民族大道",
                nextRoadName = "凤岭立交",
                nextNextRoadName = "泉南高速",
                turnIcon = 9,
                newTurnIcon = 9,
                nextNextTurnIcon = 5,
                segRemainDis = 320,
                segRemainTime = 45,
                nextSegRemainDis = 960,
                nextRoadProgressPercent = 60,
                routeRemainDis = 9_800,
                routeRemainTime = 1_320,
                routeAllDis = 14_500,
                etaText = "15:18",
                routeRemainTrafficLightNum = 4,
                endPoiName = "南宁东站",
                limitedSpeed = 60,
                roadType = 1,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 5, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 1, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 1, advised = false, laneType = 2),
                    NavLaneItem(laneNo = 3, icon = 2, advised = false, laneType = 3),
                    NavLaneItem(laneNo = 4, icon = 2, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 5, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 6, icon = 0, advised = true, laneType = 4),
                    NavLaneItem(laneNo = 7, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 8, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 9, icon = 7, advised = false, laneType = 3),
                    NavLaneItem(laneNo = 10, icon = 4, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 11, icon = 4, advised = false, laneType = 2),
                    NavLaneItem(laneNo = 12, icon = 3, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 13, icon = 3, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 14, icon = 12, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 15, icon = 3, advised = false, laneType = 1),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 9,
                aroundNum = 0,
                roads = straightRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(9, 0, straightRoads),
                routeEpoch = 9L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 2,
                status = 2,
                redCountDownSec = 0,
                greenLastSec = 16,
                waitRound = 0,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 28_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 1, status = 1, redCountDownSec = 28, greenLastSec = 0, waitRound = 2),
                    NavTrafficLightItem(dir = 2, status = 2, redCountDownSec = 0, greenLastSec = 16, waitRound = 0),
                    NavTrafficLightItem(dir = 3, status = 1, redCountDownSec = 19, greenLastSec = 0, waitRound = 1),
                ),
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 14_500,
                remainDistance = 9_800,
                finishDistance = 4_700,
                items = listOf(
                    NavTmcItem(status = 1, distance = 4_200, percent = 0.29f),
                    NavTmcItem(status = 2, distance = 3_600, percent = 0.25f),
                    NavTmcItem(status = 3, distance = 2_200, percent = 0.15f),
                    NavTmcItem(status = 1, distance = 4_500, percent = 0.31f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("民族大道", "凤岭立交", "泉南高速", "南宁东站"),
                totalDistance = 14_500,
                totalTime = 1_920,
                trafficLights = 12,
                tolls = 0,
                endPoiName = "南宁东站",
                routeEpoch = 9L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 72f,
                speedKmh = SPEED_COMPLEX_LANES_16_KMH.toFloat(),
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** v4 收费站/隧道/充电站/随后转向验收样例（无直行冲突矢量，保留可信隧道图标与 <=300m 随后转向）。 */
    private fun buildTollTunnelCharge(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_TOLL_TUNNEL_CHARGE_KMH.toFloat()
        val trail = buildSmoothTrail(
            baseLat = 22.86020,
            baseLon = 108.48800,
            dLat = 0.00032,
            dLon = 0.00056,
            bearingDeg = 58f,
            speedKmh = speedF,
            count = 20,
            nowElapsedMs = nowElapsedMs,
        )
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 10L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "G72 泉南高速",
                nextRoadName = "青秀山隧道",
                nextNextRoadName = "南宁东收费站",
                turnIcon = 16,
                newTurnIcon = 16,
                nextNextTurnIcon = 3,
                segRemainDis = 480,
                segRemainTime = 22,
                nextSegRemainDis = 220,
                nextRoadProgressPercent = 70,
                routeRemainDis = 18_600,
                routeRemainTime = 960,
                routeAllDis = 32_000,
                etaText = "15:24",
                routeRemainTrafficLightNum = 1,
                exitNameInfo = "南宁东收费站",
                exitDirectionInfo = "ETC / 人工通道",
                sapaName = "南宁东充电站",
                sapaDist = 1_400,
                sapaType = 3,
                endPoiName = "武鸣服务区",
                limitedSpeed = 80,
                roadType = 0,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 4, advised = false, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = null,
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 32_000,
                remainDistance = 18_600,
                finishDistance = 13_400,
                items = listOf(
                    NavTmcItem(status = 1, distance = 12_800, percent = 0.40f),
                    NavTmcItem(status = 2, distance = 6_400, percent = 0.20f),
                    NavTmcItem(status = 1, distance = 12_800, percent = 0.40f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("泉南高速", "青秀山隧道", "南宁东收费站", "兰海高速"),
                totalDistance = 32_000,
                totalTime = 1_560,
                trafficLights = 1,
                tolls = 22,
                endPoiName = "武鸣服务区",
                routeEpoch = 10L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 58f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + DEMO_TTL_MS,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    /** v4 边界状态验收样例：黄灯 status=3 + 异向红灯 + 未知 sapaType(99) 中性降级 + 连续近距随后转向。 */
    private fun buildEdgeStates(nowElapsedMs: Long): ClusterNavSnapshot {
        val exp = nowElapsedMs + DEMO_TTL_MS
        val speedF = SPEED_EDGE_STATES_KMH.toFloat()
        val edgeRoads = listOf(
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 0,
                vectorPoints = intArrayOf(128, 236, 128, 28),
            ),
            NavManeuverRoad(
                roadType = 2,
                roadUsage = 0,
                vectorPoints = intArrayOf(28, 128, 228, 128),
            ),
            NavManeuverRoad(
                roadType = 1,
                roadUsage = 1,
                vectorPoints = intArrayOf(128, 236, 128, 144, 122, 134, 110, 128, 32, 128),
            ),
        )
        val trail = buildCityLeftTurnTrail(nowElapsedMs, speedF)
        return ClusterNavSnapshot(
            sourceEpoch = 1L,
            routeEpoch = 11L,
            visibleVersion = 1L,
            mode = NavMode.NAVIGATING,
            isSimulation = false,
            isDemo = true,
            guide = NavGuideData(
                curRoadName = "厢竹大道辅路",
                nextRoadName = "长虹路",
                nextNextRoadName = "昆仑大道",
                turnIcon = 2,
                newTurnIcon = 2,
                nextNextTurnIcon = 3,
                segRemainDis = 85,
                segRemainTime = 10,
                nextSegRemainDis = 120,
                nextRoadProgressPercent = 82,
                routeRemainDis = 2_400,
                routeRemainTime = 420,
                routeAllDis = 5_100,
                etaText = "15:10",
                routeRemainTrafficLightNum = 3,
                sapaName = "综合驿站",
                sapaDist = 1_800,
                sapaType = 99,
                endPoiName = "嘉和城温泉谷",
                limitedSpeed = 50,
                roadType = 2,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(
                    NavLaneItem(laneNo = 0, icon = 1, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 1, icon = 2, advised = true, laneType = 0),
                    NavLaneItem(laneNo = 2, icon = 0, advised = false, laneType = 0),
                    NavLaneItem(laneNo = 3, icon = 4, advised = false, laneType = 0),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            maneuverVector = NavManeuverVectorData(
                iconId = 2,
                aroundNum = 0,
                roads = edgeRoads,
                contentHash = AmapNavProtocolParser.computeManeuverHash(2, 0, edgeRoads),
                routeEpoch = 11L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            trafficLight = NavTrafficLightData(
                dir = 1,
                status = 3,
                redCountDownSec = 0,
                greenLastSec = 0,
                waitRound = 0,
                anchorElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = nowElapsedMs + 14_000L,
                source = NavChannelSource.DEMO,
                items = listOf(
                    NavTrafficLightItem(dir = 1, status = 3, redCountDownSec = 0, greenLastSec = 0, waitRound = 0),
                    NavTrafficLightItem(dir = 3, status = 1, redCountDownSec = 14, greenLastSec = 0, waitRound = 1),
                ),
            ),
            tmc = NavTmcData(
                enabled = true,
                totalDistance = 5_100,
                remainDistance = 2_400,
                finishDistance = 2_700,
                items = listOf(
                    NavTmcItem(status = 2, distance = 1_800, percent = 0.35f),
                    NavTmcItem(status = 3, distance = 1_200, percent = 0.24f),
                    NavTmcItem(status = 1, distance = 2_100, percent = 0.41f),
                ),
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            routeOverview = NavRouteOverviewData(
                streetNames = listOf("厢竹大道辅路", "长虹路", "昆仑大道"),
                totalDistance = 5_100,
                totalTime = 780,
                trafficLights = 5,
                tolls = 0,
                endPoiName = "嘉和城温泉谷",
                routeEpoch = 11L,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            location = NavLocationData(
                valid = true,
                lat = trail.last().lat,
                lon = trail.last().lon,
                bearingDeg = 272f,
                speedKmh = speedF,
                trail = trail,
                updatedAtElapsedMs = nowElapsedMs,
                expiresAtElapsedMs = exp,
                source = NavChannelSource.DEMO,
            ),
            nextVisualDeadlineElapsedMs = nowElapsedMs + 1_000L,
            diagnostics = demoDiagnostics(nowElapsedMs),
        )
    }

    private fun buildSmoothTrail(
        baseLat: Double,
        baseLon: Double,
        dLat: Double,
        dLon: Double,
        bearingDeg: Float,
        speedKmh: Float,
        count: Int,
        nowElapsedMs: Long,
    ): List<NavTrailPoint> = List(count) { i ->
        val offset = i - (count - 1)
        NavTrailPoint(
            lat = baseLat + i * dLat,
            lon = baseLon + i * dLon,
            bearingDeg = bearingDeg,
            speedKmh = speedKmh,
            timestampElapsedMs = (nowElapsedMs + offset * 1_000L).coerceAtLeast(0L),
        )
    }

    private fun buildCityTurnTrail(nowElapsedMs: Long): List<NavTrailPoint> {
        val points = ArrayList<NavTrailPoint>(24)
        var lat = 22.81100
        var lon = 108.37400
        val cruiseSpeedF = SPEED_CITY_NAV_KMH.toFloat()
        for (i in 0 until 24) {
            val heading = when {
                i < 12 -> 18f
                i < 18 -> 18f + (i - 11) * 10f
                else -> 88f
            }
            val rad = Math.toRadians(heading.toDouble())
            lat += kotlin.math.cos(rad) * 0.00018
            lon += kotlin.math.sin(rad) * 0.00018
            points.add(
                NavTrailPoint(
                    lat = lat,
                    lon = lon,
                    bearingDeg = heading,
                    speedKmh = if (i in 12..17) 32f else cruiseSpeedF,
                    timestampElapsedMs = (nowElapsedMs + (i - 23) * 1_000L).coerceAtLeast(0L),
                ),
            )
        }
        return points
    }

    private fun buildCityLeftTurnTrail(nowElapsedMs: Long, speedKmh: Float): List<NavTrailPoint> {
        val points = ArrayList<NavTrailPoint>(24)
        var lat = 22.81100
        var lon = 108.37400
        for (i in 0 until 24) {
            val heading = when {
                i < 12 -> 342f
                i < 18 -> 342f - (i - 11) * 10f
                else -> 272f
            }
            val rad = Math.toRadians(heading.toDouble())
            lat += kotlin.math.cos(rad) * 0.00018
            lon += kotlin.math.sin(rad) * 0.00018
            points.add(
                NavTrailPoint(
                    lat = lat,
                    lon = lon,
                    bearingDeg = heading,
                    speedKmh = if (i in 12..17) 32f else speedKmh,
                    timestampElapsedMs = (nowElapsedMs + (i - 23) * 1_000L).coerceAtLeast(0L),
                ),
            )
        }
        return points
    }

    private fun demoDiagnostics(nowElapsedMs: Long) = NavDiagnostics(
        connectionState = NavConnectionState.READY,
        aidlBound = false,
        aidlPackets = 0L,
        broadcastPackets = 0L,
        lastProtocolId = 0,
        seenProtocolIds = emptyList(),
        lastPacketElapsedMs = nowElapsedMs,
        lastError = "",
    )
}
