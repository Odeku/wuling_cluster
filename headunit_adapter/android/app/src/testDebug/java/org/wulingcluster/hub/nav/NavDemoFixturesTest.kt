package org.wulingcluster.hub.nav

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.NavChannelSource
import org.wulingcluster.sdk.NavMode
import org.wulingcluster.sdk.StandardVehicleState

class NavDemoFixturesTest {
    @Test
    fun demoFixturesSmoke() {
        assertFalse(NavDemoFixtures.buildSnapshot(NavDemoScenario.OFF, 1_000L).isDemo)
        assertTrue(NavDemoFixtures.buildSnapshot(NavDemoScenario.CRUISE, 1_000L).isDemo)
        val city = NavDemoFixtures.buildSnapshot(NavDemoScenario.CITY_NAV, 1_000L)
        assertEquals(4, city.lanes?.items?.size)
        assertTrue(city.maneuverVector?.roads?.isNotEmpty() == true)
        val hw = NavDemoFixtures.buildSnapshot(NavDemoScenario.HIGHWAY_NAV, 1_000L)
        assertEquals("伶俐服务区", hw.guide?.sapaName)
        assertEquals(8_000, hw.camera?.intervalDistance)
    }

    @Test
    fun allDemoPresetsCarryDemoSourceAndParseShortNames() {
        val now = 10_000L
        for (preset in NavDemoPreset.entries) {
            val snap = NavDemoFixtures.buildSnapshot(preset, now)
            if (preset == NavDemoPreset.OFF) {
                assertFalse(snap.isDemo)
                continue
            }
            assertTrue("${preset.name} 必须标记 isDemo=true", snap.isDemo)
            snap.guide?.let { assertEquals("${preset.name}.guide", NavChannelSource.DEMO, it.source) }
            snap.lanes?.let { assertEquals("${preset.name}.lanes", NavChannelSource.DEMO, it.source) }
            snap.maneuverVector?.let { assertEquals("${preset.name}.maneuverVector", NavChannelSource.DEMO, it.source) }
            snap.trafficLight?.let { assertEquals("${preset.name}.trafficLight", NavChannelSource.DEMO, it.source) }
            snap.camera?.let { assertEquals("${preset.name}.camera", NavChannelSource.DEMO, it.source) }
            snap.safetyAlert?.let { assertEquals("${preset.name}.safetyAlert", NavChannelSource.DEMO, it.source) }
            snap.tmc?.let { assertEquals("${preset.name}.tmc", NavChannelSource.DEMO, it.source) }
            snap.routeOverview?.let { assertEquals("${preset.name}.routeOverview", NavChannelSource.DEMO, it.source) }
            snap.location?.let { assertEquals("${preset.name}.location", NavChannelSource.DEMO, it.source) }
        }

        // v4 新增及升级预设关键内容校验
        val city = NavDemoFixtures.buildSnapshot(NavDemoPreset.CITY_NAV, now)
        assertTrue((city.trafficLight?.items?.size ?: 0) >= 2)
        assertEquals(1, city.camera?.cameraType)

        val highway = NavDemoFixtures.buildSnapshot(NavDemoPreset.HIGHWAY_NAV, now)
        assertTrue(highway.camera!!.isIntervalSpeedCamera())
        assertEquals(0, highway.guide?.sapaType)

        val safetyCruise = NavDemoFixtures.buildSnapshot(NavDemoPreset.SAFETY_CRUISE, now)
        assertEquals(NavMode.CRUISE, safetyCruise.mode)
        assertTrue(safetyCruise.safetyAlert?.isValidAt(now) == true)
        assertEquals(11, safetyCruise.safetyAlert?.facilityType)

        val lane16 = NavDemoFixtures.buildSnapshot(NavDemoPreset.COMPLEX_LANES_16, now)
        assertEquals(16, lane16.lanes?.items?.size)
        val laneTypes = lane16.lanes!!.items.map { it.laneType }.toSet()
        assertTrue(laneTypes.containsAll(listOf(1, 2, 3, 4)))
        assertEquals(0, NavDemoFixtures.demoSpeedKmh(NavDemoPreset.COMPLEX_LANES_16))
        assertEquals(0, NavDemoFixtures.buildDemoVehicleState(NavDemoPreset.COMPLEX_LANES_16, StandardVehicleState()).speedKmh)

        val tollCharge = NavDemoFixtures.buildSnapshot(NavDemoPreset.TOLL_TUNNEL_CHARGE, now)
        assertEquals(16, tollCharge.guide?.turnIcon)
        assertNull(tollCharge.maneuverVector)
        assertTrue((tollCharge.guide?.nextNextTurnIcon ?: 0) > 0)
        assertTrue((tollCharge.guide?.nextSegRemainDis ?: 0) in 1..300)
        assertTrue(tollCharge.guide?.sapaName?.isNotBlank() == true)
        assertEquals(3, tollCharge.guide?.sapaType)

        val edge = NavDemoFixtures.buildSnapshot(NavDemoPreset.EDGE_STATES, now)
        assertTrue(edge.trafficLight!!.items.any { it.status == 3 })
        assertTrue(edge.trafficLight!!.items.any { it.status == 1 && it.dir != edge.trafficLight!!.dir })
        assertEquals(99, edge.guide?.sapaType)
        assertTrue((edge.guide?.nextSegRemainDis ?: 0) in 1..200)

        // parsePreset 短名映射校验
        assertEquals(NavDemoPreset.SAFETY_CRUISE, NavDemoFixtures.parsePreset("safety_cruise"))
        assertEquals(NavDemoPreset.SAFETY_CRUISE, NavDemoFixtures.parsePreset("SAFETY_CRUISE"))
        assertEquals(NavDemoPreset.COMPLEX_LANES_16, NavDemoFixtures.parsePreset("lane16"))
        assertEquals(NavDemoPreset.COMPLEX_LANES_16, NavDemoFixtures.parsePreset("complex_lanes_16"))
        assertEquals(NavDemoPreset.TOLL_TUNNEL_CHARGE, NavDemoFixtures.parsePreset("toll_charge"))
        assertEquals(NavDemoPreset.TOLL_TUNNEL_CHARGE, NavDemoFixtures.parsePreset("toll_tunnel_charge"))
        assertEquals(NavDemoPreset.EDGE_STATES, NavDemoFixtures.parsePreset("edge"))
        assertEquals(NavDemoPreset.EDGE_STATES, NavDemoFixtures.parsePreset("edge_states"))
    }
}
