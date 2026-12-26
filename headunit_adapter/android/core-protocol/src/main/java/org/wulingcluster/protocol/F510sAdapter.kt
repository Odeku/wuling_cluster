package org.wulingcluster.protocol

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import org.wulingcluster.sdk.StandardVehicleState

/** 安全接管状态机不可变快照（供 F510sAdapter 内部与纯函数单测共用）。 */
data class SafetyMachineSnapshot(
    val state: SafetyTakeoverState = SafetyTakeoverState.OEM,
    val yieldReason: String? = null,
    val clearSinceMs: Long? = null,
    val clearSnapshotCount: Int = 0,
    val recoveryReady: Boolean = false,
)

/** 安全接管状态机触发事件。 */
enum class SafetyEvent {
    TICK,
    SNAPSHOT_RECEIVED,
    START_REQUESTED,
    START_ACK_OK,
    START_ACK_FAIL,
    STOP_ACK_OK,
    STOP_ACK_FAIL_OR_DISCONNECT,
    EXTERNAL_YIELD,
}

/**
 * F510S（星光 S）双端口适配驱动：
 * - 车机作为 TCP Server 监听 0.0.0.0:10010（控制与视频）与 0.0.0.0:10011（车身遥测只读）
 * - 落地 6 态安全接管状态机（OEM -> ARMING -> STARTING -> ACTIVE -> YIELDING -> COOLDOWN）
 * - 10010 采用单写入线程 + 容量 1 最新帧覆盖槽 + STOP_SESSION 最高优先级 + 200ms 监督线程
 * - 取消独立 MSG_PING 保活定时器，由渲染器以 1 fps 有效安全帧刷新看门狗
 */
class F510sAdapter(
    private val port10010: Int = 10010,
    private val port10011: Int = 10011,
    private val listener: VehicleAdapterListener,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : VehicleAdapter {

    private val running = AtomicBoolean(false)
    private val seq10010 = AtomicInteger(1)
    private val connEpoch10010 = AtomicInteger(0)
    private val connEpoch10011 = AtomicInteger(0)
    private val ioExec = Executors.newCachedThreadPool()

    @Volatile private var srv10010: ServerSocket? = null
    @Volatile private var srv10011: ServerSocket? = null
    @Volatile private var sock10010: Socket? = null
    @Volatile private var sock10011: Socket? = null
    private val probe = RestartProbe()
    private var firstFrame: Int? = null
    private var firstFrameConfirmed = false

    // 单写入者独立锁（锁序恒定：this -> writerLock，严禁反向加锁或在持锁期间执行网络 IO）
    private val writerLock = Object()
    private var activeOut10010: BufferedOutputStream? = null
    private var activeOutEpoch = -1
    private var pendingStopCmd: WriteCmd? = null
    private val controlQueue = ArrayDeque<WriteCmd>()
    private var latestVideoFrame: PendingVideoFrame? = null
    private var writeInFlightSinceMs: Long? = null
    private var writeInFlightEpoch = -1
    private var writeInFlightId = 0L
    private var nextWriteId = 0L

    // 保留持久化配置字段（兼容既有 API）；严禁在 allowDisp=0 时自动反开 SET_GATE
    @Volatile private var persistGateEnabled = true
    @Volatile private var restoreWithSplash = true
    @Volatile private var desiredGateOn = false
    @Volatile private var gateSplashInFlight = false
    @Volatile private var seenFirstTelemThisConn = false

    private data class Pending(val seq: Int, val since: Long, val connEpoch: Int)

    private class WriteCmd(
        val connEpoch: Int,
        val msgType: Int,
        val seq: Int,
        val payload: ByteArray,
        val flags: Int = 0,
    )

    private class PendingVideoFrame(
        val connEpoch: Int,
        val session: Int,
        val seq: Int,
        val safetyEpoch: Long,
        val jpegBytes: ByteArray,
        val wantAck: Boolean,
        val restart: Boolean,
        val enqueuedAtMs: Long,
    )

    private var startRequest: Pending? = null
    private var stopRequest: Pending? = null
    private var gateRequest: Int? = null
    private var window: VideoWindow? = null
    @Volatile private var activeSession: Int? = null

    // 6 态安全接管状态与视频 ACK/解码错误追踪（均受 this 监视器保护）
    private var safetySnapshot = SafetyMachineSnapshot()
    private var latchedDisconnectReason: String? = null
    private var lastVideoAckMs = 0L
    private var pendingVideoAckSinceMs: Long? = null
    private var pendingVideoAckSeq: Int? = null
    private var consecutiveDecodeErrors = 0

    private val linkRef = AtomicReference(ClusterLinkSnapshot())
    private val telemetry = VehicleFreshness()

    // 胎温四轮轮询缓存 & 分页历史
    private var previousPayload: ByteArray? = null
    private val tireTempCache = intArrayOf(25, 25, 25, 25)
    @Volatile private var lastKnownPage = -1
    private val pageCycle = intArrayOf(0, 1, 2, 4, 5)

    // 发送帧率统计（使用注入单调时钟）
    private var fpsWindowStart = elapsedMs()
    private var fpsWindowFrames = 0
    private var lastFrameKb = 0f
    @Volatile private var totalSentFrames = 0L

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        listener.onProtocolLog("info", "F510sAdapter 启动监听: TCP $port10010 & TCP $port10011")
        ioExec.execute { acceptLoop10010() }
        ioExec.execute { acceptLoop10011() }
        ioExec.execute { writerLoop10010() }
        ioExec.execute { supervisorLoop() }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        synchronized(writerLock) {
            activeOut10010 = null
            activeOutEpoch = -1
            pendingStopCmd = null
            controlQueue.clear()
            latestVideoFrame = null
            writeInFlightSinceMs = null
            writeInFlightEpoch = -1
            writerLock.notifyAll()
        }
        runCatching { srv10010?.close() }
        runCatching { srv10011?.close() }
        runCatching { sock10010?.close() }
        runCatching { sock10011?.close() }
        srv10010 = null
        srv10011 = null
        sock10010 = null
        sock10011 = null
        synchronized(this) {
            resetControl()
            telemetry.reset()
            latchedDisconnectReason = null
            safetySnapshot = SafetyMachineSnapshot(state = SafetyTakeoverState.OEM)
            updateLink {
                it.copy(
                    port10010Connected = false,
                    port10011Connected = false,
                    vehicleFresh = false,
                    sessionReady = false,
                    outputFps = 0f,
                )
            }
        }
        ioExec.shutdownNow()
        listener.onProtocolLog("warn", "F510sAdapter 已停止")
    }

    override fun setPersistEnabled(enabled: Boolean, playSplashOnRestore: Boolean) {
        persistGateEnabled = enabled
        restoreWithSplash = playSplashOnRestore
    }

    @Synchronized
    override fun requestGate(enable: Boolean, playSplash: Boolean) {
        desiredGateOn = enable
        if (enable && currentSample() == null) {
            listener.onProtocolLog("warn", "等待有效车况后才能投屏")
            return
        }
        if (!enable) {
            enterYieldingLocked("GATE_DISABLED_BY_USER")
        }
        gateSplashInFlight = true
        val epoch = connEpoch10010.get()
        val seq = seq10010.getAndIncrement()
        gateRequest = seq
        if (
            !enqueueControlCommand(
                epoch,
                Xg10Protocol.MSG_SET_GATE,
                seq,
                Xg10Protocol.packSetGate(enable, playSplash),
            )
        ) {
            gateRequest = null
            gateSplashInFlight = false
        }
    }

    private fun resetControl() {
        startRequest = null
        stopRequest = null
        activeSession = null
        firstFrame = null
        firstFrameConfirmed = false
        window = null
        gateRequest = null
        gateSplashInFlight = false
        pendingVideoAckSinceMs = null
        pendingVideoAckSeq = null
        consecutiveDecodeErrors = 0
        synchronized(writerLock) {
            pendingStopCmd = null
            controlQueue.clear()
            latestVideoFrame = null
        }
    }

    // 仅由合成器请求会话；须通过 1500ms 且 ≥2 份递增快照的恢复迟滞后才可发出 START_SESSION。
    @Synchronized
    override fun prepareSession(window: VideoWindow, sample: VehicleSample): Int? {
        val now = elapsedMs()
        evaluateAndStepLocked(SafetyEvent.TICK, now)
        val link = linkRef.get()
        if (
            !link.port10010Connected ||
                !link.allowDisp ||
                !link.animDone ||
                gateSplashInFlight ||
                !telemetry.isSafeSample(sample, sample.safetyEpoch, now) ||
                stopRequest != null
        ) {
            return null
        }
        if (
            window.x < 0 ||
                window.y < 0 ||
                window.width <= 0 ||
                window.height <= 0 ||
                window.x + window.width > link.deviceInfo.screenWidth ||
                window.y + window.height > link.deviceInfo.screenHeight
        ) {
            enterYieldingLocked("INVALID_WINDOW")
            return null
        }
        val hazard = evaluateHazardReasonLocked(sample.state, now, sample.receivedAtMs)
        if (hazard != null) {
            enterYieldingLocked(hazard)
            return null
        }
        if (safetySnapshot.state == SafetyTakeoverState.ACTIVE && this.window == window) {
            return activeSession
        }
        if (this.window != null && this.window != window) {
            enterYieldingLocked("WINDOW_RECONFIGURE")
            return null
        }
        if (startRequest != null || activeSession != null) {
            return null
        }
        if (safetySnapshot.state != SafetyTakeoverState.ARMING || !safetySnapshot.recoveryReady) {
            return null
        }
        val epoch = connEpoch10010.get()
        val seq = seq10010.getAndIncrement()
        val command =
            Xg10Protocol.packStartSession(
                window.x,
                window.y,
                window.mode.keepLayer1,
                0,
                window.hudThreshold,
            )
        if (!enqueueControlCommand(epoch, Xg10Protocol.MSG_START_SESSION, seq, command)) {
            return null
        }
        this.window = window
        startRequest = Pending(seq, now, epoch)
        safetySnapshot =
            stepSafetyMachine(
                safetySnapshot,
                hazardReason = null,
                event = SafetyEvent.START_REQUESTED,
                nowMs = now,
            )
        return null
    }

    @Synchronized
    override fun stopSession() {
        // 幂等守卫：无活跃/挂起会话时不重复发 STOP_SESSION，也不扰动 OEM/COOLDOWN 状态
        if (activeSession == null && startRequest == null) return
        enterYieldingLocked("STOP_SESSION_REQUESTED")
    }

    @Synchronized
    override fun keepAlive(session: Int, sample: VehicleSample): Boolean {
        val now = elapsedMs()
        if (
            safetySnapshot.state != SafetyTakeoverState.ACTIVE ||
                session != activeSession ||
                !firstFrameConfirmed ||
                !linkRef.get().port10010Connected ||
                !linkRef.get().allowDisp ||
                !telemetry.isSafeSample(sample, sample.safetyEpoch, now) ||
                evaluateHazardReasonLocked(sample.state, now, sample.receivedAtMs) != null
        ) {
            return false
        }
        val epoch = connEpoch10010.get()
        val seq = seq10010.getAndIncrement()
        return enqueueControlCommand(epoch, Xg10Protocol.MSG_PING, seq, ByteArray(0))
    }

    @Synchronized
    override fun mayEncodeRestart(sample: VehicleSample): Boolean {
        val current = telemetry.current(elapsedMs()) ?: return false
        // Unknown gear bytes have a display fallback of P. Never use that to authorize a probe.
        return probe.status.permits(current.state) &&
            probe.status.permits(sample.state) &&
            (probe.status == RestartSupport.ACCEPTED ||
                previousPayload?.get(16 + 0x3c) == 'P'.code.toByte())
    }

    @Synchronized
    override fun sendVideoFrame(
        session: Int,
        sample: VehicleSample,
        jpegBytes: ByteArray,
        wantAck: Boolean,
        length: Int,
        restart: Boolean,
    ): Boolean {
        val now = elapsedMs()
        if (
            safetySnapshot.state != SafetyTakeoverState.ACTIVE ||
                session != activeSession ||
                !telemetry.isSafeSample(sample, sample.safetyEpoch, now) ||
                evaluateHazardReasonLocked(sample.state, now, sample.receivedAtMs) != null ||
                length !in 16..minOf(jpegBytes.size, Xg10Protocol.MAX_JPEG_BYTES)
        ) {
            return false
        }
        if (
            restart &&
                (window?.mode != ClusterOutputMode.FULL_THEME || !mayEncodeRestart(sample))
        ) {
            return false
        }
        val epoch = connEpoch10010.get()
        if (!linkRef.get().port10010Connected || !hasActiveOutForEpoch(epoch)) return false
        val seq = seq10010.getAndIncrement()
        val effectiveWantAck =
            wantAck ||
                !firstFrameConfirmed ||
                (restart && probe.status == RestartSupport.UNKNOWN) ||
                probe.status == RestartSupport.PROBING
        val frame =
            PendingVideoFrame(
                connEpoch = epoch,
                session = session,
                seq = seq,
                safetyEpoch = sample.safetyEpoch,
                jpegBytes = jpegBytes.copyOf(length),
                wantAck = effectiveWantAck,
                restart = restart,
                enqueuedAtMs = now,
            )
        synchronized(writerLock) {
            if (activeOutEpoch != epoch || activeOut10010 == null) return false
            // 容量 1 最新帧覆盖槽：直接覆盖待发旧帧，防止低带宽下延迟堆积
            latestVideoFrame = frame
            writerLock.notifyAll()
        }
        return true
    }

    override fun currentLink(): ClusterLinkSnapshot = linkRef.get()

    @Synchronized override fun currentSample(): VehicleSample? = telemetry.current(elapsedMs())

    private fun publishRestartSupport() {
        if (probe.status == linkRef.get().restartSupport) return
        updateLink { it.copy(restartSupport = probe.status) }
        if (probe.status == RestartSupport.DISABLED)
            listener.onProtocolLog("warn", "分段 JPEG 未获确认，已切回常规编码")
        else if (probe.status == RestartSupport.ACCEPTED)
            listener.onProtocolLog("ok", "仪表已确认分段 JPEG 解码")
    }

    @Synchronized
    override fun currentSafetyStatus(): SafetyStatus =
        SafetyStatus(
            state = safetySnapshot.state,
            yieldReason = safetySnapshot.yieldReason,
            safetyEpoch = telemetry.currentSafetyEpoch(),
            lastVideoAckMs = lastVideoAckMs,
            consecutiveDecodeErrors = consecutiveDecodeErrors,
        )

    @Synchronized
    override fun isSafeToSend(expectedSafetyEpoch: Long): Boolean {
        val now = elapsedMs()
        if (safetySnapshot.state != SafetyTakeoverState.ACTIVE) return false
        if (activeSession == null) return false
        val cur = telemetry.current(now) ?: return false
        if (!telemetry.isSafeSample(cur, expectedSafetyEpoch, now)) return false
        return evaluateHazardReasonLocked(cur.state, now, cur.receivedAtMs) == null
    }

    @Synchronized
    override fun triggerSafetyYield(reason: String) {
        val safeReason = reason.ifBlank { "EXTERNAL_YIELD" }
        listener.onProtocolLog("warn", "触发安全退让: $safeReason")
        enterYieldingLocked(safeReason)
    }

    @Synchronized
    private fun isSafeToSendForWriter(session: Int, expectedSafetyEpoch: Long): Boolean =
        activeSession == session && isSafeToSend(expectedSafetyEpoch)

    private fun evaluateHazardReasonLocked(
        state: StandardVehicleState?,
        nowMs: Long,
        receivedAtMs: Long?,
        externalYieldReason: String? = null,
    ): String? {
        val pendingAckAgeMs = pendingVideoAckSinceMs?.let { nowMs - it } ?: 0L
        val writeAgeMs = readWriteInFlightAgeMs(nowMs)
        return evaluateHazardReason(
            state = state,
            nowMs = nowMs,
            link = linkRef.get(),
            receivedAtMs = receivedAtMs,
            pendingAckAgeMs = pendingAckAgeMs,
            writeInFlightAgeMs = writeAgeMs,
            decodeErrors = consecutiveDecodeErrors,
            externalYieldReason = externalYieldReason,
        )
    }

    private fun evaluateAndStepLocked(
        event: SafetyEvent,
        nowMs: Long,
        isNewSnapshot: Boolean = false,
    ) {
        val cur = telemetry.current(nowMs)
        val rawHazard = evaluateHazardReasonLocked(cur?.state, nowMs, cur?.receivedAtMs)
        val hazard =
            if (!linkRef.get().port10010Connected && latchedDisconnectReason != null) {
                latchedDisconnectReason
            } else {
                rawHazard
            }
        if (hazard != null) {
            if (
                safetySnapshot.state == SafetyTakeoverState.ACTIVE ||
                    safetySnapshot.state == SafetyTakeoverState.STARTING
            ) {
                enterYieldingLocked(hazard)
                return
            }
            safetySnapshot =
                stepSafetyMachine(
                    current = safetySnapshot,
                    hazardReason = hazard,
                    event = event,
                    nowMs = nowMs,
                    isNewSnapshot = isNewSnapshot,
                )
            return
        }
        safetySnapshot =
            stepSafetyMachine(
                current = safetySnapshot,
                hazardReason = null,
                event = event,
                nowMs = nowMs,
                isNewSnapshot = isNewSnapshot,
            )
    }

    private fun enterYieldingLocked(reason: String) {
        val hadSession = activeSession != null || startRequest != null
        val alreadyYielding =
            safetySnapshot.state == SafetyTakeoverState.YIELDING && stopRequest != null
        if (
            !hadSession &&
                !alreadyYielding &&
                safetySnapshot.state != SafetyTakeoverState.ACTIVE &&
                safetySnapshot.state != SafetyTakeoverState.STARTING
        ) {
            telemetry.bumpSafetyEpoch()
            clearLatestVideoFrame()
            val nextState =
                if (safetySnapshot.state == SafetyTakeoverState.COOLDOWN) {
                    SafetyTakeoverState.COOLDOWN
                } else {
                    SafetyTakeoverState.OEM
                }
            safetySnapshot = SafetyMachineSnapshot(state = nextState, yieldReason = reason)
            return
        }
        if (alreadyYielding) {
            clearLatestVideoFrame()
            return
        }

        // 0ms 零防抖撤销 safetyEpoch 与待发视频帧
        telemetry.bumpSafetyEpoch()
        val canceledStartSeq = startRequest?.seq
        val epoch = connEpoch10010.get()
        activeSession = null
        firstFrame = null
        firstFrameConfirmed = false
        startRequest = null
        window = null
        pendingVideoAckSinceMs = null
        pendingVideoAckSeq = null
        clearLatestVideoFrame()

        // 若未发出的 START_SESSION 仍在 controlQueue 中，直接撤回，避免先 STOP 后 START 或误触发无会话错误
        val canceledQueuedStart =
            canceledStartSeq != null && cancelQueuedStartCommand(epoch, canceledStartSeq)
        if (canceledQueuedStart) {
            stopRequest = null
            safetySnapshot =
                SafetyMachineSnapshot(state = SafetyTakeoverState.COOLDOWN, yieldReason = reason)
            updateLink { it.copy(sessionReady = false, outputFps = 0f) }
            listener.onProtocolLog("warn", "安全退让($reason)：已撤回未发出的 START_SESSION")
            return
        }

        val canSendStop = linkRef.get().port10010Connected && hasActiveOutForEpoch(epoch)
        if (canSendStop) {
            val seq = seq10010.getAndIncrement()
            stopRequest = Pending(seq, elapsedMs(), epoch)
            safetySnapshot =
                SafetyMachineSnapshot(state = SafetyTakeoverState.YIELDING, yieldReason = reason)
            enqueueStopCommand(epoch, seq)
        } else {
            stopRequest = null
            consecutiveDecodeErrors = 0
            safetySnapshot =
                SafetyMachineSnapshot(state = SafetyTakeoverState.OEM, yieldReason = reason)
        }
        updateLink { it.copy(sessionReady = false, outputFps = 0f) }
        listener.onProtocolLog("warn", "安全退让($reason)：撤销会话并请求恢复原车仪表")
    }

    private fun supervisorLoop() {
        while (running.get()) {
            try {
                Thread.sleep(SUPERVISOR_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break
            checkTimeouts()
        }
    }

    private fun checkTimeouts() {
        val now = elapsedMs()
        var closeEpoch: Int? = null
        var closeReason = ""

        // 先无嵌套锁读取写阻塞状态
        val (stuckEpoch, stuckAge) = readWriteInFlightSnapshot(now)

        synchronized(this) {
            if (stuckEpoch >= 0 && stuckAge > WRITE_BLOCK_TIMEOUT_MS) {
                if (connEpoch10010.get() == stuckEpoch) {
                    if (latchedDisconnectReason == null) {
                        latchedDisconnectReason = "WRITE_BLOCK_TIMEOUT"
                    }
                    enterYieldingLocked("WRITE_BLOCK_TIMEOUT")
                    closeEpoch = stuckEpoch
                    closeReason = "10010 写入阻塞超时(${stuckAge}ms)"
                }
            }
            val ackSince = pendingVideoAckSinceMs
            if (closeEpoch == null && ackSince != null && now - ackSince > VIDEO_ACK_TIMEOUT_MS) {
                val epoch = connEpoch10010.get()
                if (latchedDisconnectReason == null) {
                    latchedDisconnectReason = "VIDEO_ACK_TIMEOUT"
                }
                enterYieldingLocked("VIDEO_ACK_TIMEOUT")
                closeEpoch = epoch
                closeReason = "10010 视频 ACK 超时(${now - ackSince}ms)"
            }
            if (closeEpoch == null) {
                if (probe.status == RestartSupport.PROBING) {
                    val expiredActive = probe.expire(now, activeSession)
                    publishRestartSupport()
                    if (expiredActive) {
                        enterYieldingLocked("RESTART_PROBE_TIMEOUT")
                    }
                }
                if (linkRef.get().vehicleFresh && telemetry.current(now) == null) {
                    invalidateVehicleLocked("车况更新超时")
                }
                val pending = stopRequest ?: startRequest
                if (pending != null && now - pending.since > CONTROL_ACK_TIMEOUT_MS) {
                    if (latchedDisconnectReason == null) {
                        latchedDisconnectReason = "CONTROL_ACK_TIMEOUT"
                    }
                    closeEpoch = pending.connEpoch
                    closeReason = "10010 控制指令 ACK 超时"
                } else {
                    evaluateAndStepLocked(SafetyEvent.TICK, now)
                }
            }
            val dt = now - fpsWindowStart
            if (activeSession != null && dt >= 1000L) {
                val fps = fpsWindowFrames * 1000f / max(1L, dt)
                fpsWindowFrames = 0
                fpsWindowStart = now
                if (fps != 0f || linkRef.get().outputFps != 0f) {
                    updateLink {
                        it.copy(
                            sentFrames = totalSentFrames,
                            lastFrameKb = lastFrameKb,
                            outputFps = fps,
                        )
                    }
                }
            }
        }

        // 在锁外按匹配的 connEpoch 精确强关旧 Socket，绝不误关重连后的新 Socket
        val targetEpoch = closeEpoch
        if (targetEpoch != null) {
            closeSocket10010IfEpoch(targetEpoch, closeReason)
        }
    }

    private fun invalidateVehicleLocked(reason: String, disconnect: Boolean = false) {
        val wasFresh = linkRef.get().vehicleFresh
        enterYieldingLocked(if (disconnect) "PORT_10011_DISCONNECTED" else "VEHICLE_TIMEOUT")
        telemetry.reset(keepTick = !disconnect)
        lastKnownPage = -1
        tireTempCache.fill(25)
        updateLink {
            it.copy(
                vehicleFresh = false,
                dispMode = 0,
                port10011Connected = it.port10011Connected && !disconnect,
                remote10011 = if (disconnect) "" else it.remote10011,
            )
        }
        if (wasFresh) listener.onProtocolLog("warn", "$reason，停止会话并恢复原车仪表")
    }

    @Synchronized
    private fun updateLink(block: (ClusterLinkSnapshot) -> ClusterLinkSnapshot) {
        val next = block(linkRef.get())
        linkRef.set(next)
        listener.onLinkChanged(next)
    }

    // ==================== 10010 单写入者与最新帧覆盖槽 ====================

    private fun hasActiveOutForEpoch(epoch: Int): Boolean =
        synchronized(writerLock) { activeOutEpoch == epoch && activeOut10010 != null }

    private fun readWriteInFlightSnapshot(nowMs: Long): Pair<Int, Long> =
        synchronized(writerLock) {
            val since = writeInFlightSinceMs ?: return -1 to 0L
            writeInFlightEpoch to (nowMs - since)
        }

    private fun readWriteInFlightAgeMs(nowMs: Long): Long =
        synchronized(writerLock) {
            val since = writeInFlightSinceMs ?: return 0L
            nowMs - since
        }

    private fun clearLatestVideoFrame() {
        synchronized(writerLock) { latestVideoFrame = null }
    }

    private fun cancelQueuedStartCommand(epoch: Int, seq: Int): Boolean =
        synchronized(writerLock) {
            val it = controlQueue.iterator()
            var removed = false
            while (it.hasNext()) {
                val cmd = it.next()
                if (
                    cmd.connEpoch == epoch &&
                        cmd.msgType == Xg10Protocol.MSG_START_SESSION &&
                        cmd.seq == seq
                ) {
                    it.remove()
                    removed = true
                }
            }
            removed
        }

    private fun enqueueStopCommand(epoch: Int, seq: Int): Boolean =
        synchronized(writerLock) {
            if (activeOutEpoch != epoch || activeOut10010 == null) return false
            latestVideoFrame = null
            pendingStopCmd = WriteCmd(epoch, Xg10Protocol.MSG_STOP_SESSION, seq, ByteArray(0))
            writerLock.notifyAll()
            true
        }

    private fun enqueueControlCommand(
        epoch: Int,
        msgType: Int,
        seq: Int,
        payload: ByteArray,
        flags: Int = 0,
    ): Boolean =
        synchronized(writerLock) {
            if (activeOutEpoch != epoch || activeOut10010 == null) return false
            controlQueue.addLast(WriteCmd(epoch, msgType, seq, payload, flags))
            writerLock.notifyAll()
            true
        }

    private fun writerLoop10010() {
        while (running.get()) {
            var cmd: WriteCmd? = null
            var video: PendingVideoFrame? = null
            synchronized(writerLock) {
                while (
                    running.get() &&
                        pendingStopCmd == null &&
                        controlQueue.isEmpty() &&
                        latestVideoFrame == null
                ) {
                    try {
                        writerLock.wait(SUPERVISOR_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        if (!running.get()) return
                    }
                }
                if (!running.get()) return
                when {
                    pendingStopCmd != null -> {
                        cmd = pendingStopCmd
                        pendingStopCmd = null
                        latestVideoFrame = null // STOP_SESSION 绝对优先
                    }
                    controlQueue.isNotEmpty() -> {
                        cmd = controlQueue.removeFirst()
                    }
                    latestVideoFrame != null -> {
                        video = latestVideoFrame
                        latestVideoFrame = null
                    }
                }
            }

            if (cmd != null) {
                val c = cmd!!
                if (c.connEpoch != connEpoch10010.get()) continue
                if (c.msgType == Xg10Protocol.MSG_START_SESSION && !shouldStillSendStart(c)) {
                    continue
                }
                val pkt = Xg10Protocol.packFrame(c.msgType, c.seq, c.payload, c.flags)
                writeRawPacket10010(c.connEpoch, pkt)
            } else if (video != null) {
                val frame = video!!
                val ticket = claimVideoWriteLocked(frame) ?: continue
                val flags = if (ticket.wantAck) Xg10Protocol.FLAG_WANT_ACK else 0
                val pkt =
                    Xg10Protocol.packFrame(
                        Xg10Protocol.MSG_VIDEO_MJPEG,
                        frame.seq,
                        frame.jpegBytes,
                        flags,
                    )
                val ok = writeClaimedPacket10010(ticket.connEpoch, ticket.out, ticket.writeId, pkt)
                if (ok) {
                    onVideoFrameWritten(frame)
                } else {
                    rollbackVideoAckOnFailure(ticket)
                }
            }
        }
    }

    private class VideoWriteTicket(
        val connEpoch: Int,
        val out: BufferedOutputStream,
        val writeId: Long,
        val armedAckSeq: Int?,
        val wantAck: Boolean,
    )

    @Synchronized
    private fun claimVideoWriteLocked(frame: PendingVideoFrame): VideoWriteTicket? {
        val now = elapsedMs()
        if (
            frame.connEpoch != connEpoch10010.get() ||
                !isSafeToSendForWriter(frame.session, frame.safetyEpoch)
        ) {
            return null
        }
        // 仅在真正发出前登记首帧与 RestartProbe，避免覆盖槽丢弃旧帧导致 firstFrame/probe.firstSeq 悬空
        if (frame.restart) {
            probe.sent(frame.session, frame.seq, now)
            publishRestartSupport()
        }
        if (firstFrame == null) {
            firstFrame = frame.seq
        }
        val effectiveWantAck =
            frame.wantAck || !firstFrameConfirmed || probe.status == RestartSupport.PROBING
        // 单向锁序 this -> writerLock：将最终 safetyEpoch 校验、writeInFlight 与 ACK 登记原子收敛
        val out: BufferedOutputStream
        val myWriteId: Long
        synchronized(writerLock) {
            if (activeOutEpoch != frame.connEpoch) return null
            out = activeOut10010 ?: return null
            myWriteId = ++nextWriteId
            writeInFlightId = myWriteId
            writeInFlightEpoch = frame.connEpoch
            writeInFlightSinceMs = now
        }
        var armedAckSeq: Int? = null
        if (effectiveWantAck && pendingVideoAckSinceMs == null) {
            // 在 socket.write 之前登记 pendingVideoAck，避免极快 ACK 抢先到达导致状态错位
            pendingVideoAckSinceMs = now
            pendingVideoAckSeq = frame.seq
            armedAckSeq = frame.seq
        }
        return VideoWriteTicket(frame.connEpoch, out, myWriteId, armedAckSeq, effectiveWantAck)
    }

    @Synchronized
    private fun rollbackVideoAckOnFailure(ticket: VideoWriteTicket) {
        if (ticket.armedAckSeq != null && pendingVideoAckSeq == ticket.armedAckSeq) {
            pendingVideoAckSinceMs = null
            pendingVideoAckSeq = null
        }
    }

    @Synchronized
    private fun shouldStillSendStart(cmd: WriteCmd): Boolean =
        safetySnapshot.state == SafetyTakeoverState.STARTING &&
            startRequest?.seq == cmd.seq &&
            startRequest?.connEpoch == cmd.connEpoch

    private fun writeRawPacket10010(expectedEpoch: Int, pkt: ByteArray): Boolean {
        val out: BufferedOutputStream
        val myWriteId: Long
        synchronized(writerLock) {
            if (activeOutEpoch != expectedEpoch) return false
            out = activeOut10010 ?: return false
            myWriteId = ++nextWriteId
            writeInFlightId = myWriteId
            writeInFlightEpoch = expectedEpoch
            writeInFlightSinceMs = elapsedMs()
        }
        return writeClaimedPacket10010(expectedEpoch, out, myWriteId, pkt)
    }

    private fun writeClaimedPacket10010(
        expectedEpoch: Int,
        out: BufferedOutputStream,
        myWriteId: Long,
        pkt: ByteArray,
    ): Boolean =
        try {
            out.write(pkt)
            out.flush()
            true
        } catch (e: Exception) {
            closeSocket10010IfEpoch(expectedEpoch, "10010 写入失败: ${e.message}")
            false
        } finally {
            synchronized(writerLock) {
                if (writeInFlightId == myWriteId) {
                    writeInFlightSinceMs = null
                    writeInFlightEpoch = -1
                }
            }
        }

    @Synchronized
    private fun onVideoFrameWritten(frame: PendingVideoFrame) {
        val now = elapsedMs()
        lastFrameKb = frame.jpegBytes.size / 1024f
        totalSentFrames++
        fpsWindowFrames++
        val dt = now - fpsWindowStart
        if (dt >= 1000L) {
            val fps = fpsWindowFrames * 1000f / max(1L, dt)
            fpsWindowFrames = 0
            fpsWindowStart = now
            updateLink {
                it.copy(
                    sentFrames = totalSentFrames,
                    lastFrameKb = lastFrameKb,
                    outputFps = fps,
                )
            }
        }
    }

    private fun closeSocket10010IfEpoch(expectedEpoch: Int, reason: String) {
        val toClose: Socket? =
            synchronized(this) {
                if (connEpoch10010.get() != expectedEpoch) return
                sock10010
            }
        if (toClose != null) {
            listener.onProtocolLog("warn", "$reason (epoch=$expectedEpoch)，关闭对应 10010 连接")
            runCatching { toClose.close() }
        }
    }

    // ==================== TCP 10010 Accept & Session Loop ====================

    private fun acceptLoop10010() {
        while (running.get()) {
            try {
                val server =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", port10010))
                    }
                srv10010 = server
                while (running.get()) {
                    val sock = server.accept()
                    val oldSock: Socket?
                    val epoch: Int
                    synchronized(this) {
                        oldSock = sock10010
                        epoch = connEpoch10010.incrementAndGet()
                    }
                    runCatching { oldSock?.close() }
                    ioExec.execute { handleClient10010(sock, epoch) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    listener.onProtocolLog("warn", "10010 Server 重建中: ${e.message}")
                    runCatching { Thread.sleep(1000) }
                }
            }
        }
    }

    private fun handleClient10010(sock: Socket, epoch: Int) {
        val remote = sock.remoteSocketAddress.toString()
        sock.tcpNoDelay = true
        sock.soTimeout = 5500 // 5.5 秒读超时，防止锁车异常掉电半开连接
        synchronized(this) {
            if (connEpoch10010.get() != epoch) {
                runCatching { sock.close() }
                return
            }
            resetControl()
            probe.connected()
            sock10010 = sock
            val out = BufferedOutputStream(sock.getOutputStream(), 128 * 1024)
            synchronized(writerLock) {
                activeOut10010 = out
                activeOutEpoch = epoch
                pendingStopCmd = null
                controlQueue.clear()
                latestVideoFrame = null
            }
            seenFirstTelemThisConn = false
            latchedDisconnectReason = null
            // 重连必须等待新的有效车况，绝不复用旧连接状态
            telemetry.reset(keepTick = true)
            safetySnapshot = SafetyMachineSnapshot(state = SafetyTakeoverState.OEM)
            updateLink {
                it.copy(
                    port10010Connected = true,
                    restartSupport = probe.status,
                    remote10010 = remote,
                    vehicleFresh = false,
                    animDone = false,
                    allowDisp = false,
                    sessionReady = false,
                    outputFps = 0f,
                )
            }
        }
        listener.onProtocolLog("ok", "10010 仪表已连入: $remote (epoch=$epoch)")

        try {
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 32 * 1024))
            while (running.get() && !sock.isClosed && connEpoch10010.get() == epoch) {
                val frame = Xg10Protocol.readFrame(input)
                synchronized(this) {
                    if (connEpoch10010.get() != epoch) return
                    val now = elapsedMs()
                    when (frame.msgType) {
                        Xg10Protocol.MSG_HELLO_TELEMETRY ->
                            Xg10Protocol.parseTelemetry(frame.payload)?.let { t ->
                                val prev = linkRef.get()
                                if (
                                    seenFirstTelemThisConn &&
                                        !gateSplashInFlight &&
                                        t.animDone &&
                                        t.allowDisp != prev.allowDisp
                                ) {
                                    desiredGateOn = t.allowDisp
                                }
                                // PING also succeeds on an idle cluster. Its HELLO is authoritative
                                // if a watchdog or a reset removed our acknowledged session.
                                val sessionLostOnCluster =
                                    activeSession != null && t.videoState == 0
                                if (sessionLostOnCluster) {
                                    telemetry.bumpSafetyEpoch()
                                    activeSession = null
                                    firstFrame = null
                                    firstFrameConfirmed = false
                                    startRequest = null
                                    window = null
                                    pendingVideoAckSinceMs = null
                                    pendingVideoAckSeq = null
                                    clearLatestVideoFrame()
                                    safetySnapshot =
                                        SafetyMachineSnapshot(
                                            state = SafetyTakeoverState.COOLDOWN,
                                            yieldReason = "CLUSTER_SESSION_LOST",
                                        )
                                }
                                seenFirstTelemThisConn = true
                                updateLink {
                                    it.copy(
                                        animDone = t.animDone,
                                        allowDisp = t.allowDisp,
                                        sessionReady =
                                            activeSession != null &&
                                                safetySnapshot.state == SafetyTakeoverState.ACTIVE,
                                        outputFps = if (activeSession == null) 0f else it.outputFps,
                                        clusterDecodedFrames = t.decodedFrames,
                                        clusterErrFrames = t.errFrames,
                                        deviceInfo =
                                            it.deviceInfo.copy(
                                                screenWidth = t.screenW,
                                                screenHeight = t.screenH,
                                                caps = t.caps,
                                            ),
                                    )
                                }
                                if (!t.allowDisp || !t.animDone) {
                                    enterYieldingLocked(
                                        if (!t.allowDisp) "ALLOW_DISP_OFF" else "ANIM_NOT_DONE",
                                    )
                                } else if (!sessionLostOnCluster) {
                                    evaluateAndStepLocked(SafetyEvent.TICK, now)
                                }
                            }
                        Xg10Protocol.MSG_DEVICE_INFO -> {
                            runCatching {
                                val o = org.json.JSONObject(String(frame.payload, Charsets.UTF_8))
                                val dev =
                                    linkRef
                                        .get()
                                        .deviceInfo
                                        .copy(
                                            modelId = o.optString("modelId", "F510S"),
                                            displayName = o.optString("displayName", "五菱液晶仪表"),
                                            detectedBy = "MSG_DEVICE_INFO(0x03)",
                                            swVersion = o.optString("swVersion", ""),
                                        )
                                updateLink { it.copy(deviceInfo = dev) }
                                listener.onProtocolLog(
                                    "ok",
                                    "收到扩展机型声明 0x03: ${dev.modelId} (${dev.displayName})",
                                )
                            }
                        }
                        Xg10Protocol.MSG_ACK ->
                            Xg10Protocol.parseAck(frame.payload)?.let { ack ->
                                handleAckLocked(frame.seq, ack.reqType, ack.errCode, now)
                            }
                        else -> Unit
                    }
                }
            }
        } catch (e: SocketTimeoutException) {
            listener.onProtocolLog("warn", "10010 读超时（仪表可能已下电），等待下次重连")
        } catch (_: Exception) {
            listener.onProtocolLog("warn", "10010 仪表已断开: $remote")
        } finally {
            runCatching { sock.close() }
            synchronized(this) {
                synchronized(writerLock) {
                    if (activeOutEpoch == epoch) {
                        activeOut10010 = null
                        activeOutEpoch = -1
                        pendingStopCmd = null
                        controlQueue.clear()
                        latestVideoFrame = null
                    }
                }
                if (connEpoch10010.get() == epoch && sock10010 === sock) {
                    sock10010 = null
                    telemetry.bumpSafetyEpoch()
                    resetControl()
                    val reason =
                        latchedDisconnectReason
                            ?: if (
                                safetySnapshot.state == SafetyTakeoverState.YIELDING &&
                                    !safetySnapshot.yieldReason.isNullOrBlank()
                            ) {
                                safetySnapshot.yieldReason
                            } else {
                                "PORT_10010_DISCONNECTED"
                            }
                    safetySnapshot =
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.OEM,
                            yieldReason = reason,
                        )
                    updateLink {
                        it.copy(
                            port10010Connected = false,
                            remote10010 = "",
                            animDone = false,
                            allowDisp = false,
                            sessionReady = false,
                            outputFps = 0f,
                        )
                    }
                }
            }
        }
    }

    private fun handleAckLocked(seq: Int, request: Int, error: Int, nowMs: Long) {
        val ok = error == Xg10Protocol.ERR_OK
        when (request) {
            Xg10Protocol.MSG_SET_GATE -> {
                if (gateRequest != seq) return
                gateRequest = null
                gateSplashInFlight = false
                if (ok) {
                    updateLink { it.copy(allowDisp = desiredGateOn) }
                    if (!desiredGateOn) {
                        evaluateAndStepLocked(SafetyEvent.TICK, nowMs)
                    }
                }
            }
            Xg10Protocol.MSG_STOP_SESSION -> {
                if (stopRequest?.seq != seq) return
                stopRequest = null
                if (ok) {
                    consecutiveDecodeErrors = 0
                    val cur = telemetry.current(nowMs)
                    val hazard = evaluateHazardReasonLocked(cur?.state, nowMs, cur?.receivedAtMs)
                    safetySnapshot =
                        stepSafetyMachine(
                            current = safetySnapshot,
                            hazardReason = hazard,
                            event = SafetyEvent.STOP_ACK_OK,
                            nowMs = nowMs,
                        )
                } else {
                    val epoch = connEpoch10010.get()
                    val stopErrReason = "STOP_ACK_ERR_$error"
                    if (latchedDisconnectReason == null) {
                        latchedDisconnectReason = stopErrReason
                    }
                    safetySnapshot =
                        stepSafetyMachine(
                            current = safetySnapshot,
                            hazardReason = stopErrReason,
                            event = SafetyEvent.STOP_ACK_FAIL_OR_DISCONNECT,
                            nowMs = nowMs,
                        )
                    listener.onProtocolLog("warn", "STOP_SESSION ACK 异常 err=$error，关闭连接")
                    sock10010?.takeIf { connEpoch10010.get() == epoch }?.let { s ->
                        runCatching { s.close() }
                    }
                }
            }
            Xg10Protocol.MSG_START_SESSION -> {
                if (startRequest?.seq != seq) return
                startRequest = null
                if (ok) {
                    val cur = telemetry.current(nowMs)
                    val hazard = evaluateHazardReasonLocked(cur?.state, nowMs, cur?.receivedAtMs)
                    activeSession = seq
                    firstFrame = null
                    firstFrameConfirmed = false
                    fpsWindowStart = nowMs
                    fpsWindowFrames = 0
                    if (hazard != null || cur == null || !linkRef.get().allowDisp) {
                        enterYieldingLocked(hazard ?: "NO_VEHICLE_STATE")
                    } else {
                        safetySnapshot =
                            stepSafetyMachine(
                                current = safetySnapshot,
                                hazardReason = null,
                                event = SafetyEvent.START_ACK_OK,
                                nowMs = nowMs,
                            )
                        updateLink { it.copy(sessionReady = true) }
                    }
                } else {
                    window = null
                    safetySnapshot =
                        stepSafetyMachine(
                            current = safetySnapshot,
                            hazardReason = "START_ACK_ERR_$error",
                            event = SafetyEvent.START_ACK_FAIL,
                            nowMs = nowMs,
                        )
                }
            }
            Xg10Protocol.MSG_VIDEO_MJPEG -> {
                val start = activeSession ?: return
                if (seq - start <= 0) return
                probe.acknowledge(start, seq, error)
                publishRestartSupport()
                if (ok && seq == firstFrame) {
                    firstFrameConfirmed = true
                }
                if (error == Xg10Protocol.ERR_DECODE_FAIL || error == Xg10Protocol.ERR_BAD_FRAME) {
                    updateLink { it.copy(rejectedSession = start) }
                }
                if (error == Xg10Protocol.ERR_OK || error == Xg10Protocol.ERR_VBUF_BUSY) {
                    lastVideoAckMs = nowMs
                    consecutiveDecodeErrors = 0
                    val pendingSeq = pendingVideoAckSeq
                    if (pendingSeq != null && seq - pendingSeq >= 0) {
                        pendingVideoAckSinceMs = null
                        pendingVideoAckSeq = null
                    }
                } else if (
                    error == Xg10Protocol.ERR_NO_SESSION || error == Xg10Protocol.ERR_DISALLOWED
                ) {
                    enterYieldingLocked("VIDEO_ACK_ERR_$error")
                } else {
                    consecutiveDecodeErrors++
                    if (consecutiveDecodeErrors >= MAX_CONSECUTIVE_DECODE_ERRORS) {
                        enterYieldingLocked("CONSECUTIVE_DECODE_ERRORS")
                    }
                }
            }
        }
        if (!ok) listener.onProtocolLog("warn", "指令 $request 返回 err=$error")
    }

    // ==================== TCP 10011 Accept & Vehicle Telemetry Loop ====================

    private fun acceptLoop10011() {
        while (running.get()) {
            try {
                val server =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", port10011))
                    }
                srv10011 = server
                while (running.get()) {
                    val sock = server.accept()
                    val oldSock: Socket?
                    val epoch: Int
                    synchronized(this) {
                        oldSock = sock10011
                        sock10011 = sock
                        epoch = connEpoch10011.incrementAndGet()
                    }
                    runCatching { oldSock?.close() }
                    ioExec.execute { handleClient10011(sock, epoch) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    listener.onProtocolLog("warn", "10011 Server 重建中: ${e.message}")
                    runCatching { Thread.sleep(1000) }
                }
            }
        }
    }

    private fun handleClient10011(sock: Socket, epoch: Int) {
        val remote = sock.remoteSocketAddress.toString()
        sock.soTimeout = 5500
        synchronized(this) {
            if (epoch != connEpoch10011.get()) {
                runCatching { sock.close() }
                return
            }
            invalidateVehicleLocked("车况通道更换", disconnect = true)
            updateLink { it.copy(port10011Connected = true, remote10011 = remote) }
        }
        listener.onProtocolLog("ok", "10011 车身通道已连入: $remote")

        try {
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 16 * 1024))
            while (running.get() && !sock.isClosed && connEpoch10011.get() == epoch) {
                val frame = Xg10Protocol.readFrame(input)
                if (frame.msgType != Xg10Protocol.MSG_VEHICLE_STATE || frame.payload.size < 184)
                    continue
                val state =
                    synchronized(this) {
                        if (epoch != connEpoch10011.get()) return
                        decodeVehicleState184Locked(frame.payload)
                    }
                if (state != null) listener.onVehicleState(state)
            }
        } catch (_: Exception) {
            listener.onProtocolLog("warn", "10011 车身通道已断开: $remote")
        } finally {
            runCatching { sock.close() }
            synchronized(this) {
                if (connEpoch10011.get() == epoch) {
                    invalidateVehicleLocked("车况通道断开", disconnect = true)
                }
            }
        }
    }

    private fun decodeVehicleState184Locked(payload: ByteArray): StandardVehicleState? {
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val uptimeMs = bb.int.toLong() and 0xFFFFFFFFL
        bb.int // seqChanges
        val allowDisp = (bb.get().toInt() and 0xFF) != 0
        val curPage = bb.get().toInt() and 0xFF
        val dispMode = bb.get().toInt() and 0xFF
        bb.get() // flags
        val pkt10Len = bb.short.toInt() and 0xFFFF
        val pkt11Len = bb.short.toInt() and 0xFFFF
        if (pkt10Len != 112 || pkt11Len != 56 || payload.size != 16 + pkt10Len + pkt11Len)
            return null
        if (!telemetry.advances(uptimeMs)) return null

        val now = elapsedMs()
        // A heartbeat still renews freshness and reaches every subscriber. Reuse the
        // decoded values only for the same live generation and identical body/page/gate.
        val previous = previousPayload
        val old = telemetry.current(now)?.state
        previousPayload = payload
        if (
            old != null &&
                previous != null &&
                old.curPage == curPage &&
                old.allowDisp == allowDisp &&
                old.dispMode == dispMode &&
                (16 until payload.size).all { payload[it] == previous[it] }
        ) {
            val current = old.copy(uptimeMs = uptimeMs, animDone = linkRef.get().animDone)
            return publishAndStepVehicleStateLocked(current, dispMode, now)
        }

        val p10 = ByteBuffer.wrap(payload, 16, pkt10Len).slice().order(ByteOrder.LITTLE_ENDIAN)
        val p11 =
            ByteBuffer.wrap(payload, 16 + pkt10Len, pkt11Len).slice().order(ByteOrder.LITTLE_ENDIAN)

        val powertrain = if ((p10.get(0x01).toInt() and 0xFF) == 0) "EV" else "PHEV"
        val word1 = p10.getInt(0x08).toLong() and 0xFFFFFFFFL
        val word2 = p10.getInt(0x0C).toLong() and 0xFFFFFFFFL
        val odoKm = p10.getInt(0x14).toLong() and 0xFFFFFFFFL
        val tripKm = (p10.getInt(0x18).toLong() and 0xFFFFFFFFL) / 10.0
        val speedKmh = p10.getShort(0x1C).toInt() and 0xFFFF
        val pwrRaw = p10.getShort(0x20).toInt() and 0x7FFF
        val powerKw = pwrRaw - 1020
        val evRangeKm = p10.getShort(0x26).toInt() and 0xFFFF
        val soc = (p10.get(0x2A).toInt() and 0xFF).coerceIn(0, 100)
        val fuelRangeKm = p10.getShort(0x38).toInt() and 0xFFFF
        val fuelBars = p10.get(0x3A).toInt() and 0xFF
        val driveModeByte = p10.get(0x3B).toInt() and 0xFF
        val gearByte = p10.get(0x3C).toInt() and 0xFF
        val driveMode = if (driveModeByte in 32..126) driveModeByte.toChar().toString() else "N"
        // 严禁非法挡位字节回退 "P"：仅 'P'/'R'/'N'/'D' 合法
        val gearValid =
            gearByte == 'P'.code ||
                gearByte == 'R'.code ||
                gearByte == 'N'.code ||
                gearByte == 'D'.code
        val gear = if (gearValid) gearByte.toChar().toString() else "?"
        val powerPct = (p10.get(0x3E).toInt() and 0xFF) - 100
        val faultPopupId = p10.get(0x44).toInt() and 0xFF
        val adasPopupId = p10.get(0x46).toInt() and 0xFF

        val tpmsAlertWord = p10.getShort(0x48).toInt() and 0xFFFF
        val tireAlert =
            intArrayOf(
                tpmsAlertWord and 0x7,
                (tpmsAlertWord ushr 3) and 0x7,
                (tpmsAlertWord ushr 8) and 0x7,
                (tpmsAlertWord ushr 11) and 0x7,
            )
        val tireKpa =
            IntArray(4) { i ->
                val raw = p10.get(0x4A + i).toInt() and 0xFF
                (raw * 137 + 50) / 100
            }
        val muxIdx = p10.get(0x4E).toInt() and 0x03
        val rawTemp = p10.get(0x4F).toInt() and 0xFF
        tireTempCache[muxIdx] = (rawTemp * 65 + 50) / 100 - 40

        val modeAndHighBeamByte = p10.get(0x68).toInt() and 0xFF
        val themeDark = (modeAndHighBeamByte and 0x3F) == 1
        val autoHighBeamMode = (modeAndHighBeamByte ushr 6) and 0x03
        val hdcState = ((word2 ushr 22) and 0x03L).toInt()
        val adasCollisionState = p10.get(0x60).toInt() and 0x07
        val brakeRedActive = (word1 and Xg10Protocol.BRAKE_RED_MASK) != 0L
        val brakeYellowActive =
            !brakeRedActive && ((word1 and Xg10Protocol.BRAKE_YELLOW_MASK) != 0L)
        val unknownLampState = adasCollisionState == 7
        val activeLamps =
            Xg10Protocol.decodeActiveLamps(word1, word2, adasCollisionState, hdcState).toList()

        val hour = p11.get(0x08).toInt() and 0xFF
        val minute = p11.get(0x09).toInt() and 0xFF
        val clockOffset = 16 + pkt10Len + 0x08
        val clockText =
            if (
                old != null &&
                    previous != null &&
                    previous[clockOffset] == hour.toByte() &&
                    previous[clockOffset + 1] == minute.toByte()
            )
                old.clockText
            else String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        val swOffset = 16 + pkt10Len + 0x18
        var swLength = 0
        while (swLength < 19 && payload[swOffset + swLength] != 0.toByte()) swLength++
        val swVersion = String(payload, swOffset, swLength, Charsets.US_ASCII)
        val hevOdoKm = p11.getInt(0x2C).toLong() and 0xFFFFFFFFL

        // 自动机型识别（若未收到 0x03 扩展包，根据软件号特征 + 1280x480 识别 F510S）
        val curLink = linkRef.get()
        val gateTurnedOff = !allowDisp && curLink.allowDisp && !gateSplashInFlight
        if (gateTurnedOff) {
            desiredGateOn = false
        }
        if (curLink.deviceInfo.detectedBy != "MSG_DEVICE_INFO(0x03)" && swVersion.isNotBlank()) {
            val detectedModel =
                when {
                    swVersion.contains("510S", ignoreCase = true) -> "F510S"
                    swVersion.contains("510C", ignoreCase = true) -> "F510C"
                    else -> "F510S"
                }
            if (
                curLink.deviceInfo.swVersion != swVersion ||
                    curLink.deviceInfo.modelId != detectedModel
            ) {
                val dev =
                    curLink.deviceInfo.copy(
                        modelId = detectedModel,
                        displayName =
                            if (detectedModel == "F510S") "五菱星光 S (F510S)"
                            else "五菱车型 ($detectedModel)",
                        detectedBy = "pkt11软件号+分辨率自动识别",
                        swVersion = swVersion,
                    )
                updateLink {
                    it.copy(
                        dispMode = dispMode,
                        allowDisp = if (gateTurnedOff) false else it.allowDisp,
                        deviceInfo = dev,
                    )
                }
            } else if (curLink.dispMode != dispMode || gateTurnedOff) {
                updateLink {
                    it.copy(
                        dispMode = dispMode,
                        allowDisp = if (gateTurnedOff) false else it.allowDisp,
                    )
                }
            }
        } else if (curLink.dispMode != dispMode || gateTurnedOff) {
            updateLink {
                it.copy(
                    dispMode = dispMode,
                    allowDisp = if (gateTurnedOff) false else it.allowDisp,
                )
            }
        }

        // 方向盘分页键变化与方向检测
        if (lastKnownPage != -1 && curPage != lastKnownPage) {
            val dir = computePageDirection(lastKnownPage, curPage)
            listener.onPageKeyEvent(lastKnownPage, curPage, dir)
        }
        lastKnownPage = curPage

        val latestLink = linkRef.get()
        val st =
            StandardVehicleState(
                modelId = latestLink.deviceInfo.modelId,
                screenWidth = latestLink.deviceInfo.screenWidth,
                screenHeight = latestLink.deviceInfo.screenHeight,
                uptimeMs = uptimeMs,
                powertrain = powertrain,
                themeDark = themeDark,
                gear = gear,
                driveMode = driveMode,
                speedKmh = speedKmh,
                powerKw = powerKw,
                powerPct = powerPct,
                soc = soc,
                evRangeKm = evRangeKm,
                fuelRangeKm = fuelRangeKm,
                fuelBars = fuelBars,
                odoKm = odoKm,
                tripKm = tripKm,
                hevOdoKm = hevOdoKm,
                curPage = curPage,
                allowDisp = allowDisp,
                dispMode = dispMode,
                animDone = latestLink.animDone,
                faultPopupId = faultPopupId,
                adasPopupId = adasPopupId,
                tireKpa = tireKpa,
                tireTempC = tireTempCache.copyOf(),
                tireAlert = tireAlert,
                lampWord1 = word1,
                lampWord2 = word2,
                activeLamps = activeLamps,
                swVersion = swVersion,
                clockText = clockText,
                autoHighBeamMode = autoHighBeamMode,
                hdcState = hdcState,
                adasCollisionState = adasCollisionState,
                brakeRedActive = brakeRedActive,
                brakeYellowActive = brakeYellowActive,
                gearValid = gearValid,
                unknownLampState = unknownLampState,
            )
        return publishAndStepVehicleStateLocked(st, dispMode, elapsedMs())
    }

    private fun publishAndStepVehicleStateLocked(
        state: StandardVehicleState,
        dispMode: Int,
        now: Long,
    ): StandardVehicleState {
        val latestLink = linkRef.get()
        val pubResult = telemetry.publishChecked(state, now)
        if (pubResult == VehicleFreshness.PublishResult.IGNORED) {
            return state
        }
        if (!latestLink.vehicleFresh) {
            updateLink { it.copy(vehicleFresh = true, dispMode = dispMode) }
        }
        if (pubResult == VehicleFreshness.PublishResult.EXPIRED_THEN_PUBLISHED) {
            // 跨超时窗口到达的新快照：先强制退让（撤销 safetyEpoch 并单次发 STOP_SESSION）或清零恢复计时
            if (
                safetySnapshot.state == SafetyTakeoverState.ACTIVE ||
                    safetySnapshot.state == SafetyTakeoverState.STARTING
            ) {
                enterYieldingLocked("VEHICLE_TELEMETRY_TIMEOUT")
                return state
            }
            safetySnapshot =
                stepSafetyMachine(
                    current = safetySnapshot,
                    hazardReason = "VEHICLE_TELEMETRY_TIMEOUT",
                    event = SafetyEvent.SNAPSHOT_RECEIVED,
                    nowMs = now,
                    isNewSnapshot = false,
                )
        }
        // 若新快照包含任意退让条件，0ms 立即递增 safetyEpoch 并撤销当前会话；否则计入恢复周期第 1+ 份快照
        evaluateAndStepLocked(SafetyEvent.SNAPSHOT_RECEIVED, now, isNewSnapshot = true)
        return state
    }

    internal fun currentConnEpoch10010(): Int = connEpoch10010.get()

    internal fun markWriteInFlightForTest(epoch: Int, sinceMs: Long?) {
        synchronized(writerLock) {
            if (sinceMs == null) {
                writeInFlightSinceMs = null
                writeInFlightEpoch = -1
            } else {
                writeInFlightId = ++nextWriteId
                writeInFlightEpoch = epoch
                writeInFlightSinceMs = sinceMs
            }
        }
    }

    private fun computePageDirection(prev: Int, curr: Int): Int {
        val iPrev = pageCycle.indexOf(prev)
        val iCurr = pageCycle.indexOf(curr)
        if (iPrev < 0 || iCurr < 0) return 1
        return if ((iPrev + 1) % pageCycle.size == iCurr) 1 else -1
    }

    companion object {
        const val RECOVERY_HOLD_MS = 1500L
        const val RECOVERY_MIN_SNAPSHOTS = 2
        const val VIDEO_ACK_TIMEOUT_MS = 1500L
        const val WRITE_BLOCK_TIMEOUT_MS = 600L
        const val MAX_CONSECUTIVE_DECODE_ERRORS = 2
        const val SUPERVISOR_INTERVAL_MS = 200L
        const val CONTROL_ACK_TIMEOUT_MS = 2500L

        /** 纯函数：按 9 项退让并集判定是否必须 0ms 退回原厂仪表；安全返回 null，否则返回原因码。 */
        fun evaluateHazardReason(
            state: StandardVehicleState?,
            nowMs: Long,
            link: ClusterLinkSnapshot =
                ClusterLinkSnapshot(
                    port10010Connected = true,
                    port10011Connected = true,
                    animDone = true,
                    allowDisp = state?.allowDisp ?: false,
                ),
            receivedAtMs: Long? = null,
            pendingAckAgeMs: Long = 0L,
            writeInFlightAgeMs: Long = 0L,
            decodeErrors: Int = 0,
            externalYieldReason: String? = null,
        ): String? {
            if (!externalYieldReason.isNullOrBlank()) return externalYieldReason
            if (!link.port10010Connected) return "PORT_10010_DISCONNECTED"
            if (!link.port10011Connected) return "PORT_10011_DISCONNECTED"
            if (state == null) return "NO_VEHICLE_STATE"
            if (receivedAtMs != null && nowMs - receivedAtMs !in 0 until VehicleFreshness.TIMEOUT_MS) {
                return "VEHICLE_TIMEOUT"
            }
            if (writeInFlightAgeMs > WRITE_BLOCK_TIMEOUT_MS) return "WRITE_BLOCK_TIMEOUT"
            if (pendingAckAgeMs > VIDEO_ACK_TIMEOUT_MS) return "VIDEO_ACK_TIMEOUT"
            if (decodeErrors >= MAX_CONSECUTIVE_DECODE_ERRORS) return "CONSECUTIVE_DECODE_ERRORS"
            if (!link.animDone) return "ANIM_NOT_DONE"
            if (!state.allowDisp || !link.allowDisp) return "ALLOW_DISP_OFF"
            if (!state.gearValid) return "GEAR_INVALID"
            if (state.gear == "R") return "GEAR_REVERSE"
            if (state.curPage != 0) return "NON_ZERO_PAGE"
            if (state.faultPopupId != 0) return "FAULT_POPUP_${state.faultPopupId}"
            if (state.adasPopupId != 0) return "ADAS_POPUP_${state.adasPopupId}"
            if (state.unknownLampState) return "UNKNOWN_LAMP_STATE"
            if (Xg10Protocol.isSevereRedAlert(state)) return "SEVERE_RED_ALERT"
            return null
        }

        /** 纯函数：6 态安全接管状态机转移（0ms 零防抖退让 + 1.5s 且 ≥2 份递增快照恢复迟滞）。 */
        fun stepSafetyMachine(
            current: SafetyMachineSnapshot,
            hazardReason: String?,
            event: SafetyEvent,
            nowMs: Long,
            isNewSnapshot: Boolean = false,
        ): SafetyMachineSnapshot {
            // 优先处理终结态 ACK 与外部强制退让事件
            if (
                current.state == SafetyTakeoverState.YIELDING &&
                    (event == SafetyEvent.STOP_ACK_OK ||
                        event == SafetyEvent.STOP_ACK_FAIL_OR_DISCONNECT)
            ) {
                return SafetyMachineSnapshot(
                    state = SafetyTakeoverState.COOLDOWN,
                    yieldReason = current.yieldReason ?: hazardReason,
                )
            }
            if (
                current.state == SafetyTakeoverState.STARTING &&
                    event == SafetyEvent.START_ACK_FAIL
            ) {
                return SafetyMachineSnapshot(
                    state = SafetyTakeoverState.COOLDOWN,
                    yieldReason = hazardReason ?: current.yieldReason ?: "START_ACK_FAIL",
                )
            }
            if (event == SafetyEvent.EXTERNAL_YIELD) {
                val next =
                    if (
                        current.state == SafetyTakeoverState.STARTING ||
                            current.state == SafetyTakeoverState.ACTIVE
                    ) {
                        SafetyTakeoverState.YIELDING
                    } else {
                        SafetyTakeoverState.COOLDOWN
                    }
                return SafetyMachineSnapshot(
                    state = next,
                    yieldReason = hazardReason ?: "EXTERNAL_YIELD",
                )
            }

            if (hazardReason != null) {
                return when (current.state) {
                    SafetyTakeoverState.OEM ->
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.OEM,
                            yieldReason = hazardReason,
                        )
                    SafetyTakeoverState.ARMING ->
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.OEM,
                            yieldReason = hazardReason,
                        )
                    SafetyTakeoverState.STARTING,
                    SafetyTakeoverState.ACTIVE ->
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.YIELDING,
                            yieldReason = hazardReason,
                        )
                    SafetyTakeoverState.YIELDING ->
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.YIELDING,
                            yieldReason = current.yieldReason ?: hazardReason,
                        )
                    SafetyTakeoverState.COOLDOWN ->
                        // 恢复期内再遇任何退让条件立即归零重计
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.COOLDOWN,
                            yieldReason = hazardReason,
                        )
                }
            }

            fun advanceClear(base: SafetyMachineSnapshot): Triple<Long, Int, Boolean> {
                val startMs = base.clearSinceMs ?: nowMs
                val count = base.clearSnapshotCount + (if (isNewSnapshot) 1 else 0)
                val ready =
                    (nowMs - startMs >= RECOVERY_HOLD_MS) && (count >= RECOVERY_MIN_SNAPSHOTS)
                return Triple(startMs, count, ready)
            }

            return when (current.state) {
                SafetyTakeoverState.OEM -> {
                    val (startMs, count, ready) = advanceClear(current)
                    SafetyMachineSnapshot(
                        state = SafetyTakeoverState.ARMING,
                        yieldReason = null,
                        clearSinceMs = startMs,
                        clearSnapshotCount = count,
                        recoveryReady = ready,
                    )
                }
                SafetyTakeoverState.ARMING -> {
                    if (event == SafetyEvent.START_REQUESTED && current.recoveryReady) {
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.STARTING,
                            yieldReason = null,
                            clearSinceMs = current.clearSinceMs,
                            clearSnapshotCount = current.clearSnapshotCount,
                            recoveryReady = true,
                        )
                    } else {
                        val (startMs, count, ready) = advanceClear(current)
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.ARMING,
                            yieldReason = null,
                            clearSinceMs = startMs,
                            clearSnapshotCount = count,
                            recoveryReady = ready,
                        )
                    }
                }
                SafetyTakeoverState.STARTING -> {
                    if (event == SafetyEvent.START_ACK_OK) {
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.ACTIVE,
                            yieldReason = null,
                            clearSinceMs = current.clearSinceMs,
                            clearSnapshotCount = current.clearSnapshotCount,
                            recoveryReady = true,
                        )
                    } else {
                        current
                    }
                }
                SafetyTakeoverState.ACTIVE -> current
                SafetyTakeoverState.YIELDING -> current
                SafetyTakeoverState.COOLDOWN -> {
                    val (startMs, count, ready) = advanceClear(current)
                    if (ready) {
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.ARMING,
                            yieldReason = null,
                            clearSinceMs = startMs,
                            clearSnapshotCount = count,
                            recoveryReady = true,
                        )
                    } else {
                        SafetyMachineSnapshot(
                            state = SafetyTakeoverState.COOLDOWN,
                            yieldReason = current.yieldReason,
                            clearSinceMs = startMs,
                            clearSnapshotCount = count,
                            recoveryReady = false,
                        )
                    }
                }
            }
        }
    }
}
