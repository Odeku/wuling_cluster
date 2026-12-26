package org.wulingcluster.theme

import android.graphics.Path
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.NavLaneData
import org.wulingcluster.sdk.NavLaneItem

class F510sNavLaneGeometryTest {

    private fun laneData(
        count: Int,
        advisedIndices: Set<Int> = emptySet(),
        iconProvider: (Int) -> Int = { 0 },
        typeProvider: (Int) -> Int = { 0 },
        laneNoProvider: (Int) -> Int = { it + 1 },
        enabled: Boolean = true,
        expiresAtElapsedMs: Long = 0L,
    ): NavLaneData = NavLaneData(
        enabled = enabled,
        items = List(count) { idx ->
            NavLaneItem(
                laneNo = laneNoProvider(idx),
                icon = iconProvider(idx),
                advised = idx in advisedIndices,
                laneType = typeProvider(idx),
            )
        },
        expiresAtElapsedMs = expiresAtElapsedMs,
    )

    private fun sampleM5Road(laneCount: Int = 8, bend: Float = 0f): NavRoadGeometry = NavRoadGeometry().apply {
        sample(
            left = NavRoadGeometry.DEFAULT_LEFT,
            top = NavRoadGeometry.DEFAULT_TOP,
            right = NavRoadGeometry.DEFAULT_RIGHT,
            bottom = NavRoadGeometry.DEFAULT_BOTTOM,
            noseY = NavCarPose.NOSE_Y,
            bend = bend,
            laneCount = laneCount,
        )
    }

    /** 绕过 android.jar Path 构造器桩，仅用于验证返回 false 时完全不触碰 outPath。 */
    private fun allocateStubPath(): Path {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, Path::class.java) as Path
    }

    private fun branchCount(mask: LaneArrowMask): Int =
        (if (mask.straight) 1 else 0) +
            (if (mask.left) 1 else 0) +
            (if (mask.right) 1 else 0) +
            (if (mask.uTurnLeft) 1 else 0) +
            (if (mask.uTurnRight) 1 else 0)

    @Test
    fun noDataDisabledAndExpiredFallbackToThreeIllustrativeLanes() {
        val layout = NavLaneLayout()

        layout.update(null, nowElapsedMs = 5_000L)
        assertFalse(layout.hasProtocolData)
        assertEquals(0, layout.totalCount)
        assertEquals(0, layout.roadStart)
        assertEquals(3, layout.roadCount)

        layout.update(laneData(4, enabled = false), nowElapsedMs = 5_000L)
        assertFalse(layout.hasProtocolData)
        assertEquals(0, layout.totalCount)
        assertEquals(3, layout.roadCount)

        layout.update(laneData(0, enabled = true), nowElapsedMs = 5_000L)
        assertFalse(layout.hasProtocolData)
        assertEquals(0, layout.totalCount)
        assertEquals(3, layout.roadCount)

        // 统一过期边界：now == expires - 1 有效，now >= expires 立即失效回退。
        val timed = laneData(8, advisedIndices = setOf(4, 5, 6), expiresAtElapsedMs = 10_000L)
        layout.update(timed, nowElapsedMs = 9_999L)
        assertTrue(layout.hasProtocolData)
        assertEquals(8, layout.totalCount)
        assertEquals(0, layout.roadStart)
        assertEquals(8, layout.roadCount)

        layout.update(timed, nowElapsedMs = 10_000L)
        assertFalse(layout.hasProtocolData)
        assertEquals(0, layout.totalCount)
        assertEquals(0, layout.roadStart)
        assertEquals(3, layout.roadCount)

        layout.update(timed, nowElapsedMs = 10_001L)
        assertFalse(layout.hasProtocolData)
        assertEquals(3, layout.roadCount)

        // 未传有效时间戳（默认 Long.MIN_VALUE）时不误判为过期。
        layout.update(timed)
        assertTrue(layout.hasProtocolData)
        assertEquals(8, layout.totalCount)
        assertEquals(8, layout.roadCount)
    }

    @Test
    fun supportsFull1To16LanesWithoutTruncationAndPreservesArrayOrder() {
        val layout = NavLaneLayout()

        // laneNo 故意倒序，验证严格保持原始数组顺序不翻转。
        val reversedLaneNo = laneData(
            count = 4,
            advisedIndices = setOf(0, 3),
            iconProvider = { idx -> listOf(1, 0, 3, 5)[idx] },
            typeProvider = { idx -> idx + 1 },
            laneNoProvider = { idx -> 4 - idx },
        )
        layout.update(reversedLaneNo)
        assertTrue(layout.hasProtocolData)
        assertEquals(4, layout.totalCount)
        assertEquals(0, layout.roadStart)
        assertEquals(4, layout.roadCount)
        assertEquals(1, layout.icons[0])
        assertEquals(0, layout.icons[1])
        assertEquals(3, layout.icons[2])
        assertEquals(5, layout.icons[3])
        assertEquals(1, layout.types[0])
        assertEquals(4, layout.types[3])
        assertTrue(layout.advised[0])
        assertFalse(layout.advised[1])
        assertTrue(layout.advised[3])

        // 1..16 全量车道直接落地路面，零 5 道窗口与 10 道岛截断。
        for (n in 1..16) {
            layout.reset()
            layout.update(
                laneData(
                    count = n,
                    advisedIndices = setOf(0, n - 1),
                    iconProvider = { idx -> idx % 24 },
                    typeProvider = { idx -> if (idx == n - 1) 1 else 0 },
                ),
            )
            assertTrue("n=$n", layout.hasProtocolData)
            assertEquals("n=$n totalCount", n, layout.totalCount)
            assertEquals("n=$n roadStart", 0, layout.roadStart)
            assertEquals("n=$n roadCount", n, layout.roadCount)
            for (i in 0 until n) {
                assertEquals("n=$n icon[$i]", i % 24, layout.icons[i])
                assertEquals("n=$n advised[$i]", i == 0 || i == n - 1, layout.advised[i])
            }
            for (i in n until NavLaneLayout.MAX_SLOTS) {
                assertEquals("n=$n cleared icon[$i]", 0, layout.icons[i])
                assertFalse("n=$n cleared advised[$i]", layout.advised[i])
            }
        }

        // 超出协议上限 16（如 20 条）截断至 16 条。
        layout.update(laneData(20, advisedIndices = setOf(15, 19)))
        assertTrue(layout.hasProtocolData)
        assertEquals(16, layout.totalCount)
        assertEquals(0, layout.roadStart)
        assertEquals(16, layout.roadCount)
        assertTrue(layout.advised[15])
    }

    private val details = listOf(
        LaneArrowDetail.FULL, LaneArrowDetail.MEDIUM, LaneArrowDetail.COMPACT, LaneArrowDetail.MICRO,
    )

    private val validLaneIcons = (0..14).toList() + (16..20).toList()

    @Test
    fun allKnownLaneIconsProduceZeroArcHardCornerMastersMatchingMaskAndMirrorSymmetry() {
        val geom = NavLaneGeometry()
        val pts = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val sizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val tips = IntArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES)

        assertEquals(0f, NavLaneGeometry.NORMAL_STROKE, 0f)
        assertEquals(1.45f, NavLaneGeometry.ADVISED_STROKE, 0f)
        assertEquals(1.45f, NavLaneGeometry.outlineWidth(LaneArrowDetail.FULL), 0f)
        assertEquals(1.45f, NavLaneGeometry.outlineWidth(LaneArrowDetail.MEDIUM), 0f)
        assertEquals(1.8f, NavLaneGeometry.outlineWidth(LaneArrowDetail.COMPACT), 0f)
        assertEquals(1.8f, NavLaneGeometry.outlineWidth(LaneArrowDetail.MICRO), 0f)
        assertEquals(0f, NavLaneGeometry.maxWidthPxFor(LaneArrowDetail.HIDDEN), 0f)
        assertEquals(49f, NavLaneGeometry.maxWidthPxFor(LaneArrowDetail.FULL), 0f)
        assertEquals(0f, NavLaneGeometry.maxHeightPxFor(LaneArrowDetail.HIDDEN), 0f)
        assertEquals(32f, NavLaneGeometry.maxHeightPxFor(LaneArrowDetail.FULL), 0f)

        for (detail in details) for (icon in validLaneIcons) {
            val label = "$detail icon=$icon"
            assertTrue(label, isKnownLaneIcon(icon))
            assertTrue(label, NavLaneGeometry.isKnownLaneIcon(icon))
            assertTrue(label, NavLaneLayout.isKnownLaneIcon(icon))

            val expected = F510sAmapNavVectorLogic.resolveLaneArrowMask(icon)
            val contours = F510sNavVectorAssets.buildLaneVertices(icon, detail.ordinal, 36f, 0f, pts, sizes, tips)
            assertEquals(label, branchCount(expected), contours)

            val template = geom.templateFor(icon, detail)
            var totalVerts = 0
            for (c in 0 until contours) totalVerts += sizes[c]
            assertEquals(label, totalVerts, template.totalVertices)
            // 国标硬折角零圆弧母版：全部线段均为直线（4 浮点），零二次/三次贝塞尔曲线。
            assertTrue("$label must contain only straight segments", template.segments.all { it.size == 4 })

            var up = false
            var left = false
            var right = false
            var backLeft = false
            var backRight = false
            var offset = 0
            for (c in 0 until contours) {
                val n = sizes[c]
                val contourXY = FloatArray(n * 2) { pts[offset * 2 + it] }
                assertSimpleContour("$label c=$c", contourXY)
                // 全部轮廓统一同向 winding（屏幕 y 向下时逆时针有向面积 < 0）。
                assertTrue("$label c=$c winding", signedArea(contourXY) < -1f)
                for (k in 0 until n) {
                    val x = contourXY[2 * k]
                    val y = contourXY[2 * k + 1]
                    assertTrue("$label c=$c x=$x out of [-18, 18]", abs(x) <= 18.001f)
                    assertTrue("$label c=$c y=$y out of [1.75, 30.25]", y in 1.749f..30.251f)
                }
                // 杆底收口水平。
                assertEquals("$label c=$c tail y", 30.25f, contourXY[1], 1e-4f)
                assertEquals("$label c=$c tail y end", 30.25f, contourXY[2 * (n - 1) + 1], 1e-4f)

                when (n) {
                    7 -> {
                        assertEquals("$label straight tip y", 1.75f, contourXY[2 * 3 + 1], 1e-4f)
                        for (k in 0 until n) assertEquals("$label straight has no lateral tip", 0, tips[offset + k])
                        up = true
                    }
                    9 -> {
                        // 横臂上下边严格等高，翼背与杆缘垂直直角（硬折角零圆弧）。
                        assertEquals(label, contourXY[3], contourXY[5], 1e-4f)
                        assertEquals(label, contourXY[13], contourXY[15], 1e-4f)
                        assertEquals(label, contourXY[4], contourXY[6], 1e-4f)
                        assertEquals(label, contourXY[6], contourXY[10], 1e-4f)
                        assertEquals(label, contourXY[10], contourXY[12], 1e-4f)
                        assertEquals(label, contourXY[0], contourXY[2], 1e-4f)
                        assertEquals(label, contourXY[14], contourXY[16], 1e-4f)
                        val tipDir = tips[offset + 4]
                        for (k in 0 until n) if (k != 4) assertEquals(label, 0, tips[offset + k])
                        when (tipDir) {
                            -1 -> { assertTrue(label, contourXY[8] < contourXY[4]); left = true }
                            1 -> { assertTrue(label, contourXY[8] > contourXY[4]); right = true }
                            else -> throw AssertionError("$label invalid lateral tip dir=$tipDir")
                        }
                    }
                    11 -> {
                        // 平顶双直角掉头：外顶、内顶严格水平，四段立边严格垂直。
                        assertEquals(label, contourXY[3], contourXY[5], 1e-4f)
                        assertEquals(label, contourXY[17], contourXY[19], 1e-4f)
                        assertEquals(label, contourXY[0], contourXY[2], 1e-4f)
                        assertEquals(label, contourXY[4], contourXY[6], 1e-4f)
                        assertEquals(label, contourXY[14], contourXY[16], 1e-4f)
                        assertEquals(label, contourXY[18], contourXY[20], 1e-4f)
                        assertTrue(label, contourXY[11] > contourXY[9])
                        for (k in 0 until n) assertEquals(label, 0, tips[offset + k])
                        val stemMidX = (contourXY[0] + contourXY[20]) * 0.5f
                        if (contourXY[10] < stemMidX) backLeft = true else backRight = true
                    }
                    else -> throw AssertionError("$label unexpected contour size=$n")
                }
                offset += n
            }
            assertEquals(
                label,
                expected,
                LaneArrowMask(straight = up, left = left, right = right, uTurnLeft = backLeft, uTurnRight = backRight),
            )
        }

        // 左右镜像图标对及自对称图标在鸟瞰母版上严格关于 x=0 镜像对称。
        val mirrorPairs = listOf(
            0 to 0, 6 to 6, 7 to 7,
            1 to 3, 2 to 4, 5 to 8, 9 to 10, 11 to 12, 14 to 12, 17 to 20,
        )
        val ptsR = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val sizesR = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val tipsR = IntArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES)
        for (detail in details) for ((l, r) in mirrorPairs) {
            val cL = F510sNavVectorAssets.buildLaneVertices(l, detail.ordinal, 36f, 0f, pts, sizes, tips)
            val cR = F510sNavVectorAssets.buildLaneVertices(r, detail.ordinal, 36f, 0f, ptsR, sizesR, tipsR)
            assertEquals("$detail pair ($l, $r) contours", cL, cR)
            val leftContours = extractContours(pts, sizes, cL)
            val rightContours = extractContours(ptsR, sizesR, cR)
            val matched = BooleanArray(cR)
            for (lc in leftContours) {
                val m = lc.size / 2
                val idx = rightContours.indices.firstOrNull { ri ->
                    if (matched[ri] || rightContours[ri].size != lc.size) return@firstOrNull false
                    val rc = rightContours[ri]
                    (0 until m).all { k ->
                        val mk = m - 1 - k
                        abs(-lc[2 * mk] - rc[2 * k]) < 1e-4f && abs(lc[2 * mk + 1] - rc[2 * k + 1]) < 1e-4f
                    }
                }
                assertTrue("$detail pair ($l, $r) missing mirrored contour", idx != null)
                matched[idx!!] = true
            }
        }
    }

    private fun extractContours(xy: FloatArray, sizes: IntArray, count: Int): List<FloatArray> {
        val result = ArrayList<FloatArray>(count)
        var offset = 0
        for (c in 0 until count) {
            val n = sizes[c]
            result.add(FloatArray(n * 2) { xy[offset * 2 + it] })
            offset += n
        }
        return result
    }

    private fun signedArea(xy: FloatArray): Float {
        val n = xy.size / 2
        var sum = 0f
        for (i in 0 until n) {
            val j = (i + 1) % n
            sum += xy[2 * i] * xy[2 * j + 1] - xy[2 * j] * xy[2 * i + 1]
        }
        return sum * 0.5f
    }

    /** 单个闭合轮廓（含杆底收口边）不允许退化边或非邻边自相交。 */
    private fun assertSimpleContour(label: String, xy: FloatArray) {
        val n = xy.size / 2
        fun cross(a: Int, b: Int, c: Int): Float =
            (xy[2 * b] - xy[2 * a]) * (xy[2 * c + 1] - xy[2 * a + 1]) -
                (xy[2 * b + 1] - xy[2 * a + 1]) * (xy[2 * c] - xy[2 * a])
        for (a in 0 until n) {
            val b = (a + 1) % n
            val x0 = minOf(xy[2 * a], xy[2 * b])
            val x1 = maxOf(xy[2 * a], xy[2 * b])
            val y0 = minOf(xy[2 * a + 1], xy[2 * b + 1])
            val y1 = maxOf(xy[2 * a + 1], xy[2 * b + 1])
            assertTrue("$label degenerate edge $a", x1 > x0 || y1 > y0)
            for (c in a + 2 until n) {
                val d = (c + 1) % n
                if (d == a) continue
                if (maxOf(xy[2 * c], xy[2 * d]) < x0 || minOf(xy[2 * c], xy[2 * d]) > x1 ||
                    maxOf(xy[2 * c + 1], xy[2 * d + 1]) < y0 || minOf(xy[2 * c + 1], xy[2 * d + 1]) > y1
                ) continue
                assertTrue(
                    "$label edges $a and $c intersect",
                    cross(a, b, c) * cross(a, b, d) > 0f || cross(c, d, a) * cross(c, d, b) > 0f,
                )
            }
        }
    }

    @Test
    fun detailThresholdsAndM5CalibratedLaneWidthsMatchContract() {
        val geom = NavLaneGeometry()
        val road8 = sampleM5Road(laneCount = 8, bend = 0f)
        val laneW8 = road8.laneWidthAtY(296f, 8)
        assertEquals((352f + (480f - 352f) / 3f) / 8f, laneW8, 1e-4f)
        assertEquals(LaneArrowDetail.FULL, geom.detailForLaneWidthPx(laneW8))

        val road12 = sampleM5Road(laneCount = 12, bend = 0f)
        assertEquals(LaneArrowDetail.COMPACT, geom.detailForLaneWidthPx(road12.laneWidthAtY(296f, 12)))

        val road16 = sampleM5Road(laneCount = 16, bend = 0f)
        assertEquals(LaneArrowDetail.MICRO, geom.detailForLaneWidthPx(road16.laneWidthAtY(296f, 16)))

        // 验证五级宽度阈值与非有限输入防护。
        assertEquals(LaneArrowDetail.FULL, geom.detailForLaneWidthPx(44f))
        assertEquals(LaneArrowDetail.FULL, geom.detailForLaneWidthPx(64f))
        assertEquals(LaneArrowDetail.MEDIUM, geom.detailForLaneWidthPx(43.99f))
        assertEquals(LaneArrowDetail.MEDIUM, geom.detailForLaneWidthPx(36f))
        assertEquals(LaneArrowDetail.COMPACT, geom.detailForLaneWidthPx(35.99f))
        assertEquals(LaneArrowDetail.COMPACT, geom.detailForLaneWidthPx(30f))
        assertEquals(LaneArrowDetail.MICRO, geom.detailForLaneWidthPx(29.99f))
        assertEquals(LaneArrowDetail.MICRO, geom.detailForLaneWidthPx(26f))
        assertEquals(LaneArrowDetail.HIDDEN, geom.detailForLaneWidthPx(25.99f))
        assertEquals(LaneArrowDetail.HIDDEN, geom.detailForLaneWidthPx(0f))
        assertEquals(LaneArrowDetail.HIDDEN, geom.detailForLaneWidthPx(-10f))
        assertEquals(LaneArrowDetail.HIDDEN, geom.detailForLaneWidthPx(Float.NaN))
        assertEquals(LaneArrowDetail.HIDDEN, geom.detailForLaneWidthPx(Float.POSITIVE_INFINITY))
        assertEquals(LaneArrowDetail.HIDDEN, geom.detailForLaneWidthPx(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun straightWithUTurnIconsKeepUTurnBelowStraightWingAndAllValidCodesSimpleInSlot() {
        val pts = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val sizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val tips = IntArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES)
        val minSpanForLevel = floatArrayOf(36f, 30f, 24f, 19.5f)
        val straightUTurnIcons = listOf(16, 9, 10, 19) // SLU, SU, SV, SRU

        for (level in 0..3) {
            val spans = listOf(36f, minSpanForLevel[level]).distinct()
            for (span in spans) {
                for (icon in validLaneIcons) {
                    val label = "level=$level span=$span icon=$icon"
                    val contours = F510sNavVectorAssets.buildLaneVertices(icon, level, span, 0f, pts, sizes, tips)
                    assertTrue("$label contours=$contours", contours > 0)
                    var offset = 0
                    var uTurnCount = 0
                    for (c in 0 until contours) {
                        val n = sizes[c]
                        val contourXY = FloatArray(n * 2) { pts[offset * 2 + it] }
                        assertSimpleContour("$label c=$c", contourXY)
                        assertTrue("$label c=$c winding", signedArea(contourXY) < -1f)
                        for (k in 0 until n) {
                            val x = contourXY[2 * k]
                            val y = contourXY[2 * k + 1]
                            assertTrue("$label c=$c x=$x out of [${-span * 0.5f}, ${span * 0.5f}]", abs(x) <= span * 0.5f + 1e-3f)
                            assertTrue("$label c=$c y=$y out of [1.75, 30.25]", y in 1.749f..30.251f)
                        }
                        if (icon in straightUTurnIcons && n == 11) {
                            uTurnCount++
                            for (k in 0 until n) {
                                val y = contourXY[2 * k + 1]
                                assertTrue("$label U/V vertex $k y=$y must stay strictly below straight wing 11.25f", y > 11.25f)
                            }
                            if (icon == 16) {
                                assertEquals("$label SLU U outer", 18.8f, contourXY[3], 1e-4f)
                                assertEquals("$label SLU U inner", 21.4f, contourXY[17], 1e-4f)
                                assertEquals("$label SLU U bottom", 29.4f, contourXY[11], 1e-4f)
                                assertTrue("$label SLU U bottom < tail", contourXY[11] < 30.25f)
                            } else {
                                val topA = contourXY[3]
                                val topB = contourXY[17]
                                assertEquals("$label U/V outer", 12.2f, minOf(topA, topB), 1e-4f)
                                assertEquals("$label U/V inner", 15.2f, maxOf(topA, topB), 1e-4f)
                                assertEquals("$label U/V bottom", 27.0f, contourXY[11], 1e-4f)
                            }
                        } else if (icon == 16 && n == 9) {
                            // SLU 左转横臂身 y ∈ [12.7, 16.9]，不碰直行箭翼 y <= 11.25
                            val armTop = minOf(contourXY[3], contourXY[13])
                            val armBot = maxOf(contourXY[3], contourXY[13])
                            assertTrue("$label SLU L armTop=$armTop > 11.25f", armTop > 11.25f)
                            assertTrue("$label SLU L armTop=$armTop >= 12.7f", armTop >= 12.7f - 1e-3f)
                            assertTrue("$label SLU L armBot=$armBot <= 16.9f", armBot <= 16.9f + 1e-3f)
                        }
                        offset += n
                    }
                    if (icon in straightUTurnIcons) {
                        assertEquals("$label must contain 1 U/V contour", 1, uTurnCount)
                    }
                }
            }
        }
    }

    @Test
    fun unknownIconIdsReturnFalseWithoutMutatingPathAndGuardInvalidParams() {
        val geom = NavLaneGeometry()
        val road = sampleM5Road(laneCount = 8, bend = 0f)
        val stubPath = allocateStubPath()
        val outXY = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val outSizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val tips = IntArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES)

        for (unknown in listOf(-1, -100, 15, 21, 22, 23, 24, 25, 26, 255, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertFalse("unknown=$unknown", isKnownLaneIcon(unknown))
            assertFalse("unknown=$unknown", geom.isKnownLaneIcon(unknown))
            assertFalse("unknown=$unknown", NavLaneLayout.isKnownLaneIcon(unknown))
            assertEquals("unknown=$unknown mask", LaneArrowMask(), F510sAmapNavVectorLogic.resolveLaneArrowMask(unknown))
            assertEquals(
                "unknown=$unknown buildLaneVertices",
                0,
                F510sNavVectorAssets.buildLaneVertices(unknown, 0, 36f, 0f, outXY, outSizes, tips),
            )
            assertEquals("unknown=$unknown template", 0, geom.templateFor(unknown, LaneArrowDetail.FULL).totalVertices)
            assertEquals(
                0,
                geom.projectArrowVertices(road, 0, 8, unknown, 280f, 312f, 44f, outXY, outSizes),
            )
            // 返回 false 且绝不触碰 Drawing 或 outPath（否则 android.jar 桩会立即抛 RuntimeException）。
            assertFalse(
                "unknown=$unknown must return false",
                geom.appendLaneArrow(road, 0, 8, unknown, 280f, 312f, LaneArrowDetail.FULL, false, stubPath),
            )
        }

        // HIDDEN、有效净宽 < 26px、越界车道、非法纵坐标、缓冲不足均安全返回 0 / false。
        assertEquals(0, geom.templateFor(0, LaneArrowDetail.HIDDEN).totalVertices)
        assertFalse(geom.appendLaneArrow(road, 0, 8, 0, 280f, 312f, LaneArrowDetail.HIDDEN, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, -1, 8, 0, 280f, 312f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 8, 8, 0, 280f, 312f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 0, 0, 0, 280f, 312f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 0, 17, 0, 280f, 312f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 0, 8, 0, 250f, 312f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 0, 8, 0, 280f, 380f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 0, 8, 0, 312f, 280f, LaneArrowDetail.FULL, false, stubPath))
        assertFalse(geom.appendLaneArrow(road, 0, 8, 0, Float.NaN, 312f, LaneArrowDetail.FULL, false, stubPath))
        assertEquals(0, geom.projectArrowVertices(road, 0, 8, 0, 280f, 312f, 25.9f, outXY, outSizes))
        assertEquals(0, geom.projectArrowVertices(road, 0, 8, 0, 280f, 312f, Float.NaN, outXY, outSizes))
        assertEquals(0, geom.projectArrowVertices(road, 0, 8, 0, 280f, 312f, 44f, FloatArray(4), outSizes))
        assertEquals(0, geom.projectArrowVertices(road, 0, 8, 0, 280f, 312f, 44f, outXY, IntArray(0)))
        assertEquals(0, F510sNavVectorAssets.buildLaneVertices(0, -1, 36f, 0f, outXY, outSizes, tips))
        assertEquals(0, F510sNavVectorAssets.buildLaneVertices(0, 4, 36f, 0f, outXY, outSizes, tips))
        assertEquals(0, F510sNavVectorAssets.buildLaneVertices(0, 0, 0f, 0f, outXY, outSizes, tips))
        assertEquals(0, F510sNavVectorAssets.buildLaneVertices(0, 0, Float.NaN, 0f, outXY, outSizes, tips))
        assertEquals(0, F510sNavVectorAssets.buildLaneVertices(0, 0, 36f, Float.NaN, outXY, outSizes, tips))
    }

    @Test
    fun fourPointHomographyMatchesAnalyticFormulaAndKeepsHorizontalArmsLevel() {
        val geom = NavLaneGeometry()
        val projXY = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val projSizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val bendXY = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val bendSizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val rawXY = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val rawSizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val rawTips = IntArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES)
        val topY = NavLaneGeometry.DEFAULT_ARROW_TOP_Y
        val bottomY = NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y
        val height = bottomY - topY

        for (n in listOf(1, 3, 4, 6, 8, 12, 15, 16)) {
            val road = sampleM5Road(n, bend = 0f)
            val roadWithBend = sampleM5Road(n, bend = 1f)
            val effW = maxOf(26f, road.laneWidthAtY(296f, n) - 2f)
            val detail = geom.detailForLaneWidthPx(effW)
            for (idx in listOf(0, n / 2, n - 1).distinct()) {
                val leftU = 2f * idx / n - 1f
                val rightU = 2f * (idx + 1) / n - 1f
                val tl = road.projectXAtY(leftU, topY)
                val tr = road.projectXAtY(rightU, topY)
                val bl = road.projectXAtY(leftU, bottomY)
                val br = road.projectXAtY(rightU, bottomY)
                val slope = maxOf(abs(bl - tl), abs(br - tr)) / height
                val guard = 1.1f + 1.6f * sqrt(1f + slope * slope)
                val far = tr - tl - 2f * guard
                val ratio = (tr - tl) / (br - bl)
                val span = 2f * far / (1f + ratio)
                val topCenter = (tl + tr) * 0.5f
                val bottomCenter = (bl + br) * 0.5f
                val fall = (bottomCenter - topCenter) / height

                for (icon in validLaneIcons) {
                    val label = "n=$n idx=$idx icon=$icon"
                    val rawContours = F510sNavVectorAssets.buildLaneVertices(
                        icon, detail.ordinal, span, fall, rawXY, rawSizes, rawTips,
                    )
                    val projContours = geom.projectArrowVertices(
                        road, idx, n, icon, topY, bottomY, effW, projXY, projSizes,
                    )
                    assertEquals(label, rawContours, projContours)

                    // M5 路面零弯曲：传入任意 bend 必须产生完全一致的投影坐标。
                    assertEquals(
                        label,
                        projContours,
                        geom.projectArrowVertices(roadWithBend, idx, n, icon, topY, bottomY, effW, bendXY, bendSizes),
                    )

                    var totalVerts = 0
                    for (c in 0 until projContours) {
                        assertEquals("$label size[$c]", rawSizes[c], projSizes[c])
                        totalVerts += projSizes[c]
                    }
                    for (k in 0 until totalVerts * 2) {
                        assertEquals("$label bend invariance[$k]", projXY[k], bendXY[k], 0f)
                    }

                    // 由首顶点（母版 y=30.25）反推纵深缩放系数 depth，验证单应解析式精确一致。
                    val t0 = (projXY[1] - topY) / height
                    val v0 = t0 / (ratio * (1f - t0) + t0)
                    val depth = (v0 * 32f - 16f) / (rawXY[1] - 16f)
                    assertTrue("$label depth=$depth out of (0.05, 1]", depth in 0.05f..1.0002f)
                    if (n % 2 == 1 && idx == n / 2) {
                        assertEquals("$label center lane needs no depth shrink", 1f, depth, 1e-4f)
                    }

                    for (i in 0 until totalVerts) {
                        val v = (16f + (rawXY[2 * i + 1] - 16f) * depth) / 32f
                        val denom = 1f - v + ratio * v
                        val expectedX = topCenter + ((bottomCenter - topCenter) * ratio * v + rawXY[2 * i] * far / span) / denom
                        val expectedY = topY + height * (ratio * v / denom)
                        val sx = projXY[2 * i]
                        val sy = projXY[2 * i + 1]
                        assertEquals("$label x[$i]", expectedX, sx, 1e-3f)
                        assertEquals("$label y[$i]", expectedY, sy, 1e-3f)
                        assertTrue("$label sy=$sy outside [$topY, $bottomY]", sy in topY..bottomY)
                        val laneL = road.projectXAtY(leftU, sy)
                        val laneR = road.projectXAtY(rightU, sy)
                        assertTrue("$label sx=$sx violates guard on [$laneL, $laneR]", sx >= laneL + guard - 0.02f && sx <= laneR - guard + 0.02f)
                    }

                    // 验证横臂与平顶掉头经四点透视后仍严格水平贴地，且横向箭尖净空 > 0.55px。
                    var offset = 0
                    for (c in 0 until projContours) {
                        val m = projSizes[c]
                        if (m == 9) {
                            assertEquals(label, projXY[2 * (offset + 1) + 1], projXY[2 * (offset + 2) + 1], 1e-4f)
                            assertEquals(label, projXY[2 * (offset + 6) + 1], projXY[2 * (offset + 7) + 1], 1e-4f)
                            val tipIdx = offset + 4
                            val dir = rawTips[tipIdx]
                            val tipX = projXY[2 * tipIdx]
                            for (j in 0 until totalVerts) {
                                if (j != tipIdx) {
                                    assertTrue("$label tip clearance v=$j", dir * (tipX - projXY[2 * j]) > 0.55f - 1e-3f)
                                }
                            }
                        } else if (m == 11) {
                            assertEquals(label, projXY[2 * (offset + 1) + 1], projXY[2 * (offset + 2) + 1], 1e-4f)
                            assertEquals(label, projXY[2 * (offset + 8) + 1], projXY[2 * (offset + 9) + 1], 1e-4f)
                        }
                        offset += m
                    }
                }
            }
        }
    }

    @Test
    fun lanes6To16WindowAndWideAdvisedSpecialLanesRemainValidAndVisible() {
        val geom = NavLaneGeometry()
        val layout = NavLaneLayout()
        val badge = SpecialBadgePlacement()
        val outXY = FloatArray(NavLaneGeometry.MAX_TEMPLATE_VERTICES * 2)
        val outSizes = IntArray(NavLaneGeometry.MAX_TEMPLATE_CONTOURS)
        val topY = NavLaneGeometry.DEFAULT_ARROW_TOP_Y
        val bottomY = NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y

        fun assertLaneArrowVisible(
            label: String,
            road: NavRoadGeometry,
            laneIdx: Int,
            laneCount: Int,
            iconId: Int,
        ): Float {
            val effW = effectiveArrowWidthPx(road, laneIdx, laneCount, layout)
            assertTrue(
                "$label effW=$effW must be > 26.2f",
                effW.isFinite() && effW > 26.2f,
            )
            assertTrue(
                "$label detail must not be HIDDEN (effW=$effW)",
                geom.detailForLaneWidthPx(effW) != LaneArrowDetail.HIDDEN,
            )
            val contours = geom.projectArrowVertices(
                road = road,
                laneIndex = laneIdx,
                laneCount = laneCount,
                iconId = iconId,
                topY = topY,
                bottomY = bottomY,
                effectiveWidthPx = effW,
                outXY = outXY,
                outContourSizes = outSizes,
            )
            assertTrue("$label icon=$iconId contours=$contours must produce path", contours > 0)
            var totalPts = 0
            for (c in 0 until contours) totalPts += outSizes[c]
            val laneSpanU = 2f / laneCount.toFloat()
            val laneCenterU = -1f + (laneIdx + 0.5f) * laneSpanU
            val laneLeftU = -1f + laneIdx * laneSpanU
            val laneRightU = -1f + (laneIdx + 1) * laneSpanU
            for (p in 0 until totalPts) {
                val sx = outXY[p * 2]
                val sy = outXY[p * 2 + 1]
                val laneLeftX = road.projectXAtY(laneLeftU, sy)
                val laneRightX = road.projectXAtY(laneRightU, sy)
                val laneCenterX = road.projectXAtY(laneCenterU, sy)
                assertTrue("$label sx=$sx outside [$laneLeftX, $laneRightX]", sx in laneLeftX..laneRightX)
                assertTrue("$label |sx-cx| > effW/2", abs(sx - laneCenterX) <= effW * 0.5f + 0.01f)
            }
            return effW
        }

        // 6..16 全车道窗口合法性：无窗口截断、特种徽标可摆放、全有效方向图标合法可见。
        for (laneCount in 6..16) {
            val road = sampleM5Road(laneCount = laneCount, bend = 0f)
            val midIdx = laneCount / 2
            layout.update(
                laneData(
                    count = laneCount,
                    advisedIndices = setOf(0, midIdx, laneCount - 1),
                    iconProvider = { idx -> validLaneIcons[idx % validLaneIcons.size] },
                    typeProvider = { idx -> if (idx == midIdx) (laneCount % 6) + 1 else 0 },
                ),
            )
            assertEquals("lanes=$laneCount roadStart", 0, layout.roadStart)
            assertEquals("lanes=$laneCount roadCount", laneCount, layout.roadCount)
            assertEquals("lanes=$laneCount totalCount", laneCount, layout.totalCount)

            for (slot in listOf(0, midIdx, laneCount - 1)) {
                assertTrue(
                    "lanes=$laneCount slot=$slot badge fit",
                    badge.fit(road, slot, laneCount, inkWidth = 24f, inkHeight = 12f, compact = laneCount >= 12),
                )
                assertEquals(267f, badge.centerY, 0f)
                assertTrue(badge.scaleX > 0f && badge.scaleX <= 1f)
                assertEquals(1f, badge.scaleY, 0f)
                assertLaneArrowVisible(
                    "window6to16 lanes=$laneCount slot=$slot",
                    road,
                    slot,
                    laneCount,
                    validLaneIcons[slot % validLaneIcons.size],
                )
            }
        }

        // 15/16 道极限压力场景：孤立推荐、特种车道、连续推荐起止/中段全覆盖。
        for (laneCount in listOf(15, 16)) {
            for (bend in listOf(-1f, 0f, 1f)) {
                val road = sampleM5Road(laneCount = laneCount, bend = bend)

                // 1. 孤立推荐车道（覆盖 COMPLEX_LANES_16 真实排布 laneNo=10 即 index=9，以及首尾边界道）。
                for (isolatedIdx in listOf(0, 9, laneCount - 1)) {
                    layout.update(
                        laneData(
                            count = laneCount,
                            advisedIndices = setOf(isolatedIdx),
                            iconProvider = { idx -> if (idx == isolatedIdx) 4 else 0 },
                        ),
                    )
                    for (icon in validLaneIcons) {
                        assertLaneArrowVisible(
                            label = "isolated lanes=$laneCount bend=$bend idx=$isolatedIdx",
                            road = road,
                            laneIdx = isolatedIdx,
                            laneCount = laneCount,
                            iconId = icon,
                        )
                    }
                }

                // 2. 孤立推荐车道叠加六种特种车道类型（1=公交, 2=潮汐, 3=可变, 4=多乘, 5=专用, 6=ETC）。
                for (specialType in 1..6) {
                    layout.update(
                        laneData(
                            count = laneCount,
                            advisedIndices = setOf(9),
                            iconProvider = { idx -> if (idx == 9) 19 else 0 },
                            typeProvider = { idx -> if (idx == 9) specialType else 0 },
                        ),
                    )
                    assertLaneArrowVisible(
                        label = "isolated+special($specialType) lanes=$laneCount bend=$bend",
                        road = road,
                        laneIdx = 9,
                        laneCount = laneCount,
                        iconId = 19,
                    )
                }

                // 3. 连续推荐车道起止端与中间道（同时并存孤立推荐道 index=9）。
                layout.update(
                    laneData(
                        count = laneCount,
                        advisedIndices = setOf(4, 5, 6, 9),
                        iconProvider = { idx ->
                            when (idx) {
                                4 -> 2
                                5 -> 0
                                6 -> 4
                                9 -> 3
                                else -> 0
                            }
                        },
                        typeProvider = { idx -> if (idx == 6) 1 else 0 },
                    ),
                )
                val startEff = assertLaneArrowVisible("runStart lanes=$laneCount bend=$bend", road, 4, laneCount, 2)
                val midEff = assertLaneArrowVisible("runMid lanes=$laneCount bend=$bend", road, 5, laneCount, 0)
                val endEff = assertLaneArrowVisible("runEnd lanes=$laneCount bend=$bend", road, 6, laneCount, 4)
                assertLaneArrowVisible("coexistIsolated lanes=$laneCount bend=$bend", road, 9, laneCount, 3)
                assertTrue("run middle ($midEff) should be >= run start ($startEff)", midEff >= startEff - 1e-4f)
                assertTrue("run middle ($midEff) should be >= run end ($endEff)", midEff >= endEff - 1e-4f)
            }
        }
    }
}
