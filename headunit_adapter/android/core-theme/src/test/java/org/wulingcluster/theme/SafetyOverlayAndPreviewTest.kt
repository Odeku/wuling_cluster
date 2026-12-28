package org.wulingcluster.theme

import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.StandardVehicleState

class SafetyOverlayAndPreviewTest {
    private val expectedKeys: Set<String> = setOf(
        // 原 42 项逻辑顶灯
        "side_marker", "low_beam", "rear_fog", "front_fog", "turn_left", "turn_right",
        "door_open", "hood_open", "trunk_open", "charging_line", "charging_status", "soc_low",
        "batt_12v_fault", "batt_heat", "power_recycle", "epb_work", "epb_fault", "avh_work",
        "avh_fault", "power_limit", "insulated_fault", "evp_fault", "eps_fault", "tire_pressure",
        "abs_fault", "brake_system", "thermal_runaway", "motor_overheat", "vehicle_fault",
        "airbag", "seat_belt", "seat_belt2", "antitheft", "lam_off", "esc_work", "esc_off",
        "hv_ready", "engine_fault", "eng_oil_prs", "water_overheat", "gpf_warn", "trans_mlf",
        // 新增 3 项
        "high_beam", "hdc", "adas_collision",
    )

    @Test
    fun fortyFiveSlotsCoverAllKeysWithoutDuplicatesOrOverlaps() {
        val slots = F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS
        assertEquals(45, slots.size)
        assertEquals(expectedKeys, slots.map { it.key }.toSet())
        assertEquals(45, slots.map { it.key }.distinct().size)

        val row1 = slots.filter { it.row == 1 }
        val row2 = slots.filter { it.row == 2 }
        assertEquals(18, row1.size)
        assertEquals(27, row2.size)
        assertEquals(4, row2.count { it.group == 1 })
        assertEquals(6, row2.count { it.group == 2 })
        assertEquals(10, row2.count { it.group == 3 })
        assertEquals(7, row2.count { it.group == 4 })

        for (slot in slots) {
            assertTrue("标签非空 ${slot.key}", slot.label.isNotBlank())
            assertTrue("PNG 文件名 ${slot.defaultIconFile}", slot.defaultIconFile.endsWith(".png"))
            assertTrue("左边界 ${slot.key}", slot.x >= 0)
            assertTrue("上边界 ${slot.key}", slot.y >= 0)
            assertTrue("右边界 ${slot.key}", slot.x + slot.width <= F510sSafetyOverlayRenderer.CANVAS_WIDTH)
            assertTrue("下边界 ${slot.key}", slot.y + slot.height <= 98)
        }

        // 校验任意两槽位几何零重叠
        for (i in slots.indices) {
            val a = slots[i]
            for (j in i + 1 until slots.size) {
                val b = slots[j]
                val overlapX = a.x < b.x + b.width && a.x + a.width > b.x
                val overlapY = a.y < b.y + b.height && a.y + a.height > b.y
                assertFalse("槽位重叠: ${a.key} <-> ${b.key}", overlapX && overlapY)
            }
        }

        // 核对原厂固件特殊拼写
        val map = slots.associateBy { it.key }
        assertEquals("ICON_TrunLeft.png", map.getValue("turn_left").defaultIconFile)
        assertEquals("ICON_TrunRight.png", map.getValue("turn_right").defaultIconFile)
        assertEquals("ICON_VehicleInsulatedFalut.png", map.getValue("insulated_fault").defaultIconFile)
    }

    @Test
    fun polymorphicIconSelectionMatchesMcuStates() {
        val base = StandardVehicleState()
        assertEquals("ICON_HighBeam.png", F510sSafetyOverlayRenderer.resolveIconFileName("high_beam", base.copy(autoHighBeamMode = 0)))
        assertEquals("ICON_HighBeam.png", F510sSafetyOverlayRenderer.resolveIconFileName("high_beam", base.copy(autoHighBeamMode = 1)))
        assertEquals("ADAS_AutoHighLowBeamB.png", F510sSafetyOverlayRenderer.resolveIconFileName("high_beam", base.copy(autoHighBeamMode = 2)))

        val brakeSlot = F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS.first { it.key == "brake_system" }
        assertEquals("ICON_BrakeSystem.png", F510sSafetyOverlayRenderer.resolveIconFileName(brakeSlot, base.copy(brakeRedActive = true)))
        assertEquals(F510sSafetyOverlayRenderer.COLOR_M_RED, F510sSafetyOverlayRenderer.resolveSemanticColor(brakeSlot, base.copy(brakeRedActive = true)))
        assertEquals("ICON_BrakeSystemY.png", F510sSafetyOverlayRenderer.resolveIconFileName(brakeSlot, base.copy(brakeRedActive = false, brakeYellowActive = true)))
        assertEquals(F510sSafetyOverlayRenderer.COLOR_SEMANTIC_AMBER, F510sSafetyOverlayRenderer.resolveSemanticColor(brakeSlot, base.copy(brakeRedActive = false, brakeYellowActive = true)))

        val hdcSlot = F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS.first { it.key == "hdc" }
        assertEquals("ICON_HDC_G.png", F510sSafetyOverlayRenderer.resolveIconFileName(hdcSlot, base.copy(hdcState = 1)))
        assertEquals("ICON_HDC_G.png", F510sSafetyOverlayRenderer.resolveIconFileName(hdcSlot, base.copy(hdcState = 2)))
        assertEquals(F510sSafetyOverlayRenderer.COLOR_SEMANTIC_GREEN, F510sSafetyOverlayRenderer.resolveSemanticColor(hdcSlot, base.copy(hdcState = 2)))
        assertEquals("ICON_HDC_R.png", F510sSafetyOverlayRenderer.resolveIconFileName(hdcSlot, base.copy(hdcState = 3)))
        assertEquals(F510sSafetyOverlayRenderer.COLOR_M_RED, F510sSafetyOverlayRenderer.resolveSemanticColor(hdcSlot, base.copy(hdcState = 3)))

        val adasSlot = F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS.first { it.key == "adas_collision" }
        for (st in 1..4) {
            assertEquals("ADAS_Collision.png", F510sSafetyOverlayRenderer.resolveIconFileName(adasSlot, base.copy(adasCollisionState = st)))
            assertEquals(F510sSafetyOverlayRenderer.COLOR_SEMANTIC_AMBER, F510sSafetyOverlayRenderer.resolveSemanticColor(adasSlot, base.copy(adasCollisionState = st)))
        }
        assertEquals("ADAS_CollisionOFF.png", F510sSafetyOverlayRenderer.resolveIconFileName(adasSlot, base.copy(adasCollisionState = 5)))
        assertEquals(F510sSafetyOverlayRenderer.COLOR_SEMANTIC_GRAY, F510sSafetyOverlayRenderer.resolveSemanticColor(adasSlot, base.copy(adasCollisionState = 5)))
        assertEquals("ADAS_CollisionRed.png", F510sSafetyOverlayRenderer.resolveIconFileName(adasSlot, base.copy(adasCollisionState = 6)))
        assertEquals(F510sSafetyOverlayRenderer.COLOR_M_RED, F510sSafetyOverlayRenderer.resolveSemanticColor(adasSlot, base.copy(adasCollisionState = 6)))
    }

    @Test
    fun monotonicBlinkPeriodsAndDeadlinesAreExact() {
        val base = StandardVehicleState()
        // 转向灯与常驻灯严禁本地闪烁
        assertNull(F510sSafetyOverlayRenderer.blinkHalfPeriodMs("turn_left", base))
        assertNull(F510sSafetyOverlayRenderer.blinkHalfPeriodMs("turn_right", base))
        assertNull(F510sSafetyOverlayRenderer.blinkHalfPeriodMs("seat_belt", base))
        assertNull(F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(activeLamps = listOf("turn_left", "seat_belt")), 100L))

        // HDC: 仅 state==2 按 500ms (1Hz) 闪烁
        assertNull(F510sSafetyOverlayRenderer.blinkHalfPeriodMs("hdc", base.copy(hdcState = 1)))
        assertNull(F510sSafetyOverlayRenderer.blinkHalfPeriodMs("hdc", base.copy(hdcState = 3)))
        assertEquals(500L, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("hdc", base.copy(hdcState = 2)))
        assertTrue(F510sSafetyOverlayRenderer.isBlinkVisible(500L, 0L))
        assertTrue(F510sSafetyOverlayRenderer.isBlinkVisible(500L, 499L))
        assertFalse(F510sSafetyOverlayRenderer.isBlinkVisible(500L, 500L))
        assertFalse(F510sSafetyOverlayRenderer.isBlinkVisible(500L, 999L))
        assertTrue(F510sSafetyOverlayRenderer.isBlinkVisible(500L, 1000L))
        val hdcBlink = base.copy(hdcState = 2)
        assertEquals(500L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(hdcBlink, 0L))
        assertEquals(500L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(hdcBlink, 499L))
        assertEquals(1000L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(hdcBlink, 500L))

        // ADAS 前碰撞: 2/6=125ms, 3=250ms, 4=500ms; 1/5=不闪烁
        assertNull(F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(adasCollisionState = 1), 50L))
        assertNull(F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(adasCollisionState = 5), 50L))

        assertEquals(125L, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("adas_collision", base.copy(adasCollisionState = 2)))
        assertEquals(250L, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("adas_collision", base.copy(adasCollisionState = 3)))
        assertEquals(500L, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("adas_collision", base.copy(adasCollisionState = 4)))
        assertEquals(125L, F510sSafetyOverlayRenderer.blinkHalfPeriodMs("adas_collision", base.copy(adasCollisionState = 6)))

        assertTrue(F510sSafetyOverlayRenderer.isBlinkVisible(125L, 0L))
        assertFalse(F510sSafetyOverlayRenderer.isBlinkVisible(125L, 125L))
        assertTrue(F510sSafetyOverlayRenderer.isBlinkVisible(125L, 250L))

        assertEquals(125L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(adasCollisionState = 2), 10L))
        assertEquals(250L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(adasCollisionState = 3), 10L))
        assertEquals(500L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(adasCollisionState = 4), 10L))
        assertEquals(250L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(base.copy(adasCollisionState = 6), 125L))

        // 同时存在多档闪烁时取最早翻转时刻
        val both = base.copy(hdcState = 2, adasCollisionState = 2)
        assertEquals(125L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(both, 10L))
        assertEquals(500L, F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(both, 375L))
    }

    @Test
    fun noTakeTwelveTruncationAndDefaultPresetIsNav() {
        val allActive = StandardVehicleState(activeLamps = expectedKeys.toList())
        val labels = F510sSafetyOverlayRenderer.activeLabels(allActive)
        assertEquals(45, labels.size)

        val twoLamps = StandardVehicleState(activeLamps = listOf("seat_belt", "epb_work"))
        assertEquals(
            "点亮 2 项: 主驾安全带 · 电子驻车",
            F510sSafetyOverlayRenderer.formatActiveSummary(F510sSafetyOverlayRenderer.activeLabels(twoLamps)),
        )

        val stripItems = ThemeCanvasRenderer.layoutLampStripItems(74f, 10f, 1204f, 36f, allActive)
        assertEquals(43, stripItems.size) // 45 减掉独立槽位的左右转向灯
        for (item in stripItems) {
            assertTrue(item.left >= 74f - 0.01f)
            assertTrue(item.right <= 1204f + 0.01f)
            assertTrue(item.top >= 10f - 0.01f)
            assertTrue(item.bottom <= 36f + 0.01f)
        }

        assertEquals(BuiltInPresets.f510sAmapNavVector().manifest.id, BuiltInPresets.DEFAULT_THEME_ID)
        assertTrue(BuiltInPresets.all().none { it.manifest.id in BuiltInPresets.retiredIds })
        assertTrue(BuiltInPresets.all().any { it.manifest.id == BuiltInPresets.DEFAULT_THEME_ID })
        assertEquals(L31Constants.THEME_ID, BuiltInPresets.all().first().manifest.id)
        val profile = TargetProfile(
            "F510S",
            1280,
            480,
            listOf(0, 1, 2, 4, 5),
            mapOf("turn_left" to "左", "turn_right" to "右"),
        )
        assertTrue(BuiltInPresets.f510sOemClean().scene.problems(profile).isEmpty())
        assertTrue(BuiltInPresets.f510sL31AuroraWing().scene.problems(profile).isEmpty())
        assertTrue(BuiltInPresets.f510sAllIconsPreview().scene.problems(profile).isEmpty())
    }

    @Test
    fun legacyPresetsKeepSpeedInSafetyPassAndPreviewSpeedIsProtected() {
        val state = StandardVehicleState(speedKmh = 68)
        val legacyPresets = listOf(
            BuiltInPresets.f510sOemClean(),
            BuiltInPresets.f510sNavWide(),
            BuiltInPresets.f510sSport(),
        )
        for (preset in legacyPresets) {
            val nonSafety = preset.scene.ordered.filter { !it.topSafety && preset.scene.shown(it, state) }
            val safety = preset.scene.ordered.filter { it.topSafety && preset.scene.shown(it, state) }
            assertTrue(
                "预设 ${preset.manifest.id} 的非安全 pass 不应独吞车速",
                nonSafety.none { it.binding == "speed_kmh" && it.type == WidgetType.TEXT },
            )
            val speedNode = safety.firstOrNull { it.binding == "speed_kmh" && it.type == WidgetType.TEXT }
            assertNotNull("预设 ${preset.manifest.id} 必须保留 topSafety=true 车速节点", speedNode)
            assertTrue(
                "预设 ${preset.manifest.id} 车速节点需位于 45 槽安全顶栏下方避免被覆盖",
                speedNode!!.y >= F510sSafetyOverlayRenderer.SAFETY_BAR_HEIGHT,
            )
        }

        // 默认全屏预览主题：车速节点归属 topSafety=true 且渲染逻辑声明车速归属安全叠加 pass
        val preview = BuiltInPresets.f510sAllIconsPreview()
        assertTrue(F510sSafetyOverlayRenderer.FULLSCREEN_SPEED_IN_SAFETY_PASS)
        assertTrue(preview.scene.ordered.any { it.topSafety && it.type == WidgetType.TEXT && it.binding == "speed_kmh" })
        assertTrue(preview.scene.ordered.none { !it.topSafety && it.type == WidgetType.TEXT && it.binding == "speed_kmh" })
    }
}
