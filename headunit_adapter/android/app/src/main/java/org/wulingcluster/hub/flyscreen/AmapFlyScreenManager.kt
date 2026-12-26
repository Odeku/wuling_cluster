package org.wulingcluster.hub.flyscreen

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.wulingcluster.sdk.FlyFrameProfile
import org.wulingcluster.sdk.InternalMapFrame
import org.wulingcluster.sdk.InternalMapFrameSource
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class FlyState {
    OFF,
    STARTING,
    WAIT_FRAME,
    LIVE,
    STOPPING,
    BACKOFF,
}

/** 飞屏对外状态快照（保留旧 state/statusSummary 流的同时提供目标/实际档位视图）。 */
data class FlyScreenStatus(
    val state: FlyState = FlyState.OFF,
    val summary: String = "飞屏未启用",
    val requestedProfile: FlyFrameProfile = FlyFrameProfile.EMBED_496X288,
    val observedProfile: FlyFrameProfile? = null,
)

/**
 * 单档位双槽位图池（由 frameLock 保护）：
 * - inUseCount[idx] 记录锁外读者占用计数；
 * - 写者仅选 idx != frontIdx && inUseCount[idx] == 0 && idx != writingIdx 的空闲槽；
 * - 换档时直接新建池实例，旧池脱链交 GC 回收，严禁立即 recycle()。
 */
internal class BitmapPool(
    val profile: FlyFrameProfile,
    val bitmaps: Array<Any?> = arrayOfNulls(SLOT_COUNT),
    val inUseCount: IntArray = IntArray(SLOT_COUNT),
    var frontIdx: Int = -1,
    var writingIdx: Int = -1,
) {
    fun pickWritableSlot(): Int {
        for (i in 0 until SLOT_COUNT) {
            if (i != frontIdx && inUseCount[i] == 0 && i != writingIdx) return i
        }
        return -1
    }

    companion object {
        const val SLOT_COUNT = 2
    }
}

internal enum class FramePublishResult {
    PUBLISHED,
    DROPPED_BUSY,
    REJECTED_STALE_OR_WRONG_PROFILE,
}

internal data class LeasedFrame<F : Any>(
    val pool: BitmapPool,
    val slotIdx: Int,
    val frame: F,
)

/**
 * 双槽 + 读者占用保护 + 档位过滤的纯核心状态机（供生产与 JVM 单测共享）：
 * - 仅当收到匹配 requestedProfile 且属当前代际的帧时才发布、更新 observedProfile 或换池；
 * - 双槽均被读者借用时直接丢帧，绝不覆写、绝不阻塞；
 * - 旧池脱链后交 GC 回收，绝不调用 recycle()。
 */
internal class DualSlotFrameStore<B : Any, F : Any>(
    private val frameLock: Any,
    private val bitmapFactory: (FlyFrameProfile) -> B,
    private val copyPixels: (B, ByteBuffer) -> Unit,
    private val frameFactory: (gen: Int, seq: Int, capturedElapsedNs: Long, profile: FlyFrameProfile, bitmap: B) -> F,
    private val isRecycled: (B) -> Boolean = { false },
) {
    @Volatile var observedProfile: FlyFrameProfile? = null
        private set
    internal var activePool: BitmapPool? = null
        private set
    private var latestPool: BitmapPool? = null
    private var latestSlotIdx: Int = -1
    private var latestFrameRef: F? = null
    private var clearEpoch: Long = 0L

    var poolCreateCount: Int = 0
        private set
    var droppedBusyCount: Int = 0
        private set

    fun latestFrameLocked(): F? = latestFrameRef

    fun acquireLatestLocked(): LeasedFrame<F>? {
        val pool = latestPool ?: return null
        val idx = latestSlotIdx
        val frame = latestFrameRef ?: return null
        if (idx !in 0 until BitmapPool.SLOT_COUNT) return null
        pool.inUseCount[idx]++
        return LeasedFrame(pool, idx, frame)
    }

    fun releaseLocked(pool: BitmapPool, slotIdx: Int) {
        if (slotIdx in 0 until BitmapPool.SLOT_COUNT && pool.inUseCount[slotIdx] > 0) {
            pool.inUseCount[slotIdx]--
        }
    }

    fun clearLocked(dropPool: Boolean = false): Boolean {
        val prevObs = observedProfile
        clearEpoch++
        latestPool = null
        latestSlotIdx = -1
        latestFrameRef = null
        observedProfile = null
        if (dropPool) {
            activePool = null
        }
        return prevObs != null
    }

    @Suppress("UNCHECKED_CAST")
    fun tryPublish(
        gen: Int,
        seq: Int,
        capturedElapsedNs: Long,
        headerProfile: FlyFrameProfile,
        rgbaWrap: ByteBuffer,
        isCurrentGen: (Int) -> Boolean,
        requestedProfile: () -> FlyFrameProfile,
        onPublishedLocked: () -> Unit = {},
    ): FramePublishResult {
        val targetPool: BitmapPool
        val targetSlot: Int
        val isNewPool: Boolean
        val existingBmp: B?
        val startClearEpoch: Long

        synchronized(frameLock) {
            if (!isCurrentGen(gen) || headerProfile != requestedProfile()) {
                return FramePublishResult.REJECTED_STALE_OR_WRONG_PROFILE
            }
            startClearEpoch = clearEpoch
            val current = activePool
            if (current != null && current.profile == headerProfile) {
                val picked = current.pickWritableSlot()
                if (picked < 0) {
                    droppedBusyCount++
                    return FramePublishResult.DROPPED_BUSY
                }
                current.writingIdx = picked
                targetPool = current
                targetSlot = picked
                isNewPool = false
                existingBmp = current.bitmaps[picked] as? B
            } else {
                // 目标档位变化时延迟至新帧写入成功再切换池引用，旧池脱链交 GC 回收
                targetPool = BitmapPool(headerProfile)
                targetPool.writingIdx = 0
                targetSlot = 0
                isNewPool = true
                existingBmp = null
            }
        }

        val frame: F
        val bmp: B
        var clearedWriting = false
        try {
            bmp = if (existingBmp != null && !isRecycled(existingBmp)) {
                existingBmp
            } else {
                bitmapFactory(headerProfile)
            }
            rgbaWrap.clear()
            rgbaWrap.limit(headerProfile.payloadBytes)
            copyPixels(bmp, rgbaWrap)
            frame = frameFactory(gen, seq, capturedElapsedNs, headerProfile, bmp)
        } finally {
            if (!isNewPool) {
                // 失败或异常时复位 writingIdx，避免槽位泄漏
                synchronized(frameLock) {
                    if (targetPool.writingIdx == targetSlot) {
                        targetPool.writingIdx = -1
                    }
                    clearedWriting = true
                }
            }
        }

        synchronized(frameLock) {
            if (!clearedWriting && targetPool.writingIdx == targetSlot) {
                targetPool.writingIdx = -1
            }
            if (!isCurrentGen(gen) || headerProfile != requestedProfile() || clearEpoch != startClearEpoch) {
                return FramePublishResult.REJECTED_STALE_OR_WRONG_PROFILE
            }
            if (isNewPool) {
                poolCreateCount++
                activePool = targetPool
            }
            targetPool.bitmaps[targetSlot] = bmp
            targetPool.frontIdx = targetSlot
            latestPool = targetPool
            latestSlotIdx = targetSlot
            latestFrameRef = frame
            observedProfile = headerProfile
            onPublishedLocked()
            return FramePublishResult.PUBLISHED
        }
    }
}

/**
 * 单一模式权威源与串行 MODE 控制通道：
 * - stateLock 仅保护内存状态（requestedProfile / 连接代次 / 活动写句柄），绝不持锁做 I/O；
 * - 所有写入经 dispatch 串行投递执行，旧连接回调按代次严格隔离，绝不覆盖新意图或新连接。
 */
internal class ProfileCommandChannel(
    initialProfile: FlyFrameProfile = FlyFrameProfile.EMBED_496X288,
    private val dispatch: (() -> Unit) -> Unit = { task -> task() },
    private val onSendError: (gen: Int, reason: String) -> Unit = { _, _ -> },
) {
    private val stateLock = Any()
    @Volatile private var _requestedProfile: FlyFrameProfile = initialProfile
    private var activeConnGen: Int = 0
    private var activeWriter: ((ByteArray) -> Unit)? = null
    private var lastSentGen: Int = 0
    private var lastSentProfile: FlyFrameProfile? = null

    val requestedProfile: FlyFrameProfile
        get() = _requestedProfile

    fun setRequestedProfile(profile: FlyFrameProfile): Boolean {
        val shouldFlush: Boolean
        val changed: Boolean
        synchronized(stateLock) {
            changed = _requestedProfile != profile
            _requestedProfile = profile
            shouldFlush = activeWriter != null
        }
        if (shouldFlush) {
            dispatch { flushLatest() }
        }
        return changed
    }

    /** 鉴权握手成功后绑定新连接并原子读取最新 requestedProfile 立即补发。 */
    fun onConnectionAuthenticated(gen: Int, writer: (ByteArray) -> Unit) {
        val accepted: Boolean
        synchronized(stateLock) {
            if (gen < activeConnGen) {
                accepted = false
            } else {
                activeConnGen = gen
                activeWriter = writer
                lastSentGen = 0
                lastSentProfile = null
                accepted = true
            }
        }
        if (accepted) {
            dispatch { flushLatest() }
        }
    }

    /** 仅在代次匹配当前活动连接时摘除句柄，绝不影响新连接或最新 requestedProfile。 */
    fun onConnectionClosed(gen: Int) {
        synchronized(stateLock) {
            if (activeConnGen == gen) {
                activeWriter = null
            }
        }
    }

    private fun flushLatest() {
        val gen: Int
        val writer: (ByteArray) -> Unit
        val profile: FlyFrameProfile
        synchronized(stateLock) {
            val w = activeWriter ?: return
            val p = _requestedProfile
            if (activeConnGen == lastSentGen && p == lastSentProfile) return
            gen = activeConnGen
            writer = w
            profile = p
        }
        val payload = FlyScreenProtocol.formatProfileCommand(profile).toByteArray(Charsets.US_ASCII)
        try {
            writer(payload)
            synchronized(stateLock) {
                if (activeConnGen == gen && activeWriter === writer) {
                    lastSentGen = gen
                    lastSentProfile = profile
                }
            }
        } catch (t: Throwable) {
            var cleared = false
            synchronized(stateLock) {
                if (activeConnGen == gen && activeWriter === writer) {
                    activeWriter = null
                    cleared = true
                }
            }
            if (cleared) {
                onSendError(gen, "mode_send_failed:${t.javaClass.simpleName}")
            }
        }
    }
}

/** 纯逻辑重试策略：总计最多 3 次尝试，失败按 3s / 10s 两档退避后耗尽。 */
internal class FlyRetryPolicy(
    val maxAttempts: Int = FlyScreenProtocol.MAX_START_ATTEMPTS,
    val backoffDelaysMs: LongArray = FlyScreenProtocol.BACKOFF_DELAYS_MS,
) {
    var attemptsMade: Int = 0
        private set
    var exhausted: Boolean = false
        private set

    fun nextAttemptAllowed(): Boolean = !exhausted && attemptsMade < maxAttempts

    fun recordAttemptStarted(): Int {
        check(nextAttemptAllowed()) { "no more attempts allowed" }
        attemptsMade++
        return attemptsMade
    }

    /** 记录一次失败，返回下一步退避毫秒数；若达到 maxAttempts 返回 null 并标记耗尽。 */
    fun recordFailure(): Long? {
        if (attemptsMade >= maxAttempts) {
            exhausted = true
            return null
        }
        val delayIdx = (attemptsMade - 1).coerceIn(0, backoffDelaysMs.lastIndex)
        return backoffDelaysMs[delayIdx]
    }

    fun reset() {
        attemptsMade = 0
        exhausted = false
    }
}

internal data class WakeStep(
    val delayMs: Long,
    val mode: Int,
)

/** 稳定常驻 VD 模式下的轻量 10116 唤醒序列定义：t=0(mode=1) -> +2s(mode=1) -> +4s(mode=0)。 */
internal object FlyWakeSchedule {
    val STEPS: List<WakeStep> = listOf(
        WakeStep(delayMs = 0L, mode = FlyScreenProtocol.EXTSCREEN_MODE_INFO),
        WakeStep(delayMs = FlyScreenProtocol.WAKE_STEP2_DELAY_MS, mode = FlyScreenProtocol.EXTSCREEN_MODE_INFO),
        WakeStep(delayMs = FlyScreenProtocol.WAKE_STEP3_DELAY_MS, mode = FlyScreenProtocol.EXTSCREEN_MODE_FALLBACK),
    )
}

/** LIVE 态停帧后的轻唤醒重试策略：最多 2 次延迟重试（3s / 10s），耗尽后安静待机不销毁 VD。 */
internal class StaleWakeRetryPolicy(
    private val backoffDelaysMs: LongArray = FlyScreenProtocol.STALE_WAKE_BACKOFF_MS,
) {
    var retriesIssued: Int = 0
        private set

    fun nextBackoffDelayMs(): Long? {
        if (retriesIssued >= backoffDelaysMs.size) return null
        return backoffDelaysMs[retriesIssued++]
    }

    fun reset() {
        retriesIssued = 0
    }
}

internal enum class AmapProcessProbeResult {
    ALIVE,
    NOT_RUNNING,
    QUERY_FAILED,
}

internal enum class ResidentPollAction {
    IGNORE_KEEP_SESSION,
    ENTER_STANDBY_AMAP_EXITED,
    WAKE_AMAP_COLD_START,
    NOOP,
}

/** 将 ps 输出分类为三态：空输出/错误/异常提示一律归 QUERY_FAILED，严禁误判为 NOT_RUNNING。 */
internal fun classifyAmapProbeOutput(rawOutput: String): AmapProcessProbeResult {
    val trimmed = rawOutput.trim()
    if (trimmed.isEmpty() ||
        trimmed.contains("Exception", ignoreCase = true) ||
        trimmed.contains("Error", ignoreCase = true) ||
        trimmed.contains("Failure", ignoreCase = true) ||
        trimmed.contains("Permission Denial", ignoreCase = true) ||
        trimmed.contains("not found", ignoreCase = true) ||
        trimmed.startsWith("usage:", ignoreCase = true) ||
        trimmed.startsWith("ps:", ignoreCase = true)
    ) {
        return AmapProcessProbeResult.QUERY_FAILED
    }
    if (FlyScreenProtocol.isAmapMainProcessRunning(trimmed)) {
        return AmapProcessProbeResult.ALIVE
    }
    // 需确认确实是有效的 ps 进程列表（表头或含至少一行合法名称），否则判 QUERY_FAILED
    val hasValidLine = trimmed.lineSequence().any { raw ->
        val line = raw.replace("\r", "").trim()
        line == "NAME" || line == "CMD" || line.startsWith("USER ") || line.startsWith("PID ") ||
            line.contains('.') || line.contains(':')
    }
    return if (hasValidLine) AmapProcessProbeResult.NOT_RUNNING else AmapProcessProbeResult.QUERY_FAILED
}

/**
 * 稳定常驻 VD 模式下基于高德三态探测的轮询决策（绝不因高德未启动/退出而销毁 VD）：
 * - QUERY_FAILED：保留现有会话、画面与全部重试状态；
 * - NOT_RUNNING（且上次为 ALIVE）：清画面、停唤醒、转入常驻待机；
 * - ALIVE（从 NOT_RUNNING 恢复）：延迟 4000ms 发起一轮轻量 10116 唤醒。
 */
internal fun decideResidentPollAction(
    probe: AmapProcessProbeResult,
    wasAlive: Boolean,
): ResidentPollAction = when (probe) {
    AmapProcessProbeResult.QUERY_FAILED -> ResidentPollAction.IGNORE_KEEP_SESSION
    AmapProcessProbeResult.NOT_RUNNING ->
        if (wasAlive) ResidentPollAction.ENTER_STANDBY_AMAP_EXITED else ResidentPollAction.NOOP
    AmapProcessProbeResult.ALIVE ->
        if (!wasAlive) ResidentPollAction.WAKE_AMAP_COLD_START else ResidentPollAction.NOOP
}

/**
 * 代际安全的第二次 10116 广播门禁（线程安全）：
 * 小八版高德 9.5 建 Surface 时会先吐 1 帧初始化帧，故需至少收到 confirmFrames(默认3) 帧
 * 才确认持续出流并取消计划中的第 2 次 10116；仅收到 1~2 帧时 1500ms 到点仍补发。
 */
internal class SecondBroadcastGuard(
    val confirmFrames: Int = FlyScreenProtocol.LIVE_CONFIRM_FRAMES,
    val liveMinFrames: Int = FlyScreenProtocol.LIVE_MIN_FRAMES,
) {
    init {
        require(confirmFrames >= 1) { "confirmFrames must be >= 1" }
        require(liveMinFrames >= 1) { "liveMinFrames must be >= 1" }
    }

    private var currentGen: Int = 0
    private var receivedFrames: Int = 0
    private var secondBroadcastCancelled: Boolean = false

    @Synchronized
    fun onNewSession(gen: Int) {
        currentGen = gen
        receivedFrames = 0
        secondBroadcastCancelled = false
    }

    /** 记录本代收到一帧；仅在累计帧数首次达到 confirmFrames 时返回 true（通知取消第 2 次 10116）。 */
    @Synchronized
    fun onFrameReceived(gen: Int): Boolean {
        if (gen != currentGen) return false
        receivedFrames++
        if (!secondBroadcastCancelled && receivedFrames >= confirmFrames) {
            secondBroadcastCancelled = true
            return true
        }
        return false
    }

    @Synchronized
    fun receivedFrameCount(gen: Int): Int = if (gen == currentGen) receivedFrames else 0

    @Synchronized
    fun shouldEnterLive(gen: Int): Boolean =
        gen == currentGen && receivedFrames >= liveMinFrames

    @Synchronized
    fun shouldSendSecondBroadcast(taskGen: Int): Boolean =
        taskGen == currentGen && !secondBroadcastCancelled && receivedFrames < confirmFrames
}

/**
 * 帧保鲜与会话活性分离追踪器：
 * 渲染线程只读调用 isRenderable()，严禁清零 sessionLastFrameElapsedMs；
 * 仅控制执行器调用 isSessionStale() 判定停帧超时并执行 clearSession()。
 */
internal class FrameFreshnessTracker(
    private val staleTimeoutMs: Long = FlyScreenProtocol.STALE_FRAME_TIMEOUT_MS,
) {
    @Volatile var sessionLastFrameElapsedMs: Long = 0L
        private set
    @Volatile var hasVisibleFrame: Boolean = false
        private set

    fun recordFrame(nowElapsedMs: Long): Boolean {
        val wasFirst = !hasVisibleFrame
        hasVisibleFrame = true
        sessionLastFrameElapsedMs = nowElapsedMs
        return wasFirst
    }

    /** 仅判断当前是否可向渲染层暴露画面，绝对不修改 sessionLastFrameElapsedMs。 */
    fun isRenderable(isLiveState: Boolean, nowElapsedMs: Long): Boolean {
        val last = sessionLastFrameElapsedMs
        if (!isLiveState || !hasVisibleFrame || last <= 0L) return false
        return (nowElapsedMs - last) < staleTimeoutMs
    }

    /** 由控制执行器统一检查停帧超时。 */
    fun isSessionStale(isLiveState: Boolean, nowElapsedMs: Long): Boolean {
        val last = sessionLastFrameElapsedMs
        return isLiveState && last > 0L && (nowElapsedMs - last) >= staleTimeoutMs
    }

    fun clearSession() {
        hasVisibleFrame = false
        sessionLastFrameElapsedMs = 0L
    }
}

/**
 * 残留偏移恢复硬门禁与独立重试状态：
 * - 启动恢复或停止还原失败时置 pendingOffsetRecovery = true，阻断任何新建 VD / 夺权；
 * - pollRecoveryIfNeeded() 独立于高德主进程存活状态重试还原。
 */
internal class FlyRecoveryGate(
    private val store: MockOffsetOwnershipStore,
) {
    var startupRecoveryDone: Boolean = false
        private set
    var pendingOffsetRecovery: Boolean = false
        private set

    fun needsRecovery(): Boolean = !startupRecoveryDone || pendingOffsetRecovery

    fun ensureRecoveredBeforeStart(): Boolean {
        if (!needsRecovery()) return true
        val ok = if (!startupRecoveryDone) {
            store.cleanupStaleOnStartup()
        } else {
            store.restoreIfOwned("pending_recovery_gate")
        }
        if (ok) {
            startupRecoveryDone = true
            pendingOffsetRecovery = false
            return true
        }
        pendingOffsetRecovery = true
        return false
    }

    fun onStopRestoreFinished(restored: Boolean) {
        if (restored) {
            pendingOffsetRecovery = false
            startupRecoveryDone = true
        } else {
            pendingOffsetRecovery = true
        }
    }

    fun pollRecoveryIfNeeded(): Boolean {
        if (!needsRecovery()) return true
        val ok = if (!startupRecoveryDone) {
            store.cleanupStaleOnStartup()
        } else {
            store.restoreIfOwned("poll_recovery")
        }
        if (ok) {
            startupRecoveryDone = true
            pendingOffsetRecovery = false
            return true
        }
        pendingOffsetRecovery = true
        return false
    }
}

/**
 * 高德 9.5 原生 1002 专用飞屏管理器（稳定常驻 VD + 轻量 10116 唤醒）：
 * - 高德 9.5 在初始化时缓存已有 Display 与 VIRTUAL_DISPLAY_MOCK_OFFSET，故保持唯一常驻 VD 不因无帧/高德未起重建；
 * - 仅守护崩溃、帧 Socket EOF、ADB 失败、stop() 或 MOCK_OFFSET 外部篡改冲突时销毁 VD；
 * - 100% 保留 MockOffsetOwnershipStore、FlyRecoveryGate、FrameFreshnessTracker 与三态进程探测安全门禁。
 */
class AmapFlyScreenManager(
    private val context: Context,
    private val onLog: (String) -> Unit,
) : InternalMapFrameSource {

    private val _state = MutableStateFlow(FlyState.OFF)
    val state: StateFlow<FlyState> = _state.asStateFlow()

    private val _statusSummary = MutableStateFlow("飞屏未启用")
    val statusSummary: StateFlow<String> = _statusSummary.asStateFlow()

    private val _status = MutableStateFlow(FlyScreenStatus())
    val status: StateFlow<FlyScreenStatus> = _status.asStateFlow()

    private val statusLock = Any()
    @Volatile private var currentState: FlyState = FlyState.OFF
    @Volatile private var currentSummary: String = "飞屏未启用"

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lf_fly_ctrl").apply { isDaemon = true }
    }
    private val cmdExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lf_fly_cmd_tx").apply { isDaemon = true }
    }

    private val profileChannel = ProfileCommandChannel(
        initialProfile = FlyFrameProfile.EMBED_496X288,
        dispatch = { task -> cmdExecutor.execute(task) },
        onSendError = { gen, reason ->
            executor.execute {
                if (enabled && gen == activeGen &&
                    (_state.value == FlyState.WAIT_FRAME || _state.value == FlyState.LIVE)
                ) {
                    handleDaemonFailureLocked(gen, reason)
                }
            }
        },
    )

    private val adbClient by lazy { LocalAdb5557Client(keyDir = context.filesDir) }
    private val mockOffsetStore by lazy {
        MockOffsetOwnershipStore(
            persistence = AtomicFileMockOffsetPersistence(
                File(context.filesDir, "flyscreen_mock_offset.state"),
            ),
            settings = AdbMockOffsetSettingsGateway(adbClient),
            onLog = ::emitLog,
        )
    }
    private val recoveryGate by lazy { FlyRecoveryGate(mockOffsetStore) }

    private val secureRandom = SecureRandom()
    private val daemonRetryPolicy = FlyRetryPolicy()
    private val staleWakeRetryPolicy = StaleWakeRetryPolicy()
    private val secondBroadcastGuard = SecondBroadcastGuard()
    private val freshness = FrameFreshnessTracker()
    private val daemonGenCounter = AtomicInteger(0)
    private val wakeGenCounter = AtomicInteger(0)

    // 帧槽双缓冲与读者占用保护（由 frameLock 保护）
    private val frameLock = Any()
    private val slotStore = DualSlotFrameStore<Bitmap, InternalMapFrame>(
        frameLock = frameLock,
        bitmapFactory = { profile ->
            Bitmap.createBitmap(profile.dstW, profile.dstH, Bitmap.Config.ARGB_8888)
        },
        copyPixels = { bmp, rgbaWrap -> bmp.copyPixelsFromBuffer(rgbaWrap) },
        frameFactory = { gen, seq, capturedElapsedNs, profile, bmp ->
            InternalMapFrame(
                generation = gen,
                frameSeq = seq,
                capturedElapsedNs = capturedElapsedNs,
                width = profile.dstW,
                height = profile.dstH,
                bitmap = bmp,
            )
        },
        isRecycled = { bmp -> bmp.isRecycled },
    )
    @Volatile private var activeGen = 0
    @Volatile private var activeWakeGen = 0
    @Volatile private var activeSeq = 0

    // 控制线程专属状态
    @Volatile private var enabled = false
    private var ownerSession: String = ""
    private var activeDisplayId = -1
    private var controlStream: Adb5557Stream? = null
    private var frameSocket: Socket? = null
    private var stdoutThread: Thread? = null
    private var frameRxThread: Thread? = null
    private var startBroadcastSent = false
    private var lastAmapAlive = false
    private var exhaustedDaemon = false
    private var inStaleWakeLoop = false
    private var liveSinceElapsedMs = 0L

    @Volatile private var wakeStepFutures: List<ScheduledFuture<*>> = emptyList()
    @Volatile private var wakeRoundTimeoutFuture: ScheduledFuture<*>? = null
    private var staleWakeRetryFuture: ScheduledFuture<*>? = null
    private var backoffFuture: ScheduledFuture<*>? = null
    private var watchdogFuture: ScheduledFuture<*>? = null
    private var amapPollFuture: ScheduledFuture<*>? = null

    fun start() {
        enabled = true
        executor.execute {
            if (!enabled) return@execute
            exhaustedDaemon = false
            daemonRetryPolicy.reset()
            staleWakeRetryPolicy.reset()
            ensureWatchersLocked()
            if (!isDaemonHealthyLocked() &&
                (_state.value == FlyState.OFF || _state.value == FlyState.BACKOFF)
            ) {
                attemptStartDaemonLocked()
            }
        }
    }

    fun stop() {
        enabled = false
        executor.execute {
            if (enabled) return@execute
            exhaustedDaemon = false
            daemonRetryPolicy.reset()
            staleWakeRetryPolicy.reset()
            cancelDaemonAndWakeTimersLocked()
            watchdogFuture?.cancel(false)
            watchdogFuture = null
            stopSessionLocked(restoreMockOffset = true, reason = "stop")
            if (recoveryGate.needsRecovery()) {
                // 停止时若还原失败，保留低频轮询独立重试，直至 5557 恢复并清除残留
                ensurePollWatcherLocked()
                setState(FlyState.OFF, "待恢复系统偏移残留")
            } else {
                amapPollFuture?.cancel(false)
                amapPollFuture = null
                setState(FlyState.OFF, "飞屏已停止")
            }
        }
    }

    fun reconnectNow() {
        enabled = true
        executor.execute {
            if (!enabled) return@execute
            ensureWatchersLocked()
            if (recoveryGate.needsRecovery()) {
                exhaustedDaemon = false
                daemonRetryPolicy.reset()
                staleWakeRetryPolicy.reset()
                attemptStartDaemonLocked()
                return@execute
            }
            if (isDaemonHealthyLocked()) {
                // VD 已健康常驻：复核 MOCK_OFFSET 归属后直接轻量唤醒，绝不销毁重涨 displayId
                when (mockOffsetStore.acquireChecked(ownerSession, activeDisplayId)) {
                    MockOffsetAcquireResult.CONFLICT_EXTERNAL_MODIFICATION -> {
                        exhaustedDaemon = true
                        cancelDaemonAndWakeTimersLocked()
                        stopSessionLocked(restoreMockOffset = false, reason = "mock_offset_conflict")
                        setState(FlyState.OFF, "系统偏移已被外部修改，已中止飞屏")
                        emitLog("flyscreen: 重连复核发现 MOCK_OFFSET 被外部修改，拒绝覆盖并中止会话")
                        return@execute
                    }
                    MockOffsetAcquireResult.ERROR -> {
                        emitLog("flyscreen: 重连复核 MOCK_OFFSET 失败，保留常驻 VD 继续尝试轻唤醒")
                    }
                    MockOffsetAcquireResult.ACQUIRED -> Unit
                }
                staleWakeRetryPolicy.reset()
                inStaleWakeLoop = false
                synchronized(frameLock) { clearFrameLocked() }
                scheduleWakeRoundLocked(initialDelayMs = 0L, reason = "manual_reconnect", fromStaleRetry = false)
                return@execute
            }
            exhaustedDaemon = false
            daemonRetryPolicy.reset()
            staleWakeRetryPolicy.reset()
            cancelDaemonAndWakeTimersLocked()
            stopSessionLocked(restoreMockOffset = false, reason = "reconnect")
            attemptStartDaemonLocked()
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled) start() else stop()
    }

    /** 设置目标飞屏档位；已鉴权连接存在时直接热切发送 MODE <token>\n（不重启守护、不重建 VD、不改 MOCK_OFFSET）。 */
    fun setRequestedProfile(profile: FlyFrameProfile) {
        val changed = profileChannel.setRequestedProfile(profile)
        if (changed) {
            publishStatus()
            emitLog("flyscreen: 切换目标档位 profile=${profile.wireToken} (vd=$activeDisplayId)")
        }
    }

    override val observedProfile: FlyFrameProfile?
        get() = slotStore.observedProfile

    override fun snapshotLatestFrame(nowElapsedMs: Long): InternalMapFrame? {
        synchronized(frameLock) {
            // 仅返回可见性结果，严禁在此修改/清零 sessionLastFrameElapsedMs 以防看门狗失效
            return if (isFrameLiveLocked(nowElapsedMs)) slotStore.latestFrameLocked() else null
        }
    }

    override fun <T> withLatestFrame(nowMs: Long, block: (InternalMapFrame?) -> T): T {
        var leased: LeasedFrame<InternalMapFrame>? = null
        synchronized(frameLock) {
            if (isFrameLiveLocked(nowMs)) {
                leased = slotStore.acquireLatestLocked()
            }
        }
        val activeLease = leased
        return try {
            block(activeLease?.frame)
        } finally {
            if (activeLease != null) {
                synchronized(frameLock) {
                    slotStore.releaseLocked(activeLease.pool, activeLease.slotIdx)
                }
            }
        }
    }

    override fun isStreamLive(nowElapsedMs: Long): Boolean = synchronized(frameLock) {
        isFrameLiveLocked(nowElapsedMs)
    }

    override fun currentGeneration(): Int = activeGen

    override fun currentFrameSeq(): Int = activeSeq

    private fun isFrameLiveLocked(nowElapsedMs: Long): Boolean =
        slotStore.latestFrameLocked() != null && freshness.isRenderable(_state.value == FlyState.LIVE, nowElapsedMs)

    private fun clearFrameLocked(dropPool: Boolean = false): Boolean {
        val obsChanged = slotStore.clearLocked(dropPool = dropPool)
        freshness.clearSession()
        activeSeq = 0
        return obsChanged
    }

    private fun ensureWatchersLocked() {
        ensurePollWatcherLocked()
        if (watchdogFuture == null || watchdogFuture?.isCancelled == true) {
            watchdogFuture = executor.scheduleWithFixedDelay(
                { checkFrameStaleLocked() },
                WATCHDOG_INTERVAL_MS,
                WATCHDOG_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun ensurePollWatcherLocked() {
        if (amapPollFuture == null || amapPollFuture?.isCancelled == true) {
            amapPollFuture = executor.scheduleWithFixedDelay(
                { pollAmapAndWatchdogLocked() },
                AMAP_POLL_INTERVAL_MS,
                AMAP_POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun isDaemonHealthyLocked(): Boolean {
        val stream = controlStream ?: return false
        val sock = frameSocket ?: return false
        return activeDisplayId > 0 && !stream.isClosed() && !sock.isClosed
    }

    private fun cancelWakeTimersLocked() {
        wakeStepFutures.forEach { it.cancel(false) }
        wakeStepFutures = emptyList()
        wakeRoundTimeoutFuture?.cancel(false)
        wakeRoundTimeoutFuture = null
        staleWakeRetryFuture?.cancel(false)
        staleWakeRetryFuture = null
    }

    private fun cancelDaemonAndWakeTimersLocked() {
        cancelWakeTimersLocked()
        backoffFuture?.cancel(false)
        backoffFuture = null
    }

    private fun standbySummary(): String =
        if (activeDisplayId > 0) {
            "飞屏待机(vd=$activeDisplayId)，等待高德导航或重连"
        } else {
            "飞屏待机，等待高德导航或重连"
        }

    private fun attemptStartDaemonLocked() {
        if (!enabled) return
        cancelDaemonAndWakeTimersLocked()

        // 硬门禁：存在上次崩溃残留或停止还原未完成且当前无法恢复时，严禁新建 VD 或夺权
        if (!recoveryGate.ensureRecoveredBeforeStart()) {
            setState(FlyState.OFF, "待恢复系统偏移残留，暂缓建屏")
            return
        }

        if (!daemonRetryPolicy.nextAttemptAllowed()) {
            exhaustedDaemon = true
            stopSessionLocked(restoreMockOffset = true, reason = "daemon_attempts_exhausted")
            setState(FlyState.OFF, "无地图（守护已失败${daemonRetryPolicy.maxAttempts}次，等待手动重连）")
            return
        }

        val attemptNo = daemonRetryPolicy.recordAttemptStarted()
        val gen = daemonGenCounter.incrementAndGet()
        val wakeGen = wakeGenCounter.incrementAndGet()
        synchronized(frameLock) {
            activeGen = gen
            activeWakeGen = wakeGen
            clearFrameLocked()
        }
        secondBroadcastGuard.onNewSession(wakeGen)
        liveSinceElapsedMs = 0L
        inStaleWakeLoop = false
        activeDisplayId = -1
        if (ownerSession.isEmpty()) {
            ownerSession = UUID.randomUUID().toString()
        }
        setState(FlyState.STARTING, "正在启动常驻飞屏守护 ($attemptNo/${daemonRetryPolicy.maxAttempts})")

        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isBlank() || apkPath.contains('\'') || apkPath.contains('\n') ||
            apkPath.contains('\r') || apkPath.contains('\u0000')
        ) {
            handleDaemonFailureLocked(gen, "invalid_apk_path")
            return
        }

        val tokenBytes = ByteArray(FlyScreenProtocol.AUTH_TOKEN_BYTES).also { secureRandom.nextBytes(it) }
        val tokenHex = FlyScreenProtocol.encodeHexToken(tokenBytes)

        val startProfile = profileChannel.requestedProfile
        val daemonCmd = "CLASSPATH='$apkPath' exec app_process / " +
            "org.wulingcluster.hub.flyscreen.AmapFlyDaemonMain " +
            "gen=$gen dpi=${FlyScreenProtocol.VD_DPI} " +
            "minIntervalNs=${FlyScreenProtocol.DEFAULT_MIN_INTERVAL_NS} " +
            "--profile ${startProfile.wireToken}"

        val stream = try {
            adbClient.openExecOnlyStream(daemonCmd, 6_000L)
        } catch (t: Throwable) {
            tokenBytes.fill(0)
            handleDaemonFailureLocked(gen, "adb_open_failed:${t.javaClass.simpleName}")
            return
        }
        controlStream = stream

        // 32B hex 随机 token 仅经 stdin 首行注入，严禁进入命令行与日志
        if (!stream.writeLine(tokenHex, 3_000L)) {
            tokenBytes.fill(0)
            handleDaemonFailureLocked(gen, "token_inject_failed")
            return
        }

        val ready = awaitDaemonReady(stream, 8_000L)
        if (ready == null) {
            tokenBytes.fill(0)
            handleDaemonFailureLocked(gen, "daemon_ready_timeout")
            return
        }
        val displayId = ready["displayId"]?.toIntOrNull() ?: -1
        val framePort = ready["port"]?.toIntOrNull() ?: -1
        if (displayId <= 0 || framePort <= 0) {
            tokenBytes.fill(0)
            handleDaemonFailureLocked(gen, "daemon_ready_invalid")
            return
        }

        // 启动常驻 stdout 监测线程（监听 EXIT/ERROR 或控制流断开）
        startStdoutMonitor(stream, gen)

        when (mockOffsetStore.acquireChecked(ownerSession, displayId)) {
            MockOffsetAcquireResult.ACQUIRED -> Unit
            MockOffsetAcquireResult.CONFLICT_EXTERNAL_MODIFICATION -> {
                tokenBytes.fill(0)
                // 外部已修改全局偏移：中止覆盖并进入无地图状态，不自动重抢
                exhaustedDaemon = true
                stopSessionLocked(restoreMockOffset = false, reason = "mock_offset_conflict")
                setState(FlyState.OFF, "系统偏移已被外部修改，已中止飞屏")
                emitLog("flyscreen: 检测到 MOCK_OFFSET 被外部修改，拒绝覆盖并中止本次会话")
                return
            }
            MockOffsetAcquireResult.ERROR -> {
                tokenBytes.fill(0)
                handleDaemonFailureLocked(gen, "mock_offset_acquire_failed")
                return
            }
        }

        val sock = try {
            connectFrameSocket(framePort, tokenBytes)
        } catch (t: Throwable) {
            handleDaemonFailureLocked(gen, "frame_socket_failed:${t.javaClass.simpleName}")
            return
        } finally {
            tokenBytes.fill(0)
        }
        frameSocket = sock
        activeDisplayId = displayId
        // 鉴权握手成功后立即绑定连接代次并补发最新目标档位
        profileChannel.onConnectionAuthenticated(gen) { bytes ->
            val out = sock.getOutputStream()
            out.write(bytes)
            out.flush()
        }
        startFrameReceiver(sock, gen)

        // 常驻 VD 建立成功：即使高德尚未启动也稳定待机 WAIT_FRAME，避免 displayId 递增
        emitLog("flyscreen: 常驻飞屏守护就绪 vd=$displayId gen=$gen（固定 VD，不因无帧重建）")
        when (queryAmapMainProcess()) {
            AmapProcessProbeResult.ALIVE -> {
                lastAmapAlive = true
                scheduleWakeRoundLocked(initialDelayMs = 0L, reason = "daemon_ready_amap_alive", fromStaleRetry = false)
            }
            AmapProcessProbeResult.NOT_RUNNING -> {
                lastAmapAlive = false
                setState(FlyState.WAIT_FRAME, standbySummary())
                emitLog("flyscreen: 高德主进程未启动，保持常驻 VD=$displayId 待机")
            }
            AmapProcessProbeResult.QUERY_FAILED -> {
                setState(FlyState.WAIT_FRAME, standbySummary())
                emitLog("flyscreen: 高德主进程探测失败，保持常驻 VD=$displayId 待下轮轮询")
            }
        }
    }

    /**
     * 在常驻 VD 上发起一轮轻量 10116 唤醒序列（不销毁 VD）：
     * t=0(mode=1) -> t=+2000ms(mode=1) -> t=+4000ms(mode=0)；本轮收满 3 帧立即取消剩余唤醒。
     */
    private fun scheduleWakeRoundLocked(
        initialDelayMs: Long,
        reason: String,
        fromStaleRetry: Boolean,
    ) {
        if (!enabled || !isDaemonHealthyLocked()) return
        cancelWakeTimersLocked()

        val daemonGen = activeGen
        val wakeGen = wakeGenCounter.incrementAndGet()
        activeWakeGen = wakeGen
        secondBroadcastGuard.onNewSession(wakeGen)
        inStaleWakeLoop = fromStaleRetry
        liveSinceElapsedMs = 0L

        setState(
            FlyState.WAIT_FRAME,
            if (initialDelayMs > 0L) {
                "检测到高德启动，${initialDelayMs / 1000}s 后唤醒飞屏 (vd=$activeDisplayId)"
            } else {
                "正在唤醒高德飞屏 (vd=$activeDisplayId, $reason)"
            },
        )
        emitLog(
            "flyscreen: 调度 10116 唤醒轮次 reason=$reason vd=$activeDisplayId " +
                "daemonGen=$daemonGen wakeGen=$wakeGen initialDelayMs=$initialDelayMs",
        )

        val steps = ArrayList<ScheduledFuture<*>>(FlyWakeSchedule.STEPS.size)
        for (step in FlyWakeSchedule.STEPS) {
            val fireDelayMs = initialDelayMs + step.delayMs
            val future = executor.schedule(
                {
                    if (!enabled || daemonGen != activeGen || wakeGen != activeWakeGen) return@schedule
                    if (!isDaemonHealthyLocked()) return@schedule
                    if (!secondBroadcastGuard.shouldSendSecondBroadcast(wakeGen)) return@schedule
                    val frames = secondBroadcastGuard.receivedFrameCount(wakeGen)
                    startBroadcastSent = true
                    sendExtScreenBroadcast(FlyScreenProtocol.EXTSCREEN_OPERATE_START, step.mode)
                    emitLog(
                        "flyscreen: 发送 10116 (mode=${step.mode}, +${step.delayMs}ms, " +
                            "frames=$frames, vd=$activeDisplayId, wakeGen=$wakeGen)",
                    )
                },
                fireDelayMs,
                TimeUnit.MILLISECONDS,
            )
            steps.add(future)
        }
        wakeStepFutures = steps

        wakeRoundTimeoutFuture = executor.schedule(
            {
                if (!enabled || daemonGen != activeGen || wakeGen != activeWakeGen) return@schedule
                if (_state.value != FlyState.WAIT_FRAME || !isDaemonHealthyLocked()) return@schedule
                onWakeRoundTimeoutLocked(wakeGen, reason)
            },
            initialDelayMs + FlyScreenProtocol.WAKE_ROUND_TIMEOUT_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun onWakeRoundTimeoutLocked(wakeGen: Int, reason: String) {
        if (wakeGen != activeWakeGen) return
        wakeStepFutures.forEach { it.cancel(false) }
        wakeStepFutures = emptyList()
        wakeRoundTimeoutFuture = null

        if (inStaleWakeLoop) {
            val nextDelay = staleWakeRetryPolicy.nextBackoffDelayMs()
            if (nextDelay != null) {
                emitLog("flyscreen: 停帧轻唤醒($reason)未恢复，${nextDelay / 1000}s 后继续轻唤醒(不销毁 VD=$activeDisplayId)")
                setState(FlyState.WAIT_FRAME, "停帧恢复中，${nextDelay / 1000}s 后重唤 (vd=$activeDisplayId)")
                staleWakeRetryFuture = executor.schedule(
                    {
                        if (!enabled || !isDaemonHealthyLocked()) return@schedule
                        scheduleWakeRoundLocked(initialDelayMs = 0L, reason = "stale_retry", fromStaleRetry = true)
                    },
                    nextDelay,
                    TimeUnit.MILLISECONDS,
                )
                return
            }
            inStaleWakeLoop = false
        }

        // 不销毁 VD！安静待机，画面为空自动退回 L3.1 S2/S1
        setState(FlyState.WAIT_FRAME, standbySummary())
        emitLog("flyscreen: 唤醒轮次($reason)结束未进 LIVE，保持常驻 VD=$activeDisplayId 待机")
    }

    private fun awaitDaemonReady(stream: Adb5557Stream, timeoutMs: Long): Map<String, String>? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (enabled) {
            val rem = deadline - SystemClock.elapsedRealtime()
            if (rem <= 0L) return null
            val slice = minOf(rem, 250L)
            val line = try {
                stream.readLine(slice)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                return null
            } ?: return null
            val parsed = FlyScreenProtocol.parseKvLine(line) ?: continue
            val (verb, kv) = parsed
            if (verb == "READY") return kv
            if (verb == "ERROR" || verb == "EXIT") {
                emitLog("flyscreen: 守护启动异常 verb=$verb reason=${kv["reason"]}")
                return null
            }
        }
        return null
    }

    private fun startStdoutMonitor(stream: Adb5557Stream, gen: Int) {
        stdoutThread = Thread({
            try {
                while (true) {
                    val line = stream.readLine(0L) ?: break
                    val parsed = FlyScreenProtocol.parseKvLine(line) ?: continue
                    val (verb, kv) = parsed
                    if (verb == "ERROR") {
                        emitLog("flyscreen: 守护上报错误 cmd=${kv["cmd"]} reason=${kv["reason"]}")
                    } else if (verb == "EXIT") {
                        emitLog("flyscreen: 守护退出 reason=${kv["reason"]}")
                        break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                executor.execute {
                    if (enabled && gen == activeGen &&
                        (_state.value == FlyState.WAIT_FRAME || _state.value == FlyState.LIVE)
                    ) {
                        handleDaemonFailureLocked(gen, "daemon_stream_closed")
                    }
                }
            }
        }, "lf_fly_stdout_$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun connectFrameSocket(port: Int, tokenBytes: ByteArray): Socket {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            sock.soTimeout = FRAME_SOCKET_SO_TIMEOUT_MS
            sock.getOutputStream().write(tokenBytes)
            sock.getOutputStream().flush()
            return sock
        } catch (t: Throwable) {
            runCatching { sock.close() }
            throw t
        }
    }

    private fun startFrameReceiver(sock: Socket, gen: Int) {
        frameRxThread = Thread({
            val hdrBuf = ByteArray(FlyScreenProtocol.FRAME_HEADER_BYTES)
            val rgbaBuf = ByteArray(FlyScreenProtocol.MAX_FRAME_PAYLOAD_BYTES)
            val rgbaWrap = ByteBuffer.wrap(rgbaBuf)
            val skipScratch = ByteArray(16 * 1024)
            var fpsWinStartMs = 0L
            var fpsWinFrames = 0
            try {
                val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 128 * 1024))
                while (enabled && gen == activeGen && !sock.isClosed) {
                    if (!readFullyInterruptible(input, hdrBuf, hdrBuf.size, gen, sock)) break
                    val hdr = FlyScreenProtocol.parseFrameHeader(hdrBuf)
                        ?: throw IOException("invalid_frame_header")
                    val hdrProfile = FlyFrameProfile.fromPayloadBytes(hdr.payloadLen)
                        ?: throw IOException("invalid_frame_payload_len")
                    if (hdr.gen != gen) {
                        // 丢弃旧代/错代载荷，保持流对齐
                        if (!skipFullyInterruptible(input, hdr.payloadLen, skipScratch, gen, sock)) break
                        continue
                    }
                    // 在途错档帧：完整跳过载荷保持流对齐，丢弃不发布、不刷新 LIVE、不换池
                    if (hdrProfile != profileChannel.requestedProfile) {
                        if (!skipFullyInterruptible(input, hdr.payloadLen, skipScratch, gen, sock)) break
                        continue
                    }
                    if (!readFullyInterruptible(input, rgbaBuf, hdr.payloadLen, gen, sock)) break
                    if (!enabled || gen != activeGen) break

                    val nowElapsedMs = SystemClock.elapsedRealtime()
                    val wakeGen = activeWakeGen
                    val prevObserved = slotStore.observedProfile
                    val publishResult = slotStore.tryPublish(
                        gen = gen,
                        seq = hdr.seq,
                        capturedElapsedNs = hdr.capturedElapsedNs,
                        headerProfile = hdrProfile,
                        rgbaWrap = rgbaWrap,
                        isCurrentGen = { g -> enabled && g == activeGen },
                        requestedProfile = { profileChannel.requestedProfile },
                        onPublishedLocked = {
                            freshness.recordFrame(nowElapsedMs)
                            activeSeq = hdr.seq
                        },
                    )
                    if (publishResult != FramePublishResult.PUBLISHED) continue
                    if (prevObserved != hdrProfile) {
                        publishStatus()
                    }
                    val shouldCancelRemaining = secondBroadcastGuard.onFrameReceived(wakeGen)
                    val frameCount = secondBroadcastGuard.receivedFrameCount(wakeGen)
                    if (shouldCancelRemaining) {
                        // 本轮收满 3 帧确认持续出流，立即取消剩余唤醒步骤与轮次超时
                        wakeStepFutures.forEach { it.cancel(false) }
                        wakeStepFutures = emptyList()
                        wakeRoundTimeoutFuture?.cancel(false)
                        wakeRoundTimeoutFuture = null
                        emitLog("flyscreen: 已收满${FlyScreenProtocol.LIVE_CONFIRM_FRAMES}帧确认出流，取消剩余 10116 (vd=$activeDisplayId, wakeGen=$wakeGen)")
                    }
                    if (frameCount == 1) {
                        emitLog("flyscreen: 收到第1帧（初始化帧），等待持续出流与二次唤醒检查 (vd=$activeDisplayId, wakeGen=$wakeGen)")
                    } else if (frameCount == FlyScreenProtocol.LIVE_MIN_FRAMES) {
                        wakeRoundTimeoutFuture?.cancel(false)
                        wakeRoundTimeoutFuture = null
                        executor.execute { onStreamConfirmedLocked(gen, wakeGen, nowElapsedMs) }
                    }

                    if (fpsWinStartMs == 0L) {
                        fpsWinStartMs = nowElapsedMs
                        fpsWinFrames = 1
                    } else {
                        fpsWinFrames++
                        val dt = nowElapsedMs - fpsWinStartMs
                        if (dt >= FPS_LOG_INTERVAL_MS) {
                            val fps = fpsWinFrames * 1000.0 / dt
                            emitLog("flyscreen: 出流统计 gen=$gen profile=${hdrProfile.wireToken} frames=$fpsWinFrames fps=${"%.1f".format(java.util.Locale.US, fps)}")
                            fpsWinStartMs = nowElapsedMs
                            fpsWinFrames = 0
                        }
                    }
                }
            } catch (_: Throwable) {
                // 交由控制执行器处理断链
            } finally {
                profileChannel.onConnectionClosed(gen)
                runCatching { sock.close() }
                executor.execute {
                    if (enabled && gen == activeGen &&
                        (_state.value == FlyState.WAIT_FRAME || _state.value == FlyState.LIVE)
                    ) {
                        handleDaemonFailureLocked(gen, "frame_stream_disconnected")
                    }
                }
            }
        }, "lf_fly_rx_$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun onStreamConfirmedLocked(daemonGen: Int, wakeGen: Int, nowElapsedMs: Long) {
        if (!enabled || daemonGen != activeGen || wakeGen != activeWakeGen) return
        if (!secondBroadcastGuard.shouldEnterLive(wakeGen)) return
        wakeRoundTimeoutFuture?.cancel(false)
        wakeRoundTimeoutFuture = null
        staleWakeRetryFuture?.cancel(false)
        staleWakeRetryFuture = null
        inStaleWakeLoop = false
        staleWakeRetryPolicy.reset()
        if (_state.value == FlyState.WAIT_FRAME) {
            liveSinceElapsedMs = nowElapsedMs
            setState(FlyState.LIVE, "飞屏实时渲染中 (vd=$activeDisplayId)")
            emitLog("flyscreen: 收到第${FlyScreenProtocol.LIVE_MIN_FRAMES}帧，切入 LIVE (vd=$activeDisplayId, wakeGen=$wakeGen)")
        }
    }

    private fun checkFrameStaleLocked() {
        if (!enabled || _state.value != FlyState.LIVE) return
        val now = SystemClock.elapsedRealtime()
        if (!freshness.isSessionStale(isLiveState = true, nowElapsedMs = now)) return

        // LIVE 态停帧 >5000ms：清除过期画面并回 WAIT_FRAME（递增 wakeGen 重置帧计数），绝不销毁 VD，仅发起最多 2 次轻唤醒重试
        val nextWakeGen = wakeGenCounter.incrementAndGet()
        synchronized(frameLock) {
            activeWakeGen = nextWakeGen
            clearFrameLocked()
        }
        secondBroadcastGuard.onNewSession(nextWakeGen)
        liveSinceElapsedMs = 0L
        cancelWakeTimersLocked()
        if (!isDaemonHealthyLocked()) {
            handleDaemonFailureLocked(activeGen, "stale_frame_daemon_dead")
            return
        }
        staleWakeRetryPolicy.reset()
        inStaleWakeLoop = true
        val delayMs = staleWakeRetryPolicy.nextBackoffDelayMs() ?: run {
            setState(FlyState.WAIT_FRAME, standbySummary())
            return
        }
        setState(FlyState.WAIT_FRAME, "飞屏停帧，${delayMs / 1000}s 后轻唤醒 (vd=$activeDisplayId)")
        emitLog("flyscreen: LIVE 停帧超 5s，清画面回 WAIT_FRAME（保持 VD=$activeDisplayId），${delayMs / 1000}s 后轻唤醒重试")
        staleWakeRetryFuture = executor.schedule(
            {
                if (!enabled || !isDaemonHealthyLocked()) return@schedule
                scheduleWakeRoundLocked(initialDelayMs = 0L, reason = "stale_retry", fromStaleRetry = true)
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun pollAmapAndWatchdogLocked() {
        // 独立闭环：无论高德是否存活或飞屏是否已停止，只要存在待恢复偏移残留就先重试还原
        if (recoveryGate.needsRecovery() && _state.value == FlyState.OFF) {
            val recovered = recoveryGate.pollRecoveryIfNeeded()
            if (!recovered) {
                setState(FlyState.OFF, "待恢复系统偏移残留")
                return
            }
            if (!enabled) {
                amapPollFuture?.cancel(false)
                amapPollFuture = null
                setState(FlyState.OFF, "飞屏已停止")
                return
            }
            ownerSession = ""
        }
        if (!enabled) return

        // 若守护尚未启动/已退避待机，无需等高德先存活，直接拉起常驻 VD
        if (!isDaemonHealthyLocked()) {
            if (_state.value == FlyState.OFF && !exhaustedDaemon) {
                attemptStartDaemonLocked()
            }
            return
        }

        val probe = queryAmapMainProcess()
        val action = decideResidentPollAction(probe = probe, wasAlive = lastAmapAlive)
        when (action) {
            ResidentPollAction.IGNORE_KEEP_SESSION -> {
                // ADB 超时/异常/空输出：保留现有常驻 VD、画面、唤醒状态与重试额度
                emitLog("flyscreen: 轮询高德主进程失败，保留常驻 VD=$activeDisplayId 与当前状态")
            }
            ResidentPollAction.ENTER_STANDBY_AMAP_EXITED -> {
                // 高德退出：不销毁 VD！清画面、递增 wakeGen、取消唤醒，回常驻待机
                lastAmapAlive = false
                inStaleWakeLoop = false
                staleWakeRetryPolicy.reset()
                cancelWakeTimersLocked()
                val nextWakeGen = wakeGenCounter.incrementAndGet()
                synchronized(frameLock) {
                    activeWakeGen = nextWakeGen
                    clearFrameLocked()
                }
                secondBroadcastGuard.onNewSession(nextWakeGen)
                liveSinceElapsedMs = 0L
                setState(FlyState.WAIT_FRAME, standbySummary())
                emitLog("flyscreen: 检测到高德主进程退出，保持常驻 VD=$activeDisplayId 待机")
            }
            ResidentPollAction.WAKE_AMAP_COLD_START -> {
                // 高德从离线冷启动：延迟 4000ms 给地图引擎初始化，再发起一轮 10116 唤醒
                lastAmapAlive = true
                inStaleWakeLoop = false
                staleWakeRetryPolicy.reset()
                scheduleWakeRoundLocked(
                    initialDelayMs = FlyScreenProtocol.AMAP_COLD_START_WAKE_DELAY_MS,
                    reason = "amap_cold_start",
                    fromStaleRetry = false,
                )
            }
            ResidentPollAction.NOOP -> Unit
        }
    }

    private fun handleDaemonFailureLocked(gen: Int, reason: String) {
        if (gen != activeGen) return
        cancelDaemonAndWakeTimersLocked()

        // 若此前稳定 LIVE 超过 10s，则重新给足 3 次守护重建额度并走首档 3s 退避；闪现掉线继续累加防止死循环
        val now = SystemClock.elapsedRealtime()
        val wasStableLive = _state.value == FlyState.LIVE && liveSinceElapsedMs > 0L &&
            now - liveSinceElapsedMs >= STABLE_LIVE_RESET_MS
        if (wasStableLive) {
            daemonRetryPolicy.reset()
        }
        liveSinceElapsedMs = 0L

        val delayMs = when {
            !enabled -> null
            wasStableLive -> FlyScreenProtocol.BACKOFF_DELAYS_MS[0]
            else -> daemonRetryPolicy.recordFailure()
        }
        if (!enabled) {
            stopSessionLocked(restoreMockOffset = true, reason = reason)
            setState(FlyState.OFF, "飞屏已停止")
            return
        }
        if (delayMs == null) {
            // 守护崩溃 3 次耗尽：还原 MOCK_OFFSET 并进入无地图等待状态
            exhaustedDaemon = true
            stopSessionLocked(restoreMockOffset = true, reason = reason)
            setState(FlyState.OFF, "无地图（守护失败: $reason，等待手动重连）")
            emitLog("flyscreen: 守护重建已达最大次数(${daemonRetryPolicy.maxAttempts})，停止并还原 reason=$reason")
            return
        }

        // 退避重建：暂不清除 MOCK_OFFSET 所有权记录，下次重建不覆盖原值
        stopSessionLocked(restoreMockOffset = false, reason = "backoff_$reason")
        setState(FlyState.BACKOFF, "飞屏守护重试等待 ${delayMs / 1000}s ($reason)")
        emitLog("flyscreen: 守护异常 reason=$reason，${delayMs / 1000}s 后重建")
        backoffFuture = executor.schedule(
            {
                if (!enabled) return@schedule
                attemptStartDaemonLocked()
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun stopSessionLocked(restoreMockOffset: Boolean, reason: String) {
        setState(FlyState.STOPPING, "正在停止飞屏 ($reason)")
        // 递增双代际并解绑旧连接命令句柄，使旧读线程和延迟任务立刻失效
        val closingGen = activeGen
        val nextDaemonGen = daemonGenCounter.incrementAndGet()
        val nextWakeGen = wakeGenCounter.incrementAndGet()
        profileChannel.onConnectionClosed(closingGen)
        synchronized(frameLock) {
            activeGen = nextDaemonGen
            activeWakeGen = nextWakeGen
            clearFrameLocked(dropPool = true)
        }
        publishStatus()
        secondBroadcastGuard.onNewSession(nextWakeGen)
        activeDisplayId = -1
        inStaleWakeLoop = false
        liveSinceElapsedMs = 0L

        if (startBroadcastSent) {
            startBroadcastSent = false
            runCatching { sendExtScreenBroadcast(FlyScreenProtocol.EXTSCREEN_OPERATE_STOP) }
        }

        val stream = controlStream
        controlStream = null
        if (stream != null) {
            runCatching { stream.writeLine("STOP", 800L) }
            runCatching { stream.close() }
        }
        val sock = frameSocket
        frameSocket = null
        runCatching { sock?.close() }
        stdoutThread = null
        frameRxThread = null

        if (restoreMockOffset) {
            val restored = mockOffsetStore.restoreIfOwned(reason)
            recoveryGate.onStopRestoreFinished(restored)
            if (restored) {
                ownerSession = ""
            } else {
                emitLog("flyscreen: 恢复 MOCK_OFFSET 失败($reason)，保留恢复记录待轮询重试")
            }
        }
    }

    private fun queryAmapMainProcess(): AmapProcessProbeResult {
        val out = try {
            adbClient.execCommand("ps -A -o NAME", 3_000L)
        } catch (_: Throwable) {
            return AmapProcessProbeResult.QUERY_FAILED
        }
        val primary = classifyAmapProbeOutput(out)
        if (primary != AmapProcessProbeResult.QUERY_FAILED) return primary

        // 精简 ps 参数在旧 ROM 异常或无输出时，回退标准 ps -A；若仍失败则返回 QUERY_FAILED
        val fallback = try {
            adbClient.execCommand("ps -A", 3_000L)
        } catch (_: Throwable) {
            return AmapProcessProbeResult.QUERY_FAILED
        }
        return classifyAmapProbeOutput(fallback)
    }

    private fun sendExtScreenBroadcast(
        operateType: Int,
        mode: Int = FlyScreenProtocol.EXTSCREEN_MODE_INFO,
    ) {
        val intent = Intent(FlyScreenProtocol.EXTSCREEN_ACTION).apply {
            setPackage(FlyScreenProtocol.AMAP_PACKAGE)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            putExtra("KEY_TYPE", FlyScreenProtocol.KEY_TYPE_EXTSCREEN)
            putExtra("EXTSCREEN_OPERATE_TYPE", operateType)
            putExtra("EXTSCREEN_WINDOW_INFO", FlyScreenProtocol.EXTSCREEN_WINDOW_INFO)
            putExtra("EXTSCREEN_MODE_INFO", mode)
        }
        runCatching { context.sendBroadcast(intent) }
            .onFailure { emitLog("flyscreen: 发送 10116(op=$operateType, mode=$mode) 广播失败: ${it.javaClass.simpleName}") }
    }

    private fun readFullyInterruptible(
        input: DataInputStream,
        buf: ByteArray,
        totalLen: Int,
        gen: Int,
        sock: Socket,
    ): Boolean {
        var read = 0
        while (read < totalLen) {
            if (!enabled || gen != activeGen || sock.isClosed) return false
            try {
                val n = input.read(buf, read, totalLen - read)
                if (n < 0) throw EOFException("frame_stream_eof")
                read += n
            } catch (_: SocketTimeoutException) {
                // 超时后复核停止/代际状态，保留已读偏移避免半包错位
                continue
            }
        }
        return true
    }

    private fun skipFullyInterruptible(
        input: DataInputStream,
        totalBytes: Int,
        scratch: ByteArray,
        gen: Int,
        sock: Socket,
    ): Boolean {
        var remaining = totalBytes
        while (remaining > 0) {
            val toRead = minOf(remaining, scratch.size)
            if (!readFullyInterruptible(input, scratch, toRead, gen, sock)) return false
            remaining -= toRead
        }
        return true
    }

    private fun emitLog(msg: String) {
        runCatching { android.util.Log.i(LOG_TAG, msg) }
        onLog(msg)
    }

    private fun setState(next: FlyState, summary: String) {
        synchronized(statusLock) {
            currentState = next
            currentSummary = summary
            publishStatusLocked()
        }
    }

    private fun publishStatus() {
        synchronized(statusLock) {
            publishStatusLocked()
        }
    }

    private fun publishStatusLocked() {
        val curState = currentState
        val curSummary = currentSummary
        val curReq = profileChannel.requestedProfile
        val curObs = slotStore.observedProfile
        _state.value = curState
        _statusSummary.value = curSummary
        _status.value = FlyScreenStatus(
            state = curState,
            summary = curSummary,
            requestedProfile = curReq,
            observedProfile = curObs,
        )
    }

    companion object {
        private const val LOG_TAG = "AmapFly"
        private const val AMAP_POLL_INTERVAL_MS = 5_000L
        private const val WATCHDOG_INTERVAL_MS = 500L
        private const val STABLE_LIVE_RESET_MS = 10_000L
        private const val FPS_LOG_INTERVAL_MS = 3_000L
        private const val FRAME_SOCKET_SO_TIMEOUT_MS = 2_000
    }
}
