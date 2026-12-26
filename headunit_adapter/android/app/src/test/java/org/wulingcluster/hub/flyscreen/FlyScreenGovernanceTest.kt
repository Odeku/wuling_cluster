package org.wulingcluster.hub.flyscreen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.FlyFrameProfile
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.charset.StandardCharsets

class FlyScreenGovernanceTest {

    // ==================== 1. MOCK_OFFSET 所有权与跨死亡恢复 ====================

    private class InMemoryPersistence(
        var record: MockOffsetRecord? = null,
    ) : MockOffsetPersistence {
        override fun load(): MockOffsetRecord? = record
        override fun save(record: MockOffsetRecord): Boolean {
            this.record = record
            return true
        }
        override fun clear(): Boolean {
            record = null
            return true
        }
    }

    private class FakeSettingsGateway(
        var present: Boolean,
        var value: String?,
        var readOk: Boolean = true,
    ) : MockOffsetSettingsGateway {
        val putCalls = mutableListOf<String>()
        var deleteCalls = 0

        override fun readGlobal(key: String): SettingReadResult =
            if (!readOk) SettingReadResult(ok = false, exists = false, value = null)
            else SettingReadResult(ok = true, exists = present, value = if (present) value else null)

        override fun putGlobal(key: String, value: String): Boolean {
            putCalls.add(value)
            present = true
            this.value = value
            return true
        }

        override fun deleteGlobal(key: String): Boolean {
            deleteCalls++
            present = false
            value = null
            return true
        }
    }

    @Test
    fun mockOffset_originalAbsent_acquireAndRestoreDeletesKey() {
        val persistence = InMemoryPersistence()
        val settings = FakeSettingsGateway(present = false, value = null)
        val store = MockOffsetOwnershipStore(persistence, settings)

        assertTrue(store.acquire("sess-1", displayId = 10))
        assertTrue(settings.present)
        assertEquals("8", settings.value)
        assertFalse(persistence.record!!.originalPresent)
        assertNull(persistence.record!!.originalValue)

        assertTrue(store.restoreIfOwned("stop"))
        assertFalse(settings.present)
        assertEquals(1, settings.deleteCalls)
        assertNull(persistence.record)
    }

    @Test
    fun mockOffset_original13_rebuildDoesNotOverwriteOriginalValue() {
        val persistence = InMemoryPersistence()
        val settings = FakeSettingsGateway(present = true, value = "13")
        val store = MockOffsetOwnershipStore(persistence, settings)

        assertTrue(store.acquire("sess-1", displayId = 10))
        assertEquals("8", settings.value)
        assertEquals("13", persistence.record!!.originalValue)

        // 重建新 VD（displayId=12 -> offset=10）不得覆盖原值 "13"
        assertTrue(store.acquire("sess-1", displayId = 12))
        assertEquals("10", settings.value)
        assertTrue(persistence.record!!.originalPresent)
        assertEquals("13", persistence.record!!.originalValue)
        assertEquals("10", persistence.record!!.writtenValue)

        assertTrue(store.restoreIfOwned("stop"))
        assertTrue(settings.present)
        assertEquals("13", settings.value)
        assertNull(persistence.record)
    }

    @Test
    fun mockOffset_crashRecoveryOnStartup_restoresOriginalValue() {
        val dir = Files.createTempDirectory("lf_mock_offset_test").toFile()
        try {
            val file = dir.resolve("state.kv")
            val persistence1 = AtomicFileMockOffsetPersistence(file)
            val settings = FakeSettingsGateway(present = true, value = "13")
            val store1 = MockOffsetOwnershipStore(persistence1, settings)
            assertTrue(store1.acquire("sess-old", displayId = 9))
            assertEquals("7", settings.value)

            // 模拟进程重启，由新实例接管残留持久化文件
            val persistence2 = AtomicFileMockOffsetPersistence(file)
            val store2 = MockOffsetOwnershipStore(persistence2, settings)
            assertTrue(store2.cleanupStaleOnStartup())
            assertTrue(settings.present)
            assertEquals("13", settings.value)
            assertNull(persistence2.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mockOffset_crashDuringAcquirePending_stillRestoresOriginalValue() {
        val persistence = InMemoryPersistence(
            MockOffsetRecord(
                ownerSession = "sess-crash",
                originalPresent = true,
                originalValue = "0",
                writtenValue = "8",
                pendingValue = "9",
                displayId = 11,
                lifecyclePhase = MockOffsetPhase.ACQUIRING,
            ),
        )
        val settings = FakeSettingsGateway(present = true, value = "9")
        val store = MockOffsetOwnershipStore(persistence, settings)

        assertTrue(store.cleanupStaleOnStartup())
        assertEquals("0", settings.value)
        assertNull(persistence.record)
    }

    @Test
    fun mockOffset_externalTampering_doesNotOverwrite() {
        val persistence = InMemoryPersistence()
        val settings = FakeSettingsGateway(present = true, value = "13")
        val store = MockOffsetOwnershipStore(persistence, settings)

        assertTrue(store.acquire("sess-1", displayId = 10))
        assertEquals("8", settings.value)

        // 外部修改 settings 值为 "99"
        settings.value = "99"
        val putCountBefore = settings.putCalls.size

        assertTrue(store.restoreIfOwned("stop"))
        assertEquals("99", settings.value)
        assertEquals(putCountBefore, settings.putCalls.size)
        assertEquals(0, settings.deleteCalls)
        assertNull(persistence.record)
    }

    @Test
    fun mockOffset_invalidDisplayId_rejected() {
        val persistence = InMemoryPersistence()
        val settings = FakeSettingsGateway(present = true, value = "13")
        val store = MockOffsetOwnershipStore(persistence, settings)

        assertFalse(store.acquire("sess-1", displayId = 1))
        assertEquals("13", settings.value)
        assertNull(persistence.record)
    }

    @Test
    fun mockOffset_parseSettingsGetOutput_distinguishesNullAndValues() {
        val absent = MockOffsetOwnershipStore.parseSettingsGetOutput("null\n")
        assertTrue(absent.ok)
        assertFalse(absent.exists)
        assertNull(absent.value)

        val zero = MockOffsetOwnershipStore.parseSettingsGetOutput("0\n")
        assertTrue(zero.ok)
        assertTrue(zero.exists)
        assertEquals("0", zero.value)

        val thirteen = MockOffsetOwnershipStore.parseSettingsGetOutput("13\r\n")
        assertTrue(thirteen.ok)
        assertTrue(thirteen.exists)
        assertEquals("13", thirteen.value)

        val err = MockOffsetOwnershipStore.parseSettingsGetOutput("SecurityException: denied")
        assertFalse(err.ok)

        val empty = MockOffsetOwnershipStore.parseSettingsGetOutput("")
        assertFalse(empty.ok)

        val whitespace = MockOffsetOwnershipStore.parseSettingsGetOutput("  \r\n")
        assertFalse(whitespace.ok)

        val multiLine = MockOffsetOwnershipStore.parseSettingsGetOutput("13\nextra line")
        assertFalse(multiLine.ok)
    }

    // ==================== 1b. P0/P1 故障注入回归单测 ====================

    @Test
    fun mockOffset_rebuildAfterExternalModification_rejectsOverwriteAndClearsRecord() {
        val persistence = InMemoryPersistence()
        val settings = FakeSettingsGateway(present = true, value = "13")
        val store = MockOffsetOwnershipStore(persistence, settings)

        assertEquals(MockOffsetAcquireResult.ACQUIRED, store.acquireChecked("sess-1", displayId = 6))
        assertEquals("4", settings.value)
        assertEquals("13", persistence.record!!.originalValue)

        // 外部修改全局偏移 4 -> 8，随后触发重连/退避重建
        settings.value = "8"
        val putCountBefore = settings.putCalls.size

        assertEquals(
            MockOffsetAcquireResult.CONFLICT_EXTERNAL_MODIFICATION,
            store.acquireChecked("sess-1", displayId = 10),
        )
        assertEquals("8", settings.value)
        assertEquals(putCountBefore, settings.putCalls.size)
        assertNull(persistence.record)
    }

    @Test
    fun adbTimeoutAndEmptyOutput_preserveRecoveryRecord() {
        val persistence = InMemoryPersistence()
        val settings = FakeSettingsGateway(present = true, value = "13")
        val store = MockOffsetOwnershipStore(persistence, settings)
        assertTrue(store.acquire("sess-1", displayId = 10))
        assertEquals("8", settings.value)

        // 模拟 ADB 读取超时 / 空输出
        settings.readOk = false
        assertFalse(store.restoreIfOwned("stop"))
        assertNotNull(persistence.record)

        val emptyRes = MockOffsetOwnershipStore.parseSettingsGetOutput("   ")
        assertFalse(emptyRes.ok)

        // 直接验证 Adb5557Stream.readAllUntilClose 区分超时、异常断流与正常 EOF
        val streamTimeout = Adb5557Stream(localId = 1, transport = dummyUnconnectedTransport())
        streamTimeout.onOpenOkay(rid = 2)
        var gotTimeout = false
        try {
            streamTimeout.readAllUntilClose(30L)
        } catch (_: SocketTimeoutException) {
            gotTimeout = true
        }
        assertTrue(gotTimeout)

        val streamError = Adb5557Stream(localId = 2, transport = dummyUnconnectedTransport())
        streamError.onOpenOkay(rid = 3)
        streamError.onIncomingData("13\n".toByteArray(StandardCharsets.UTF_8))
        streamError.onRemoteClose(isError = true)
        var gotIoError = false
        try {
            streamError.readAllUntilClose(50L)
        } catch (_: IOException) {
            gotIoError = true
        }
        assertTrue(gotIoError)

        val streamClean = Adb5557Stream(localId = 3, transport = dummyUnconnectedTransport())
        streamClean.onOpenOkay(rid = 4)
        streamClean.onIncomingData("13\n".toByteArray(StandardCharsets.UTF_8))
        streamClean.onRemoteClose(isError = false)
        assertEquals("13\n", streamClean.readAllUntilClose(50L))
    }

    @Test
    fun recoveryGate_blocksStartOnFailureAndRecoversWithoutAmap() {
        val persistence = InMemoryPersistence(
            MockOffsetRecord(
                ownerSession = "sess-stale",
                originalPresent = true,
                originalValue = "13",
                writtenValue = "4",
                displayId = 6,
                lifecyclePhase = MockOffsetPhase.ACTIVE,
            ),
        )
        val settings = FakeSettingsGateway(present = true, value = "4", readOk = false)
        val store = MockOffsetOwnershipStore(persistence, settings)
        val gate = FlyRecoveryGate(store)

        // 5557 不可用：恢复失败硬门禁阻断新建屏，且保留残留记录
        assertFalse(gate.ensureRecoveredBeforeStart())
        assertTrue(gate.pendingOffsetRecovery)
        assertNotNull(persistence.record)

        // 停止还原再次失败同样保留待恢复状态
        gate.onStopRestoreFinished(false)
        assertTrue(gate.pendingOffsetRecovery)

        // 模拟高德离线期间 5557 恢复：独立轮询成功还原原值并放行后续建屏
        settings.readOk = true
        assertTrue(gate.pollRecoveryIfNeeded())
        assertFalse(gate.pendingOffsetRecovery)
        assertTrue(gate.startupRecoveryDone)
        assertEquals("13", settings.value)
        assertNull(persistence.record)
        assertTrue(gate.ensureRecoveredBeforeStart())
    }

    @Test
    fun frameFreshnessTracker_expiredRenderReadDoesNotBreakWatchdog() {
        val tracker = FrameFreshnessTracker(staleTimeoutMs = 3_500L)
        assertTrue(tracker.recordFrame(nowElapsedMs = 1_000L))
        assertFalse(tracker.recordFrame(nowElapsedMs = 1_000L))

        assertTrue(tracker.isRenderable(isLiveState = true, nowElapsedMs = 4_000L))
        assertFalse(tracker.isSessionStale(isLiveState = true, nowElapsedMs = 4_000L))

        // 渲染线程先读到过期帧返回 false，但不得清零 sessionLastFrameElapsedMs
        assertFalse(tracker.isRenderable(isLiveState = true, nowElapsedMs = 4_600L))
        assertEquals(1_000L, tracker.sessionLastFrameElapsedMs)

        // 控制面看门狗随后仍可按时触发停帧超时
        assertTrue(tracker.isSessionStale(isLiveState = true, nowElapsedMs = 4_600L))
        tracker.clearSession()
        assertEquals(0L, tracker.sessionLastFrameElapsedMs)
        assertFalse(tracker.isSessionStale(isLiveState = true, nowElapsedMs = 4_600L))
        // 校验默认停帧超时为 5000ms，唤醒轮次超时为 7000ms，冷启动延迟为 4000ms
        assertEquals(5_000L, FlyScreenProtocol.STALE_FRAME_TIMEOUT_MS)
        assertEquals(7_000L, FlyScreenProtocol.WAKE_ROUND_TIMEOUT_MS)
        assertEquals(4_000L, FlyScreenProtocol.AMAP_COLD_START_WAKE_DELAY_MS)
        val defaultTracker = FrameFreshnessTracker()
        defaultTracker.recordFrame(nowElapsedMs = 1_000L)
        assertTrue(defaultTracker.isRenderable(isLiveState = true, nowElapsedMs = 5_500L))
        assertFalse(defaultTracker.isSessionStale(isLiveState = true, nowElapsedMs = 5_500L))
        assertTrue(defaultTracker.isSessionStale(isLiveState = true, nowElapsedMs = 6_000L))
    }

    private fun dummyUnconnectedTransport(): Adb5557Transport {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val f = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, Adb5557Transport::class.java) as Adb5557Transport
    }

    // ==================== 2. 3 次尝试 2 档退避与代际取消 ====================

    @Test
    fun retryPolicy_threeAttemptsWithTwoBackoffTiers() {
        val policy = FlyRetryPolicy()
        assertTrue(policy.nextAttemptAllowed())

        assertEquals(1, policy.recordAttemptStarted())
        assertEquals(3_000L, policy.recordFailure())
        assertFalse(policy.exhausted)

        assertEquals(2, policy.recordAttemptStarted())
        assertEquals(10_000L, policy.recordFailure())
        assertFalse(policy.exhausted)

        assertEquals(3, policy.recordAttemptStarted())
        assertNull(policy.recordFailure())
        assertTrue(policy.exhausted)
        assertFalse(policy.nextAttemptAllowed())

        policy.reset()
        assertTrue(policy.nextAttemptAllowed())
        assertEquals(0, policy.attemptsMade)
    }

    @Test
    fun secondBroadcastGuard_requiresThreeFramesAndBlocksStaleGeneration() {
        val guard = SecondBroadcastGuard()
        guard.onNewSession(gen = 5)
        assertTrue(guard.shouldSendSecondBroadcast(5))
        assertFalse(guard.shouldSendSecondBroadcast(4))
        assertFalse(guard.shouldEnterLive(5))

        // 旧代连续收到多帧不得影响当前代
        repeat(3) { assertFalse(guard.onFrameReceived(4)) }
        assertTrue(guard.shouldSendSecondBroadcast(5))
        assertEquals(0, guard.receivedFrameCount(5))

        // 第 1 帧（初始化帧）：不进 LIVE，不取消第 2 次 10116
        assertFalse(guard.onFrameReceived(5))
        assertEquals(1, guard.receivedFrameCount(5))
        assertFalse(guard.shouldEnterLive(5))
        assertTrue(guard.shouldSendSecondBroadcast(5))

        // 第 2 帧：可进入 LIVE，但未满 3 帧仍不取消第 2 次 10116
        assertFalse(guard.onFrameReceived(5))
        assertEquals(2, guard.receivedFrameCount(5))
        assertTrue(guard.shouldEnterLive(5))
        assertTrue(guard.shouldSendSecondBroadcast(5))

        // 第 3 帧：确认持续出流，首次触发取消第 2 次 10116
        assertTrue(guard.onFrameReceived(5))
        assertEquals(3, guard.receivedFrameCount(5))
        assertFalse(guard.shouldSendSecondBroadcast(5))

        // 第 4 帧：幂等返回 false，持续保持取消状态
        assertFalse(guard.onFrameReceived(5))
        assertFalse(guard.shouldSendSecondBroadcast(5))

        // 切换到新一代后，旧代延时任务仍被阻止，新一代重新计数
        guard.onNewSession(gen = 6)
        assertFalse(guard.shouldSendSecondBroadcast(5))
        assertTrue(guard.shouldSendSecondBroadcast(6))
        assertEquals(0, guard.receivedFrameCount(6))
        assertFalse(guard.shouldEnterLive(6))
    }

    // ==================== 3. 24B 帧头校验、旧代丢弃与 Token ====================

    @Test
    fun frameHeader_24ByteLittleEndianRoundTripAndValidation() {
        val capturedNs = 0x0102_0304_0506_0708L
        val raw = FlyScreenProtocol.encodeFrameHeader(
            gen = 7,
            seq = 42,
            payloadLen = FlyScreenProtocol.FRAME_PAYLOAD_BYTES,
            capturedElapsedNs = capturedNs,
        )
        assertEquals(24, raw.size)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x4D444332, bb.int)
        assertEquals(7, bb.int)
        assertEquals(42, bb.int)
        assertEquals(571_392, bb.int)
        assertEquals(capturedNs, bb.long)

        val decoded = FlyScreenProtocol.decodeFrameHeader(raw, expectedGen = 7)
        assertNotNull(decoded)
        assertEquals(7, decoded!!.gen)
        assertEquals(42, decoded.seq)
        assertEquals(571_392, decoded.payloadLen)
        assertEquals(capturedNs, decoded.capturedElapsedNs)

        // 旧代丢弃
        assertNull(FlyScreenProtocol.decodeFrameHeader(raw, expectedGen = 8))
        assertNotNull(FlyScreenProtocol.parseFrameHeader(raw))

        // 错误 magic
        val badMagic = raw.copyOf()
        badMagic[0] = 0x00
        assertNull(FlyScreenProtocol.parseFrameHeader(badMagic))

        // 错误 payloadLen
        val badLen = FlyScreenProtocol.encodeFrameHeader(7, 42, 1024, capturedNs)
        assertNull(FlyScreenProtocol.parseFrameHeader(badLen))

        // 非法 gen / seq / 长度 / 负时间戳
        assertNull(FlyScreenProtocol.parseFrameHeader(ByteArray(20)))
        assertNull(FlyScreenProtocol.parseFrameHeader(FlyScreenProtocol.encodeFrameHeader(0, 1, 571_392, 1L)))
        assertNull(FlyScreenProtocol.parseFrameHeader(FlyScreenProtocol.encodeFrameHeader(1, 0, 571_392, 1L)))
        assertNull(FlyScreenProtocol.parseFrameHeader(FlyScreenProtocol.encodeFrameHeader(1, 1, 571_392, -1L)))
    }

    @Test
    fun authToken_32ByteHexRoundTripAndRejectInvalid() {
        val raw = ByteArray(32) { i -> (i * 7 + 3).toByte() }
        val hex = FlyScreenProtocol.encodeHexToken(raw)
        assertEquals(64, hex.length)
        assertArrayEquals(raw, FlyScreenProtocol.decodeHexToken(hex))
        assertNull(FlyScreenProtocol.decodeHexToken(hex.substring(0, 62)))
        assertNull(FlyScreenProtocol.decodeHexToken("z" + hex.substring(1)))
    }

    // ==================== 4. 高德主进程名精确匹配与裁缩 ====================

    @Test
    fun residentVd_wakeScheduleAndStaleWakeRetryPolicy() {
        // 唤醒序列：t=0(mode=1) -> +2000ms(mode=1) -> +4000ms(mode=0)
        assertEquals(
            listOf(WakeStep(0L, 1), WakeStep(2_000L, 1), WakeStep(4_000L, 0)),
            FlyWakeSchedule.STEPS,
        )

        // LIVE 停帧后最多 2 次轻唤醒重试（3s / 10s），之后安静待机不销毁 VD
        val staleRetry = StaleWakeRetryPolicy()
        assertEquals(3_000L, staleRetry.nextBackoffDelayMs())
        assertEquals(1, staleRetry.retriesIssued)
        assertEquals(10_000L, staleRetry.nextBackoffDelayMs())
        assertEquals(2, staleRetry.retriesIssued)
        assertNull(staleRetry.nextBackoffDelayMs())

        staleRetry.reset()
        assertEquals(0, staleRetry.retriesIssued)
        assertEquals(3_000L, staleRetry.nextBackoffDelayMs())
    }

    @Test
    fun amapProcessProbe_queryFailedKeepsResidentVdAndRetryQuota() {
        // 三态分类：空输出/错误/异常输出一律为 QUERY_FAILED，非 NOT_RUNNING
        assertEquals(AmapProcessProbeResult.QUERY_FAILED, classifyAmapProbeOutput(""))
        assertEquals(AmapProcessProbeResult.QUERY_FAILED, classifyAmapProbeOutput("   \r\n"))
        assertEquals(AmapProcessProbeResult.QUERY_FAILED, classifyAmapProbeOutput("SecurityException: denied"))
        assertEquals(AmapProcessProbeResult.QUERY_FAILED, classifyAmapProbeOutput("usage: ps [-A]"))
        assertEquals(AmapProcessProbeResult.QUERY_FAILED, classifyAmapProbeOutput("ps: bad -o NAME"))
        assertEquals(AmapProcessProbeResult.NOT_RUNNING, classifyAmapProbeOutput("NAME\ncom.autonavi.amapauto:push\n"))
        assertEquals(AmapProcessProbeResult.ALIVE, classifyAmapProbeOutput("NAME\ncom.autonavi.amapauto\n"))

        // 常驻 VD 模式下遇到 QUERY_FAILED：保留会话、画面与重试额度
        val policy = FlyRetryPolicy()
        repeat(3) {
            policy.recordAttemptStarted()
            policy.recordFailure()
        }
        assertTrue(policy.exhausted)
        assertEquals(
            ResidentPollAction.IGNORE_KEEP_SESSION,
            decideResidentPollAction(probe = AmapProcessProbeResult.QUERY_FAILED, wasAlive = true),
        )
        assertEquals(
            ResidentPollAction.IGNORE_KEEP_SESSION,
            decideResidentPollAction(probe = AmapProcessProbeResult.QUERY_FAILED, wasAlive = false),
        )
        assertTrue(policy.exhausted)
        assertEquals(3, policy.attemptsMade)

        // 明确 NOT_RUNNING（且此前存活）：转入常驻待机（不销毁 VD）；若本就离线则 NOOP
        assertEquals(
            ResidentPollAction.ENTER_STANDBY_AMAP_EXITED,
            decideResidentPollAction(probe = AmapProcessProbeResult.NOT_RUNNING, wasAlive = true),
        )
        assertEquals(
            ResidentPollAction.NOOP,
            decideResidentPollAction(probe = AmapProcessProbeResult.NOT_RUNNING, wasAlive = false),
        )

        // 从离线冷启动变为 ALIVE：延迟 4000ms 发起一轮轻量 10116 唤醒；本就存活则 NOOP 不重复打扰
        assertEquals(
            ResidentPollAction.WAKE_AMAP_COLD_START,
            decideResidentPollAction(probe = AmapProcessProbeResult.ALIVE, wasAlive = false),
        )
        assertEquals(
            ResidentPollAction.NOOP,
            decideResidentPollAction(probe = AmapProcessProbeResult.ALIVE, wasAlive = true),
        )
    }

    @Test
    fun amapMainProcess_exactMatchExcludesSubprocesses() {
        assertFalse(FlyScreenProtocol.isAmapMainProcessRunning(""))
        assertFalse(FlyScreenProtocol.isAmapMainProcessRunning("NAME\ncom.autonavi.amapauto:push\n"))
        assertFalse(
            FlyScreenProtocol.isAmapMainProcessRunning(
                "NAME\ncom.autonavi.amapauto:push\ncom.autonavi.amapauto:locationservice\n",
            ),
        )
        assertFalse(FlyScreenProtocol.isAmapMainProcessRunning("NAME\ncom.autonavi.amapauto.helper\n"))
        assertFalse(
            FlyScreenProtocol.isAmapMainProcessRunning(
                "shell 1234 1 0 0 0 0 S grep com.autonavi.amapauto\n",
            ),
        )
        assertTrue(
            FlyScreenProtocol.isAmapMainProcessRunning(
                "NAME\ncom.autonavi.amapauto:push\ncom.autonavi.amapauto\n",
            ),
        )
        assertTrue(
            FlyScreenProtocol.isAmapMainProcessRunning(
                "USER PID PPID VSIZE RSS WCHAN PC NAME\n" +
                    "u0_a55 3100 512 102400 4096 SyS_epoll_ 0 S com.autonavi.amapauto:locationservice\n" +
                    "u0_a55 3012 512 204800 8192 SyS_epoll_ 0 S com.autonavi.amapauto\n",
            ),
        )
    }

    @Test
    fun cropAndDownscaleRgba_area3to2WithRowPaddingAndOpaqueAlpha() {
        assertEquals(588, FlyScreenProtocol.CROP_X)
        assertEquals(180, FlyScreenProtocol.CROP_Y)
        assertEquals(744, FlyScreenProtocol.CROP_W)
        assertEquals(432, FlyScreenProtocol.CROP_H)
        assertEquals(496, FlyScreenProtocol.DST_W)
        assertEquals(288, FlyScreenProtocol.DST_H)
        assertEquals(FlyScreenProtocol.DST_W * 3, FlyScreenProtocol.CROP_W * 2)
        assertEquals(FlyScreenProtocol.DST_H * 3, FlyScreenProtocol.CROP_H * 2)
        assertEquals(0, FlyScreenProtocol.CROP_W % 3)
        assertEquals(0, FlyScreenProtocol.CROP_H % 3)

        val srcW = 1920
        val srcH = 720
        val pixelStride = 4
        val rowStride = srcW * pixelStride + 64 // 模拟硬件行对齐填充
        val src = ByteBuffer.allocate(rowStride * srcH)
        val cropX = FlyScreenProtocol.CROP_X
        val cropY = FlyScreenProtocol.CROP_Y
        val cropW = FlyScreenProtocol.CROP_W
        val cropH = FlyScreenProtocol.CROP_H
        val dstW = FlyScreenProtocol.DST_W
        val dstH = FlyScreenProtocol.DST_H

        fun putPx(x: Int, y: Int, r: Int, g: Int, b: Int, a: Int) {
            val off = y * rowStride + x * pixelStride
            src.put(off, r.toByte())
            src.put(off + 1, g.toByte())
            src.put(off + 2, b.toByte())
            src.put(off + 3, a.toByte())
        }

        fun assertPx(buf: ByteArray, dx: Int, dy: Int, r: Int, g: Int, b: Int) {
            val off = (dy * dstW + dx) * 4
            assertEquals("dx=$dx dy=$dy R", r, buf[off].toInt() and 0xFF)
            assertEquals("dx=$dx dy=$dy G", g, buf[off + 1].toInt() and 0xFF)
            assertEquals("dx=$dx dy=$dy B", b, buf[off + 2].toInt() and 0xFF)
            assertEquals("dx=$dx dy=$dy A", 0xFF, buf[off + 3].toInt() and 0xFF)
        }

        // 裁剪区外填满干扰亮色，验证严格不渗入输出
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                putPx(x, y, 0xFA, 0x05, 0xF0, 0x10)
            }
        }

        // 1. 纯色与半透 Alpha：全帧必须精准无偏移且 Alpha 固定 0xFF
        for (y in cropY until cropY + cropH) {
            for (x in cropX until cropX + cropW) {
                putPx(x, y, 0x37, 0x9B, 0xE3, if ((x + y) and 1 == 0) 0x00 else 0x80)
            }
        }
        val dstSolid = ByteArray(FlyScreenProtocol.FRAME_PAYLOAD_BYTES)
        val oneRowScratch = ByteArray(cropW * pixelStride + 4) // 兼容 AmapFlyDaemonMain 单行缓冲
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgba(src, srcW, srcH, rowStride, pixelStride, dstSolid, oneRowScratch),
        )
        for (i in 0 until dstSolid.size step 4) {
            assertEquals(0x37.toByte(), dstSolid[i])
            assertEquals(0x9B.toByte(), dstSolid[i + 1])
            assertEquals(0xE3.toByte(), dstSolid[i + 2])
            assertEquals(0xFF.toByte(), dstSolid[i + 3])
        }

        // 2. 黑白棋盘 + 渐变像素 + 左上 3x3 非对称样本 + 右下角边界覆写 3:2 面积平均验证
        for (y in cropY until cropY + cropH) {
            for (x in cropX until cropX + cropW) {
                val checker = if ((x + y) and 1 == 0) 0 else 255
                val gradG = ((x - cropX) * 255) / (cropW - 1)
                val gradB = ((y - cropY) * 255) / (cropH - 1)
                putPx(x, y, checker, gradG, gradB, 0x7F)
            }
        }
        // 左上 3x3 覆写非对称权重与舍入样本（覆盖 2x2 全部四个输出位置）
        putPx(588, 180, 10, 0, 255, 0x01)
        putPx(589, 180, 40, 255, 255, 0x02)
        putPx(590, 180, 100, 0, 255, 0x03)
        putPx(588, 181, 20, 0, 255, 0x04)
        putPx(589, 181, 70, 0, 255, 0x05)
        putPx(590, 181, 190, 255, 255, 0x06)
        putPx(588, 182, 50, 255, 0, 0x07)
        putPx(589, 182, 130, 0, 0, 0x08)
        putPx(590, 182, 250, 0, 0, 0x09)
        // 右下角 1330..1331, 610..611 显式覆写以便手算核对 (1,2,2,4)/9 边界权重
        putPx(1330, 610, 10, 20, 30, 0x11)
        putPx(1331, 610, 50, 60, 70, 0x22)
        putPx(1330, 611, 90, 100, 110, 0x33)
        putPx(1331, 611, 210, 220, 230, 0x44)

        val dstOneRow = ByteArray(FlyScreenProtocol.FRAME_PAYLOAD_BYTES)
        val dstThreeRow = ByteArray(FlyScreenProtocol.FRAME_PAYLOAD_BYTES)
        val threeRowScratch = ByteArray(((cropW - 1) * pixelStride + 4) * 3)
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgba(src, srcW, srcH, rowStride, pixelStride, dstOneRow, oneRowScratch),
        )
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgba(src, srcW, srcH, rowStride, pixelStride, dstThreeRow, threeRowScratch),
        )
        // 单行兼容路径（ThreadLocal 三行回退）与直传三行路径必须逐字节一致
        assertArrayEquals(dstThreeRow, dstOneRow)

        // 手算 3x3 -> 2x2 样本与棋盘/右下角边界点验证
        assertPx(dstThreeRow, 0, 0, 26, 57, 255)
        assertPx(dstThreeRow, 1, 0, 103, 113, 255)
        assertPx(dstThreeRow, 0, 1, 63, 113, 85)
        assertPx(dstThreeRow, 1, 1, 190, 57, 85)
        // (dx=2, dy=2) 落在未覆写 3x3 棋盘 (591..593, 183..185)：R=(4*255+4)/9=113
        assertPx(dstThreeRow, 2, 2, 113, 1, 1)
        // (dx=495, dy=287)：R=(10+100+180+840+4)/9=126, G=136, B=146
        assertPx(dstThreeRow, 495, 287, 126, 136, 146)

        // 全帧逐像素对照 3:2 面积平均参考值与 Alpha=0xFF
        val blocksY = dstH ushr 1
        val blocksX = dstW ushr 1
        for (by in 0 until blocksY) {
            val sy0 = cropY + by * 3
            for (bx in 0 until blocksX) {
                val sx0 = cropX + bx * 3
                val o00 = sy0 * rowStride + sx0 * pixelStride
                val o01 = o00 + pixelStride
                val o02 = o01 + pixelStride
                val o10 = o00 + rowStride
                val o11 = o10 + pixelStride
                val o12 = o11 + pixelStride
                val o20 = o10 + rowStride
                val o21 = o20 + pixelStride
                val o22 = o21 + pixelStride
                for (c in 0..2) {
                    val v00 = src.get(o00 + c).toInt() and 0xFF
                    val v01 = src.get(o01 + c).toInt() and 0xFF
                    val v02 = src.get(o02 + c).toInt() and 0xFF
                    val v10 = src.get(o10 + c).toInt() and 0xFF
                    val v11 = src.get(o11 + c).toInt() and 0xFF
                    val v12 = src.get(o12 + c).toInt() and 0xFF
                    val v20 = src.get(o20 + c).toInt() and 0xFF
                    val v21 = src.get(o21 + c).toInt() and 0xFF
                    val v22 = src.get(o22 + c).toInt() and 0xFF
                    val h00 = 2 * v00 + v01
                    val h10 = v01 + 2 * v02
                    val h01 = 2 * v10 + v11
                    val h11 = v11 + 2 * v12
                    val h02 = 2 * v20 + v21
                    val h12 = v21 + 2 * v22
                    val e00 = (2 * h00 + h01 + 4) / 9
                    val e10 = (2 * h10 + h11 + 4) / 9
                    val e01 = (h01 + 2 * h02 + 4) / 9
                    val e11 = (h11 + 2 * h12 + 4) / 9
                    val d00 = (((by * 2) * dstW) + bx * 2) * 4
                    val d10 = d00 + 4
                    val d01 = d00 + dstW * 4
                    val d11 = d01 + 4
                    assertEquals("bx=$bx by=$by c=$c TL", e00, dstThreeRow[d00 + c].toInt() and 0xFF)
                    assertEquals("bx=$bx by=$by c=$c TR", e10, dstThreeRow[d10 + c].toInt() and 0xFF)
                    assertEquals("bx=$bx by=$by c=$c BL", e01, dstThreeRow[d01 + c].toInt() and 0xFF)
                    assertEquals("bx=$bx by=$by c=$c BR", e11, dstThreeRow[d11 + c].toInt() and 0xFF)
                    if (c == 0) {
                        assertEquals(0xFF, dstThreeRow[d00 + 3].toInt() and 0xFF)
                        assertEquals(0xFF, dstThreeRow[d10 + 3].toInt() and 0xFF)
                        assertEquals(0xFF, dstThreeRow[d01 + 3].toInt() and 0xFF)
                        assertEquals(0xFF, dstThreeRow[d11 + 3].toInt() and 0xFF)
                    }
                }
            }
        }

        // 截断 buffer 与紧缺 1 字节的 buffer 必须安全返回 false
        val tiny = ByteBuffer.allocate(1024)
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgba(tiny, srcW, srcH, rowStride, pixelStride, dstThreeRow, threeRowScratch),
        )
        val exactEnd = (cropY + cropH - 1) * rowStride + (cropX + cropW - 1) * pixelStride + 4
        val oneByteShort = ByteBuffer.allocate(exactEnd - 1)
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgba(oneByteShort, srcW, srcH, rowStride, pixelStride, dstThreeRow, threeRowScratch),
        )
    }

    @Test
    fun cropAndDownscaleRgba_supportsPixelStrideGreaterThan4WithoutPadding() {
        val cropX = FlyScreenProtocol.CROP_X
        val cropY = FlyScreenProtocol.CROP_Y
        val cropW = FlyScreenProtocol.CROP_W
        val cropH = FlyScreenProtocol.CROP_H
        val srcW = cropX + cropW
        val srcH = cropY + cropH
        val pixelStride = 8
        val rowStride = srcW * pixelStride
        val src = ByteBuffer.allocate(rowStride * srcH)

        for (y in cropY until srcH) {
            for (x in cropX until srcW) {
                val off = y * rowStride + x * pixelStride
                src.put(off, if ((x + y) and 1 == 0) 0.toByte() else 200.toByte())
                src.put(off + 1, 80.toByte())
                src.put(off + 2, 160.toByte())
                src.put(off + 3, 0x10.toByte())
            }
        }
        // 显式覆写 (bx=1, by=1) 对应的 3x3 块 (591..593, 183..185)，验证 stride=8 无错位
        for (y in cropY + 3 until cropY + 6) {
            for (x in cropX + 3 until cropX + 6) {
                val off = y * rowStride + x * pixelStride
                src.put(off, 200.toByte())
                src.put(off + 1, 120.toByte())
                src.put(off + 2, 40.toByte())
                src.put(off + 3, 0x22.toByte())
            }
        }
        val dstOneRow = ByteArray(FlyScreenProtocol.FRAME_PAYLOAD_BYTES)
        val dstThreeRow = ByteArray(FlyScreenProtocol.FRAME_PAYLOAD_BYTES)
        val oneRowScratch = ByteArray(cropW * pixelStride + 4)
        val threeRowScratch = ByteArray(((cropW - 1) * pixelStride + 4) * 3)
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgba(src, srcW, srcH, rowStride, pixelStride, dstOneRow, oneRowScratch),
        )
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgba(src, srcW, srcH, rowStride, pixelStride, dstThreeRow, threeRowScratch),
        )
        assertArrayEquals(dstThreeRow, dstOneRow)
        // (dx=0, dy=0) 落在 3x3 棋盘 (588..590, 180..182)：R=(4*200+4)/9=89
        assertEquals(89, dstThreeRow[0].toInt() and 0xFF)
        assertEquals(80, dstThreeRow[1].toInt() and 0xFF)
        assertEquals(160, dstThreeRow[2].toInt() and 0xFF)
        assertEquals(0xFF, dstThreeRow[3].toInt() and 0xFF)
        // (dx=2, dy=2) 落在覆写块：R=200, G=120, B=40, A=0xFF
        val centerOff = (2 * FlyScreenProtocol.DST_W + 2) * 4
        assertEquals(200, dstThreeRow[centerOff].toInt() and 0xFF)
        assertEquals(120, dstThreeRow[centerOff + 1].toInt() and 0xFF)
        assertEquals(40, dstThreeRow[centerOff + 2].toInt() and 0xFF)
        assertEquals(0xFF, dstThreeRow[centerOff + 3].toInt() and 0xFF)
    }

    @Test
    fun cropAndDownscaleRgbaArea3to2_fullFrame1920x720To1280x480AndInvalidBounds() {
        val srcW = 1920
        val srcH = 720
        val dstW = 1280
        val dstH = 480
        val pixelStride = 4
        val rowStride = srcW * pixelStride + 32
        val src = ByteBuffer.allocate(rowStride * srcH)
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                val off = y * rowStride + x * pixelStride
                src.put(off, ((x * 3 + y * 5) and 0xFF).toByte())
                src.put(off + 1, ((x + y) and 0xFF).toByte())
                src.put(off + 2, 0x5A.toByte())
                src.put(off + 3, 0x33.toByte())
            }
        }
        // 覆写右下角最后 2x2 像素验证全幅末尾行/列不越界且权重精确
        val brPoints = arrayOf(
            intArrayOf(1918, 718, 10, 20, 30),
            intArrayOf(1919, 718, 50, 60, 70),
            intArrayOf(1918, 719, 90, 100, 110),
            intArrayOf(1919, 719, 210, 220, 230),
        )
        for (p in brPoints) {
            val off = p[1] * rowStride + p[0] * pixelStride
            src.put(off, p[2].toByte())
            src.put(off + 1, p[3].toByte())
            src.put(off + 2, p[4].toByte())
            src.put(off + 3, 0x10.toByte())
        }

        val dstSmallScratch = ByteArray(dstW * dstH * 4)
        val dstThreeRowScratch = ByteArray(dstW * dstH * 4)
        val threeRowScratch = ByteArray(((srcW - 1) * pixelStride + 4) * 3)
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                buffer = src, srcW = srcW, srcH = srcH, rowStride = rowStride, pixelStride = pixelStride,
                cropX = 0, cropY = 0, cropW = srcW, cropH = srcH,
                dst = dstSmallScratch, dstW = dstW, dstH = dstH, rowScratch = ByteArray(16),
            ),
        )
        assertTrue(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                buffer = src, srcW = srcW, srcH = srcH, rowStride = rowStride, pixelStride = pixelStride,
                cropX = 0, cropY = 0, cropW = srcW, cropH = srcH,
                dst = dstThreeRowScratch, dstW = dstW, dstH = dstH, rowScratch = threeRowScratch,
            ),
        )
        assertArrayEquals(dstThreeRowScratch, dstSmallScratch)

        // 右下角输出像素 (1279, 479)：(10+100+180+840+4)/9 = 126, G=136, B=146, A=0xFF
        val brOff = ((dstH - 1) * dstW + (dstW - 1)) * 4
        assertEquals(126, dstThreeRowScratch[brOff].toInt() and 0xFF)
        assertEquals(136, dstThreeRowScratch[brOff + 1].toInt() and 0xFF)
        assertEquals(146, dstThreeRowScratch[brOff + 2].toInt() and 0xFF)
        assertEquals(0xFF, dstThreeRowScratch[brOff + 3].toInt() and 0xFF)
        // 左上角 (0, 0) 源块 R=[0,3,6; 5,8,11; 10,13,16]，G=[0,1,2; 1,2,3; 2,3,4]，B=0x5A
        // R: (4*0+2*3+2*5+1*8+4)/9 = 28/9 = 3; G: (0+2+2+2+4)/9 = 10/9 = 1
        assertEquals(3, dstThreeRowScratch[0].toInt() and 0xFF)
        assertEquals(1, dstThreeRowScratch[1].toInt() and 0xFF)
        assertEquals(0x5A, dstThreeRowScratch[2].toInt() and 0xFF)
        assertEquals(0xFF, dstThreeRowScratch[3].toInt() and 0xFF)

        // 边界防护：非 3:2、不可被 3 整除、crop 越界、pixelStride<4、rowStride 不足、dst 不足
        val smallBuf = ByteBuffer.allocate(64 * 64 * 4)
        val smallDst = ByteArray(16 * 16 * 4)
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                smallBuf, 64, 64, 64 * 4, 4, 0, 0, 12, 12, smallDst, 10, 10, ByteArray(0),
            ),
        )
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                smallBuf, 64, 64, 64 * 4, 4, 0, 0, 10, 6, smallDst, 6, 4, ByteArray(0),
            ),
        )
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                smallBuf, 64, 64, 64 * 4, 4, 58, 0, 12, 12, smallDst, 8, 8, ByteArray(0),
            ),
        )
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                smallBuf, 64, 64, 64 * 4, 3, 0, 0, 12, 12, smallDst, 8, 8, ByteArray(0),
            ),
        )
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                smallBuf, 64, 64, 64 * 4 - 4, 4, 0, 0, 12, 12, smallDst, 8, 8, ByteArray(0),
            ),
        )
        assertFalse(
            FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                smallBuf, 64, 64, 64 * 4, 4, 0, 0, 12, 12, ByteArray(8 * 8 * 4 - 1), 8, 8, ByteArray(0),
            ),
        )
    }

    // ==================== 5. 双档热切协议、读者占用保护与错档过滤 ====================

    @Test
    fun frameHeader_profileWhitelistAcceptsEmbedAndFullAndRejectsOthers() {
        assertEquals(571_392, FlyFrameProfile.EMBED_496X288.payloadBytes)
        assertEquals(2_457_600, FlyFrameProfile.FULL_1280X480.payloadBytes)
        assertEquals(2_457_600, FlyScreenProtocol.MAX_FRAME_PAYLOAD_BYTES)

        val embedHdr = FlyScreenProtocol.encodeFrameHeader(3, 1, 571_392, 100L)
        val fullHdr = FlyScreenProtocol.encodeFrameHeader(3, 2, 2_457_600, 200L)
        assertEquals(571_392, FlyScreenProtocol.parseFrameHeader(embedHdr)?.payloadLen)
        assertEquals(2_457_600, FlyScreenProtocol.parseFrameHeader(fullHdr)?.payloadLen)
        assertNotNull(FlyScreenProtocol.decodeFrameHeader(fullHdr, expectedGen = 3))
        assertNull(FlyScreenProtocol.decodeFrameHeader(fullHdr, expectedGen = 4))

        val invalidLens = intArrayOf(0, -1, 1024, 571_391, 571_393, 2_457_599, 2_457_601)
        for (len in invalidLens) {
            val bad = FlyScreenProtocol.encodeFrameHeader(3, 1, len, 100L)
            assertNull("payloadLen=$len should be rejected", FlyScreenProtocol.parseFrameHeader(bad))
        }
    }

    @Test
    fun profileCommand_formatAndStrictAsciiValidation() {
        assertEquals(64, FlyScreenProtocol.MAX_CMD_LINE_BYTES)
        assertEquals("MODE EMBED\n", FlyScreenProtocol.formatProfileCommand(FlyFrameProfile.EMBED_496X288))
        assertEquals("MODE FULL\n", FlyScreenProtocol.formatProfileCommand(FlyFrameProfile.FULL_1280X480))

        assertEquals(FlyFrameProfile.EMBED_496X288, FlyScreenProtocol.parseProfileCommand("MODE EMBED"))
        assertEquals(FlyFrameProfile.FULL_1280X480, FlyScreenProtocol.parseProfileCommand("MODE FULL"))

        // 严格拒绝空串、大小写不符、多余空白、控制字符、非 ASCII、未知档位与超长行
        val badLines = listOf(
            "",
            "mode embed",
            "mode full",
            "MODE embed",
            "MODE EMBED\n",
            "MODE EMBED\r",
            " MODE EMBED",
            "MODE EMBED ",
            "MODE  FULL",
            "MODE HD",
            "MODE\u0000EMBED",
            "MODE FULL\u007F",
            "MODE 中文",
            "A".repeat(64),
            "MODE FULL" + " ".repeat(56),
            "A".repeat(65),
        )
        for (line in badLines) {
            assertNull("line='${line.replace('\n', '↵').replace('\r', '⏎')}' should be rejected", FlyScreenProtocol.parseProfileCommand(line))
        }
    }

    private class FakeBitmap(val profile: FlyFrameProfile) {
        var tag: Int = 0
        var writeCount: Int = 0
        var recycled: Boolean = false
    }

    private data class FakeFrame(
        val seq: Int,
        val profile: FlyFrameProfile,
        val bitmap: FakeBitmap,
    )

    @Test
    fun dualSlotFrameStore_readerPinPreventsOverwriteAndDropsWhenBothBusy() {
        val lock = Any()
        var currentGen = 1
        val requested = FlyFrameProfile.EMBED_496X288
        val store = DualSlotFrameStore<FakeBitmap, FakeFrame>(
            frameLock = lock,
            bitmapFactory = { profile -> FakeBitmap(profile) },
            copyPixels = { bmp, buf ->
                bmp.tag = buf.get(0).toInt() and 0xFF
                bmp.writeCount++
            },
            frameFactory = { _, seq, _, profile, bmp -> FakeFrame(seq, profile, bmp) },
            isRecycled = { it.recycled },
        )
        val buf = ByteBuffer.allocate(FlyScreenProtocol.MAX_FRAME_PAYLOAD_BYTES)

        // 写入第 1 帧（槽 0）
        buf.put(0, 11)
        assertEquals(
            FramePublishResult.PUBLISHED,
            store.tryPublish(1, 1, 100L, FlyFrameProfile.EMBED_496X288, buf, { it == currentGen }, { requested }),
        )
        val lease1 = synchronized(lock) { store.acquireLatestLocked() }!!
        assertEquals(0, lease1.slotIdx)
        assertEquals(11, lease1.frame.bitmap.tag)

        // 读者 A 借用槽 0 期间写入第 2 帧：必须写入槽 1，绝不覆写槽 0
        buf.put(0, 22)
        assertEquals(
            FramePublishResult.PUBLISHED,
            store.tryPublish(1, 2, 200L, FlyFrameProfile.EMBED_496X288, buf, { it == currentGen }, { requested }),
        )
        assertEquals(11, lease1.frame.bitmap.tag)
        val lease2 = synchronized(lock) { store.acquireLatestLocked() }!!
        assertEquals(1, lease2.slotIdx)
        assertEquals(22, lease2.frame.bitmap.tag)

        // 双槽均被借用：写入第 3 帧必须安全丢帧，绝不覆写任一槽位
        buf.put(0, 33)
        var liveUpdated = false
        assertEquals(
            FramePublishResult.DROPPED_BUSY,
            store.tryPublish(
                gen = 1,
                seq = 3,
                capturedElapsedNs = 300L,
                headerProfile = FlyFrameProfile.EMBED_496X288,
                rgbaWrap = buf,
                isCurrentGen = { it == currentGen },
                requestedProfile = { requested },
                onPublishedLocked = { liveUpdated = true },
            ),
        )
        assertFalse(liveUpdated)
        assertEquals(1, store.droppedBusyCount)
        assertEquals(11, lease1.frame.bitmap.tag)
        assertEquals(22, lease2.frame.bitmap.tag)

        // 模拟读者 A 在异常路径仍释放槽 0，随后第 4 帧安全复用槽 0，且不影响槽 1 的读者 B
        try {
            throw IllegalStateException("reader_boom")
        } catch (_: IllegalStateException) {
            synchronized(lock) { store.releaseLocked(lease1.pool, lease1.slotIdx) }
        }
        buf.put(0, 44)
        assertEquals(
            FramePublishResult.PUBLISHED,
            store.tryPublish(1, 4, 400L, FlyFrameProfile.EMBED_496X288, buf, { it == currentGen }, { requested }),
        )
        assertEquals(44, lease1.frame.bitmap.tag)
        assertEquals(22, lease2.frame.bitmap.tag)
        assertEquals(2, lease1.frame.bitmap.writeCount)
        synchronized(lock) { store.releaseLocked(lease2.pool, lease2.slotIdx) }
    }

    @Test
    fun dualSlotFrameStore_wrongProfileFilteredWithoutObservedPollutionOrPoolSwap() {
        val lock = Any()
        var requested = FlyFrameProfile.FULL_1280X480
        var publishedCallbacks = 0
        val createdBitmaps = mutableListOf<FakeBitmap>()
        val store = DualSlotFrameStore<FakeBitmap, FakeFrame>(
            frameLock = lock,
            bitmapFactory = { profile -> FakeBitmap(profile).also { createdBitmaps.add(it) } },
            copyPixels = { bmp, buf -> bmp.tag = buf.get(0).toInt() and 0xFF },
            frameFactory = { _, seq, _, profile, bmp -> FakeFrame(seq, profile, bmp) },
            isRecycled = { it.recycled },
        )
        val buf = ByteBuffer.allocate(FlyScreenProtocol.MAX_FRAME_PAYLOAD_BYTES)

        // 1. 尚无帧且目标为 FULL 时收到 EMBED：不污染 observedProfile、不建池、不刷 LIVE
        assertEquals(
            FramePublishResult.REJECTED_STALE_OR_WRONG_PROFILE,
            store.tryPublish(
                1, 1, 100L, FlyFrameProfile.EMBED_496X288, buf, { it == 1 }, { requested },
                onPublishedLocked = { publishedCallbacks++ },
            ),
        )
        assertNull(store.observedProfile)
        assertEquals(0, store.poolCreateCount)
        assertEquals(0, publishedCallbacks)

        // 2. 切回 EMBED 并发布首帧：建 EMBED 池，observedProfile = EMBED
        requested = FlyFrameProfile.EMBED_496X288
        buf.put(0, 7)
        assertEquals(
            FramePublishResult.PUBLISHED,
            store.tryPublish(
                1, 2, 200L, FlyFrameProfile.EMBED_496X288, buf, { it == 1 }, { requested },
                onPublishedLocked = { publishedCallbacks++ },
            ),
        )
        assertEquals(FlyFrameProfile.EMBED_496X288, store.observedProfile)
        assertEquals(1, store.poolCreateCount)
        assertEquals(1, publishedCallbacks)
        val embedPool = store.activePool!!
        val embedBmp = createdBitmaps.single()

        // 3. 切到 FULL 后收到在途旧 EMBED 帧：丢弃，不污染 observedProfile、不换池、不刷 LIVE
        requested = FlyFrameProfile.FULL_1280X480
        val staleLease = synchronized(lock) { store.acquireLatestLocked() }!!
        buf.put(0, 9)
        assertEquals(
            FramePublishResult.REJECTED_STALE_OR_WRONG_PROFILE,
            store.tryPublish(
                1, 3, 300L, FlyFrameProfile.EMBED_496X288, buf, { it == 1 }, { requested },
                onPublishedLocked = { publishedCallbacks++ },
            ),
        )
        assertEquals(FlyFrameProfile.EMBED_496X288, store.observedProfile)
        assertEquals(1, store.poolCreateCount)
        assertSame(embedPool, store.activePool)
        assertEquals(1, publishedCallbacks)
        assertEquals(7, staleLease.frame.bitmap.tag)

        // 4. 收到新 FULL 帧：新建 FULL 池，旧池脱链且严禁立即 recycle()
        buf.put(0, 99)
        assertEquals(
            FramePublishResult.PUBLISHED,
            store.tryPublish(
                1, 4, 400L, FlyFrameProfile.FULL_1280X480, buf, { it == 1 }, { requested },
                onPublishedLocked = { publishedCallbacks++ },
            ),
        )
        assertEquals(FlyFrameProfile.FULL_1280X480, store.observedProfile)
        assertEquals(2, store.poolCreateCount)
        assertNotSame(embedPool, store.activePool)
        assertFalse(embedBmp.recycled)
        assertEquals(2, publishedCallbacks)

        // 旧池读者仍安全归还计数，不影响新池
        synchronized(lock) { store.releaseLocked(staleLease.pool, staleLease.slotIdx) }
        assertEquals(0, embedPool.inUseCount[staleLease.slotIdx])
    }

    @Test
    fun profileCommandChannel_replayLatestAndIsolateOldGeneration() {
        val sentLog = mutableListOf<String>()
        val pendingTasks = ArrayDeque<() -> Unit>()
        val channel = ProfileCommandChannel(
            initialProfile = FlyFrameProfile.EMBED_496X288,
            dispatch = { task -> pendingTasks.addLast(task) },
        )

        // 鉴权前先切到 FULL；gen=1 鉴权成功后原子补发最新 FULL
        channel.setRequestedProfile(FlyFrameProfile.FULL_1280X480)
        assertTrue(pendingTasks.isEmpty())
        channel.onConnectionAuthenticated(1) { bytes ->
            sentLog.add("g1:${String(bytes, StandardCharsets.US_ASCII)}")
        }
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        assertEquals(listOf("g1:MODE FULL\n"), sentLog)

        // 重复切同档幂等，不重复发送
        channel.setRequestedProfile(FlyFrameProfile.FULL_1280X480)
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        assertEquals(listOf("g1:MODE FULL\n"), sentLog)

        // 异步窗口内连切 EMBED -> FULL -> EMBED，仅补发最新 EMBED
        channel.setRequestedProfile(FlyFrameProfile.EMBED_496X288)
        channel.setRequestedProfile(FlyFrameProfile.FULL_1280X480)
        channel.setRequestedProfile(FlyFrameProfile.EMBED_496X288)
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        assertEquals(listOf("g1:MODE FULL\n", "g1:MODE EMBED\n"), sentLog)

        // 新连接 gen=2 鉴权成功后立即补发当前最新 EMBED；旧连接 gen=1 关闭回调不得影响 gen=2
        channel.onConnectionAuthenticated(2) { bytes ->
            sentLog.add("g2:${String(bytes, StandardCharsets.US_ASCII)}")
        }
        channel.onConnectionClosed(1)
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        channel.setRequestedProfile(FlyFrameProfile.FULL_1280X480)
        while (pendingTasks.isNotEmpty()) pendingTasks.removeFirst().invoke()
        assertEquals(
            listOf("g1:MODE FULL\n", "g1:MODE EMBED\n", "g2:MODE EMBED\n", "g2:MODE FULL\n"),
            sentLog,
        )

        // 验证对外状态默认档位字段
        val defaultStatus = FlyScreenStatus()
        assertEquals(FlyFrameProfile.EMBED_496X288, defaultStatus.requestedProfile)
        assertNull(defaultStatus.observedProfile)
    }
}
