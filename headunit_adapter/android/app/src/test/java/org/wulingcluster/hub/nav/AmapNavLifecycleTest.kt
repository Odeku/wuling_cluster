package org.wulingcluster.hub.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.NavChannelSource
import org.wulingcluster.sdk.NavConnectionState
import org.wulingcluster.sdk.NavMode

class AmapNavLifecycleTest {
    private fun packet(id: Int, data: String) = checkNotNull(
        AmapNavProtocolParser.parseAidlJson("""{"protocolId":$id,"messageType":"dispatch","statusCode":200,"data":$data}"""),
    )

    private fun auto(code: Int) = packet(30200, """{"autoStatus":$code,"statusDetails":-1,"resultCode":10000}""")
    private fun guide(end: String = "A") = packet(
        30407,
        """{"type":0,"icon":3,"newIcon":3,"nextRoadName":"R1","routeRemainDis":26064,"segRemainDis":0,"endPOIName":"$end"}""",
    )

    private val lane = packet(30424, """{"trafficLaneEnabled":true,"trafficLaneInfos":[{"trafficLaneNo":0,"trafficLaneIcon":0}]}""")
    private val vector = packet(30426, """{"iconId":3,"iconRoadInfoList":[{"roadUsage":1,"vectorPoints":[50,100,50,50,100,50]}]}""")
    private val overview = packet(30005, """{"protocolRouteInfos":[{"streetNames":["R1"],"distance":26064,"endPOIName":"A"}]}""")
    private val tmc = packet(30435, """{"tmcEnabled":true,"tmcInfoList":[{"status":1,"distance":1000,"percent":100}]}""")
    private val green = packet(80189, """{"dir":4,"trafficLightStatus":4,"redLightCountDownSeconds":25,"greenLightLastSecond":3}""")
    private val cruise = packet(30407, """{"type":2,"curRoadName":"C","limitedSpeed":60,"icon":3,"newIcon":3,"nextRoadName":"R1","routeRemainDis":800,"endPOIName":"A"}""")

    private fun activeRoute(): AmapNavStateReducer = AmapNavStateReducer().apply {
        applyEvent(guide(), 0L)
        applyEvent(packet(80057, """{"curRoadName":"OLD"}"""), 100L)
        applyEvent(lane, 200L)
        applyEvent(vector, 300L)
        applyEvent(overview, 400L)
        val before = applyEvent(tmc, 500L)
        assertEquals(NavMode.NAVIGATING, before.mode)
        assertEquals("OLD", before.guide?.curRoadName)
        assertNotNull(before.lanes)
        assertNotNull(before.maneuverVector)
        assertNotNull(before.tmc)
        assertEquals("A", before.routeOverview?.endPoiName)
    }

    private fun assertRouteCleared(s: ClusterNavSnapshot) {
        assertNull(s.lanes)
        assertNull(s.maneuverVector)
        assertNull(s.routeOverview)
        assertNull(s.tmc)
        assertFalse(s.isSimulation)
    }

    @Test
    fun capturedStatusOrderStopsOnceThenRequiresActualGuidanceToRestart() {
        // 实车 58 条状态关键字段的顺序；时间间隔和 30407 为测试输入，并非现场完整时间轴。
        val r = activeRoute()
        val epoch = r.currentSnapshot().routeEpoch
        val beforeExit = listOf(12, 12, 12, 12, 12, 12, 1044, 1035, 1113, 17, 1316, 1308, 1035)
        val afterExit = listOf(25, 104, 25, 25, 1046, 19, 12, 12, 13, 14, 1047, 26, 0, 107, 19,
            25, 1043, 104, 1043, 1301, 1048, 16, 1315, 1112, 1307, 20, 20, 15, 1306, 12,
            1043, 1044, 19, 1043, 25, 12, 20, 20, 20, 20, 20, 20, 20, 20, 20)
        assertEquals(58, beforeExit.size + afterExit.size)
        beforeExit.forEachIndexed { i, code ->
            val s = r.applyEvent(auto(code), 1_000L + i * 100L)
            assertEquals(NavMode.NAVIGATING, s.mode)
            assertEquals(epoch, s.routeEpoch)
        }
        assertEquals(4_400L, r.nextDeadlineElapsedMs())
        assertNull(r.onTick(4_399L))
        val stopped = checkNotNull(r.onTick(4_400L))
        assertEquals(NavMode.STANDBY, stopped.mode)
        assertEquals(epoch + 1L, stopped.routeEpoch)
        assertNull(stopped.guide)
        assertRouteCleared(stopped)
        afterExit.forEachIndexed { i, code ->
            val s = r.applyEvent(auto(code), 4_500L + i * 100L)
            assertEquals(NavMode.STANDBY, s.mode)
            assertEquals(stopped.routeEpoch, s.routeEpoch)
        }
        val resumed = r.applyEvent(guide("B"), 9_500L)
        assertEquals(NavMode.NAVIGATING, resumed.mode)
        assertEquals(epoch + 2L, resumed.routeEpoch)
        assertEquals("B", resumed.guide?.endPoiName)
        assertEquals("", resumed.guide?.curRoadName)
        assertEquals(3, resumed.guide?.newTurnIcon)
        assertRouteCleared(resumed)
    }

    @Test
    fun isolatedDuplicateDistantAndFailedStatusesNeverStopOrStartNavigation() {
        val r = activeRoute()
        listOf(12, 9, 11, 35, 25, 20, 1044, 1043, 16, 17, 17).forEachIndexed { i, code ->
            val status = auto(code)
            assertTrue(status is ParsedNavEvent.StateUpdate)
            assertEquals(code, (status as ParsedNavEvent.StateUpdate).rawState)
            r.applyEvent(status, 1_000L + i * 10L)
        }
        r.applyEvent(packet(30200, """{"autoStatus":1113,"resultCode":10001}"""), 1_200L)
        r.applyEvent(packet(30200, """{"autoStatus":1316.9}"""), 1_300L)
        r.applyEvent(AmapNavProtocolParser.parseAidlJson("""{"protocolId":30200,"statusCode":500,"data":{"autoStatus":1308}}""")!!, 1_400L)
        r.applyEvent(AmapNavProtocolParser.parseAidlJson("""{"protocolId":30200,"data":{"autoStatus":1113}}""", NavChannelSource.BROADCAST)!!, 1_500L)
        r.applyEvent(auto(1113), 6_200L)
        r.applyEvent(auto(1316), 6_300L)
        r.onTick(9_500L)
        assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
        assertNotNull(r.currentSnapshot().maneuverVector)
        val idle = AmapNavStateReducer()
        listOf(16, 1112, 1315, 1307, 8, 10, 34, 24).forEach { assertEquals(NavMode.STANDBY, idle.applyEvent(auto(it), 0L).mode) }
        val legacy = packet(30200, """{"EXTRA_STATE":9,"autoStatus":12}""")
        assertEquals(NavMode.STANDBY, r.applyEvent(legacy, 9_600L).mode)
        r.applyEvent(auto(16), 9_700L)
        assertEquals(NavMode.STANDBY, r.applyEvent(guide(), 10_000L).mode)
    }

    @Test
    fun freshGuideFromEitherChannelCancelsExitAndRenewsEvenWhenContentIsUnchanged() {
        val broadcast = AmapNavProtocolParser.parseBroadcast(MapNavExtraReader(mapOf(
            "KEY_TYPE" to 10001, "TYPE" to 0, "NEXT_ROAD_NAME" to "R1", "ICON" to 3,
            "NEW_ICON" to 3, "ROUTE_REMAIN_DIS" to 26064, "END_POI_NAME" to "A",
        )))!!
        for (next in listOf(guide(), broadcast)) {
            val r = activeRoute()
            val epoch = r.currentSnapshot().routeEpoch
            r.applyEvent(auto(17), 1_000L)
            r.applyEvent(auto(1308), 1_200L)
            r.applyEvent(next, 3_500L)
            for (t in 13_500L..73_500L step 10_000L) {
                r.onTick(t - 1L)
                assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
                val s = r.applyEvent(next, t)
                assertEquals(epoch, s.routeEpoch)
                assertNotNull(s.maneuverVector)
                assertNotNull(s.routeOverview)
            }
        }
    }

    @Test
    fun silenceExpiresAtGuideDeadlineEvenWithLocationRoadAndStatusTraffic() {
        val r = activeRoute()
        r.applyEvent(packet(80057, """{"curRoadName":"R0"}"""), 10_000L)
        r.applyEvent(packet(80063, """{"latitude":30.0,"longitude":110.0}"""), 10_500L)
        r.applyEvent(auto(12), 11_000L)
        r.applyEvent(green, 11_500L)
        r.onTick(11_999L)
        assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
        assertEquals(12_000L, r.nextDeadlineElapsedMs())
        val stopped = checkNotNull(r.onTick(12_000L))
        assertEquals(NavMode.STANDBY, stopped.mode)
        assertNull(stopped.guide)
        assertRouteCleared(stopped)
        val fresh = r.applyEvent(guide(), 12_001L)
        assertEquals(NavMode.NAVIGATING, fresh.mode)
        assertEquals("", fresh.guide?.curRoadName)
        assertEquals(2, fresh.trafficLight?.status)
        assertTrue(fresh.routeEpoch > stopped.routeEpoch)
        assertRouteCleared(fresh)
    }

    @Test
    fun overdueEventBeforeTickStartsNewSessionAndBareStartHasAnExpiry() {
        val r = activeRoute()
        val old = r.currentSnapshot()
        val fresh = r.applyEvent(guide(), 13_000L)
        assertTrue(fresh.routeEpoch > old.routeEpoch)
        assertEquals(NavMode.NAVIGATING, fresh.mode)
        assertRouteCleared(fresh)
        r.reset()
        r.applyEvent(packet(30200, """{"state":10}"""), 20_000L)
        assertEquals(32_000L, r.nextDeadlineElapsedMs())
        val idle = r.applyEvent(auto(12), 32_000L)
        assertTrue(r.lastEventChangedVisible)
        assertFalse(idle.isSimulation)
        assertEquals(NavMode.STANDBY, idle.mode)
        assertEquals(Long.MAX_VALUE, r.nextDeadlineElapsedMs())
    }

    @Test
    fun confirmedExitBlocksLateRouteButNotCruiseOrFreshTrafficLights() {
        val r = activeRoute()
        r.applyEvent(packet(30200, """{"state":24}"""), 600L)
        r.applyEvent(auto(17), 1_000L)
        r.applyEvent(packet(30200, """"{\"autoStatus\":\"1316\"}""""), 1_100L)
        r.applyEvent(green, 3_400L)
        val exited = r.applyEvent(auto(25), 3_600L)
        assertEquals(NavMode.CRUISE, exited.mode)
        assertEquals(2, exited.trafficLight?.status)
        assertNull(exited.guide)
        assertRouteCleared(exited)
        listOf(guide(), lane, vector, overview, tmc).forEachIndexed { i, event ->
            val late = r.applyEvent(event, 3_700L + i)
            assertEquals(NavMode.CRUISE, late.mode)
            assertNull(late.guide)
            assertRouteCleared(late)
        }
        val cruising = r.applyEvent(cruise, 4_000L)
        assertEquals(NavMode.CRUISE, cruising.mode)
        assertEquals("C", cruising.guide?.curRoadName)
        assertEquals(60, cruising.guide?.limitedSpeed)
        assertEquals("", cruising.guide?.nextRoadName)
        assertEquals(0, cruising.guide?.newTurnIcon)
        assertEquals(0, cruising.guide?.routeRemainDis)
        assertEquals("", cruising.guide?.endPoiName)
        val updated = r.applyEvent(green, 4_100L)
        assertEquals(4_100L, updated.trafficLight?.anchorElapsedMs)
        assertEquals(NavMode.CRUISE, r.applyEvent(guide(), 6_099L).mode)
        assertEquals(NavMode.NAVIGATING, r.applyEvent(guide(), 6_100L).mode)
    }

    @Test
    fun rapidRestartRequiresNewGuideAndSeparatesIdenticalTurns() {
        for (at in listOf(1_500L, 3_800L)) {
            val r = activeRoute()
            val old = r.currentSnapshot().routeEpoch
            r.applyEvent(auto(1113), 900L)
            r.applyEvent(auto(17), 1_000L)
            val awaiting = r.applyEvent(auto(16), at)
            assertEquals(NavMode.STANDBY, awaiting.mode)
            val next = r.applyEvent(guide("B"), at + 1L)
            assertEquals(NavMode.NAVIGATING, next.mode)
            assertTrue(next.routeEpoch > old)
            assertEquals("B", next.guide?.endPoiName)
            assertRouteCleared(next)
        }
    }

    @Test
    fun newDestinationBeforeExitConfirmationOrWithoutStopDoesNotInheritIdenticalTurn() {
        for (withHints in listOf(true, false)) {
            val r = activeRoute()
            val previous = r.currentSnapshot()
            // 部分引导不带终点，不可据此清路线，也不能忘掉上一条带终点的引导。
            val partial = r.applyEvent(guide(""), 600L)
            assertEquals(previous.routeEpoch, partial.routeEpoch)
            assertNotNull(partial.maneuverVector)
            if (withHints) {
                r.applyEvent(auto(17), 700L)
                r.applyEvent(auto(1113), 800L)
            }
            r.applyEvent(green, 850L)
            val switched = r.applyEvent(guide("B"), 900L)
            assertEquals(NavMode.NAVIGATING, switched.mode)
            assertTrue(switched.routeEpoch > previous.routeEpoch)
            assertEquals("B", switched.guide?.endPoiName)
            assertEquals("", switched.guide?.curRoadName)
            assertEquals(2, switched.trafficLight?.status)
            assertRouteCleared(switched)
            // 旧终点概况在新引导之后才到达，不能覆盖新会话。
            assertRouteCleared(r.applyEvent(overview, 950L))
            r.onTick(3_300L)
            assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
            assertEquals(switched.routeEpoch, r.currentSnapshot().routeEpoch)
            val matching = packet(30005, """{"protocolRouteInfos":[{"endPOIName":"B","distance":26064}]}""")
            assertEquals("B", r.applyEvent(matching, 3_400L).routeOverview?.endPoiName)
        }
    }

    @Test
    fun destinationFromOverviewAlsoSeparatesRoutesWhenFirstGuideOmitsIt() {
        val r = AmapNavStateReducer()
        val initial = r.applyEvent(guide(""), 0L)
        assertEquals("A", r.applyEvent(overview, 100L).routeOverview?.endPoiName)
        r.applyEvent(vector, 200L)
        assertEquals(initial.routeEpoch, r.applyEvent(guide(""), 300L).routeEpoch)
        val next = r.applyEvent(guide("B"), 400L)
        assertTrue(next.routeEpoch > initial.routeEpoch)
        assertEquals("B", next.guide?.endPoiName)
        assertRouteCleared(next)
    }

    @Test
    fun staleBroadcastCannotUndoFreshAidlCruiseOrSwitchBackToPreviousDestination() {
        val oldBroadcast = checkNotNull(AmapNavProtocolParser.parseBroadcast(MapNavExtraReader(mapOf(
            "KEY_TYPE" to 10001, "TYPE" to 0, "NEXT_ROAD_NAME" to "R1", "ICON" to 3,
            "NEW_ICON" to 3, "ROUTE_REMAIN_DIS" to 26064, "END_POI_NAME" to "A",
        ))))
        val r = activeRoute()
        val stopped = r.applyEvent(cruise, 1_000L)
        assertEquals(NavMode.CRUISE, r.applyEvent(oldBroadcast, 1_200L).mode)
        val fresh = r.applyEvent(guide("B"), 1_300L)
        assertTrue(fresh.routeEpoch > stopped.routeEpoch)
        assertEquals("B", fresh.guide?.endPoiName)
        r.applyEvent(oldBroadcast, 1_400L)
        r.onTick(2_801L)
        assertEquals("B", r.currentSnapshot().guide?.endPoiName)
        assertEquals(fresh.routeEpoch, r.currentSnapshot().routeEpoch)
        assertEquals(13_300L, r.nextDeadlineElapsedMs())
        // AIDL 优先窗过后，广播仍可单独接续真实的新导航。
        val fallback = r.applyEvent(oldBroadcast, 3_000L)
        assertEquals("A", fallback.guide?.endPoiName)
        assertTrue(fallback.routeEpoch > fresh.routeEpoch)
        assertRouteCleared(fallback)
    }

    @Test
    fun lateRouteDetailsAfterSilenceOrCruiseCannotRepopulateSlotsOrTimers() {
        for (toCruise in listOf(true, false)) {
            val r = activeRoute()
            val exit = if (toCruise) r.applyEvent(cruise, 11_900L) else checkNotNull(r.onTick(12_000L))
            assertEquals(if (toCruise) NavMode.CRUISE else NavMode.STANDBY, exit.mode)
            assertRouteCleared(exit)
            val fallback = packet(30005, """{"protocolRouteInfos":[{"distance":1000,"tmcSegments":{"tmc_info":[{"status":1,"distance":1000}]}}]}""")
            assertNotNull((fallback as ParsedNavEvent.RouteOverviewUpdate).initialTmc)
            listOf(tmc, fallback, lane, vector, overview).forEachIndexed { i, event ->
                val after = r.applyEvent(event, 12_001L + i)
                assertEquals(exit.mode, after.mode)
                assertEquals(exit.routeEpoch, after.routeEpoch)
                assertRouteCleared(after)
                assertEquals(exit.nextVisualDeadlineElapsedMs, r.nextDeadlineElapsedMs())
            }
            r.onTick(24_000L)
            assertEquals(Long.MAX_VALUE, r.nextDeadlineElapsedMs())
            if (toCruise) {
                val plainLanes = packet(30424, """{"trafficLaneInfos":[{"trafficLaneNo":0,"trafficLaneIcon":15}]}""")
                val fresh = r.applyEvent(plainLanes, 24_100L)
                assertEquals(false, fresh.lanes?.items?.single()?.advised)
            }
            val resumed = r.applyEvent(guide(), 24_200L)
            assertEquals(NavMode.NAVIGATING, resumed.mode)
            assertRouteCleared(resumed)
            assertNotNull(r.applyEvent(lane, 24_300L).lanes)
            assertNotNull(r.applyEvent(vector, 24_400L).maneuverVector)
            assertNotNull(r.applyEvent(fallback, 24_500L).tmc)
        }
    }

    @Test
    fun resetAndSourceChangesDoNotCarryUnconfirmedHintsAcrossConnections() {
        val r = activeRoute()
        r.applyEvent(auto(1113), 1_000L)
        r.updateConnectionState(NavConnectionState.READY, aidlBound = true, bumpSourceEpoch = true)
        r.applyEvent(auto(17), 1_200L)
        r.onTick(4_000L)
        assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
        r.applyEvent(auto(1316), 4_100L)
        r.applyEvent(auto(17), 4_200L)
        assertEquals(6_700L, r.nextDeadlineElapsedMs())
        r.updateConnectionState(NavConnectionState.READY, aidlBound = true, bumpSourceEpoch = true)
        r.onTick(6_700L)
        assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
        assertEquals(10_100L, r.nextDeadlineElapsedMs()) // 当前道路过期，早于引导期限。
        r.applyEvent(auto(17), 6_800L)
        r.applyEvent(auto(1308), 6_900L)
        assertEquals(9_400L, r.nextDeadlineElapsedMs())
        r.reset()
        assertEquals(Long.MAX_VALUE, r.nextDeadlineElapsedMs())
        r.applyEvent(guide(), 7_000L)
        r.onTick(9_400L)
        assertEquals(NavMode.NAVIGATING, r.currentSnapshot().mode)
        assertEquals(19_000L, r.nextDeadlineElapsedMs())
    }
}
