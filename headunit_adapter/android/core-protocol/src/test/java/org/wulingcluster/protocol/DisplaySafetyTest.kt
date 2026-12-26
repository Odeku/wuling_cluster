package org.wulingcluster.protocol

import java.io.DataInputStream
import java.io.EOFException
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

class DisplaySafetyTest {
    @Test
    fun heartbeatExpiryAndNewGeneration() {
        val clock = VehicleFreshness()
        val state = StandardVehicleState(uptimeMs = 900, speedKmh = 79)
        assertNull(clock.current(0))
        val e0 = clock.currentSafetyEpoch()
        assertTrue(clock.publish(state, 0))
        val first = clock.current(1)!!
        assertEquals(e0, first.safetyEpoch)
        assertTrue(clock.isSafeSample(first, e0, 1))
        assertFalse(clock.publish(state, 1500))
        assertFalse(clock.publish(state.copy(uptimeMs = 895), 1600))
        assertNotNull(clock.current(1799))
        assertNull(clock.current(1800))
        assertFalse(clock.isSafeSample(first, e0, 1800))
        assertTrue(clock.publish(state.copy(uptimeMs = 2700, speedKmh = 0), 1801))
        assertEquals(0, clock.current(1801)!!.state.speedKmh)
        assertFalse(clock.accepts(first, 1801))
        val second = clock.current(1801)!!
        val e1 = clock.bumpSafetyEpoch()
        assertNotEquals(e0, e1)
        assertFalse(clock.isSafeSample(second, e0, 1802))
        clock.reset()
        assertTrue(clock.publish(state, 1810))
        assertFalse(clock.accepts(second, 1811))
        assertTrue(clock.currentSnapshotSeq() >= 3L)
    }

    @Test
    fun wrapAndIdleHeartbeat() {
        val clock = VehicleFreshness()
        assertTrue(clock.publish(StandardVehicleState(uptimeMs = 0xfffffffeL), 0))
        assertTrue(clock.publish(StandardVehicleState(uptimeMs = 999), 1000))
        assertNotNull(clock.current(2000))
        clock.reset(keepTick = true)
        assertFalse(clock.advances(999))
        assertTrue(clock.advances(1000))
    }

    @Test
    fun lampTable45AndDecodeAllExtendedBits() {
        val table = Xg10Protocol.F510S_LAMP_TABLE
        assertEquals(45, table.size)
        assertEquals(45, table.map { it.key }.toSet().size)

        val seatBelt = table.first { it.key == "seat_belt" }
        assertEquals(2, seatBelt.word)
        assertEquals(4, seatBelt.bit)
        val epbWork = table.first { it.key == "epb_work" }
        assertEquals(1, epbWork.word)
        assertEquals(20, epbWork.bit)
        val highBeam = table.first { it.key == "high_beam" }
        assertEquals(1, highBeam.word)
        assertEquals(3, highBeam.bit)
        assertNotNull(table.firstOrNull { it.key == "hdc" })
        assertNotNull(table.firstOrNull { it.key == "adas_collision" })

        // 制动红位 18/19/31 与黄位 30 均可点亮 brake_system
        for (bit in listOf(18, 19, 30, 31)) {
            val decoded = Xg10Protocol.decodeActiveLamps(word1 = 1L shl bit, word2 = 0L)
            assertTrue("bit $bit should light brake_system", "brake_system" in decoded)
        }

        // 远光灯 + 电子驻车 + 主驾安全带 + HDC 绿1Hz + 前碰撞预警黄/红
        val w1 = (1L shl 3) or (1L shl 20)
        val w2 = (1L shl 4) or (2L shl 22)
        val lampsOn =
            Xg10Protocol.decodeActiveLamps(
                word1 = w1,
                word2 = w2,
                adasCollisionState = 6,
            )
        assertEquals(setOf("high_beam", "epb_work", "seat_belt", "hdc", "adas_collision"), lampsOn)

        // adasCollisionState == 0 或 7 不点亮 adas_collision；hdcState == 0 不点亮 hdc
        val lampsOff =
            Xg10Protocol.decodeActiveLamps(
                word1 = 0L,
                word2 = 0L,
                adasCollisionState = 7,
                hdcState = 0,
            )
        assertTrue(lampsOff.isEmpty())
    }

    @Test
    fun severeRedAlertVsNormalPrompts() {
        val severeKeys =
            listOf("thermal_runaway", "vehicle_fault", "insulated_fault", "airbag", "motor_overheat")
        for (k in severeKeys) {
            assertTrue(
                "$k should be severe",
                Xg10Protocol.isSevereRedAlert(StandardVehicleState(activeLamps = listOf(k))),
            )
        }
        assertTrue(Xg10Protocol.isSevereRedAlert(StandardVehicleState(brakeRedActive = true)))
        assertTrue(Xg10Protocol.isSevereRedAlert(StandardVehicleState(adasCollisionState = 6)))

        // 日常提示（含 seat_belt / epb_work / door_open / 黄制动 / HDC / ADAS OFF）绝不触发极端退让红警
        val benign =
            StandardVehicleState(
                activeLamps =
                    listOf("seat_belt", "seat_belt2", "epb_work", "door_open", "brake_system", "hdc"),
                brakeRedActive = false,
                brakeYellowActive = true,
                hdcState = 3,
                adasCollisionState = 5,
            )
        assertFalse(Xg10Protocol.isSevereRedAlert(benign))
    }

    @Test
    fun standardVehicleStateJsonBackwardCompat() {
        val oldJson = """{"modelId":"F510S","speedKmh":60,"gear":"D","activeLamps":["epb_work"]}"""
        val parsedOld = StandardVehicleState.fromJson(oldJson)
        assertEquals(0, parsedOld.autoHighBeamMode)
        assertEquals(0, parsedOld.hdcState)
        assertEquals(0, parsedOld.adasCollisionState)
        assertFalse(parsedOld.brakeRedActive)
        assertFalse(parsedOld.brakeYellowActive)
        assertTrue(parsedOld.gearValid)
        assertFalse(parsedOld.unknownLampState)

        val rich =
            parsedOld.copy(
                autoHighBeamMode = 2,
                hdcState = 3,
                adasCollisionState = 6,
                brakeRedActive = true,
                brakeYellowActive = false,
                gearValid = false,
                gear = "?",
                unknownLampState = true,
            )
        val roundTrip = StandardVehicleState.fromJson(rich.toJson().toString())
        assertEquals(2, roundTrip.autoHighBeamMode)
        assertEquals(3, roundTrip.hdcState)
        assertEquals(6, roundTrip.adasCollisionState)
        assertTrue(roundTrip.brakeRedActive)
        assertFalse(roundTrip.brakeYellowActive)
        assertFalse(roundTrip.gearValid)
        assertEquals("?", roundTrip.gear)
        assertTrue(roundTrip.unknownLampState)
    }

    @Test
    fun evaluateHazardUnionAndPureStateMachineHysteresis() {
        val okLink =
            ClusterLinkSnapshot(
                port10010Connected = true,
                port10011Connected = true,
                animDone = true,
                allowDisp = true,
            )
        val okState =
            StandardVehicleState(
                allowDisp = true,
                gear = "D",
                gearValid = true,
                curPage = 0,
                activeLamps = listOf("seat_belt", "epb_work"),
            )
        // seat_belt + epb_work 正常共存不退让
        assertNull(F510sAdapter.evaluateHazardReason(okState, 1000L, okLink, receivedAtMs = 900L))
        assertNotNull(F510sAdapter.evaluateHazardReason(okState, 1000L, okLink.copy(port10010Connected = false)))
        assertNotNull(F510sAdapter.evaluateHazardReason(okState, 1000L, okLink.copy(port10011Connected = false)))
        assertEquals("VEHICLE_TIMEOUT", F510sAdapter.evaluateHazardReason(okState, 2700L, okLink, receivedAtMs = 900L))
        assertEquals("WRITE_BLOCK_TIMEOUT", F510sAdapter.evaluateHazardReason(okState, 1000L, okLink, writeInFlightAgeMs = 601L))
        assertEquals("VIDEO_ACK_TIMEOUT", F510sAdapter.evaluateHazardReason(okState, 1000L, okLink, pendingAckAgeMs = 1501L))
        assertEquals("CONSECUTIVE_DECODE_ERRORS", F510sAdapter.evaluateHazardReason(okState, 1000L, okLink, decodeErrors = 2))
        assertEquals("ALLOW_DISP_OFF", F510sAdapter.evaluateHazardReason(okState.copy(allowDisp = false), 1000L, okLink))
        assertEquals("GEAR_INVALID", F510sAdapter.evaluateHazardReason(okState.copy(gear = "?", gearValid = false), 1000L, okLink))
        assertEquals("GEAR_REVERSE", F510sAdapter.evaluateHazardReason(okState.copy(gear = "R"), 1000L, okLink))
        assertEquals("NON_ZERO_PAGE", F510sAdapter.evaluateHazardReason(okState.copy(curPage = 2), 1000L, okLink))
        assertEquals("FAULT_POPUP_7", F510sAdapter.evaluateHazardReason(okState.copy(faultPopupId = 7), 1000L, okLink))
        assertEquals("ADAS_POPUP_3", F510sAdapter.evaluateHazardReason(okState.copy(adasPopupId = 3), 1000L, okLink))
        assertEquals("UNKNOWN_LAMP_STATE", F510sAdapter.evaluateHazardReason(okState.copy(unknownLampState = true), 1000L, okLink))
        assertEquals("SEVERE_RED_ALERT", F510sAdapter.evaluateHazardReason(okState.copy(brakeRedActive = true), 1000L, okLink))
        assertEquals("OVERLAY_FAIL", F510sAdapter.evaluateHazardReason(okState, 1000L, okLink, externalYieldReason = "OVERLAY_FAIL"))

        // 6 态状态机：ACTIVE 0ms 退让 -> STOP_ACK_OK 进 COOLDOWN -> 1.5s 且 ≥2 份递增快照 -> ARMING(ready)
        var s = SafetyMachineSnapshot(state = SafetyTakeoverState.ACTIVE)
        s = F510sAdapter.stepSafetyMachine(s, "FAULT_POPUP_1", SafetyEvent.SNAPSHOT_RECEIVED, 1000L, isNewSnapshot = true)
        assertEquals(SafetyTakeoverState.YIELDING, s.state)
        assertEquals("FAULT_POPUP_1", s.yieldReason)

        s = F510sAdapter.stepSafetyMachine(s, null, SafetyEvent.STOP_ACK_OK, 1050L)
        assertEquals(SafetyTakeoverState.COOLDOWN, s.state)
        assertNull(s.clearSinceMs)

        // 快照 1（t=1100）+ 快照 2（t=2000，仅 900ms < 1500ms）仍停留在 COOLDOWN
        s = F510sAdapter.stepSafetyMachine(s, null, SafetyEvent.SNAPSHOT_RECEIVED, 1100L, isNewSnapshot = true)
        s = F510sAdapter.stepSafetyMachine(s, null, SafetyEvent.SNAPSHOT_RECEIVED, 2000L, isNewSnapshot = true)
        assertEquals(SafetyTakeoverState.COOLDOWN, s.state)

        // 中途遇危害立即归零重计
        s = F510sAdapter.stepSafetyMachine(s, "GEAR_REVERSE", SafetyEvent.SNAPSHOT_RECEIVED, 2400L, isNewSnapshot = true)
        assertEquals(SafetyTakeoverState.COOLDOWN, s.state)
        assertNull(s.clearSinceMs)
        assertEquals(0, s.clearSnapshotCount)

        // 恢复：1 份快照即使过了 1600ms 仍不放行
        s = F510sAdapter.stepSafetyMachine(s, null, SafetyEvent.SNAPSHOT_RECEIVED, 2500L, isNewSnapshot = true)
        s = F510sAdapter.stepSafetyMachine(s, null, SafetyEvent.TICK, 4100L, isNewSnapshot = false)
        assertEquals(SafetyTakeoverState.COOLDOWN, s.state)

        // 第 2 份递增快照且连续清除 ≥ 1500ms -> ARMING(recoveryReady = true)
        s = F510sAdapter.stepSafetyMachine(s, null, SafetyEvent.SNAPSHOT_RECEIVED, 4150L, isNewSnapshot = true)
        assertEquals(SafetyTakeoverState.ARMING, s.state)
        assertTrue(s.recoveryReady)
    }

    private fun connect(port: Int): Socket {
        repeat(100) {
            try {
                return Socket("127.0.0.1", port).apply { soTimeout = 2500 }
            } catch (_: java.net.ConnectException) {
                Thread.sleep(10)
            }
        }
        error("accept timeout")
    }

    private fun waitFor(test: () -> Boolean) {
        repeat(200) {
            if (test()) return
            Thread.sleep(10)
        }
        fail("expected transition did not occur")
    }

    private fun Socket.write(type: Int, seq: Int, bytes: ByteArray) {
        getOutputStream().write(Xg10Protocol.packFrame(type, seq, bytes))
        getOutputStream().flush()
    }

    private fun Socket.ack(request: Xg10Protocol.Frame, errCode: Int = Xg10Protocol.ERR_OK) {
        val bytes = ByteArray(16)
        bytes[0] = request.msgType.toByte()
        bytes[1] = errCode.toByte()
        write(Xg10Protocol.MSG_ACK, request.seq, bytes)
    }

    private fun Socket.hello(animDone: Boolean = true, allowDisp: Boolean = true) {
        val hello = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
        val flags = if (allowDisp) 0x80 else 0x00
        hello.putShort(0, 1280).putShort(2, 480).put(52, if (animDone) 1 else 0).put(53, flags.toByte())
        write(Xg10Protocol.MSG_HELLO_TELEMETRY, 1, hello.array())
    }

    private fun Socket.vehicle(
        tick: Int,
        allowDisp: Boolean = true,
        curPage: Int = 0,
        gear: Int = 'P'.code,
        word1: Long = 0L,
        word2: Long = 0L,
        faultPopupId: Int = 0,
        adasPopupId: Int = 0,
        adasCollisionState: Int = 0,
        themeAndAutoHighBeam: Int = 0x01,
    ) {
        val bb = ByteBuffer.allocate(184).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, tick)
        bb.put(8, if (allowDisp) 1 else 0)
        bb.put(9, curPage.toByte())
        bb.putShort(12, 112)
        bb.putShort(14, 56)
        bb.putInt(16 + 0x08, word1.toInt())
        bb.putInt(16 + 0x0C, word2.toInt())
        bb.put(16 + 0x3C, gear.toByte())
        bb.put(16 + 0x44, faultPopupId.toByte())
        bb.put(16 + 0x46, adasPopupId.toByte())
        bb.put(16 + 0x60, adasCollisionState.toByte())
        bb.put(16 + 0x68, themeAndAutoHighBeam.toByte())
        write(Xg10Protocol.MSG_VEHICLE_STATE, tick, bb.array())
    }

    private fun receive(input: DataInputStream, expectedType: Int): Xg10Protocol.Frame =
        Xg10Protocol.readFrame(input).also { assertEquals(expectedType, it.msgType) }

    private fun primeToActive(
        adapter: F510sAdapter,
        video: Socket,
        input: DataInputStream,
        telemetry: Socket,
        time: AtomicLong,
        baseTick: Int,
        window: VideoWindow,
        word1: Long = 0L,
        word2: Long = 0L,
        gear: Int = 'D'.code,
    ): Pair<Int, VehicleSample> {
        telemetry.vehicle(baseTick, gear = gear, word1 = word1, word2 = word2)
        waitFor { adapter.currentSample()?.state?.uptimeMs == baseTick.toLong() }
        // 尚不足 1500ms 与 2 份递增快照，不得发出 START_SESSION
        assertNull(adapter.prepareSession(window, adapter.currentSample()!!))
        time.addAndGet(800)
        telemetry.vehicle(baseTick + 800, gear = gear, word1 = word1, word2 = word2)
        waitFor { adapter.currentSample()?.state?.uptimeMs == (baseTick + 800).toLong() }
        assertNull(adapter.prepareSession(window, adapter.currentSample()!!))
        time.addAndGet(700)
        telemetry.vehicle(baseTick + 1500, gear = gear, word1 = word1, word2 = word2)
        waitFor { adapter.currentSample()?.state?.uptimeMs == (baseTick + 1500).toLong() }
        val sample = adapter.currentSample()!!
        assertNull(adapter.prepareSession(window, sample))
        val start = receive(input, Xg10Protocol.MSG_START_SESSION)
        video.ack(start)
        waitFor {
            adapter.currentLink().sessionReady &&
                adapter.currentSafetyStatus().state == SafetyTakeoverState.ACTIVE
        }
        return start.seq to sample
    }

    @Test
    fun sameSocketReconfigureDropLateAckAndFallback() {
        val time = AtomicLong(1100)
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                time::get,
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        val pip = VideoWindow(ClusterOutputMode.OEM_PIP, 320, 48, 640, 384)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                val input = DataInputStream(video.getInputStream())
                video.hello()
                waitFor { adapter.currentLink().animDone }
                assertNull(adapter.currentSample())
                connect(ports.second).use { telemetry ->
                    val (oneSeq, sample1) =
                        primeToActive(adapter, video, input, telemetry, time, 100, full)
                    assertEquals(oneSeq, adapter.prepareSession(full, sample1))

                    // 切窗触发 YIELDING -> 发单次 STOP_SESSION
                    assertNull(adapter.prepareSession(pip, sample1))
                    val stop = receive(input, Xg10Protocol.MSG_STOP_SESSION)
                    // 迟到旧 START ACK 必须忽略
                    video.ack(Xg10Protocol.Frame(Xg10Protocol.MSG_START_SESSION, 0, oneSeq, ByteArray(0)))
                    assertNull(adapter.prepareSession(pip, sample1))
                    video.ack(stop)
                    waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN }

                    val (twoSeq, sample2) =
                        primeToActive(adapter, video, input, telemetry, time, 2000, pip)
                    assertFalse(adapter.sendVideoFrame(oneSeq, sample2, ByteArray(256)))
                    assertFalse(adapter.keepAlive(oneSeq, sample2))
                    assertFalse(adapter.keepAlive(twoSeq, sample2))
                    val jpeg = ByteArray(256) { it.toByte() }
                    assertFalse(adapter.sendVideoFrame(twoSeq, sample2, jpeg, length = 300))
                    assertTrue(adapter.sendVideoFrame(twoSeq, sample2, jpeg, length = 217))
                    val first = receive(input, Xg10Protocol.MSG_VIDEO_MJPEG)
                    assertArrayEquals(jpeg.copyOf(217), first.payload)
                    assertEquals(Xg10Protocol.FLAG_WANT_ACK, first.flags)
                    assertFalse(adapter.keepAlive(twoSeq, sample2))
                    video.ack(first)
                    waitFor { adapter.keepAlive(twoSeq, sample2) }
                    val ping = receive(input, Xg10Protocol.MSG_PING)
                    assertEquals(0, ping.payload.size)
                    video.ack(ping)

                    // 超时 1800ms 立刻退让发单次 STOP_SESSION
                    time.addAndGet(1800)
                    assertFalse(adapter.keepAlive(twoSeq, sample2))
                    assertFalse(adapter.sendVideoFrame(twoSeq, sample2, ByteArray(256)))
                    video.ack(receive(input, Xg10Protocol.MSG_STOP_SESSION))
                    waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN }

                    // 回放旧 tick 不续租
                    telemetry.vehicle(100)
                    assertNull(adapter.currentSample())

                    val (threeSeq, sample3) =
                        primeToActive(adapter, video, input, telemetry, time, 5000, full)
                    assertTrue(adapter.isSafeToSend(sample3.safetyEpoch))
                    assertEquals(threeSeq, adapter.prepareSession(full, sample3))
                }
                receive(input, Xg10Protocol.MSG_STOP_SESSION)
                assertNull(adapter.currentSample())
            }
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun illegalGearExtendedLampsAndNormalSeatBeltEpbStayActive() {
        val time = AtomicLong(1000)
        val states = CopyOnWriteArrayList<StandardVehicleState>()
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {
                        states.add(state)
                    }

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                time::get,
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                val input = DataInputStream(video.getInputStream())
                video.hello()
                waitFor { adapter.currentLink().animDone }
                connect(ports.second).use { telemetry ->
                    // 非法挡位字节 0x00 与 'X' 必须输出 "?" 且 gearValid=false，拒接
                    telemetry.vehicle(100, gear = 0x00)
                    waitFor { states.size == 1 }
                    assertEquals("?", states[0].gear)
                    assertFalse(states[0].gearValid)
                    assertEquals(SafetyTakeoverState.OEM, adapter.currentSafetyStatus().state)
                    assertEquals("GEAR_INVALID", adapter.currentSafetyStatus().yieldReason)

                    telemetry.vehicle(200, gear = 'X'.code)
                    waitFor { states.size == 2 }
                    assertEquals("?", states[1].gear)
                    assertFalse(states[1].gearValid)

                    // seat_belt (W2 bit4) + epb_work (W1 bit20) 正常行驶不退让，可顺利进入 ACTIVE
                    val (session, sample) =
                        primeToActive(
                            adapter,
                            video,
                            input,
                            telemetry,
                            time,
                            1000,
                            full,
                            word1 = 1L shl 20,
                            word2 = 1L shl 4,
                            gear = 'D'.code,
                        )
                    assertTrue(sample.state.hasLamp("seat_belt"))
                    assertTrue(sample.state.hasLamp("epb_work"))
                    assertTrue(adapter.isSafeToSend(sample.safetyEpoch))

                    // 注入多态灯与极端红警（brakeRed + autoHighBeam=2 + hdc=2 + adasCollision=6）
                    val severeIdx = states.size
                    telemetry.vehicle(
                        3000,
                        gear = 'D'.code,
                        word1 = (1L shl 18) or (1L shl 20),
                        word2 = (1L shl 4) or (2L shl 22),
                        adasCollisionState = 6,
                        themeAndAutoHighBeam = 0x81,
                    )
                    waitFor { states.size > severeIdx }
                    val severe = states.last()
                    assertEquals(2, severe.autoHighBeamMode)
                    assertEquals(2, severe.hdcState)
                    assertEquals(6, severe.adasCollisionState)
                    assertTrue(severe.brakeRedActive)
                    assertFalse(severe.brakeYellowActive)
                    assertFalse(severe.unknownLampState)
                    assertTrue(Xg10Protocol.isSevereRedAlert(severe))
                    // 0ms 零防抖退让并撤销 safetyEpoch
                    assertFalse(adapter.isSafeToSend(sample.safetyEpoch))
                    assertFalse(adapter.sendVideoFrame(session, sample, ByteArray(128)))
                    assertEquals(SafetyTakeoverState.YIELDING, adapter.currentSafetyStatus().state)
                    video.ack(receive(input, Xg10Protocol.MSG_STOP_SESSION))
                    waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN }

                    // 未知灯态 adasCollisionState == 7
                    val unknownIdx = states.size
                    telemetry.vehicle(3500, gear = 'D'.code, adasCollisionState = 7)
                    waitFor { states.size > unknownIdx }
                    assertTrue(states.last().unknownLampState)
                    assertEquals("UNKNOWN_LAMP_STATE", adapter.currentSafetyStatus().yieldReason)
                }
            }
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun zeroDebounceYieldOnPopupReverseNonZeroPageAndAllowDispNoAutoReopen() {
        val time = AtomicLong(2000)
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                time::get,
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                val input = DataInputStream(video.getInputStream())
                // 原厂手势关闭 allowDisp=false 时绝不自动反开 SET_GATE(true)
                video.hello(animDone = true, allowDisp = false)
                waitFor { adapter.currentLink().animDone }
                connect(ports.second).use { telemetry ->
                    telemetry.vehicle(100, allowDisp = false)
                    time.addAndGet(1600)
                    telemetry.vehicle(1700, allowDisp = false)
                    Thread.sleep(120)
                    assertEquals(0, input.available())
                    assertEquals(SafetyTakeoverState.OEM, adapter.currentSafetyStatus().state)
                    assertEquals("ALLOW_DISP_OFF", adapter.currentSafetyStatus().yieldReason)

                    // 显式开启 allowDisp 后进入 ACTIVE，再测弹窗 / R 挡 / 非页 0 零防抖退让
                    video.hello(animDone = true, allowDisp = true)
                    waitFor { adapter.currentLink().allowDisp }

                    val triggers: List<Pair<String, (Int) -> Unit>> =
                        listOf(
                            "FAULT_POPUP_5" to { t -> telemetry.vehicle(t, faultPopupId = 5) },
                            "ADAS_POPUP_2" to { t -> telemetry.vehicle(t, adasPopupId = 2) },
                            "GEAR_REVERSE" to { t -> telemetry.vehicle(t, gear = 'R'.code) },
                            "NON_ZERO_PAGE" to { t -> telemetry.vehicle(t, curPage = 2) },
                        )
                    var tick = 3000
                    for ((expectedReason, fire) in triggers) {
                        val (session, sample) =
                            primeToActive(adapter, video, input, telemetry, time, tick, full)
                        val epochBefore = sample.safetyEpoch
                        tick += 2000
                        time.addAndGet(200)
                        fire(tick)
                        val stop = receive(input, Xg10Protocol.MSG_STOP_SESSION)
                        assertTrue(adapter.currentSafetyStatus().safetyEpoch > epochBefore)
                        assertFalse(adapter.isSafeToSend(epochBefore))
                        assertFalse(adapter.sendVideoFrame(session, sample, ByteArray(128)))
                        assertEquals(expectedReason, adapter.currentSafetyStatus().yieldReason)
                        video.ack(stop)
                        waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN }
                        tick += 1000
                    }

                    // 外部 triggerSafetyYield（如安全顶栏绘制异常）同样零防抖退让
                    val (_, extSample) =
                        primeToActive(adapter, video, input, telemetry, time, tick, full)
                    adapter.triggerSafetyYield("OVERLAY_FAIL")
                    val extStop = receive(input, Xg10Protocol.MSG_STOP_SESSION)
                    assertFalse(adapter.isSafeToSend(extSample.safetyEpoch))
                    assertEquals("OVERLAY_FAIL", adapter.currentSafetyStatus().yieldReason)
                    video.ack(extStop)
                    waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN }
                }
            }
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun decodeErrorsAckTimeoutAndWriteBlockEpochIsolation() {
        val time = AtomicLong(3000)
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                time::get,
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                val input = DataInputStream(video.getInputStream())
                video.hello()
                waitFor { adapter.currentLink().animDone }
                connect(ports.second).use { telemetry ->
                    val (s1, sample1) =
                        primeToActive(adapter, video, input, telemetry, time, 100, full)

                    // 第 1 次解码错误不熔断，ERR_VBUF_BUSY 清零连续计数
                    assertTrue(adapter.sendVideoFrame(s1, sample1, ByteArray(128), wantAck = true))
                    val f1 = receive(input, Xg10Protocol.MSG_VIDEO_MJPEG)
                    video.ack(f1, Xg10Protocol.ERR_DECODE_FAIL)
                    waitFor { adapter.currentSafetyStatus().consecutiveDecodeErrors == 1 }
                    assertEquals(SafetyTakeoverState.ACTIVE, adapter.currentSafetyStatus().state)

                    assertTrue(adapter.sendVideoFrame(s1, sample1, ByteArray(128), wantAck = true))
                    val f2 = receive(input, Xg10Protocol.MSG_VIDEO_MJPEG)
                    video.ack(f2, Xg10Protocol.ERR_VBUF_BUSY)
                    waitFor { adapter.currentSafetyStatus().consecutiveDecodeErrors == 0 }

                    // 连续 2 次解码错误立即熔断
                    assertTrue(adapter.sendVideoFrame(s1, sample1, ByteArray(128), wantAck = true))
                    val f3 = receive(input, Xg10Protocol.MSG_VIDEO_MJPEG)
                    video.ack(f3, Xg10Protocol.ERR_DECODE_FAIL)
                    waitFor { adapter.currentSafetyStatus().consecutiveDecodeErrors == 1 }

                    assertTrue(adapter.sendVideoFrame(s1, sample1, ByteArray(128), wantAck = true))
                    val f4 = receive(input, Xg10Protocol.MSG_VIDEO_MJPEG)
                    video.ack(f4, Xg10Protocol.ERR_DECODE_FAIL)
                    val stop = receive(input, Xg10Protocol.MSG_STOP_SESSION)
                    assertEquals(2, adapter.currentSafetyStatus().consecutiveDecodeErrors)
                    assertEquals("CONSECUTIVE_DECODE_ERRORS", adapter.currentSafetyStatus().yieldReason)
                    video.ack(stop)
                    waitFor {
                        adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN &&
                            adapter.currentSafetyStatus().consecutiveDecodeErrors == 0
                    }

                    // 视频 ACK 超时 (>1500ms) 熔断并按 connEpoch 关闭旧 Socket
                    val oldEpoch = adapter.currentConnEpoch10010()
                    val (s2, sample2) =
                        primeToActive(adapter, video, input, telemetry, time, 2500, full)
                    assertTrue(adapter.sendVideoFrame(s2, sample2, ByteArray(128), wantAck = true))
                    receive(input, Xg10Protocol.MSG_VIDEO_MJPEG)
                    time.addAndGet(1501)
                    waitFor { !adapter.currentLink().port10010Connected }
                    assertEquals("VIDEO_ACK_TIMEOUT", adapter.currentSafetyStatus().yieldReason)

                    // 重连新 10010 连接后，旧 connEpoch 的写阻塞记录不得误关新连接
                    connect(ports.first).use { video2 ->
                        val input2 = DataInputStream(video2.getInputStream())
                        video2.hello()
                        waitFor {
                            adapter.currentLink().animDone &&
                                adapter.currentConnEpoch10010() > oldEpoch
                        }
                        val newEpoch = adapter.currentConnEpoch10010()
                        adapter.markWriteInFlightForTest(oldEpoch, time.get() - 700L)
                        Thread.sleep(320)
                        assertTrue(adapter.currentLink().port10010Connected)
                        assertEquals(newEpoch, adapter.currentConnEpoch10010())

                        // 当前 connEpoch 写阻塞 > 600ms 必须强关并保留 WRITE_BLOCK_TIMEOUT 原因
                        adapter.markWriteInFlightForTest(newEpoch, time.get() - 700L)
                        waitFor { !adapter.currentLink().port10010Connected }
                        assertEquals("WRITE_BLOCK_TIMEOUT", adapter.currentSafetyStatus().yieldReason)
                        adapter.markWriteInFlightForTest(newEpoch, null)
                        val eof =
                            try {
                                Xg10Protocol.readFrame(input2)
                                false
                            } catch (_: EOFException) {
                                true
                            } catch (_: Exception) {
                                true
                            }
                        assertTrue(eof)
                    }
                }
            }
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun crossPollTelemetryTimeoutForcesYieldAndHysteresis() {
        // 1. 确定性验证 VehicleFreshness.publishChecked 跨 >1800ms 先撤销 safetyEpoch
        val freshness = VehicleFreshness()
        val e0 = freshness.currentSafetyEpoch()
        assertEquals(
            VehicleFreshness.PublishResult.PUBLISHED,
            freshness.publishChecked(StandardVehicleState(uptimeMs = 100L), 0L),
        )
        val first = freshness.current(1L)!!
        assertEquals(e0, first.safetyEpoch)
        assertEquals(
            VehicleFreshness.PublishResult.EXPIRED_THEN_PUBLISHED,
            freshness.publishChecked(StandardVehicleState(uptimeMs = 2000L), 1850L),
        )
        val after = freshness.current(1850L)!!
        assertTrue(after.safetyEpoch > e0)
        assertFalse(freshness.isSafeSample(first, e0, 1850L))
        assertTrue(freshness.isSafeSample(after, after.safetyEpoch, 1850L))

        // 2. 端到端回归：ACTIVE 态单步跨越 >1800ms 后直接注入新 10011 快照，
        //    必须立即递增 safetyEpoch、发出 STOP_SESSION，并重新满足 1500ms + >=2 份快照才恢复 ACTIVE
        val time = AtomicLong(1000L)
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                time::get,
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                val input = DataInputStream(video.getInputStream())
                video.hello()
                waitFor { adapter.currentLink().animDone }
                connect(ports.second).use { telemetry ->
                    val (session1, sample1) =
                        primeToActive(adapter, video, input, telemetry, time, 100, full)
                    val epochBefore = sample1.safetyEpoch
                    assertTrue(adapter.isSafeToSend(epochBefore))

                    // 单步跨越 >1800ms 后立即注入自身无害的新快照（绕过或抢先 200ms 监督线程）
                    time.addAndGet(1850L)
                    telemetry.vehicle(3450, gear = 'D'.code)
                    val stop = receive(input, Xg10Protocol.MSG_STOP_SESSION)
                    assertTrue(adapter.currentSafetyStatus().safetyEpoch > epochBefore)
                    assertFalse(adapter.isSafeToSend(epochBefore))
                    assertFalse(adapter.sendVideoFrame(session1, sample1, ByteArray(128)))
                    assertNotEquals(SafetyTakeoverState.ACTIVE, adapter.currentSafetyStatus().state)
                    val reason = adapter.currentSafetyStatus().yieldReason
                    assertTrue(
                        "unexpected yieldReason=$reason",
                        reason == "VEHICLE_TELEMETRY_TIMEOUT" || reason == "VEHICLE_TIMEOUT",
                    )

                    video.ack(stop)
                    waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.COOLDOWN }

                    // 仅 1 份新快照即使跨过 1600ms 也不得恢复（1600ms < 1800ms 未超时，但快照数仅 1）
                    telemetry.vehicle(4000, gear = 'D'.code)
                    waitFor { adapter.currentSample()?.state?.uptimeMs == 4000L }
                    time.addAndGet(1600L)
                    assertNull(adapter.prepareSession(full, adapter.currentSample()!!))
                    assertEquals(SafetyTakeoverState.COOLDOWN, adapter.currentSafetyStatus().state)

                    // 第 2 份递增快照到达且已连续清除 >= 1500ms，方可进入 ARMING -> STARTING -> ACTIVE
                    telemetry.vehicle(5000, gear = 'D'.code)
                    waitFor { adapter.currentSample()?.state?.uptimeMs == 5000L }
                    waitFor { adapter.currentSafetyStatus().state == SafetyTakeoverState.ARMING }
                    val sample2 = adapter.currentSample()!!
                    assertNull(adapter.prepareSession(full, sample2))
                    val start2 = receive(input, Xg10Protocol.MSG_START_SESSION)
                    video.ack(start2)
                    waitFor {
                        adapter.currentLink().sessionReady &&
                            adapter.currentSafetyStatus().state == SafetyTakeoverState.ACTIVE
                    }
                    assertNotEquals(session1, start2.seq)
                    assertTrue(sample2.safetyEpoch > epochBefore)
                    assertTrue(adapter.isSafeToSend(sample2.safetyEpoch))
                }
            }
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun blockedReceiverCannotHoldTelemetryMonitorOrKeepOldConnection() {
        val clockOffset = AtomicLong(0L)
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                { System.nanoTime() / 1_000_000L + clockOffset.get() },
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                video.receiveBufferSize = 4096
                val input = DataInputStream(video.getInputStream())
                video.hello()
                waitFor { adapter.currentLink().animDone }
                connect(ports.second).use { telemetry ->
                    val (session, sample) =
                        primeToActive(adapter, video, input, telemetry, clockOffset, 100, full)
                    val bytes = ByteArray(Xg10Protocol.MAX_JPEG_BYTES)
                    val sender =
                        thread(isDaemon = true) {
                            while (adapter.sendVideoFrame(session, sample, bytes)) {
                                // 给 10011 与监督线程让出时间片，同时保持单写入者持续写满 TCP 缓冲
                                Thread.sleep(1)
                            }
                        }
                    Thread.sleep(150)
                    telemetry.vehicle(1700, gear = 'D'.code)
                    waitFor { adapter.currentSample()?.state?.uptimeMs == 1700L }
                    assertTrue(
                        "10011 must advance before a blocked 10010 writer times out",
                        sender.isAlive,
                    )
                    // 适配 600ms 写阻塞监督超时（含 200ms 监督轮询与调度抖动余量）
                    sender.join(1600)
                    assertFalse("write timeout must release the sender", sender.isAlive)
                    waitFor { !adapter.currentLink().port10010Connected }
                    assertEquals("WRITE_BLOCK_TIMEOUT", adapter.currentSafetyStatus().yieldReason)
                    assertFalse(adapter.keepAlive(session, sample))
                }
            }
        } finally {
            adapter.stop()
        }
    }
}

