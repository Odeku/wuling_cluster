package org.wulingcluster.hub.ui

import org.wulingcluster.protocol.Xg10Protocol
import org.wulingcluster.sdk.*
import org.wulingcluster.theme.NavCarSignals

/** 仅供主题编辑器预览，独立于实车数据源及主题文件。 */
internal object ComponentSamples {
    private val lampBits = (Xg10Protocol.F510S_LAMP_TABLE + Xg10Protocol.HV_LAMP).associateBy { it.key }

    fun nav(now: Long): ClusterNavSnapshot {
        val expiry = now + 60_000L
        val source = NavChannelSource.DEMO
        return ClusterNavSnapshot(
            mode = NavMode.NAVIGATING, isDemo = true, isSimulation = true,
            sourceEpoch = 1, routeEpoch = 1, visibleVersion = 1,
            guide = NavGuideData(
                curRoadName = "滨江快速路", nextRoadName = "湖滨大道", nextNextRoadName = "湖滨东路",
                newTurnIcon = 3, turnIcon = 3, nextNextTurnIcon = 2,
                segRemainDis = 320, nextSegRemainDis = 180, nextRoadProgressPercent = 62,
                routeRemainDis = 12_600, routeRemainTime = 1080, routeAllDis = 20_000,
                etaText = "09:39", exitNameInfo = "12B", sapaName = "绿洲服务区", sapaDist = 3200,
                limitedSpeed = 80, routeRemainTrafficLightNum = 5, endPoiName = "湖滨公园",
                updatedAtElapsedMs = now, expiresAtElapsedMs = expiry, source = source,
            ),
            lanes = NavLaneData(
                enabled = true,
                items = listOf(NavLaneItem(0, 1), NavLaneItem(1, 0), NavLaneItem(2, 0), NavLaneItem(3, 3, true)),
                updatedAtElapsedMs = now, expiresAtElapsedMs = expiry, source = source,
            ),
            trafficLight = NavTrafficLightData(
                dir = 3, status = 2, greenLastSec = 28,
                items = listOf(NavTrafficLightItem(dir = 3, status = 2, greenLastSec = 28)),
                anchorElapsedMs = now, expiresAtElapsedMs = expiry, source = source,
            ),
            camera = NavCameraAlertData(
                active = true, cameraType = 0, distanceMeters = 160, limitSpeed = 80,
                updatedAtElapsedMs = now, expiresAtElapsedMs = expiry, source = source,
            ),
            tmc = NavTmcData(
                enabled = true, totalDistance = 20_000, remainDistance = 12_600, finishDistance = 7400,
                items = listOf(NavTmcItem(1, 8600), NavTmcItem(2, 2600), NavTmcItem(3, 1400), NavTmcItem(1, 7400)),
                updatedAtElapsedMs = now, expiresAtElapsedMs = expiry, source = source,
            ),
        )
    }

    val music: L31MusicDataSource = object : L31MusicDataSource {
        private val state = L31MusicRenderState(
            snapshot = L31MusicSnapshot(
                title = "曲目名称示例", artist = "歌手名称示例", hasTrack = true,
                playbackState = L31MusicSnapshot.PLAYBACK_PAUSED,
                positionMs = 90_000L, durationMs = 225_000L,
            ),
            lyrics = listOf(
                L31LyricLine(80_000L, "上一行歌词示例"),
                L31LyricLine(89_000L, "当前歌词高亮预览"),
                L31LyricLine(94_000L, "下一行歌词示例"),
            ),
            stateVersion = 1L,
        )

        override fun snapshotMusic() = state
        override fun musicStateVersion() = state.stateVersion
    }

    fun vehicle(
        base: StandardVehicleState, model: String, mode: String, scenario: Int, bodyWord: Int,
    ): StandardVehicleState {
        val cruise = scenario == 1
        val warning = scenario == 2
        val charging = scenario == 3
        val hybrid = base.powertrain == "PHEV"
        val lamps = (base.activeLamps + when (scenario) {
            1 -> listOf("hv_ready")
            2 -> listOf("tire_pressure", "adas_collision")
            3 -> listOf("charging_line", "charging_status")
            else -> emptyList()
        }).distinct().filterNot { it == "hdc" && model != "F510S" }
        val collision = if ("adas_collision" in lamps) 1 else 0
        val hdc = if (model == "F510S" && "hdc" in lamps) 1 else 0
        val yellowBrake = "brake_system" in lamps
        val assist = if (DriverAssistState.supports(model)) {
            // 按 DriverAssistState 的位域构造，确保车道、跟车和巡航文字来自同一组原字。
            val speed = if (cruise) {
                (1L shl 5) or (90L shl 8) or (3L shl 16) or (2L shl 19) or (17L shl 24)
            } else 0L
            val lanes = if (cruise) {
                (1L shl 2) or (1L shl 5) or (2L shl 8) or (1L shl 11) or
                    (3L shl 14) or (1L shl 16) or (1L shl 20)
            } else 0L
            DriverAssistState(speed or collision.toLong(), lanes, chargingPage = if (charging) 3 else 0)
        } else null
        var word1 = 0L
        var word2 = if (charging && hybrid) (2L shl 17) or (1L shl 20) else 0L
        for (key in lamps) {
            val lamp = lampBits[key] ?: continue
            when (lamp.word) {
                1 -> word1 = word1 or (1L shl lamp.bit)
                2 -> word2 = word2 or (1L shl lamp.bit)
            }
        }
        return base.copy(
            modelId = model, driveMode = mode, powertrainCode = if (hybrid) 1 else 0,
            fuelRangeKm = if (hybrid) base.fuelRangeKm else 0,
            fuelBars = when {
                !hybrid -> 0
                warning -> 12
                else -> base.fuelBars
            },
            carBodyWord = NavCarSignals.visibleWord(model, bodyWord),
            gear = if (charging) "P" else base.gear,
            speedKmh = if (charging) 0 else base.speedKmh,
            powerKw = if (charging) 0 else base.powerKw,
            powerPct = if (charging) 0 else base.powerPct,
            activeLamps = lamps, hdcState = hdc, brakeYellowActive = yellowBrake,
            lampWord1 = word1, lampWord2 = word2,
            driverAssist = assist, adasCollisionState = collision,
            faultPopupId = if (warning) 6 else 0, adasPopupId = if (warning) 2 else 0,
            tireKpa = if (warning) intArrayOf(182, 238, 242, 245) else base.tireKpa,
            tireAlert = if (warning) intArrayOf(1, 0, 0, 0) else base.tireAlert,
        )
    }
}
