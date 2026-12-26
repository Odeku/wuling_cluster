package org.wulingcluster.theme

import android.graphics.Path
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.L31ColorTone
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot
import org.wulingcluster.sdk.L31PaletteId
import org.wulingcluster.sdk.L31SubPanelMode
import org.wulingcluster.sdk.L31VisualPrefs
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.L31AuroraWingRenderer.CenterDispatch
import org.wulingcluster.theme.ThemeCanvasRenderer.ActiveRenderKind

class FullscreenAmapThemeTest {

    private fun musicPlaying(): L31MusicRenderState = L31MusicRenderState(
        snapshot = L31MusicSnapshot(
            sourceEpoch = 1L,
            trackRevision = 1L,
            seq = 1L,
            title = "全屏导航巡航",
            artist = "测试乐队",
            playbackState = L31MusicSnapshot.PLAYBACK_PLAYING,
            positionMs = 20_000L,
            durationMs = 180_000L,
            positionCapturedElapsedMs = 0L,
            hasTrack = true,
            bridgeAvailable = true,
        ),
    )

    @Test
    fun presetRegistrationOrderAndSceneProblemsPass() {
        val all = BuiltInPresets.all()
        assertEquals(L31Constants.THEME_ID, all[0].manifest.id)
        assertEquals(L31Constants.FULLSCREEN_NAV_THEME_ID, all[1].manifest.id)
        assertEquals("全屏导航 · 沉浸飞屏", all[1].manifest.name)

        val profile = TargetProfile(
            "F510S",
            1280,
            480,
            listOf(0, 1, 2, 4, 5),
            mapOf("turn_left" to "左", "turn_right" to "右"),
        )
        val pkg = BuiltInPresets.f510sFullscreenAmap()
        assertTrue(pkg.scene.problems(profile).isEmpty())

        val mapSlot = pkg.scene.ordered.single { it.type == WidgetType.VIDEO_SLOT }
        assertEquals(0, mapSlot.x)
        assertEquals(0, mapSlot.y)
        assertEquals(1280, mapSlot.width)
        assertEquals(480, mapSlot.height)

        val speedNode = pkg.scene.ordered.first { it.binding == "speed_kmh" && it.type == WidgetType.TEXT }
        val nativeSpeed = all[0].scene.ordered.single { it.id == "speed_val" }
        assertEquals(nativeSpeed.copy(zIndex = speedNode.zIndex), speedNode)
        assertTrue(speedNode.topSafety)
        assertTrue(speedNode.y >= L31AuroraWingLogic.BODY_LOCKED_TOP_Y)
        assertTrue(pkg.scene.ordered.none { !it.topSafety && it.type == WidgetType.TEXT && it.binding == "speed_kmh" })
    }

    @Test
    fun themeClassificationHelpersMatchExpectedPresets() {
        val l31 = BuiltInPresets.f510sL31AuroraWing()
        val fs = BuiltInPresets.f510sFullscreenAmap()
        val preview = BuiltInPresets.f510sAllIconsPreview()
        val oem = BuiltInPresets.f510sOemClean()

        assertTrue(ThemeCanvasRenderer.isFullscreenAmapTheme(fs))
        assertFalse(ThemeCanvasRenderer.isFullscreenAmapTheme(l31))
        assertFalse(ThemeCanvasRenderer.isFullscreenAmapTheme(preview))
        assertFalse(ThemeCanvasRenderer.isFullscreenAmapTheme(oem))

        assertTrue(ThemeCanvasRenderer.isL31Theme(l31))
        assertFalse(ThemeCanvasRenderer.isL31Theme(fs))

        assertTrue(ThemeCanvasRenderer.isMapPoweredTheme(l31))
        assertTrue(ThemeCanvasRenderer.isMapPoweredTheme(fs))
        assertFalse(ThemeCanvasRenderer.isMapPoweredTheme(preview))
        assertFalse(ThemeCanvasRenderer.isMapPoweredTheme(oem))
    }

    @Test
    fun onlyFullscreenThemeWithLiveFrameUsesFullscreenMap() {
        assertFalse(L31AuroraWingLogic.useFullscreenMap(fullscreenAmap = false, hasLiveFrame = false))
        assertFalse(L31AuroraWingLogic.useFullscreenMap(fullscreenAmap = false, hasLiveFrame = true))
        assertTrue(L31AuroraWingLogic.useFullscreenMap(fullscreenAmap = true, hasLiveFrame = true))
        assertFalse(L31AuroraWingLogic.useFullscreenMap(fullscreenAmap = true, hasLiveFrame = false))
    }

    @Test
    fun onlyFullscreenLiveForcesNightContrastAndKeepsBothColorTones() {
        fun assertPalette(isDay: Boolean, fullscreenLive: Boolean, gold: L31PaletteId, blue: L31PaletteId) {
            val day = L31AuroraWingLogic.resolvePaletteDay(isDay, fullscreenLive)
            assertEquals(gold == L31PaletteId.DAY_GOLD, day)
            assertEquals(gold, L31AuroraWingPalette.resolve(L31ColorTone.GOLD, day).id)
            assertEquals(blue, L31AuroraWingPalette.resolve(L31ColorTone.BLUE, day).id)
        }

        assertPalette(true, false, L31PaletteId.DAY_GOLD, L31PaletteId.DAY_BLUE)
        assertPalette(true, true, L31PaletteId.NIGHT_GOLD, L31PaletteId.NIGHT_BLUE)
        assertPalette(false, true, L31PaletteId.NIGHT_GOLD, L31PaletteId.NIGHT_BLUE)
        assertPalette(false, false, L31PaletteId.NIGHT_GOLD, L31PaletteId.NIGHT_BLUE)
    }

    @Test
    fun s5AlertPreemptsAndRestoresNativeStageAndRightBay() {
        val normal = StandardVehicleState()
        val crit = normal.copy(activeLamps = listOf("vehicle_fault"))
        val tireWarn = normal.copy(tireAlert = intArrayOf(1, 0, 0, 0), tireKpa = intArrayOf(180, 240, 240, 240))
        val media = musicPlaying()

        fun checkCase(mode: L31SubPanelMode, live: Boolean, stage: L31StageMode, bay: L31RightBayMode) {
            val prefs = L31VisualPrefs(subPanelMode = mode)
            val hasMap = L31AuroraWingLogic.useFullscreenMap(fullscreenAmap = true, hasLiveFrame = live)
            val alertStage = if (live) L31StageMode.S5_NAV else L31StageMode.S5_FULL

            fun assertScene(state: StandardVehicleState, expectedStage: L31StageMode, expectedBay: L31RightBayMode) {
                val actual = L31AuroraWingLogic.resolveStageMode(state, prefs, hasMap, media)
                assertEquals(expectedStage, actual)
                assertEquals(expectedBay, L31AuroraWingLogic.resolveRightBayMode(actual, prefs, media))
            }

            assertScene(normal, stage, bay)
            assertScene(crit, alertStage, L31RightBayMode.ALERT_S5)
            assertScene(tireWarn, alertStage, L31RightBayMode.ALERT_S5)
            assertScene(normal, stage, bay)
        }

        for (mode in listOf(L31SubPanelMode.AUTO, L31SubPanelMode.MUSIC)) {
            checkCase(mode, true, L31StageMode.S3, L31RightBayMode.MUSIC)
            // 失帧后回到原生 S2：中央音乐，右翼显示胎压。
            checkCase(mode, false, L31StageMode.S2, L31RightBayMode.TPMS)
        }
        checkCase(L31SubPanelMode.TRIP, true, L31StageMode.S4, L31RightBayMode.TRIP)
        checkCase(L31SubPanelMode.TRIP, false, L31StageMode.S1, L31RightBayMode.TRIP)
        checkCase(L31SubPanelMode.TPMS, true, L31StageMode.S4, L31RightBayMode.TPMS)
        checkCase(L31SubPanelMode.TPMS, false, L31StageMode.S1, L31RightBayMode.TPMS)
    }

    @Test
    fun s6InspectModeOverridesAllAndCoversAll45Slots() {
        val crit = StandardVehicleState(activeLamps = listOf("thermal_runaway", "tire_pressure"))
        val inspectPrefs = L31VisualPrefs(inspectAll45Lamps = true)
        for (hasMap in listOf(true, false)) {
            assertEquals(L31StageMode.S6, L31AuroraWingLogic.resolveStageMode(crit, inspectPrefs, hasMap, musicPlaying()))
        }
        assertEquals(L31TopBarMode.INSPECT_45, L31AuroraWingLogic.resolveTopBarMode(crit, inspectPrefs))
        assertEquals(0xB8060910.toInt(), F510sFullscreenAmapLogic.INSPECT_DIM)
        val slots = F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS
        assertEquals(45, slots.size)
        assertTrue(slots.all { it.y + it.height <= L31AuroraWingLogic.BODY_LOCKED_TOP_Y })
    }

    @Test
    fun expandedTopBarStaysAtNativeBodyBoundaryDuringBlinkOff() {
        val prefs = L31VisualPrefs(inspectAll45Lamps = false)
        val row1Only = StandardVehicleState(activeLamps = listOf("low_beam", "seat_belt"))
        assertEquals(L31TopBarMode.NORMAL_56, L31AuroraWingLogic.resolveTopBarMode(row1Only, prefs))

        val hdcBlink = StandardVehicleState(hdcState = 2)
        assertFalse(F510sSafetyOverlayRenderer.isBlinkVisible(500L, 500L))
        val expanded = L31AuroraWingLogic.resolveTopBarMode(hdcBlink, prefs)
        assertEquals(L31TopBarMode.EXPANDED_104, expanded)
        assertEquals(104, expanded.heightPx)
        assertEquals(L31AuroraWingLogic.BODY_LOCKED_TOP_Y, expanded.heightPx)
    }

    @Test
    fun scrimsUseBalancedDefaultsAndRoundEachStopIndependently() {
        val prefs = L31VisualPrefs()
        assertEquals(68, prefs.fullscreenTopScrimAlphaPercent)
        assertEquals(64, prefs.fullscreenSideScrimAlphaPercent)
        assertEquals(
            ScrimAlphas(173, 132, 184, 139, 163, 127, 62, 101, 131, 65, 134, 82),
            computeScrimAlphas(prefs.fullscreenTopScrimAlphaPercent, prefs.fullscreenSideScrimAlphaPercent),
        )
    }

    @Test
    fun scrimsClampIndependentlyFromTransparentToBlack() {
        assertEquals(ScrimAlphas(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), computeScrimAlphas(0, 0))
        assertEquals(
            ScrimAlphas(255, 194, 255, 204, 255, 199, 97, 158, 204, 102, 209, 128),
            computeScrimAlphas(100, 100),
        )
        assertEquals(
            ScrimAlphas(0, 0, 0, 0, 255, 199, 97, 158, 204, 102, 209, 128),
            computeScrimAlphas(-1, 101),
        )
        assertEquals(
            ScrimAlphas(255, 194, 255, 204, 0, 0, 0, 0, 0, 0, 0, 0),
            computeScrimAlphas(101, -1),
        )
    }

    @Test
    fun fullscreenFeathersUseExactPixelStopsAndArgbColors() {
        fun black(vararg alphas: Int) = IntArray(alphas.size) { alphas[it] shl 24 }

        with(F510sFullscreenAmapLogic.scrims(topPct = 68, sidePct = 64)) {
            assertArrayEquals(floatArrayOf(0f, 210f, 315f, 380f), left.stops, 0f)
            assertArrayEquals(black(163, 127, 62, 0), left.colors)
            assertEquals(101 shl 24, wingHaloCenter)

            assertArrayEquals(floatArrayOf(880f, 940f, 1010f, 1280f), right.stops, 0f)
            assertArrayEquals(black(0, 65, 131, 163), right.colors)

            assertArrayEquals(floatArrayOf(406f, 446f, 480f), footer.stops, 0f)
            assertArrayEquals(black(0, 82, 134), footer.colors)

            // 正中车标下的道路不吃里程暗幕，左右平滑过渡。
            assertArrayEquals(floatArrayOf(510f, 580f, 700f, 770f), footerMask.stops, 0f)
            assertArrayEquals(intArrayOf(0xFF000000.toInt(), 0, 0, 0xFF000000.toInt()), footerMask.colors)

            assertArrayEquals(floatArrayOf(0f, 52f, 82f), normalTop.stops, 0f)
            assertArrayEquals(black(173, 132, 0), normalTop.colors)
            assertArrayEquals(floatArrayOf(0f, 98f, 128f), expandedTop.stops, 0f)
            assertArrayEquals(black(184, 139, 0), expandedTop.colors)
            assertArrayEquals(floatArrayOf(0f, 102f, 130f), inspectTop.stops, 0f)
            assertArrayEquals(expandedTop.colors, inspectTop.colors)
        }
    }

    @Test
    fun missingCriticalLampIconReturnsOkFalse() {
        val brakeFault = StandardVehicleState(activeLamps = listOf("brake_system"), brakeRedActive = true)
        val res = L31AuroraWingLogic.evaluateSafetyOverlayIntegrity(
            state = brakeFault,
            topBarMode = L31TopBarMode.NORMAL_56,
            providerAvailable = true,
            missingIconFiles = listOf("ICON_BrakeSystem.png"),
        )
        assertFalse(res.ok)
        assertEquals(1, res.activeCount)
        assertTrue(res.errorReason!!.startsWith("MISSING_ICON:"))

        val row2 = L31AuroraWingLogic.evaluateSafetyOverlayIntegrity(
            state = StandardVehicleState(hdcState = 2),
            topBarMode = L31TopBarMode.EXPANDED_104,
            providerAvailable = true,
            missingIconFiles = listOf("ICON_HDC_G.png"),
        )
        assertFalse(row2.ok)
        assertEquals("MISSING_ICON:ICON_HDC_G.png", row2.errorReason)

        val inspectRes = L31AuroraWingLogic.evaluateSafetyOverlayIntegrity(
            state = StandardVehicleState(),
            topBarMode = L31TopBarMode.INSPECT_45,
            providerAvailable = true,
            missingIconFiles = listOf("ICON_AirBag.png"),
        )
        assertFalse(inspectRes.ok)

        val noProviderRes = L31AuroraWingLogic.evaluateSafetyOverlayIntegrity(
            state = brakeFault,
            topBarMode = L31TopBarMode.NORMAL_56,
            providerAvailable = false,
            missingIconFiles = emptyList(),
        )
        assertFalse(noProviderRes.ok)
        assertEquals("ICON_PROVIDER_MISSING", noProviderRes.errorReason)
    }

    @Test
    fun motionSmootherSnapsOnHotSwitchAndResetsCleanly() {
        val smoother = FullscreenMotionSmoother(factor = 0.34f, snapEps = 0.25f)
        assertFalse(smoother.isActive())

        // 同代次热切入全屏（frozen=false, 100 km/h）：首帧必须直接贴合目标而非从 0 插值到 34 km/h
        smoother.update(targetSpeed = 100f, targetPower = 55f, frozen = false)
        assertEquals(100.0f, smoother.smoothSpeed, 0.001f)
        assertEquals(55.0f, smoother.smoothPower, 0.001f)
        assertFalse(smoother.isActive())

        // 稳态后车速突变：正常启动插值
        smoother.update(targetSpeed = 140f, targetPower = 80f, frozen = false)
        assertEquals(113.6f, smoother.smoothSpeed, 0.01f)
        assertTrue(smoother.isActive())

        // 插值中 reset() 立即停动，且再次热切入仍直接贴合实时车速
        smoother.reset()
        assertFalse(smoother.isActive())
        smoother.update(targetSpeed = 100f, targetPower = -20f, frozen = false)
        assertEquals(100.0f, smoother.smoothSpeed, 0.001f)
        assertEquals(-20.0f, smoother.smoothPower, 0.001f)
        assertFalse(smoother.isActive())
    }

    @Test
    fun smoothingQueriesOnlyTheActiveRendererOnce() {
        for (active in ActiveRenderKind.values()) {
            for (expected in listOf(false, true)) {
                val queried = mutableListOf<ActiveRenderKind>()
                fun query(kind: ActiveRenderKind): Boolean {
                    queried.add(kind)
                    return if (kind == active) expected else !expected
                }

                val actual = ThemeCanvasRenderer.resolveSmoothingActive(
                    activeKind = active,
                    legacySmoothing = { query(ActiveRenderKind.LEGACY) },
                    l31Smoothing = { query(ActiveRenderKind.L31) },
                    fullscreenSmoothing = { query(ActiveRenderKind.FULLSCREEN_AMAP) },
                )
                assertEquals(listOf(active), queried)
                assertEquals(expected, actual)
            }
        }
    }

    @Test
    fun transitionFrameCenterCropCentersAndPreservesAspectRatio() {
        val dstRatio = 1280f / 480f

        // 偏高过渡帧 496×288：水平铺满，上下对称裁切并保持 8:3 宽高比
        val taller = F510sFullscreenAmapLogic.computeMapCropRect(496, 288)
        assertFalse(taller.isExactFullFrame)
        assertEquals(0, taller.left)
        assertEquals(496, taller.right)
        assertTrue(taller.top >= 0 && taller.bottom <= 288)
        assertEquals(taller.top, 288 - taller.bottom)
        val tallerRatio = (taller.right - taller.left).toFloat() / (taller.bottom - taller.top).toFloat()
        assertEquals(dstRatio, tallerRatio, 0.02f)

        // 偏宽过渡帧 2560×480：垂直铺满，左右对称裁切并保持 8:3 宽高比
        val wider = F510sFullscreenAmapLogic.computeMapCropRect(2560, 480)
        assertFalse(wider.isExactFullFrame)
        assertEquals(0, wider.top)
        assertEquals(480, wider.bottom)
        assertTrue(wider.left >= 0 && wider.right <= 2560)
        assertEquals(wider.left, 2560 - wider.right)
        val widerRatio = (wider.right - wider.left).toFloat() / (wider.bottom - wider.top).toFloat()
        assertEquals(dstRatio, widerRatio, 0.02f)

        // 标准 1280×480 帧：1:1 直绘零裁切
        val exact = F510sFullscreenAmapLogic.computeMapCropRect(1280, 480)
        assertTrue(exact.isExactFullFrame)
        assertEquals(0, exact.left)
        assertEquals(0, exact.top)
        assertEquals(1280, exact.right)
        assertEquals(480, exact.bottom)

        // 同比例缩放帧（640×240）整帧缩放不裁切，非法 <=0 尺寸安全钳位不崩
        val scaled = F510sFullscreenAmapLogic.computeMapCropRect(640, 240)
        assertFalse(scaled.isExactFullFrame)
        assertEquals(FullscreenCropRect(0, 0, 640, 240, isExactFullFrame = false), scaled)
        val safeDegenerate = F510sFullscreenAmapLogic.computeMapCropRect(0, -10)
        assertEquals(FullscreenCropRect(0, 0, 1, 1, isExactFullFrame = false), safeDegenerate)
    }

    @Test
    fun fullscreenTransparentGaugeAnchorAndScrimBoundsAlignWithM5Shell() {
        // 独立全屏 LIVE 透明表盘（tracksOnly 360×360）锚点与左翼表心精准对齐，不侵占中央道路
        assertEquals(180f, L31AuroraWingRenderer.LEFT_WING_TEX_HALF, 0.001f)
        assertEquals(16f, L31AuroraWingRenderer.TRACK_LEFT, 0.001f)
        assertEquals(98f, L31AuroraWingRenderer.TRACK_TOP, 0.001f)
        assertEquals(L31AuroraWingLogic.WING_CX - 180f, L31AuroraWingRenderer.TRACK_LEFT, 0.001f)
        assertEquals(L31AuroraWingLogic.WING_CY - 180f, L31AuroraWingRenderer.TRACK_TOP, 0.001f)
        val gaugeRightEdge = L31AuroraWingRenderer.TRACK_LEFT + L31AuroraWingRenderer.LEFT_WING_TEX_HALF * 2f
        assertTrue(gaugeRightEdge < L31AuroraWingLogic.CENTER_LEFT)

        // 四区暗幕与 M5 壳体几何锚点完全咬合，零偏移退化
        val scrims = F510sFullscreenAmapLogic.scrims(topPct = 68, sidePct = 64)
        assertEquals(L31AuroraWingLogic.CENTER_LEFT, scrims.left.stops.last(), 0.001f)
        val wingHaloRight = L31AuroraWingLogic.WING_CX + L31AuroraWingLogic.WING_RADIUS
        assertTrue(wingHaloRight <= scrims.left.stops.last())
        assertTrue(scrims.right.stops.first() <= L31AuroraWingLogic.CENTER_RIGHT)
        assertTrue(scrims.right.stops.first() < L31AuroraWingLogic.ENERGY_X)
        assertEquals(L31AuroraWingLogic.CENTER_CONTENT_BOTTOM, scrims.footer.stops.first(), 0.001f)
        assertTrue(L31AuroraWingLogic.ODO_BASELINE_Y in scrims.footer.stops.first()..scrims.footer.stops.last())

        // 底部里程暗幕中轴挖空严格以 640px 对称，正中车标道路完全透明透出
        val mask = scrims.footerMask
        assertEquals(640f, (mask.stops[0] + mask.stops[3]) / 2f, 0.001f)
        assertEquals(640f, (mask.stops[1] + mask.stops[2]) / 2f, 0.001f)
        assertEquals(0, mask.colors[1])
        assertEquals(0, mask.colors[2])

        // 全屏 LIVE 下强制夜间高对比前景材质并保留金/蓝双色调；失帧回退即恢复日间 M5Tokens
        for (tone in listOf(L31ColorTone.GOLD, L31ColorTone.BLUE)) {
            val liveDay = L31AuroraWingLogic.resolvePaletteDay(isDay = true, fullscreenLive = true)
            val fallbackDay = L31AuroraWingLogic.resolvePaletteDay(isDay = true, fullscreenLive = false)
            val livePalette = L31AuroraWingPalette.resolve(tone, liveDay)
            val fallbackPalette = L31AuroraWingPalette.resolve(tone, fallbackDay)
            assertFalse(livePalette.m5.day)
            assertTrue(fallbackPalette.m5.day)
            assertSame(M5Tokens.forId(livePalette.id), livePalette.m5)
            assertSame(M5Tokens.forId(fallbackPalette.id), fallbackPalette.m5)
            assertNotEquals(livePalette.m5.ink, fallbackPalette.m5.ink)
        }
        assertNotEquals(
            L31AuroraWingPalette.resolve(L31ColorTone.GOLD, isDay = false).m5.N,
            L31AuroraWingPalette.resolve(L31ColorTone.BLUE, isDay = false).m5.N,
        )
    }

    @Test
    fun fullscreenCenterDispatchAndFallbackZeroRegression() {
        // 全屏 LIVE 期间中央舞台一律透出全幅道路（不被原生车模或嵌入式视口遮挡）
        for (stage in L31StageMode.values()) {
            assertEquals(
                CenterDispatch.FULLSCREEN_ROAD,
                L31AuroraWingRenderer.resolveCenterDispatch(
                    isNavVectorMode = false,
                    stageMode = stage,
                    fullscreenLive = true,
                    hasMapFrame = true,
                ),
            )
        }

        // 全屏断流失帧（fullscreenLive=false, hasMapFrame=false）平滑回退原生舞台且绝不误入 LIVE_MAP_VIEWPORT
        assertEquals(
            CenterDispatch.S2_MUSIC,
            L31AuroraWingRenderer.resolveCenterDispatch(
                isNavVectorMode = false,
                stageMode = L31StageMode.S2,
                fullscreenLive = false,
                hasMapFrame = false,
            ),
        )
        for (stage in listOf(
            L31StageMode.S1,
            L31StageMode.S3,
            L31StageMode.S4,
            L31StageMode.S5_NAV,
            L31StageMode.S5_FULL,
            L31StageMode.S6,
        )) {
            assertEquals(
                CenterDispatch.S1_CAR,
                L31AuroraWingRenderer.resolveCenterDispatch(
                    isNavVectorMode = false,
                    stageMode = stage,
                    fullscreenLive = false,
                    hasMapFrame = false,
                ),
            )
        }

        // 非全屏嵌入式地图有帧时保持 LIVE_MAP_VIEWPORT
        for (stage in listOf(L31StageMode.S3, L31StageMode.S4, L31StageMode.S5_NAV)) {
            assertEquals(
                CenterDispatch.LIVE_MAP_VIEWPORT,
                L31AuroraWingRenderer.resolveCenterDispatch(
                    isNavVectorMode = false,
                    stageMode = stage,
                    fullscreenLive = false,
                    hasMapFrame = true,
                ),
            )
        }

        // 冻结态与极值钳位保护
        val smoother = FullscreenMotionSmoother()
        smoother.update(targetSpeed = 60f, targetPower = 20f, frozen = false)
        smoother.update(targetSpeed = 260f, targetPower = -150f, frozen = true)
        assertEquals(180f, smoother.smoothSpeed, 0.001f)
        assertEquals(-100f, smoother.smoothPower, 0.001f)
        assertFalse(smoother.isActive())
        smoother.update(targetSpeed = -50f, targetPower = 150f, frozen = true)
        assertEquals(0f, smoother.smoothSpeed, 0.001f)
        assertEquals(100f, smoother.smoothPower, 0.001f)
    }

    @Test
    fun fullscreenLiveAppliesAndClearsShadowForBothBodyAndSpeedText() {
        assertEquals(2.75f, L31AuroraWingRenderer.LIVE_TEXT_SHADOW_RADIUS, 0f)
        assertEquals(0f, L31AuroraWingRenderer.LIVE_TEXT_SHADOW_DX, 0f)
        assertEquals(1f, L31AuroraWingRenderer.LIVE_TEXT_SHADOW_DY, 0f)
        assertEquals(0xD9000000.toInt(), L31AuroraWingRenderer.LIVE_TEXT_SHADOW_COLOR)

        data class FakePaint(
            var hasShadow: Boolean = false,
            var applyCount: Int = 0,
            var clearCount: Int = 0,
            var radius: Float = 0f,
            var dx: Float = 0f,
            var dy: Float = 0f,
            var color: Int = 0,
        )

        val body = FakePaint()
        val speed = FakePaint()
        var drew = false

        // 全屏 LIVE：普通文本画笔与左翼车速画笔均施加深色保护投影，并在绘制结束后清理。
        L31AuroraWingRenderer.withLiveTextShadowPair(
            fullscreenLive = true,
            textTarget = body,
            speedTarget = speed,
            applyShadow = { p, r, dx, dy, c ->
                p.hasShadow = true
                p.applyCount++
                p.radius = r
                p.dx = dx
                p.dy = dy
                p.color = c
            },
            clearShadow = { p ->
                p.hasShadow = false
                p.clearCount++
            },
        ) {
            drew = true
            assertTrue(body.hasShadow)
            assertTrue(speed.hasShadow)
            assertEquals(2.75f, speed.radius, 0f)
            assertEquals(0f, speed.dx, 0f)
            assertEquals(1f, speed.dy, 0f)
            assertEquals(0xD9000000.toInt(), speed.color)
        }
        assertTrue(drew)
        assertFalse(body.hasShadow)
        assertFalse(speed.hasShadow)
        assertEquals(1, body.applyCount)
        assertEquals(1, body.clearCount)
        assertEquals(1, speed.applyCount)
        assertEquals(1, speed.clearCount)

        // 异常路径：即使绘制体抛出异常，两支画笔的投影状态也必须彻底清除。
        var caught = false
        try {
            L31AuroraWingRenderer.withLiveTextShadowPair(
                fullscreenLive = true,
                textTarget = body,
                speedTarget = speed,
                applyShadow = { p, _, _, _, _ ->
                    p.hasShadow = true
                    p.applyCount++
                },
                clearShadow = { p ->
                    p.hasShadow = false
                    p.clearCount++
                },
            ) {
                assertTrue(body.hasShadow)
                assertTrue(speed.hasShadow)
                throw IllegalStateException("simulated draw failure")
            }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse(body.hasShadow)
        assertFalse(speed.hasShadow)
        assertEquals(2, body.applyCount)
        assertEquals(2, body.clearCount)
        assertEquals(2, speed.applyCount)
        assertEquals(2, speed.clearCount)

        // 非全屏模式（普通 L3.1 / M5 矢量导航）：零阴影施加与清理调用。
        val nonLiveBody = FakePaint()
        val nonLiveSpeed = FakePaint()
        L31AuroraWingRenderer.withLiveTextShadowPair(
            fullscreenLive = false,
            textTarget = nonLiveBody,
            speedTarget = nonLiveSpeed,
            applyShadow = { p, _, _, _, _ ->
                p.hasShadow = true
                p.applyCount++
            },
            clearShadow = { p ->
                p.hasShadow = false
                p.clearCount++
            },
        ) {
            assertFalse(nonLiveBody.hasShadow)
            assertFalse(nonLiveSpeed.hasShadow)
        }
        assertEquals(0, nonLiveBody.applyCount)
        assertEquals(0, nonLiveBody.clearCount)
        assertEquals(0, nonLiveSpeed.applyCount)
        assertEquals(0, nonLiveSpeed.clearCount)
    }

    @Test
    fun buildProjectedArrowPathEarlyExitsBeforeInitDrawingOnInvalidInputs() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val outPath = alloc.invoke(unsafe, Path::class.java) as Path
        val outlinePath = alloc.invoke(unsafe, Path::class.java) as Path

        val geom = NavLaneGeometry()
        val drawingDelegate = NavLaneGeometry::class.java
            .getDeclaredField("drawing\$delegate")
            .apply { isAccessible = true }
            .get(geom) as Lazy<*>
        val road = NavRoadGeometry().apply {
            sample(
                left = NavRoadGeometry.DEFAULT_LEFT,
                top = NavRoadGeometry.DEFAULT_TOP,
                right = NavRoadGeometry.DEFAULT_RIGHT,
                bottom = NavRoadGeometry.DEFAULT_BOTTOM,
                noseY = NavCarPose.NOSE_Y,
                bend = 0f,
                laneCount = 3,
            )
        }

        // 1. HIDDEN 有效宽度早退，不触发 Drawing() 初始化
        assertFalse(
            geom.buildProjectedArrowPath(
                road = road,
                laneIndex = 0,
                laneCount = 3,
                iconId = 0,
                topY = NavLaneGeometry.DEFAULT_ARROW_TOP_Y,
                bottomY = NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y,
                effectiveWidthPx = F510sNavRoadCanvas.MIN_ARROW_EFFECTIVE_WIDTH_PX - 1f,
                outPath = outPath,
                outlineOut = outlinePath,
                advised = true,
            ),
        )
        assertFalse(drawingDelegate.isInitialized())

        // 2. 未知图标早退，不触发 Drawing() 初始化
        assertFalse(
            geom.buildProjectedArrowPath(
                road = road,
                laneIndex = 0,
                laneCount = 3,
                iconId = 99,
                topY = NavLaneGeometry.DEFAULT_ARROW_TOP_Y,
                bottomY = NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y,
                effectiveWidthPx = 48f,
                outPath = outPath,
                outlineOut = outlinePath,
                advised = false,
            ),
        )
        assertFalse(drawingDelegate.isInitialized())

        // 3. prepare 几何非法（越界车道 / 倒置纵坐标）早退，同样不触发 Drawing() 初始化
        assertFalse(
            geom.buildProjectedArrowPath(
                road = road,
                laneIndex = 3,
                laneCount = 3,
                iconId = 0,
                topY = NavLaneGeometry.DEFAULT_ARROW_TOP_Y,
                bottomY = NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y,
                effectiveWidthPx = 48f,
                outPath = outPath,
                outlineOut = outlinePath,
                advised = false,
            ),
        )
        assertFalse(
            geom.buildProjectedArrowPath(
                road = road,
                laneIndex = 0,
                laneCount = 3,
                iconId = 0,
                topY = NavLaneGeometry.DEFAULT_ARROW_BOTTOM_Y,
                bottomY = NavLaneGeometry.DEFAULT_ARROW_TOP_Y,
                effectiveWidthPx = 48f,
                outPath = outPath,
                outlineOut = outlinePath,
                advised = false,
            ),
        )
        assertFalse(drawingDelegate.isInitialized())
    }
}
