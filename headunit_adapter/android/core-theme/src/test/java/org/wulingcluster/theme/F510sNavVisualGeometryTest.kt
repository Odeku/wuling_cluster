package org.wulingcluster.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.NavGuideData
import org.wulingcluster.sdk.NavManeuverRoad
import org.wulingcluster.sdk.NavManeuverVectorData

class F510sNavVisualGeometryTest {
    private val geometry = F510sNavVisualGeometry
    private val neutral = NavVisualGuidance(null, null, -1, 0f)
    private val right = road(0.5f, 1f, 0.5f, 0.5f, 1f, 0.5f)
    private val left = road(0.5f, 1f, 0.5f, 0.5f, 0f, 0.5f)
    private val straight = road(0.5f, 1f, 0.5f, 0f)
    private val uTurnLeftRoad = road(0.6f, 1f, 0.6f, 0.35f, 0.3f, 0.35f, 0.3f, 0.8f)
    private val uTurnRightRoad = road(0.4f, 1f, 0.4f, 0.35f, 0.7f, 0.35f, 0.7f, 0.8f)

    private fun road(vararg points: Float) = NormalizedManeuverRoad(true, points.size / 2, points)

    private fun vector(vararg roads: NormalizedManeuverRoad) =
        NormalizedManeuverSet(42, 7L, roads.size, roads.toList())

    private fun resolve(id: Int, set: NormalizedManeuverSet? = null) =
        geometry.resolveVisualGuidance(NavGuideData(turnIcon = id), set)

    @Test
    fun knownIconsWithoutVectorPreserveDirectionAndSpecialGlyphs() {
        fun check(id: Int, glyph: NavTurnGlyph, turn: Float) {
            val resolved = resolve(id)
            assertEquals(NavVisualGuidance(glyph, null, -1, turn), resolved)
            assertTrue("id=$id should be trusted", resolved.trusted)
            assertEquals(glyph, geometry.knownGlyph(id))
        }
        check(2, NavTurnGlyph.LEFT, -1f)
        check(3, NavTurnGlyph.RIGHT, 1f)
        check(4, NavTurnGlyph.SLIGHT_LEFT, -0.6f)
        check(5, NavTurnGlyph.SLIGHT_RIGHT, 0.6f)
        check(6, NavTurnGlyph.SHARP_LEFT, -1f)
        check(7, NavTurnGlyph.SHARP_RIGHT, 1f)
        check(65, NavTurnGlyph.KEEP_LEFT, -0.6f)
        check(66, NavTurnGlyph.KEEP_RIGHT, 0.6f)
        check(9, NavTurnGlyph.STRAIGHT, 0f)
        check(20, NavTurnGlyph.STRAIGHT, 0f)
        check(8, NavTurnGlyph.U_TURN_LEFT, 0f)
        check(19, NavTurnGlyph.U_TURN_RIGHT, 0f)
        check(11, NavTurnGlyph.ROUNDABOUT, 0f)
        check(12, NavTurnGlyph.ROUNDABOUT, 0f)
        check(15, NavTurnGlyph.DESTINATION, 0f)
        val round = geometry.resolveVisualGuidance(NavGuideData(roundAboutNum = 2), null)
        assertEquals(NavVisualGuidance(NavTurnGlyph.ROUNDABOUT, null, -1, 0f), round)
        assertTrue(round.trusted)
        assertFalse(neutral.trusted)
        assertEquals(null, geometry.knownGlyph(999))
        assertEquals(null, geometry.knownGlyph(0))
    }

    @Test
    fun missingUnknownAndConflictingGuidesDoNotInventDirections() {
        for (guide in listOf(
            null, NavGuideData(), NavGuideData(turnIcon = 999), NavGuideData(exitNameInfo = "12B"),
            NavGuideData(newTurnIcon = 3, turnIcon = 2),
            NavGuideData(turnIcon = 3, roundAboutNum = 2),
            NavGuideData(turnIcon = 8, roundAboutNum = 2),
            NavGuideData(turnIcon = 19, roundAboutNum = 1),
            NavGuideData(newTurnIcon = 8, turnIcon = 19),
            NavGuideData(newTurnIcon = 19, turnIcon = 8),
        )) {
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, null))
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, vector(right)))
        }
    }

    @Test
    fun matchingMainRoadUsesOriginalVectorAndCorrectArrowIndex() {
        val branch = NormalizedManeuverRoad(false, 2, straight.coords)
        val city = vector(branch, right)
        assertEquals(NavVisualGuidance(NavTurnGlyph.RIGHT, city, 1, 1f), resolve(3, city))
        val ramp = vector(road(0.5f, 1f, 0.5f, 0.6f, 0.35f, 0.3f, 0.1f, 0.1f))
        val guide = NavGuideData(newTurnIcon = 4)
        assertEquals(
            NavVisualGuidance(NavTurnGlyph.SLIGHT_LEFT, ramp, 0, -0.6f),
            geometry.resolveVisualGuidance(guide, ramp),
        )
        val ahead = vector(straight)
        assertEquals(NavVisualGuidance(NavTurnGlyph.STRAIGHT, ahead, 0, 0f), resolve(9, ahead))
    }

    @Test
    fun uTurnGuidancePreservedWithoutOppositeConflictAndRoundaboutStaysIndependent() {
        val leftFallback = NavVisualGuidance(NavTurnGlyph.U_TURN_LEFT, null, -1, 0f)
        val rightFallback = NavVisualGuidance(NavTurnGlyph.U_TURN_RIGHT, null, -1, 0f)

        // 左掉头遇无冲突普通折线（直行、同侧左转、同侧 U 形、空或损坏矢量）保留合法掉头引导，忽略不适用矢量。
        for (set in listOf(
            null,
            vector(),
            vector(straight),
            vector(left),
            vector(uTurnLeftRoad),
            vector(NormalizedManeuverRoad(true, 3, floatArrayOf(0.5f, 1f))),
            vector(road(0.5f, 1f, Float.NaN, 0.5f)),
        )) {
            assertEquals(leftFallback, resolve(8, set))
            assertEquals(leftFallback, geometry.resolveVisualGuidance(NavGuideData(newTurnIcon = 8, turnIcon = 8), set))
        }
        // 左掉头遇明确右侧反向矢量（右转、右 U 形）必须判定冲突退回中性。
        assertEquals(neutral, resolve(8, vector(right)))
        assertEquals(neutral, resolve(8, vector(uTurnRightRoad)))

        // 右掉头严格左右镜像对称。
        for (set in listOf(null, vector(), vector(straight), vector(right), vector(uTurnRightRoad))) {
            assertEquals(rightFallback, resolve(19, set))
        }
        assertEquals(neutral, resolve(19, vector(left)))
        assertEquals(neutral, resolve(19, vector(uTurnLeftRoad)))

        // 环岛独立，严禁转为掉头。
        assertEquals(0, geometry.targetUTurnSideFor(NavTurnGlyph.ROUNDABOUT))
        assertEquals(0f, geometry.targetBendFor(NavTurnGlyph.ROUNDABOUT, 100), 0f)
        assertEquals(
            NavVisualGuidance(NavTurnGlyph.ROUNDABOUT, null, -1, 0f),
            geometry.resolveVisualGuidance(NavGuideData(turnIcon = 11, roundAboutNum = 3), null),
        )
        assertEquals(neutral, resolve(11, vector(right)))
    }

    @Test
    fun uTurnNewIconAcceptsSameSideLegacyTurnAndRejectsOppositeSide() {
        val leftUTurn = NavVisualGuidance(NavTurnGlyph.U_TURN_LEFT, null, -1, 0f)
        val rightUTurn = NavVisualGuidance(NavTurnGlyph.U_TURN_RIGHT, null, -1, 0f)

        // 左掉头新图标与左系旧图标（左转 2 / 左前 4 / 左后 6 / 靠左 65）同侧兼容，保留左掉头。
        for (oldLeft in listOf(2, 4, 6, 65)) {
            val guide = NavGuideData(newTurnIcon = 8, turnIcon = oldLeft)
            assertEquals(leftUTurn, geometry.resolveVisualGuidance(guide, null))
            assertEquals(leftUTurn, geometry.resolveVisualGuidance(guide, vector(straight)))
            assertEquals(leftUTurn, geometry.resolveVisualGuidance(guide, vector(left)))
        }
        // 左掉头新图标与右系旧图标（右转 3 / 右前 5 / 右后 7 / 右掉头 19 / 靠右 66）反向冲突，降级中性。
        for (oldRight in listOf(3, 5, 7, 19, 66)) {
            val guide = NavGuideData(newTurnIcon = 8, turnIcon = oldRight)
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, null))
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, vector(straight)))
        }

        // 右掉头严格镜像对称。
        for (oldRight in listOf(3, 5, 7, 66)) {
            val guide = NavGuideData(newTurnIcon = 19, turnIcon = oldRight)
            assertEquals(rightUTurn, geometry.resolveVisualGuidance(guide, null))
            assertEquals(rightUTurn, geometry.resolveVisualGuidance(guide, vector(straight)))
            assertEquals(rightUTurn, geometry.resolveVisualGuidance(guide, vector(right)))
        }
        for (oldLeft in listOf(2, 4, 6, 8, 65)) {
            val guide = NavGuideData(newTurnIcon = 19, turnIcon = oldLeft)
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, null))
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, vector(straight)))
        }
    }

    @Test
    fun oppositeMainRoadStillWinsButUndrawableVectorsKeepTheVerifiedIcon() {
        for (id in listOf(2, 6, 8, 9, 11, 15)) assertEquals(neutral, resolve(id, vector(right)))
        for (id in listOf(3, 7, 9, 11, 15, 19)) assertEquals(neutral, resolve(id, vector(left)))
        // 非法或同侧支路不能掩盖另一条明确反向的有效主路。
        val broken = NormalizedManeuverRoad(true, 3, floatArrayOf(0.5f, 1f))
        assertEquals(neutral, resolve(3, vector(broken, right, left)))
        assertEquals(neutral, resolve(2, vector(left, left, right)))
        assertEquals(neutral, resolve(3, vector(uTurnLeftRoad)))
        assertEquals(neutral, resolve(2, vector(uTurnRightRoad)))
        val fallback = NavVisualGuidance(NavTurnGlyph.RIGHT, null, -1, 1f)
        for (set in listOf(
            vector(), vector(straight), vector(right, right),
            vector(NormalizedManeuverRoad(false, 3, right.coords)),
            vector(NormalizedManeuverRoad(true, 3, floatArrayOf(0.5f, 1f))),
            vector(road(0.5f, 1f, 0.5f, 0.5f, Float.NaN, 0.5f)),
            vector(road(0.5f, 0f, 0.5f, 0.5f, 1f, 0.5f)),
            vector(road(0.2f, 1f, 0.7f, 1f, 1f, 0.5f)),
            vector(road(0.5f, 1f, 0.5f, 0.5f, 1f, 0.5f, 0.8f, 0.5f)),
            vector(road(0.5f, 1f, 0.5f, 0.5f, 0.8f, 0.5f, 0.8f, 1f)),
            vector(road(0.5f, 1f, 0.5f, 0.3f, 0.7f, 0.3f, 0.9f, 0.7f)),
        )) assertEquals(fallback, resolve(3, set))
    }

    @Test
    fun explicitStraightFallsBackWithoutPickingAnAmbiguousOrUnreadableRoad() {
        val fallback = NavVisualGuidance(NavTurnGlyph.STRAIGHT, null, -1, 0f)
        val branch = NormalizedManeuverRoad(false, 3, right.coords)
        val invalid = NormalizedManeuverRoad(true, 3, straight.coords)
        for (set in listOf(
            vector(), vector(branch), vector(straight, straight), vector(invalid),
            vector(straight, invalid), vector(NormalizedManeuverRoad(false, 3, straight.coords), straight),
            vector(road(0.5f, 1f, Float.NaN, 0.5f)), vector(road(0.5f, 1f, 1.1f, 0.5f)),
            vector(road(0.5f, 1f, 0.5f, 1f)), vector(road(0.5f, 1f, 0.5f, 0.96f)),
            vector(road(0.5f, 0.4f, 0.5f, 0.1f)),
        )) {
            assertEquals(fallback, resolve(9, set))
            assertEquals(fallback, resolve(20, set))
            assertEquals(fallback, geometry.resolveVisualGuidance(NavGuideData(newTurnIcon = 9), set))
            assertEquals(fallback, geometry.resolveVisualGuidance(NavGuideData(turnIcon = 9, newTurnIcon = 20), set))
        }
        val ahead = vector(branch, straight)
        assertEquals(NavVisualGuidance(NavTurnGlyph.STRAIGHT, ahead, 1, 0f), resolve(20, ahead))
    }

    @Test
    fun straightConflictsWinEvenAfterMultipleMainsOrMalformedRoads() {
        val invalid = NormalizedManeuverRoad(true, 3, straight.coords)
        for (conflict in listOf(
            right, left,
            road(0.5f, 1f, 0.5f, 0.5f, 1f, 0.5f, 1f, 0.5f),
            road(0.5f, 1f, 0.5f, 1f, 0.5f, 0.5f, 0f, 0.5f),
            road(0.5f, 0f, 0.5f, 1f),
            road(0.5f, 1f, 0.5f, 0.2f, 0.7f, 0.2f, 0.7f, 0.8f),
            road(0.5f, 1f, 0.5f, 0.3f, 0.5f, 1f),
        )) {
            for (set in listOf(
                vector(conflict), vector(conflict, straight), vector(straight, conflict),
                vector(straight, straight, conflict), vector(invalid, conflict),
                vector(road(0.5f, 1f, 0.5f, 1f), conflict),
            )) {
                assertEquals(neutral, resolve(9, set))
                assertEquals(neutral, resolve(20, set))
            }
        }
    }

    @Test
    fun straightFallbackRequiresUnambiguousIcons() {
        val ambiguous = vector(straight, straight)
        // 未知编号没有方向含义。同一帧的另一已知编号仍可使用，但所有已知冲突均中性。
        for (guide in listOf(
            NavGuideData(turnIcon = 9, newTurnIcon = 999), NavGuideData(turnIcon = 999, newTurnIcon = 20),
        )) {
            assertEquals(NavTurnGlyph.STRAIGHT, geometry.resolveVisualGuidance(guide, ambiguous).glyph)
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, vector(right)))
        }
        val legacy = NavGuideData(turnIcon = 3, newTurnIcon = 999)
        assertEquals(NavTurnGlyph.RIGHT, geometry.resolveVisualGuidance(legacy, null).glyph)
        assertEquals(neutral, geometry.resolveVisualGuidance(legacy, vector(left)))
        for (guide in listOf(
            null, NavGuideData(), NavGuideData(turnIcon = 999),
            NavGuideData(turnIcon = 3, newTurnIcon = 9), NavGuideData(turnIcon = 20, newTurnIcon = 8),
            NavGuideData(turnIcon = 9, roundAboutNum = 1),
        )) {
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, null))
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, ambiguous))
            assertEquals(neutral, geometry.resolveVisualGuidance(guide, vector(straight)))
        }
    }

    @Test
    fun targetBendAlwaysZeroWhileUTurnSideFollowsGuidanceContract() {
        val progresses = listOf(-20, 0, 50, 100, 160)
        for (progress in progresses) {
            assertEquals(0f, geometry.targetBendFor(null, progress), 0f)
            for (glyph in NavTurnGlyph.values()) {
                assertEquals("glyph=$glyph progress=$progress", 0f, geometry.targetBendFor(glyph, progress), 0f)
            }
        }

        assertEquals(-1, geometry.targetUTurnSideFor(NavTurnGlyph.U_TURN_LEFT))
        assertEquals(1, geometry.targetUTurnSideFor(NavTurnGlyph.U_TURN_RIGHT))
        for (other in NavTurnGlyph.values()) {
            if (other != NavTurnGlyph.U_TURN_LEFT && other != NavTurnGlyph.U_TURN_RIGHT) {
                assertEquals(0, geometry.targetUTurnSideFor(other))
            }
        }
        assertEquals(0, geometry.targetUTurnSideFor(null))
    }

    @Test
    fun maneuverCacheGuardsAgainstHashCollisionsViaTopologyEndpoints() {
        val base = NavManeuverVectorData(
            iconId = 3,
            aroundNum = 0,
            contentHash = 0x123456,
            routeEpoch = 9L,
            roads = listOf(
                NavManeuverRoad(0, 1, intArrayOf(100, 240, 100, 120, 220, 120)),
            ),
        )
        val identical = NavManeuverVectorData(
            iconId = 3,
            aroundNum = 0,
            contentHash = 0x123456,
            routeEpoch = 9L,
            roads = listOf(
                NavManeuverRoad(0, 1, intArrayOf(100, 240, 100, 120, 220, 120)),
            ),
        )
        val sameHashDifferentEnd = NavManeuverVectorData(
            iconId = 3,
            aroundNum = 0,
            contentHash = 0x123456,
            routeEpoch = 9L,
            roads = listOf(
                NavManeuverRoad(0, 1, intArrayOf(100, 240, 100, 120, 20, 120)),
            ),
        )
        val sameHashDifferentStart = NavManeuverVectorData(
            iconId = 3,
            aroundNum = 0,
            contentHash = 0x123456,
            routeEpoch = 9L,
            roads = listOf(
                NavManeuverRoad(0, 1, intArrayOf(140, 240, 100, 120, 220, 120)),
            ),
        )
        val sameHashDifferentMid = NavManeuverVectorData(
            iconId = 3,
            aroundNum = 0,
            contentHash = 0x123456,
            routeEpoch = 9L,
            roads = listOf(
                NavManeuverRoad(0, 1, intArrayOf(100, 240, 160, 180, 220, 120)),
            ),
        )
        val zeroHash = base.copy(contentHash = 0)

        assertTrue(geometry.isSameManeuverCache(base, base))
        assertTrue(geometry.isSameManeuverCache(base, identical))
        assertFalse(geometry.isSameManeuverCache(base, null))
        assertFalse(geometry.isSameManeuverCache(null, base))
        assertFalse(geometry.isSameManeuverCache(zeroHash, zeroHash.copy()))
        assertFalse(geometry.isSameManeuverCache(base, sameHashDifferentEnd))
        assertFalse(geometry.isSameManeuverCache(base, sameHashDifferentStart))
        assertFalse(geometry.isSameManeuverCache(base, sameHashDifferentMid))
        assertFalse(geometry.isSameManeuverCache(base, base.copy(routeEpoch = 10L)))
        assertFalse(geometry.isSameManeuverCache(base, base.copy(iconId = 2)))
    }

    @Test
    fun adaptiveFarWidthIsMonotonicBoundedAndMatchesM5Table() {
        assertEquals(392f, NavRoadGeometry.DEFAULT_LEFT, 0f)
        assertEquals(256f, NavRoadGeometry.DEFAULT_TOP, 0f)
        assertEquals(888f, NavRoadGeometry.DEFAULT_RIGHT, 0f)
        assertEquals(376f, NavRoadGeometry.DEFAULT_BOTTOM, 0f)
        assertEquals(496f, NavRoadGeometry.DEFAULT_VIEWPORT_WIDTH, 0f)
        assertEquals(480f, NavRoadGeometry.NEAR_W, 0f)
        assertEquals(0f, NavRoadGeometry.BEND_SHIFT_RATIO, 0f)

        val expected = mapOf(
            1 to 312f, 2 to 312f, 3 to 312f, 4 to 312f,
            5 to 322f, 6 to 332f, 7 to 342f, 8 to 352f,
            9 to 364f, 10 to 376f, 11 to 388f, 12 to 400f,
            13 to 412f, 14 to 424f, 15 to 436f, 16 to 448f,
        )
        val road = NavRoadGeometry()
        var prev = 0f
        for (n in 1..16) {
            val w = NavRoadGeometry.adaptiveFarWidth(n)
            assertEquals("n=$n", expected.getValue(n), w, 0f)
            assertEquals("instance n=$n", w, road.adaptiveFarWidth(n), 0f)
            assertTrue("monotonicity failed at n=$n: $w < $prev", w >= prev)
            assertTrue("farW must stay below NEAR_W at n=$n: $w", w < NavRoadGeometry.NEAR_W)
            prev = w
        }
        // 越界车道数安全钳位至 1..16。
        assertEquals(312f, NavRoadGeometry.adaptiveFarWidth(0), 0f)
        assertEquals(312f, NavRoadGeometry.adaptiveFarWidth(-5), 0f)
        assertEquals(448f, NavRoadGeometry.adaptiveFarWidth(20), 0f)
        assertEquals(448f, NavRoadGeometry.adaptiveFarWidth(Int.MAX_VALUE), 0f)
    }

    @Test
    fun reversiblePerspectiveProjectionIsExactAndMonotonicAcrossAllLaneCounts() {
        val road = NavRoadGeometry()
        for (lanes in 1..16) {
            road.sample(
                left = 392f,
                top = 256f,
                right = 888f,
                bottom = 376f,
                noseY = NavCarPose.NOSE_Y,
                bend = 0.5f,
                laneCount = lanes,
            )
            assertEquals(NavRoadGeometry.SAMPLES, road.y.size)
            assertEquals(392f, road.left, 0f)
            assertEquals(256f, road.top, 0f)
            assertEquals(888f, road.right, 0f)
            assertEquals(376f, road.bottom, 0f)
            assertEquals(640f, road.cx, 0f)
            assertEquals(NavCarPose.NOSE_Y, road.noseY, 0f)
            assertEquals(0f, road.bend, 0f)
            assertEquals(lanes, road.laneCount)
            assertEquals(NavRoadGeometry.NEAR_W, road.nearW, 0f)
            assertEquals(NavRoadGeometry.adaptiveFarWidth(lanes), road.farW, 0f)

            val k = (road.nearW / road.farW) - 1f
            // 正逆投影往返精度与等腰梯形线性截面一致性。
            for (i in 0..20) {
                val s = i / 20f
                val sy = road.projectY(s)
                assertEquals("lanes=$lanes s=$s centerAtY", 640f, road.centerAtY(sy), 0f)
                assertEquals("lanes=$lanes s=$s depthAt(projectY)", s, road.depthAt(sy), 1e-4f)
                assertEquals("lanes=$lanes s=$s projectY(depthAt)", sy, road.projectY(road.depthAt(sy)), 1e-3f)
                val expectedHalf = (road.nearW * 0.5f) / (1f + k * s)
                assertEquals("lanes=$lanes s=$s halfAtDepth", expectedHalf, road.halfAtDepth(s), 1e-3f)
                assertEquals("lanes=$lanes s=$s halfAtY", expectedHalf, road.halfAtY(sy), 1e-3f)
                assertEquals(640f - expectedHalf, road.projectX(-1f, s), 1e-3f)
                assertEquals(640f + expectedHalf, road.projectX(1f, s), 1e-3f)
                assertEquals(road.projectX(-0.5f, s), road.projectXAtY(-0.5f, sy), 1e-3f)
                assertEquals(road.projectX(0.5f, s), road.projectXAtY(0.5f, sy), 1e-3f)
            }
            assertEquals(376f, road.projectY(0f), 1e-4f)
            assertEquals(256f, road.projectY(1f), 1e-4f)
            assertEquals(0f, road.depthAt(376f), 1e-4f)
            assertEquals(1f, road.depthAt(256f), 1e-4f)
            // 越界纵坐标与非有限输入安全兜底。
            assertEquals(1f, road.depthAt(100f), 1e-4f)
            assertEquals(0f, road.depthAt(450f), 1e-4f)
            assertEquals(0f, road.depthAt(Float.NaN), 0f)
            assertEquals(NavRoadGeometry.NEAR_W * 0.5f, road.halfAtDepth(Float.NaN), 0f)
            assertEquals(NavRoadGeometry.NEAR_W * 0.5f, road.halfAtY(Float.NaN), 0f)
            assertEquals(376f, road.projectY(Float.NaN), 0f)
            assertEquals(640f, road.projectX(Float.NaN, Float.NaN), 0f)
            assertEquals(640f, road.projectXAtY(Float.NaN, Float.NaN), 0f)
            assertEquals(0f, road.laneWidthAtY(296f, 0), 0f)
        }

        // M5 校准远宽在箭头中心 y=296 (t=1/3) 处的典型单道宽。
        road.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, 0f, laneCount = 4)
        assertEquals(92f, road.laneWidthAtY(296f, 4), 1e-4f)
        road.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, 0f, laneCount = 8)
        assertEquals((352f + (480f - 352f) / 3f) / 8f, road.laneWidthAtY(296f, 8), 1e-4f)
        road.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, 0f, laneCount = 12)
        assertEquals((400f + (480f - 400f) / 3f) / 12f, road.laneWidthAtY(296f, 12), 1e-4f)
        road.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, 0f, laneCount = 16)
        assertEquals((448f + (480f - 448f) / 3f) / 16f, road.laneWidthAtY(296f, 16), 1e-4f)
    }

    @Test
    fun roadRemainsStraightIsoscelesTrapezoidRegardlessOfBendOrLegacyRect() {
        val road = NavRoadGeometry()
        assertEquals(61, NavRoadGeometry.SAMPLES)
        val rects = listOf(
            floatArrayOf(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y),
            floatArrayOf(392f, 214f, 888f, 376f, NavCarPose.NOSE_Y),
            floatArrayOf(616f, 256f, 664f, 376f, NavCarPose.NOSE_Y),
            floatArrayOf(392f, 256f, 888f, 376f, 256f),
            floatArrayOf(392f, 256f, 888f, 256f, NavCarPose.NOSE_Y),
        )
        for (rect in rects) {
            for (lanes in listOf(1, 4, 8, 12, 16)) {
                for (bend in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
                    road.sample(rect[0], rect[1], rect[2], rect[3], rect[4], bend, lanes)
                    assertEquals(392f, road.left, 0f)
                    assertEquals(256f, road.top, 0f)
                    assertEquals(888f, road.right, 0f)
                    assertEquals(376f, road.bottom, 0f)
                    assertEquals(640f, road.cx, 0f)
                    assertEquals(0f, road.bend, 0f)
                    assertEquals(256f, road.y.first(), 0f)
                    assertEquals(376f, road.y.last(), 0f)
                    assertTrue(road.center.all { it == 640f })
                    for (i in 1 until road.y.size) {
                        assertTrue("y must increase at i=$i", road.y[i] > road.y[i - 1])
                        assertTrue("half must increase at i=$i", road.half[i] > road.half[i - 1])
                        assertTrue(
                            "left edge must strictly diverge at i=$i",
                            road.center[i] - road.half[i] < road.center[i - 1] - road.half[i - 1],
                        )
                        assertTrue(
                            "right edge must strictly diverge at i=$i",
                            road.center[i] + road.half[i] > road.center[i - 1] + road.half[i - 1],
                        )
                    }
                }
            }
        }
    }

    @Test
    fun outerEnvelopeNeverOverflowsAndSymmetricMirrorHoldsAcrossAllLaneCounts() {
        val leftRoad = NavRoadGeometry()
        val rightRoad = NavRoadGeometry()
        for (lanes in 1..16) {
            for (bend in listOf(-1f, -0.82f, 0f, 0.82f, 1f)) {
                leftRoad.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, bend, laneCount = lanes)
                assertEquals(0f, leftRoad.bend, 0f)
                assertEquals(640f, leftRoad.centerAtY(NavCarPose.NOSE_Y), 0f)
                assertEquals(640f, leftRoad.centerAtY(NavCarPose.GROUND_Y), 0f)
                assertEquals(640f, leftRoad.centerAtY(376f), 0f)

                // 全高度密集扫描：中心恒为 640f，外扩路肩严格收纳在 [394, 886] 内。
                for (step in 0..240) {
                    val sy = 256f + step * 0.5f
                    val center = leftRoad.centerAtY(sy)
                    val outerHalf = leftRoad.outerHalfAtY(sy)
                    assertEquals("center must stay 640f at y=$sy", 640f, center, 0f)
                    assertTrue("outerHalf overflow at lanes=$lanes y=$sy", outerHalf <= 246f)
                    assertTrue("left edge overflow at y=$sy", center - outerHalf >= 394f - 1e-4f)
                    assertTrue("right edge overflow at y=$sy", center + outerHalf <= 886f + 1e-4f)
                }

                for (i in leftRoad.y.indices) {
                    assertTrue(leftRoad.center[i] - leftRoad.half[i] >= 392f)
                    assertTrue(leftRoad.center[i] + leftRoad.half[i] <= 888f)
                }
            }

            // 正负弯度输入产出完全一致的直行左右对称等腰梯形。
            leftRoad.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, -0.82f, laneCount = lanes)
            rightRoad.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, 0.82f, laneCount = lanes)
            assertEquals(0f, leftRoad.bend, 0f)
            assertEquals(0f, rightRoad.bend, 0f)
            for (i in 0 until NavRoadGeometry.SAMPLES) {
                assertEquals(leftRoad.y[i], rightRoad.y[i], 0f)
                assertEquals(leftRoad.half[i], rightRoad.half[i], 0f)
                assertEquals(640f, leftRoad.center[i], 0f)
                assertEquals(640f, rightRoad.center[i], 0f)
            }
            for (s in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                for (u in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
                    val lx = leftRoad.projectX(-u, s) - 640f
                    val rx = rightRoad.projectX(u, s) - 640f
                    assertEquals("lanes=$lanes s=$s u=$u", -lx, rx, 1e-4f)
                }
            }
        }
    }

    @Test
    fun carPoseConstantsAreUnifiedFixedAcrossAllStatesAndFitInsideRoad() {
        with(NavCarPose) {
            assertEquals(640f, CX, 0f)
            assertEquals(367f, GROUND_Y, 0f)
            assertEquals(50f, WIDTH, 0f)
            assertEquals(56f, HEIGHT, 0f)
            assertEquals(311f, NOSE_Y, 0f)
            assertEquals(NOSE_Y, GROUND_Y - HEIGHT, 0f)
            assertTrue(WIDTH / HEIGHT in 0.85f..0.95f)
            assertEquals(12f / 84f, SHADOW_DEPTH, 0.0001f)
            // 原厂 PNG 125×96 目标矩形 [598.33, 311, 681.67, 375) 完整落于道路 [392, 256, 888, 376) 内。
            val pngHalfW = (62.5f / 84f) * HEIGHT
            assertEquals(598.33f, CX - pngHalfW, 0.02f)
            assertEquals(681.67f, CX + pngHalfW, 0.02f)
            assertEquals(375f, GROUND_Y + HEIGHT * SHADOW_DEPTH, 0.001f)
            assertTrue(GROUND_Y + HEIGHT * SHADOW_DEPTH <= NavRoadGeometry.DEFAULT_BOTTOM)
        }
    }

    @Test
    fun oemCarResourceExistsWithValidPngHeaderAndDimensions() {
        val bytes = F510sNavVectorAssets::class.java
            .getResourceAsStream(F510sNavVectorAssets.OEM_CAR_RESOURCE)
            ?.use { it.readBytes() }
        assertTrue("missing OEM ego car PNG resource", bytes != null && bytes.size >= 24)
        val data = bytes!!
        assertEquals(0x89.toByte(), data[0])
        assertEquals('P'.code.toByte(), data[1])
        assertEquals('N'.code.toByte(), data[2])
        assertEquals('G'.code.toByte(), data[3])
        assertEquals(0x0D.toByte(), data[4])
        assertEquals(0x0A.toByte(), data[5])
        assertEquals(0x1A.toByte(), data[6])
        assertEquals(0x0A.toByte(), data[7])
        val width = ((data[16].toInt() and 0xFF) shl 24) or
            ((data[17].toInt() and 0xFF) shl 16) or
            ((data[18].toInt() and 0xFF) shl 8) or
            (data[19].toInt() and 0xFF)
        val height = ((data[20].toInt() and 0xFF) shl 24) or
            ((data[21].toInt() and 0xFF) shl 16) or
            ((data[22].toInt() and 0xFF) shl 8) or
            (data[23].toInt() and 0xFF)
        assertEquals(125, width)
        assertEquals(96, height)
    }

    @Test
    fun fixedCarAnchorFitsInsideRoadPavementAcrossFullBendAndLaneRange() {
        val road = NavRoadGeometry()
        val pngHalfW = (62.5f / 84f) * NavCarPose.HEIGHT
        for (lanes in listOf(1, 4, 8, 12, 16)) {
            for (bend in listOf(-1f, 0f, 1f)) {
                road.sample(
                    left = NavRoadGeometry.DEFAULT_LEFT,
                    top = NavRoadGeometry.DEFAULT_TOP,
                    right = NavRoadGeometry.DEFAULT_RIGHT,
                    bottom = NavRoadGeometry.DEFAULT_BOTTOM,
                    noseY = NavCarPose.NOSE_Y,
                    bend = bend,
                    laneCount = lanes,
                )
                assertEquals(0f, road.bend, 0f)
                assertEquals(NavCarPose.CX, road.centerAtY(NavRoadGeometry.DEFAULT_TOP), 0f)
                assertEquals(NavCarPose.CX, road.centerAtY(NavCarPose.GROUND_Y), 0f)
                assertEquals(NavCarPose.CX, road.centerAtY(NavCarPose.NOSE_Y), 0f)
                assertTrue(pngHalfW < road.halfAtY(NavCarPose.GROUND_Y))
                assertTrue(NavCarPose.WIDTH * 0.5f < road.halfAtY(NavCarPose.NOSE_Y))
            }
        }
    }

    @Test
    fun highwayRampUsesSameDecisionForHeadArrowWhileKeepingStraightRoad() {
        val ramp = NavManeuverVectorData(
            iconId = 5,
            routeEpoch = 3L,
            roads = listOf(
                NavManeuverRoad(0, 0, intArrayOf(102, 236, 102, 168, 102, 100, 102, 28)),
                NavManeuverRoad(0, 1, intArrayOf(102, 236, 102, 166, 114, 136, 138, 106, 174, 78, 218, 44)),
            ),
        )
        val topology = requireNotNull(F510sAmapNavVectorLogic.normalizeManeuverVector(ramp))
        val guide = NavGuideData(turnIcon = 5, newTurnIcon = 5, exitNameInfo = "B出口")
        val resolved = geometry.resolveVisualGuidance(guide, topology)
        assertEquals(NavTurnGlyph.SLIGHT_RIGHT, resolved.glyph)
        assertEquals(1, resolved.arrowRoad)
        assertTrue(resolved.vector === topology)
        assertTrue(resolved.trusted)
        // M5：转向引导仅作用于顶部指令与矢量，路面投影恒直零弯曲。
        val targetBend = geometry.targetBendFor(resolved.glyph, 74)
        assertEquals(0f, targetBend, 0f)
        val road = NavRoadGeometry()
        road.sample(392f, 256f, 888f, 376f, NavCarPose.NOSE_Y, 0.82f, laneCount = 4)
        assertEquals(0f, road.bend, 0f)
        assertTrue(road.center.all { it == 640f })
        assertEquals(640f, road.centerAtY(NavCarPose.NOSE_Y), 0f)

        val conflict = guide.copy(turnIcon = 6, newTurnIcon = 6)
        assertEquals(neutral, geometry.resolveVisualGuidance(conflict, topology))
    }

    @Test
    fun routeNodesExcludeEndpointsAndBlanksBeforeLimitingDistinctStreets() {
        val names = listOf("当前路", " ", " 金湖路", "终点 ", "双拥路", "金湖路 ", "青山路")
        assertEquals(listOf("金湖路", "双拥路", "青山路"), geometry.routeNodes(names, " 当前路", "终点", 4))
        assertEquals(listOf("金湖路", "双拥路"), geometry.routeNodes(names, "当前路", "终点", 2))
        assertTrue(geometry.routeNodes(names, "", "", 0).isEmpty())
        assertTrue(geometry.routeNodes(names, "", "", -1).isEmpty())
    }
}
