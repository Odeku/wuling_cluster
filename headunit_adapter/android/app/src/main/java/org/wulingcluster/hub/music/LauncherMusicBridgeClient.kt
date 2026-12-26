package org.wulingcluster.hub.music

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import com.zzh.launcher50s.music.bridge.IClusterMusicBridge
import com.zzh.launcher50s.music.bridge.IClusterMusicCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.L31MusicDataSource
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot
import org.wulingcluster.sdk.MusicBridgeKeys
import java.util.ArrayDeque
import java.util.concurrent.Executors

/**
 * 桌面音乐直连重连与静默退避策略（纯 Kotlin，便于 JVM 单测）：
 * - `NOT_FOUND`：未安装兼容宿主桌面时停止定时重连循环，同一未安装周期仅记录一次静默待机日志，转由安装广播或显式重试探测；
 * - `BIND_FAILED` / `DISCONNECTED`：保留 `2s→5s→15s` 指数退避重连；
 * - `SIGNATURE_MISMATCH` / `PROTOCOL_MISMATCH` / `PERMISSION_DENIED`：停止周期重连，前两者等待包更新广播。
 */
internal enum class MusicBridgeFailureKind {
    NOT_FOUND,
    SIGNATURE_MISMATCH,
    PERMISSION_DENIED,
    PROTOCOL_MISMATCH,
    BIND_FAILED,
    DISCONNECTED,
}

internal data class MusicBridgeReconnectDecision(
    val shouldScheduleReconnect: Boolean,
    val delayMs: Long?,
    val shouldLog: Boolean,
    val logLevel: String,
    val waitForPackageInstall: Boolean,
)

internal class MusicBridgeReconnectPolicy(
    private val backoffMs: LongArray = DEFAULT_BACKOFF_MS,
) {
    private var backoffIndex = 0
    private var notFoundStandbyLogged = false

    fun reset() {
        backoffIndex = 0
        notFoundStandbyLogged = false
    }

    fun onConnected() {
        backoffIndex = 0
        notFoundStandbyLogged = false
    }

    fun onFailure(kind: MusicBridgeFailureKind): MusicBridgeReconnectDecision =
        when (kind) {
            MusicBridgeFailureKind.NOT_FOUND -> {
                backoffIndex = 0
                val firstNotice = !notFoundStandbyLogged
                notFoundStandbyLogged = true
                MusicBridgeReconnectDecision(
                    shouldScheduleReconnect = false,
                    delayMs = null,
                    shouldLog = firstNotice,
                    logLevel = "info",
                    waitForPackageInstall = true,
                )
            }
            MusicBridgeFailureKind.SIGNATURE_MISMATCH,
            MusicBridgeFailureKind.PROTOCOL_MISMATCH -> {
                backoffIndex = 0
                notFoundStandbyLogged = false
                MusicBridgeReconnectDecision(
                    shouldScheduleReconnect = false,
                    delayMs = null,
                    shouldLog = true,
                    logLevel = "warn",
                    waitForPackageInstall = true,
                )
            }
            MusicBridgeFailureKind.PERMISSION_DENIED -> {
                backoffIndex = 0
                notFoundStandbyLogged = false
                MusicBridgeReconnectDecision(
                    shouldScheduleReconnect = false,
                    delayMs = null,
                    shouldLog = true,
                    logLevel = "warn",
                    waitForPackageInstall = false,
                )
            }
            MusicBridgeFailureKind.BIND_FAILED,
            MusicBridgeFailureKind.DISCONNECTED -> {
                notFoundStandbyLogged = false
                val idx = backoffIndex.coerceIn(0, backoffMs.lastIndex)
                val delay = backoffMs[idx]
                if (backoffIndex < backoffMs.lastIndex) {
                    backoffIndex++
                }
                MusicBridgeReconnectDecision(
                    shouldScheduleReconnect = true,
                    delayMs = delay,
                    shouldLog = true,
                    logLevel = "info",
                    waitForPackageInstall = false,
                )
            }
        }

    companion object {
        val TARGET_PACKAGES: List<String> = listOf("com.zzh.launcher50s.alpha", "com.zzh.launcher50s")
        val DEFAULT_BACKOFF_MS: LongArray = longArrayOf(2_000L, 5_000L, 15_000L)
        const val ACTION_PACKAGE_ADDED = "android.intent.action.PACKAGE_ADDED"
        const val ACTION_PACKAGE_REPLACED = "android.intent.action.PACKAGE_REPLACED"

        fun shouldTriggerReprobeForPackageEvent(action: String?, packageName: String?): Boolean {
            if (packageName.isNullOrBlank() || packageName !in TARGET_PACKAGES) return false
            return action == ACTION_PACKAGE_ADDED || action == ACTION_PACKAGE_REPLACED
        }
    }
}

/**
 * 桌面音乐直连客户端（实现 L31MusicDataSource）：
 * - 显式解析 `com.zzh.launcher50s.alpha`（优先）→ `com.zzh.launcher50s`（次选），绑定前强制校验同签名；
 * - 未安装兼容宿主桌面时进入静默待机（不定时轮询），由包安装/替换广播或显式重试触发重新探测；
 * - 未同签时标记 `bridgeAvailable=false, unavailableReason="signature_mismatch"` 且不再反复自动绑定；
 * - 已有兼容桌面但断连 / `binderDied` / `bindFailed` 立即清零音乐、歌词与封面槽位，并按 `2s→5s→15s` 指数退避重连；
 * - 单并发后台 IO 线程拉取封面，先 `inJustDecodeBounds` 限边 ≤256px 再解码，提交前校验三元主键并延迟安全回收旧图。
 */
class LauncherMusicBridgeClient(
    context: Context,
    private val onLog: (level: String, message: String) -> Unit = { _, _ -> },
) : L31MusicDataSource {

    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val guard = LauncherMusicStateGuard()

    @Volatile private var started = false
    @Volatile private var cachedRenderState = L31MusicRenderState()
    private var currentCoverBitmap: Bitmap? = null

    private val _snapshotFlow = MutableStateFlow(L31MusicSnapshot())
    val snapshotFlow: StateFlow<L31MusicSnapshot> = _snapshotFlow.asStateFlow()

    private var bridgeThread: HandlerThread? = null
    @Volatile private var bridgeHandler: Handler? = null

    private val coverExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ClusterMusicCoverIO").apply { isDaemon = true }
    }
    private var pendingCoverKey: MusicContentKey? = null
    private var coverWorkerActive = false

    private data class RetiredBitmap(val bitmap: Bitmap, val recycleAfterMs: Long)
    private val retiredBitmaps = ArrayDeque<RetiredBitmap>()
    private val recycleRunnable = Runnable { drainRetiredBitmaps(force = false) }

    private var connGen = 0L
    private var boundAttemptActive = false
    private val reconnectPolicy = MusicBridgeReconnectPolicy(BACKOFF_MS)
    private var packageReceiver: BroadcastReceiver? = null
    private var activeBridge: IClusterMusicBridge? = null
    private var activeBinder: IBinder? = null
    private var activeDeathRecipient: IBinder.DeathRecipient? = null
    private var activeCallback: IClusterMusicCallback? = null
    private var activeServiceConn: ServiceConnection? = null

    private val reconnectRunnable = Runnable {
        if (!started) return@Runnable
        attemptBindInternal()
    }

    private sealed interface ResolveResult {
        data class Matched(val component: ComponentName, val pkg: String) : ResolveResult
        data class SignatureMismatch(val pkg: String) : ResolveResult
        data object NotFound : ResolveResult
    }

    override fun snapshotMusic(): L31MusicRenderState = cachedRenderState

    override fun musicStateVersion(): Long = cachedRenderState.stateVersion

    fun start() {
        synchronized(stateLock) {
            if (started) return
            started = true
            reconnectPolicy.reset()
            val thread = HandlerThread("ClusterMusicBridge").apply { start() }
            bridgeThread = thread
            bridgeHandler = Handler(thread.looper)
        }
        onLog("info", "桌面音乐直连客户端已启动")
        bridgeHandler?.post { attemptBindInternal() }
    }

    fun reconnectNow() {
        val handler = synchronized(stateLock) {
            if (!started) return
            reconnectPolicy.reset()
            bridgeHandler
        } ?: return
        handler.post {
            handler.removeCallbacks(reconnectRunnable)
            val hadBinding = synchronized(stateLock) {
                activeBridge != null || activeBinder != null || boundAttemptActive
            }
            if (hadBinding) {
                tearDownConnection(reason = "reconnecting", scheduleReconnect = false)
            }
            attemptBindInternal()
        }
    }

    fun stop() {
        val oldConn: ServiceConnection?
        val oldBridge: IClusterMusicBridge?
        val oldCallback: IClusterMusicCallback?
        val oldBinder: IBinder?
        val oldDeath: IBinder.DeathRecipient?
        val oldHandler: Handler?
        val oldThread: HandlerThread?
        val oldCover: Bitmap?
        val oldReceiver: BroadcastReceiver?

        synchronized(stateLock) {
            if (!started) return
            started = false
            connGen++
            pendingCoverKey = null
            reconnectPolicy.reset()
            oldConn = activeServiceConn
            oldBridge = activeBridge
            oldCallback = activeCallback
            oldBinder = activeBinder
            oldDeath = activeDeathRecipient
            oldHandler = bridgeHandler
            oldThread = bridgeThread
            oldReceiver = packageReceiver
            activeServiceConn = null
            activeBridge = null
            activeCallback = null
            activeBinder = null
            activeDeathRecipient = null
            packageReceiver = null
            boundAttemptActive = false
            bridgeHandler = null
            bridgeThread = null

            guard.resetOnDisconnect("stopped")
            oldCover = currentCoverBitmap
            currentCoverBitmap = null
            retiredBitmaps.clear()
            publishSnapshotLocked()
        }

        if (oldReceiver != null) {
            runCatching { appContext.unregisterReceiver(oldReceiver) }
        }
        oldHandler?.removeCallbacks(reconnectRunnable)
        oldHandler?.removeCallbacks(recycleRunnable)
        oldThread?.quitSafely()

        if (oldBridge != null && oldCallback != null) {
            runCatching { oldBridge.unregisterCallback(oldCallback) }
        }
        if (oldBinder != null && oldDeath != null) {
            runCatching { oldBinder.unlinkToDeath(oldDeath, 0) }
        }
        if (oldConn != null) {
            runCatching { appContext.unbindService(oldConn) }
        }

        // 不在 stop() 时立即 recycle()，避免与未 join() 的渲染线程读旧图发生竞态，交由 GC 安全回收
        @Suppress("UNUSED_VARIABLE")
        val releasedCover = oldCover
    }

    private fun attemptBindInternal() {
        if (!started) return
        when (val resolved = resolveTargetService()) {
            is ResolveResult.SignatureMismatch -> {
                val decision = synchronized(stateLock) {
                    reconnectPolicy.onFailure(MusicBridgeFailureKind.SIGNATURE_MISMATCH)
                }
                bridgeHandler?.removeCallbacks(reconnectRunnable)
                resetStateAndNotify("signature_mismatch")
                if (decision.shouldLog) {
                    onLog(decision.logLevel, "桌面音乐桥接签名不匹配 (${resolved.pkg})，已停止自动重连")
                }
                if (decision.waitForPackageInstall) {
                    registerPackageReceiverIfNeeded()
                }
                return
            }
            ResolveResult.NotFound -> {
                val decision = synchronized(stateLock) {
                    reconnectPolicy.onFailure(MusicBridgeFailureKind.NOT_FOUND)
                }
                bridgeHandler?.removeCallbacks(reconnectRunnable)
                resetStateAndNotify("service_not_found")
                if (decision.shouldLog) {
                    onLog(decision.logLevel, "未检测到兼容菱粉桌面，音乐桥接进入静默待机（安装后自动探测或手动重试）")
                }
                if (decision.waitForPackageInstall) {
                    registerPackageReceiverIfNeeded()
                }
                return
            }
            is ResolveResult.Matched -> {
                bindToComponent(resolved.component, resolved.pkg)
            }
        }
    }

    private fun registerPackageReceiverIfNeeded() {
        val shouldRegister = synchronized(stateLock) {
            started && packageReceiver == null
        }
        if (!shouldRegister) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart
                if (MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(intent?.action, pkg)) {
                    triggerReprobeFromPackageEvent(pkg!!)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(receiver, filter)
            }
            true
        }.getOrDefault(false)
        if (!registered) return

        val keep = synchronized(stateLock) {
            if (started && packageReceiver == null) {
                packageReceiver = receiver
                true
            } else {
                false
            }
        }
        if (!keep) {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    private fun unregisterPackageReceiver() {
        val old = synchronized(stateLock) {
            packageReceiver.also { packageReceiver = null }
        }
        if (old != null) {
            runCatching { appContext.unregisterReceiver(old) }
        }
    }

    private fun triggerReprobeFromPackageEvent(pkg: String) {
        val handler = synchronized(stateLock) {
            if (!started || activeBridge != null || boundAttemptActive) return
            reconnectPolicy.reset()
            bridgeHandler
        } ?: return
        handler.post {
            val active = synchronized(stateLock) {
                !started || activeBridge != null || boundAttemptActive
            }
            if (active) return@post
            handler.removeCallbacks(reconnectRunnable)
            onLog("info", "检测到宿主桌面安装/更新 ($pkg)，重新探测音乐桥接服务")
            attemptBindInternal()
        }
    }

    private fun resolveTargetService(): ResolveResult {
        val pm = appContext.packageManager
        val selfPkg = appContext.packageName
        var mismatchPkg: String? = null

        for (pkg in TARGET_PACKAGES) {
            val intent = Intent(L31Constants.MUSIC_BRIDGE_ACTION).setPackage(pkg)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveService(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveService(intent, 0)
            } ?: continue
            val serviceInfo = resolved.serviceInfo ?: continue
            if (pm.checkSignatures(selfPkg, pkg) == PackageManager.SIGNATURE_MATCH) {
                return ResolveResult.Matched(ComponentName(pkg, serviceInfo.name), pkg)
            }
            mismatchPkg = pkg
        }

        return if (mismatchPkg != null) {
            ResolveResult.SignatureMismatch(mismatchPkg)
        } else {
            ResolveResult.NotFound
        }
    }

    private fun bindToComponent(component: ComponentName, targetPkg: String) {
        val gen: Long
        synchronized(stateLock) {
            if (!started) return
            gen = ++connGen
            boundAttemptActive = true
        }
        val conn = createServiceConnection(gen, targetPkg)
        val intent = Intent(L31Constants.MUSIC_BRIDGE_ACTION).apply {
            this.component = component
        }
        val bound = try {
            appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (se: SecurityException) {
            val decision = synchronized(stateLock) {
                if (gen == connGen) boundAttemptActive = false
                reconnectPolicy.onFailure(MusicBridgeFailureKind.PERMISSION_DENIED)
            }
            resetStateAndNotify("permission_denied")
            if (decision.shouldLog) {
                onLog(decision.logLevel, "绑定桌面音乐桥接被拒绝 ($targetPkg): ${se.message}")
            }
            return
        } catch (e: Exception) {
            onLog("warn", "绑定桌面音乐桥接异常 ($targetPkg): ${e.message}")
            false
        }

        if (!bound) {
            runCatching { appContext.unbindService(conn) }
            synchronized(stateLock) {
                if (gen == connGen) {
                    boundAttemptActive = false
                    activeServiceConn = null
                }
            }
            resetStateAndNotify("bind_failed")
            scheduleReconnect(MusicBridgeFailureKind.BIND_FAILED, "bindService 返回 false ($targetPkg)")
        } else {
            synchronized(stateLock) {
                if (gen == connGen && started) {
                    activeServiceConn = conn
                } else {
                    runCatching { appContext.unbindService(conn) }
                }
            }
        }
    }

    private fun createServiceConnection(gen: Long, targetPkg: String): ServiceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    handleDisconnect(gen, "null_binder", scheduleReconnect = true)
                    return
                }
                val handler = synchronized(stateLock) {
                    if (!started || gen != connGen) {
                        runCatching { appContext.unbindService(this) }
                        return
                    }
                    bridgeHandler
                } ?: return

                val deathRecipient = IBinder.DeathRecipient {
                    handleDisconnect(gen, "binder_died", scheduleReconnect = true)
                }
                val linked = runCatching {
                    service.linkToDeath(deathRecipient, 0)
                    true
                }.getOrDefault(false)
                if (!linked) {
                    handleDisconnect(gen, "link_death_failed", scheduleReconnect = true)
                    return
                }

                val bridge = IClusterMusicBridge.Stub.asInterface(service)
                val callback = createCallback(gen)

                synchronized(stateLock) {
                    if (!started || gen != connGen) {
                        runCatching { service.unlinkToDeath(deathRecipient, 0) }
                        runCatching { appContext.unbindService(this) }
                        return
                    }
                    activeBinder = service
                    activeBridge = bridge
                    activeDeathRecipient = deathRecipient
                    activeCallback = callback
                    activeServiceConn = this
                }

                handler.post { completeHandshake(gen, bridge, callback, targetPkg) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                handleDisconnect(gen, "service_disconnected", scheduleReconnect = true)
            }

            override fun onBindingDied(name: ComponentName?) {
                handleDisconnect(gen, "binding_died", scheduleReconnect = true)
            }
        }

    private fun completeHandshake(
        gen: Long,
        bridge: IClusterMusicBridge,
        callback: IClusterMusicCallback,
        targetPkg: String,
    ) {
        if (!isGenActive(gen)) return
        try {
            val protoVersion = bridge.protocolVersion
            if (protoVersion != L31Constants.MUSIC_BRIDGE_PROTOCOL_VERSION) {
                val decision = synchronized(stateLock) {
                    reconnectPolicy.onFailure(MusicBridgeFailureKind.PROTOCOL_MISMATCH)
                }
                if (decision.shouldLog) {
                    onLog(decision.logLevel, "桌面音乐桥接协议不匹配 ($targetPkg): version=$protoVersion")
                }
                tearDownConnection(reason = "protocol_mismatch", scheduleReconnect = false)
                if (decision.waitForPackageInstall) {
                    registerPackageReceiverIfNeeded()
                }
                return
            }
            bridge.registerCallback(callback)
            val initialBundle = bridge.snapshot
            if (!isGenActive(gen)) {
                runCatching { bridge.unregisterCallback(callback) }
                return
            }
            synchronized(stateLock) {
                if (gen == connGen) {
                    reconnectPolicy.onConnected()
                }
            }
            unregisterPackageReceiver()
            if (initialBundle != null) {
                applySnapshotBundle(gen, initialBundle, SystemClock.elapsedRealtime())
            } else {
                synchronized(stateLock) {
                    if (gen == connGen && started) {
                        guard.applySnapshot(L31MusicSnapshot(bridgeAvailable = true, hasTrack = false))
                        publishSnapshotLocked()
                    }
                }
            }
            onLog("ok", "桌面音乐桥接已连接: $targetPkg (proto=$protoVersion)")
        } catch (e: RemoteException) {
            handleDisconnect(gen, "handshake_remote_error", scheduleReconnect = true)
        } catch (e: SecurityException) {
            onLog("warn", "桌面音乐桥接握手权限拒绝 ($targetPkg): ${e.message}")
            tearDownConnection(reason = "permission_denied", scheduleReconnect = false)
        }
    }

    private fun createCallback(gen: Long): IClusterMusicCallback =
        object : IClusterMusicCallback.Stub() {
            override fun onStateChanged(stateBundle: Bundle?) {
                if (stateBundle == null || !isGenActive(gen)) return
                applySnapshotBundle(gen, stateBundle, SystemClock.elapsedRealtime())
            }

            override fun onLyricsChanged(
                sourceEpoch: Long,
                trackRevision: Long,
                lyricsRevision: Long,
                lineTimesMs: LongArray?,
                lineTexts: Array<String>?,
            ) {
                if (!isGenActive(gen)) return
                synchronized(stateLock) {
                    if (!started || gen != connGen) return
                    val decision = guard.applyLyrics(
                        sourceEpoch = sourceEpoch,
                        trackRevision = trackRevision,
                        lyricsRevision = lyricsRevision,
                        lineTimesMs = lineTimesMs,
                        lineTexts = lineTexts,
                    )
                    if (decision.accepted) {
                        publishSnapshotLocked()
                    }
                }
            }
        }

    private fun applySnapshotBundle(gen: Long, bundle: Bundle, nowElapsedMs: Long) {
        val parsed = parseSnapshotBundle(bundle, nowElapsedMs)
        if (parsed == null) {
            onLog("warn", "忽略异常或协议不匹配的音乐快照")
            return
        }

        val toRetire: Bitmap?
        val fetchKey: MusicContentKey?
        synchronized(stateLock) {
            if (!started || gen != connGen) return
            val decision = guard.applySnapshot(parsed)
            if (!decision.accepted) return
            if (decision.clearOldCover) {
                toRetire = currentCoverBitmap
                currentCoverBitmap = null
            } else {
                toRetire = null
            }
            fetchKey = decision.coverKeyToFetch
            publishSnapshotLocked()
        }

        if (toRetire != null) {
            scheduleRecycle(toRetire)
        }
        if (fetchKey != null) {
            enqueueCoverFetch(gen, fetchKey)
        }
    }

    private fun enqueueCoverFetch(gen: Long, key: MusicContentKey) {
        val shouldStart: Boolean
        synchronized(stateLock) {
            if (!started || gen != connGen) return
            pendingCoverKey = key
            shouldStart = !coverWorkerActive
            if (shouldStart) {
                coverWorkerActive = true
            }
        }
        if (shouldStart) {
            coverExecutor.execute { drainCoverQueue() }
        }
    }

    private sealed interface CoverQueueStep {
        data object Stop : CoverQueueStep
        data object Skip : CoverQueueStep
        data class Fetch(
            val gen: Long,
            val key: MusicContentKey,
            val bridge: IClusterMusicBridge?,
        ) : CoverQueueStep
    }

    private fun drainCoverQueue() {
        while (true) {
            val step = synchronized(stateLock) {
                val next = pendingCoverKey
                pendingCoverKey = null
                if (!started || next == null) {
                    coverWorkerActive = false
                    CoverQueueStep.Stop
                } else if (!guard.markCoverFetchStarted(next)) {
                    CoverQueueStep.Skip
                } else {
                    CoverQueueStep.Fetch(connGen, next, activeBridge)
                }
            }
            val (gen, key, bridge) = when (step) {
                CoverQueueStep.Stop -> return
                CoverQueueStep.Skip -> continue
                is CoverQueueStep.Fetch -> step
            }

            if (bridge == null) {
                synchronized(stateLock) {
                    guard.markCoverFetchTransientFailure(key)
                }
                continue
            }

            val bytes = try {
                bridge.getCoverBytes(key.sourceEpoch, key.trackRevision, key.contentRevision)
            } catch (_: RemoteException) {
                synchronized(stateLock) {
                    guard.markCoverFetchTransientFailure(key)
                }
                continue
            } catch (_: Exception) {
                synchronized(stateLock) {
                    guard.markCoverFetchTransientFailure(key)
                }
                continue
            }

            if (bytes == null || bytes.isEmpty() || bytes.size > MAX_COVER_BYTES) {
                synchronized(stateLock) {
                    if (gen == connGen) guard.markCoverSettledEmpty(key)
                    else guard.markCoverFetchTransientFailure(key)
                }
                continue
            }

            val stillWanted = synchronized(stateLock) {
                started && gen == connGen && guard.isCoverStillWanted(key)
            }
            if (!stillWanted) {
                synchronized(stateLock) {
                    guard.markCoverFetchTransientFailure(key)
                }
                continue
            }

            val decoded = decodeBoundedCover(bytes)
            if (decoded == null) {
                synchronized(stateLock) {
                    if (gen == connGen) guard.markCoverSettledEmpty(key)
                    else guard.markCoverFetchTransientFailure(key)
                }
                continue
            }

            var toRetire: Bitmap? = null
            var accepted = false
            synchronized(stateLock) {
                if (started && gen == connGen) {
                    val commit = guard.commitCover(key)
                    if (commit.accepted) {
                        accepted = true
                        if (commit.evictPreviousCover) {
                            toRetire = currentCoverBitmap
                        }
                        currentCoverBitmap = decoded
                        publishSnapshotLocked()
                    }
                }
            }
            if (!accepted) {
                if (!decoded.isRecycled) decoded.recycle()
            } else if (toRetire != null) {
                scheduleRecycle(toRetire!!)
            }
        }
    }

    private fun handleDisconnect(expectedGen: Long, reason: String, scheduleReconnect: Boolean) {
        val shouldTearDown = synchronized(stateLock) {
            expectedGen == connGen && started
        }
        if (!shouldTearDown) return
        tearDownConnection(reason = reason, scheduleReconnect = scheduleReconnect, expectedGen = expectedGen)
    }

    private fun tearDownConnection(
        reason: String,
        scheduleReconnect: Boolean,
        expectedGen: Long? = null,
    ) {
        val oldConn: ServiceConnection?
        val oldBridge: IClusterMusicBridge?
        val oldCallback: IClusterMusicCallback?
        val oldBinder: IBinder?
        val oldDeath: IBinder.DeathRecipient?
        val oldCover: Bitmap?

        synchronized(stateLock) {
            if (expectedGen != null && expectedGen != connGen) return
            connGen++
            pendingCoverKey = null
            oldConn = activeServiceConn
            oldBridge = activeBridge
            oldCallback = activeCallback
            oldBinder = activeBinder
            oldDeath = activeDeathRecipient
            activeServiceConn = null
            activeBridge = null
            activeCallback = null
            activeBinder = null
            activeDeathRecipient = null
            boundAttemptActive = false

            guard.resetOnDisconnect(reason)
            oldCover = currentCoverBitmap
            currentCoverBitmap = null
            publishSnapshotLocked()
        }

        if (oldCover != null) {
            scheduleRecycle(oldCover)
        }
        if (oldBridge != null && oldCallback != null) {
            runCatching { oldBridge.unregisterCallback(oldCallback) }
        }
        if (oldBinder != null && oldDeath != null) {
            runCatching { oldBinder.unlinkToDeath(oldDeath, 0) }
        }
        if (oldConn != null) {
            runCatching { appContext.unbindService(oldConn) }
        }

        if (scheduleReconnect && started) {
            scheduleReconnect(MusicBridgeFailureKind.DISCONNECTED, "连接断开: $reason")
        }
    }

    private fun resetStateAndNotify(reason: String) {
        val oldCover: Bitmap?
        synchronized(stateLock) {
            guard.resetOnDisconnect(reason)
            oldCover = currentCoverBitmap
            currentCoverBitmap = null
            publishSnapshotLocked()
        }
        if (oldCover != null) {
            scheduleRecycle(oldCover)
        }
    }

    private fun scheduleReconnect(kind: MusicBridgeFailureKind, reason: String) {
        val handler: Handler
        val decision: MusicBridgeReconnectDecision
        synchronized(stateLock) {
            if (!started) return
            handler = bridgeHandler ?: return
            decision = reconnectPolicy.onFailure(kind)
        }
        handler.removeCallbacks(reconnectRunnable)
        val delayMs = decision.delayMs
        if (decision.shouldScheduleReconnect && delayMs != null) {
            handler.postDelayed(reconnectRunnable, delayMs)
            if (decision.shouldLog) {
                onLog(decision.logLevel, "桌面音乐桥接将在 ${delayMs / 1000}s 后重连 ($reason)")
            }
        }
    }

    private fun scheduleRecycle(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val handler: Handler?
        synchronized(stateLock) {
            if (bitmap === currentCoverBitmap) return
            retiredBitmaps.addLast(
                RetiredBitmap(bitmap, SystemClock.elapsedRealtime() + COVER_RECYCLE_GRACE_MS),
            )
            while (retiredBitmaps.size > MAX_RETIRED_BITMAPS) {
                val oldest = retiredBitmaps.removeFirst()
                if (!oldest.bitmap.isRecycled && oldest.bitmap !== currentCoverBitmap) {
                    oldest.bitmap.recycle()
                }
            }
            handler = bridgeHandler
        }
        if (handler != null) {
            handler.removeCallbacks(recycleRunnable)
            handler.postDelayed(recycleRunnable, COVER_RECYCLE_GRACE_MS)
        }
    }

    private fun drainRetiredBitmaps(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val toRecycle = ArrayList<Bitmap>()
        val nextDelayMs: Long?
        synchronized(stateLock) {
            val it = retiredBitmaps.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (force || now >= item.recycleAfterMs) {
                    it.remove()
                    if (!item.bitmap.isRecycled && item.bitmap !== currentCoverBitmap) {
                        toRecycle.add(item.bitmap)
                    }
                }
            }
            nextDelayMs = if (!force && retiredBitmaps.isNotEmpty()) {
                (retiredBitmaps.first.recycleAfterMs - now).coerceAtLeast(100L)
            } else {
                null
            }
        }
        for (bmp in toRecycle) {
            if (!bmp.isRecycled) bmp.recycle()
        }
        if (nextDelayMs != null) {
            bridgeHandler?.postDelayed(recycleRunnable, nextDelayMs)
        }
    }

    private fun isGenActive(gen: Long): Boolean = synchronized(stateLock) {
        started && gen == connGen
    }

    private fun publishSnapshotLocked() {
        val next = L31MusicRenderState(
            snapshot = guard.snapshot,
            lyrics = guard.lyrics,
            coverBitmap = currentCoverBitmap?.takeIf { !it.isRecycled },
            coverRevision = if (currentCoverBitmap != null) guard.appliedCoverRevision else 0L,
            stateVersion = guard.stateVersion,
        )
        cachedRenderState = next
        _snapshotFlow.value = next.snapshot
    }

    private fun decodeBoundedCover(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0 || outW > MAX_RAW_COVER_EDGE_PX || outH > MAX_RAW_COVER_EDGE_PX) {
            return@runCatching null
        }

        var sample = 1
        while ((outW / sample) > MAX_COVER_EDGE_PX || (outH / sample) > MAX_COVER_EDGE_PX) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return@runCatching null
        if (decoded.width <= MAX_COVER_EDGE_PX && decoded.height <= MAX_COVER_EDGE_PX) {
            decoded
        } else {
            val scale = minOf(
                MAX_COVER_EDGE_PX.toFloat() / decoded.width.toFloat(),
                MAX_COVER_EDGE_PX.toFloat() / decoded.height.toFloat(),
            )
            val targetW = (decoded.width * scale).toInt().coerceIn(1, MAX_COVER_EDGE_PX)
            val targetH = (decoded.height * scale).toInt().coerceIn(1, MAX_COVER_EDGE_PX)
            val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (scaled !== decoded && !decoded.isRecycled) {
                decoded.recycle()
            }
            scaled
        }
    }.getOrNull()

    private fun parseSnapshotBundle(bundle: Bundle, nowElapsedMs: Long): L31MusicSnapshot? = runCatching {
        val protoVer = bundle.getInt(
            MusicBridgeKeys.KEY_PROTOCOL_VERSION,
            L31Constants.MUSIC_BRIDGE_PROTOCOL_VERSION,
        )
        if (protoVer != L31Constants.MUSIC_BRIDGE_PROTOCOL_VERSION) {
            return@runCatching null
        }
        val captured = bundle.getLong(MusicBridgeKeys.KEY_POSITION_CAPTURED_ELAPSED_MS, 0L)
        val rawSpeed = bundle.getFloat(MusicBridgeKeys.KEY_PLAYBACK_SPEED, 1f)
        L31MusicSnapshot(
            sourceEpoch = bundle.getLong(MusicBridgeKeys.KEY_SOURCE_EPOCH, 0L),
            trackRevision = bundle.getLong(MusicBridgeKeys.KEY_TRACK_REVISION, 0L),
            seq = bundle.getLong(MusicBridgeKeys.KEY_SEQ, 0L),
            sourcePkg = bundle.getString(MusicBridgeKeys.KEY_SOURCE_PKG).orEmpty(),
            title = bundle.getString(MusicBridgeKeys.KEY_TITLE).orEmpty(),
            artist = bundle.getString(MusicBridgeKeys.KEY_ARTIST).orEmpty(),
            playbackState = bundle.getInt(
                MusicBridgeKeys.KEY_PLAYBACK_STATE,
                L31MusicSnapshot.PLAYBACK_NONE,
            ),
            positionMs = bundle.getLong(MusicBridgeKeys.KEY_POSITION_MS, 0L).coerceAtLeast(0L),
            durationMs = bundle.getLong(MusicBridgeKeys.KEY_DURATION_MS, 0L).coerceAtLeast(0L),
            playbackSpeed = if (rawSpeed.isFinite()) rawSpeed.coerceIn(0.25f, 3f) else 1f,
            positionCapturedElapsedMs = if (captured > 0L) captured else nowElapsedMs,
            coverRevision = bundle.getLong(MusicBridgeKeys.KEY_COVER_REVISION, 0L).coerceAtLeast(0L),
            lyricsRevision = bundle.getLong(MusicBridgeKeys.KEY_LYRICS_REVISION, 0L).coerceAtLeast(0L),
            hasTrack = bundle.getBoolean(MusicBridgeKeys.KEY_HAS_TRACK, false),
            bridgeAvailable = true,
            unavailableReason = "",
        )
    }.getOrNull()

    companion object {
        private val TARGET_PACKAGES = MusicBridgeReconnectPolicy.TARGET_PACKAGES
        private val BACKOFF_MS = MusicBridgeReconnectPolicy.DEFAULT_BACKOFF_MS
        private const val MAX_COVER_EDGE_PX = 256
        private const val MAX_RAW_COVER_EDGE_PX = 8192
        private const val MAX_COVER_BYTES = 2 * 1024 * 1024
        private const val COVER_RECYCLE_GRACE_MS = 1_500L
        private const val MAX_RETIRED_BITMAPS = 3
    }
}
