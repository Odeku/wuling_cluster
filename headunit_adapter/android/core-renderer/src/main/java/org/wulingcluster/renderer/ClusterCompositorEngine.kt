package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToLong
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.RestartSupport
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.protocol.VehicleSample
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.sdk.ClusterNavDataSource
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.ClusterThemeCapabilities
import org.wulingcluster.sdk.InternalMapFrameSource
import org.wulingcluster.sdk.L31MusicDataSource
import org.wulingcluster.sdk.L31VisualPrefs
import org.wulingcluster.sdk.NavChannelSource
import org.wulingcluster.sdk.NavSafetyAlertData
import org.wulingcluster.sdk.NavTrafficLightData
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.sdk.resolveThemeCapabilities
import org.wulingcluster.theme.ClusterIconProvider
import org.wulingcluster.theme.DirtyRects
import org.wulingcluster.theme.F510sSafetyOverlayRenderer
import org.wulingcluster.theme.LiveScene
import org.wulingcluster.theme.SafetyRenderResult
import org.wulingcluster.theme.ThemeCanvasRenderer
import org.wulingcluster.theme.ThemePackage

/**
 * 单线程仪表合成、JPEG 预算编码与安全推流主引擎（融合上游 Worker/FrameEncoder/Surface 底座与本地安全/导航/L3.1 策略）：
 * 1. 过程式主题（L3.1/全屏飞屏/导航矢量/全屏预览）：强制全帧 4 步合成，严格隔离外部视频并由自身渲染器绘制 45 盏安全顶栏；
 * 2. 声明式传统/V2 主题：复用 LiveScene 脏区增量，默认不强盖 45 盏安全顶栏（受 showSafetyOverlay 控制）；开启时仅在全帧、顶栏输入/脏区变化或非 scratch 路径重绘并标脏顶栏；
 * 3. 安全门禁：安全顶栏异常立即 triggerSafetyYield + stopSession；模拟导航防 TOCTOU；发帧前复核 adapter.isSafeToSend(sample.safetyEpoch)；
 * 4. 零拷贝编码预算：通过 FrameEncoder 复用缓冲 + JpegBudgetController 长度感知重载管控 384KB 导航上限与连续 3 帧超限退让。
 */
class ClusterCompositorEngine(
    private val width: Int,
    private val height: Int,
    private val adapter: VehicleAdapter,
    private val videoManager: ExternalVideoManager,
    private val onStats: (RenderStats) -> Unit,
) {
    @Volatile private var theme: ThemePackage? = null
    @Volatile private var mode = ClusterOutputMode.FULL_THEME
    @Volatile private var worker: Thread? = null
    @Volatile private var previewVisible = false
    @Volatile private var previewSurface: Surface? = null
    private val previewLock = Any()

    private val internalMapFrameSourceRef = AtomicReference<InternalMapFrameSource?>()
    private val l31MusicDataSourceRef = AtomicReference<L31MusicDataSource?>()
    private val l31VisualPrefsRef = AtomicReference(L31VisualPrefs())
    @Volatile private var navDataSource: ClusterNavDataSource? = null
    @Volatile private var allowSimulationNavOnCluster: Boolean = false
    @Volatile private var iconProviderRef: ClusterIconProvider? = null

    private val isolatedPreviewLock = Any()
    private var isolatedPreviewRenderer: ThemeCanvasRenderer? = null
    private var isolatedRoadResetToken: Long = 0L

    private val latestBitmapLock = Any()
    private var latestBitmap: Bitmap? = null
    private var latestBitmapReady: Boolean = false

    private val inputs = AtomicInteger()
    private val trimRequested = AtomicInteger()
    private val assetInvalidationSeq = AtomicLong()

    /** 声明式主题不再强锁 45 灯安全顶栏（由 showSafetyOverlay 控制）；4 套过程式主题由自身渲染器绘制顶栏。 */
    val safetyOverlayEnforced: Boolean = false

    @Volatile
    var targetFps: Int = MAX_DYNAMIC_FPS
        set(value) {
            field = value.coerceIn(5, MAX_DYNAMIC_FPS)
            wake()
        }

    @Volatile
    var jpegQuality: Int = 78
        set(value) {
            field = value.coerceIn(JpegBudgetController.MIN_QUALITY, JpegBudgetController.MAX_QUALITY)
            wake()
        }

    @Volatile
    var hudThreshold: Int = 24
        set(value) {
            field = value
            wake()
        }

    @Volatile
    var showSafetyOverlay: Boolean = DEFAULT_SHOW_SAFETY_OVERLAY
        set(value) {
            field = value
            wake()
        }

    @Volatile
    var showAllIconsPreview: Boolean = true
        set(value) {
            field = value
            wake()
        }

    @Volatile
    var showSlotGuidesInPreview: Boolean = false
        set(value) {
            field = value
            wake()
        }

    // Android's BufferQueue owns the preview buffers. Never mutate a Bitmap in a display list.
    fun attachPreview(surface: Surface) {
        synchronized(previewLock) { previewSurface = surface }
        wake()
    }

    fun detachPreview(surface: Surface) {
        synchronized(previewLock) {
            if (previewSurface === surface) previewSurface = null
            surface.release()
        }
        wake()
    }

    fun setPreviewVisible(visible: Boolean) {
        previewVisible = visible
        wake()
    }

    /** UI/lifecycle callbacks never touch worker-owned bitmaps or thread-local JNI state. */
    fun trimMemory() {
        trimRequested.set(1)
        synchronized(isolatedPreviewLock) {
            isolatedPreviewRenderer?.trimMemory()
        }
        wake()
    }

    fun setIconProvider(provider: ClusterIconProvider?) {
        iconProviderRef = provider
        wake()
    }

    fun setTheme(value: ThemePackage) {
        theme = value
        wake()
    }

    fun invalidateThemeAssets() {
        assetInvalidationSeq.incrementAndGet()
        synchronized(isolatedPreviewLock) {
            isolatedPreviewRenderer?.clearCache()
        }
        wake()
    }

    fun setOutputMode(value: ClusterOutputMode) {
        mode = value
        wake()
    }

    fun setInternalMapFrameSource(source: InternalMapFrameSource?) {
        internalMapFrameSourceRef.set(source)
        wake()
    }

    fun setL31MusicDataSource(source: L31MusicDataSource?) {
        l31MusicDataSourceRef.set(source)
        wake()
    }

    fun setL31VisualPrefs(prefs: L31VisualPrefs) {
        l31VisualPrefsRef.set(prefs)
        wake()
    }

    fun setNavDataSource(source: ClusterNavDataSource?) {
        navDataSource = source
        notifyNavStateChanged()
    }

    /** 导航状态变更时唤醒合成线程重绘（不会触发线程中断退出）。 */
    fun notifyNavStateChanged() {
        wake()
    }

    /** 是否允许模拟导航在已连接 10010 实车时进入正式编码链（默认严禁）。 */
    fun setAllowSimulationNavOnCluster(allow: Boolean) {
        if (allowSimulationNavOnCluster != allow) {
            allowSimulationNavOnCluster = allow
            wake()
        }
    }

    fun onVehicleSample() {
        inputs.incrementAndGet()
        wake()
    }

    // unpark retains a permit even when an event arrives just before the worker parks.
    fun wake() {
        LockSupport.unpark(worker)
    }

    /**
     * 物理隔离的本地演示导航预览：在独立临时 Bitmap + Canvas 与独立渲染器上渲染副本，
     * 绝不写入合成缓冲，绝不触发 10010 推流。
     */
    fun renderIsolatedNavPreview(
        demoSnapshot: ClusterNavSnapshot,
        vehicleStateOverride: StandardVehicleState? = null,
    ): Bitmap? {
        val previewState = vehicleStateOverride ?: adapter.currentSample()?.state ?: StandardVehicleState()
        val nowMs = SystemClock.elapsedRealtime()
        return renderIsolatedNavPreview(
            demoSnapshot = demoSnapshot,
            vehicleStateOverride = previewState,
            frameTimeMs = nowMs,
            roadPhase = null,
            frozenRoad = true,
            resetMotion = false,
            fixedDateText = null,
        )
    }

    /**
     * 确定性离屏隔离导航预览：独占 [isolatedPreviewRenderer]，绝不碰主渲染器、主像素缓冲或 10010。
     */
    fun renderIsolatedNavPreview(
        demoSnapshot: ClusterNavSnapshot,
        vehicleStateOverride: StandardVehicleState,
        frameTimeMs: Long,
        roadPhase: Float?,
        frozenRoad: Boolean,
        resetMotion: Boolean = false,
        fixedDateText: String? = null,
    ): Bitmap? {
        if (width <= 0 || height <= 0 || theme == null) return null
        val tmpBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            val drawn =
                drawIsolatedNavPreview(
                    target = Canvas(tmpBitmap),
                    demoSnapshot = demoSnapshot,
                    vehicleStateOverride = vehicleStateOverride,
                    frameTimeMs = frameTimeMs,
                    roadPhase = roadPhase,
                    frozenRoad = frozenRoad,
                    resetMotion = resetMotion,
                    fixedDateText = fixedDateText,
                )
            if (drawn) tmpBitmap.copy(Bitmap.Config.ARGB_8888, false) else null
        } catch (_: Throwable) {
            null
        } finally {
            if (!tmpBitmap.isRecycled) {
                tmpBitmap.recycle()
            }
        }
    }

    /**
     * 将确定性离屏隔离导航预览直接绘制到外部 [target] Canvas（零中间合成缓冲污染，支持逐像素复现）。
     */
    fun drawIsolatedNavPreview(
        target: Canvas,
        demoSnapshot: ClusterNavSnapshot,
        vehicleStateOverride: StandardVehicleState,
        frameTimeMs: Long,
        roadPhase: Float?,
        frozenRoad: Boolean,
        resetMotion: Boolean = false,
        fixedDateText: String? = null,
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        val activeTheme = theme ?: return false
        val prefs = l31VisualPrefsRef.get()
        val caps = resolveThemeCapabilities(activeTheme.manifest.id)
        val previewInspectAll = if (caps.usesL31SafetyTopBar) prefs.inspectAll45Lamps else showAllIconsPreview
        val navRoadAdvance = !frozenRoad
        val navRoadFrozenPhase = if (frozenRoad) (roadPhase ?: 0f) else null
        return try {
            synchronized(isolatedPreviewLock) {
                val renderer =
                    isolatedPreviewRenderer ?: ThemeCanvasRenderer().also {
                        isolatedPreviewRenderer = it
                    }
                if (resetMotion) {
                    isolatedRoadResetToken++
                }
                val roadResetToken = isolatedRoadResetToken
                renderer.setIconProvider(iconProviderRef)
                renderer.setL31VisualPrefs(prefs)
                renderer.setL31MusicDataSource(if (caps.supportsL31VisualPrefs) l31MusicDataSourceRef.get() else null)
                renderer.setInternalMapFrameSource(null)
                renderer.showAllIconsPreview = showAllIconsPreview
                target.drawColor(Color.BLACK)
                renderer.render(
                    canvas = target,
                    theme = activeTheme,
                    state = vehicleStateOverride,
                    safetyPassOnly = false,
                    showVideoSlotGuides = showSlotGuidesInPreview,
                    frozen = true,
                    elapsedMs = frameTimeMs,
                    navSnapshot = demoSnapshot,
                    nowElapsedMs = frameTimeMs,
                    navRoadAdvance = navRoadAdvance,
                    navRoadFrozenPhase = navRoadFrozenPhase,
                    navRoadResetToken = roadResetToken,
                    fixedDateText = fixedDateText,
                )
                renderer.render(
                    canvas = target,
                    theme = activeTheme,
                    state = vehicleStateOverride,
                    safetyPassOnly = true,
                    showVideoSlotGuides = false,
                    frozen = true,
                    elapsedMs = frameTimeMs,
                    navSnapshot = demoSnapshot,
                    nowElapsedMs = frameTimeMs,
                    navRoadAdvance = false,
                    navRoadFrozenPhase = navRoadFrozenPhase,
                    navRoadResetToken = roadResetToken,
                    fixedDateText = fixedDateText,
                )
                renderer.renderSafetyOverlay(
                    canvas = target,
                    state = vehicleStateOverride,
                    elapsedMs = frameTimeMs,
                    showAllIconsPreview = previewInspectAll,
                    fixedDateText = fixedDateText,
                )
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 按需返回最新合成完成的完整帧副本（仅在 pixels.complete && safetyOk 时加锁安全拷贝），供 App 截屏核验。 */
    fun captureLatestRenderedBitmap(): Bitmap? =
        synchronized(latestBitmapLock) {
            if (!latestBitmapReady) return@synchronized null
            latestBitmap?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
        }

    @Synchronized
    fun start() {
        if (worker != null) return
        inputs.set(0)
        videoManager.onFrameAvailable = ::wake
        val thread = Thread({ Worker().run() }, "ClusterCompositor")
        thread.priority = Thread.MAX_PRIORITY - 1
        worker = thread
        thread.start()
    }

    @Synchronized
    fun stop() {
        videoManager.onFrameAvailable = {}
        val thread = worker
        worker = null
        LockSupport.unpark(thread)
        synchronized(isolatedPreviewLock) {
            isolatedPreviewRenderer?.clearCache()
            isolatedPreviewRenderer = null
            isolatedRoadResetToken++
        }
    }

    private fun resolveFormalNavSnapshot(
        caps: ClusterThemeCapabilities,
        port10010Connected: Boolean,
    ): ClusterNavSnapshot =
        filterFormalNavSnapshot(
            raw = if (caps.usesNavProtocol) navDataSource?.snapshot() else null,
            usesNavProtocol = caps.usesNavProtocol,
            port10010Connected = port10010Connected,
            allowSimulationNavOnCluster = allowSimulationNavOnCluster,
        )

    internal data class VisibleFingerprint(
        val themeId: String,
        val themeIdentityHash: Int,
        val mode: ClusterOutputMode,
        val showAllIconsPreview: Boolean,
        val showSlotGuides: Boolean,
        val hudThreshold: Int,
        val jpegQuality: Int,
        val speedKmh: Int,
        val powerKw: Int,
        val powerPct: Int,
        val soc: Int,
        val evRangeKm: Int,
        val fuelRangeKm: Int,
        val fuelBars: Int,
        val odoKm: Long,
        val tripTenths: Long,
        val hevOdoKm: Long,
        val gear: String,
        val gearValid: Boolean,
        val driveMode: String,
        val powertrain: String,
        val themeDark: Boolean,
        val curPage: Int,
        val clockText: String,
        val faultPopupId: Int,
        val adasPopupId: Int,
        val lampWord1: Long,
        val lampWord2: Long,
        val activeLamps: List<String>,
        val autoHighBeamMode: Int,
        val hdcState: Int,
        val adasCollisionState: Int,
        val brakeRedActive: Boolean,
        val brakeYellowActive: Boolean,
        val unknownLampState: Boolean,
        val tireKpaHash: Int,
        val tireTempHash: Int,
        val tireAlertHash: Int,
        val animDone: Boolean,
        val allowDisp: Boolean,
        val screenWidth: Int,
        val screenHeight: Int,
        val safetyEpoch: Long,
        val layersSignature: String,
        val mapGeneration: Int,
        val mapFrameSeq: Int,
        val mapStreamLive: Boolean,
        val musicStateVersion: Long,
        val l31VisualPrefs: L31VisualPrefs,
        val navVisibleVersion: Long,
        val navLightRemainingSec: Int,
        val navSafetyAlertHash: Int = 0,
        val navTrafficLightItemsHash: Int = 0,
    )

    internal data class SafetyTopBarKey(
        val showAllIconsPreview: Boolean,
        val gear: String,
        val gearValid: Boolean,
        val clockText: String,
        val lampWord1: Long,
        val lampWord2: Long,
        val activeLamps: List<String>,
        val autoHighBeamMode: Int,
        val hdcState: Int,
        val adasCollisionState: Int,
        val brakeRedActive: Boolean,
        val brakeYellowActive: Boolean,
        val unknownLampState: Boolean,
        val iconProviderHash: Int = 0,
    )

    private fun buildFingerprint(
        activeTheme: ThemePackage?,
        caps: ClusterThemeCapabilities,
        isolateExternalVideo: Boolean,
        currentMode: ClusterOutputMode,
        state: StandardVehicleState,
        animDone: Boolean,
        allowDisp: Boolean,
        screenW: Int,
        screenH: Int,
        safetyEpoch: Long,
        nowMs: Long,
        l31Prefs: L31VisualPrefs,
        navSnapshot: ClusterNavSnapshot,
    ): VisibleFingerprint {
        // 仅在合成时跳过外部视频层的帧中忽略其变更。
        val layersSig =
            if (!isolateExternalVideo && videoManager.listSpecs().isNotEmpty()) {
                videoManager.listLayersJson()
            } else {
                ""
            }
        val mapSrc = if (caps.requiresFlyScreen) internalMapFrameSourceRef.get() else null
        val musicSrc = if (caps.supportsL31VisualPrefs) l31MusicDataSourceRef.get() else null
        return buildVisibleFingerprint(
            themeId = activeTheme?.manifest?.id.orEmpty(),
            themeIdentityHash = if (activeTheme != null) System.identityHashCode(activeTheme) else 0,
            caps = caps,
            mode = currentMode,
            showAllIconsPreview = showAllIconsPreview,
            showSlotGuides = showSlotGuidesInPreview,
            hudThreshold = hudThreshold,
            jpegQuality = jpegQuality,
            state = state,
            animDone = animDone,
            allowDisp = allowDisp,
            screenWidth = screenW,
            screenHeight = screenH,
            safetyEpoch = safetyEpoch,
            layersSignature = layersSig,
            mapGeneration = mapSrc?.currentGeneration() ?: 0,
            mapFrameSeq = mapSrc?.currentFrameSeq() ?: 0,
            mapStreamLive = mapSrc?.isStreamLive(nowMs) ?: false,
            musicStateVersion = musicSrc?.musicStateVersion() ?: 0L,
            l31Prefs = l31Prefs,
            navSnapshot = navSnapshot,
            nowMs = nowMs,
        )
    }

    private inner class Worker {
        private val thread = Thread.currentThread()

        private inner class Pixels {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            var encoder: FrameEncoder? = null
            var complete = true

            fun releaseEncoder() {
                encoder?.releaseCompression()
                encoder = null
            }

            fun release() {
                releaseEncoder()
                canvas.setBitmap(null)
                bitmap.recycle()
            }
        }

        private var pixels: Pixels? = null
        private var idleAt = Long.MAX_VALUE

        private fun ensurePixels(): Pixels =
            pixels
                ?: Pixels().also { p ->
                    pixels = p
                    synchronized(latestBitmapLock) {
                        latestBitmap = p.bitmap
                        latestBitmapReady = false
                    }
                }

        private fun releasePixels() {
            synchronized(latestBitmapLock) {
                latestBitmapReady = false
                latestBitmap = null
                pixels?.release()
                pixels = null
            }
        }

        private fun releaseIdle() {
            releasePixels()
            renderer.clearCache()
            live = null
            drawn = ExternalVideoManager.DrawnLayers(0, null, null)
            layers = emptyList()
            videoRevision = -1L
            directOwner = null
            directSession = null
            lastFingerprint = null
            lastSafetyTopBarKey = null
            lastBlinkDeadlineMs = null
            lastTriggeredNavDeadlineMs = Long.MIN_VALUE
            lastL31DynamicTickMs = 0L
            nextNavRoadTickMs = 0L
            lastAckSession = null
            lastAckReqMs = 0L
            nextRetryAllowedMs = 0L
            lastSafetyOk = true
            lastSafetyReason = null
            jpegBudgetController.resetFailureStreak()
            idleAt = Long.MAX_VALUE
        }

        private var previousSurface: Surface? = null
        private val previewDst = Rect()
        private val damage = DirtyRects(width, height)
        private val renderer = ThemeCanvasRenderer()
        private val stats = Performance(inputs, SystemClock.elapsedRealtime())
        private val delivery = FrameSchedule()
        private val jpegBudgetController = JpegBudgetController(initialBaseQuality = jpegQuality)
        private val placeholder = StandardVehicleState()

        private var live: LiveScene? = null
        private var generation: Long? = null
        private var lastMode: ClusterOutputMode? = null
        private var lastTheme: ThemePackage? = null
        private var lastSafety = false
        private var lastSafetyEpoch: Long? = null
        private var lastSamplePresent: Boolean? = null
        private var videoRevision = -1L
        private var layers = emptyList<LayerStamp>()
        private var drawn = ExternalVideoManager.DrawnLayers(0, null, null)
        private var nextFrame = 0L
        private var nextPreview = 0L
        private var pendingPreview = false
        private var previewing = false
        private var directSession: Int? = null
        private var directOwner: Any? = null

        private var lastAssetInvalidationSeq = assetInvalidationSeq.get()
        private var lastBoundIconProvider: ClusterIconProvider? = null
        private var lastBoundMapSource: InternalMapFrameSource? = null
        private var lastBoundMusicSource: L31MusicDataSource? = null
        private var lastBoundL31Prefs: L31VisualPrefs? = null

        private var lastFingerprint: VisibleFingerprint? = null
        private var lastSafetyTopBarKey: SafetyTopBarKey? = null
        private var lastBlinkDeadlineMs: Long? = null
        private var lastTriggeredNavDeadlineMs: Long = Long.MIN_VALUE
        private var lastL31DynamicTickMs: Long = 0L
        private var nextNavRoadTickMs: Long = 0L
        private var navRoadResetToken: Long = 0L
        private var lastFrameDurationMs: Long = 0L
        private var nextRetryAllowedMs: Long = 0L
        private var lastAckReqMs: Long = 0L
        private var lastAckSession: Int? = null
        private var lastSafetyOk: Boolean = true
        private var lastSafetyReason: String? = null

        private fun isProceduralTheme(
            activeTheme: ThemePackage,
            caps: ClusterThemeCapabilities,
        ): Boolean =
            caps.usesL31SafetyTopBar ||
                caps.requiresFlyScreen ||
                caps.usesNavProtocol ||
                renderer.isFullscreenPreviewTheme(activeTheme)

        private fun syncRendererConfig(caps: ClusterThemeCapabilities): Boolean {
            var assetsInvalidated = false
            val seq = assetInvalidationSeq.get()
            if (seq != lastAssetInvalidationSeq) {
                lastAssetInvalidationSeq = seq
                renderer.clearCache()
                live = null
                lastBoundIconProvider = null
                lastBoundMapSource = null
                lastBoundMusicSource = null
                lastBoundL31Prefs = null
                assetsInvalidated = true
            }
            val desiredIcon = iconProviderRef
            if (desiredIcon !== lastBoundIconProvider) {
                lastBoundIconProvider = desiredIcon
                renderer.setIconProvider(desiredIcon)
            }
            val desiredMap = if (caps.requiresFlyScreen) internalMapFrameSourceRef.get() else null
            if (desiredMap !== lastBoundMapSource) {
                lastBoundMapSource = desiredMap
                renderer.setInternalMapFrameSource(desiredMap)
            }
            val desiredMusic = if (caps.supportsL31VisualPrefs) l31MusicDataSourceRef.get() else null
            if (desiredMusic !== lastBoundMusicSource) {
                lastBoundMusicSource = desiredMusic
                renderer.setL31MusicDataSource(desiredMusic)
            }
            val desiredPrefs = l31VisualPrefsRef.get()
            if (desiredPrefs != lastBoundL31Prefs) {
                lastBoundL31Prefs = desiredPrefs
                renderer.setL31VisualPrefs(desiredPrefs)
            }
            renderer.showAllIconsPreview = showAllIconsPreview
            return assetsInvalidated
        }

        fun run() {
            try {
                while (worker === thread) {
                    val now = SystemClock.elapsedRealtime()
                    if (now >= stats.deadline) onStats(stats.sample(now))
                    val expiry = videoManager.expireStalledLayers(now)
                    val deadline = minOf(expiry, stats.deadline, tick(now))
                    val delay = deadline - SystemClock.elapsedRealtime()
                    if (delay > 0 && worker === thread) LockSupport.parkNanos(delay * 1_000_000L)
                }
            } finally {
                releaseIdle()
            }
        }

        private fun tick(now: Long): Long {
            val sample = adapter.currentSample()
            val link = adapter.currentLink()
            if (directSession != null && directSession == link.rejectedSession) {
                directOwner?.let(videoManager::disableDirect)
                directSession = null
                directOwner = null
            }
            val sending =
                sample != null &&
                    link.vehicleFresh &&
                    link.port10010Connected &&
                    link.animDone &&
                    link.allowDisp &&
                    link.deviceInfo.screenWidth == width &&
                    link.deviceInfo.screenHeight == height
            val surface = previewSurface
            val previewWanted =
                previewVisible && surface != null && (!link.port10010Connected || sample != null)
            val trim = trimRequested.getAndSet(0) != 0
            if (trim) {
                renderer.trimMemory()
                pixels?.encoder?.releaseCompression()
            }
            if (!sending) {
                delivery.invalidate()
                lastAckSession = null
                nextRetryAllowedMs = 0L
                jpegBudgetController.resetFailureStreak()
                if (previewWanted) pixels?.releaseEncoder()
                if (link.sessionReady) adapter.stopSession()
            }
            if (previewWanted != previewing || previousSurface !== surface) {
                if (!previewWanted) {
                    renderer.releaseStaging()
                    if (drawn.jpeg != null) releasePixels()
                }
                previousSurface = surface
                previewing = previewWanted
                pendingPreview = previewWanted
                nextPreview = 0L
            }
            if (!sending && !previewWanted) {
                // Keep buffers across a short reconnect, never indefinitely in an idle service.
                if (
                    idleAt == Long.MAX_VALUE &&
                        (pixels != null || live != null || drawn.top != null)
                ) {
                    idleAt = now + 5000L
                }
                lastMode = null
                nextFrame = 0L
                lastFingerprint = null
                lastSafetyTopBarKey = null
                lastBlinkDeadlineMs = null
                lastL31DynamicTickMs = 0L
                nextNavRoadTickMs = 0L
                if (trim || now >= idleAt) releaseIdle()
                return idleAt
            }
            idleAt = Long.MAX_VALUE

            val currentMode = mode
            val safety = showSafetyOverlay
            val active = theme
            val full = active?.takeIf { currentMode == ClusterOutputMode.FULL_THEME }
            val caps = resolveThemeCapabilities(active?.manifest?.id)
            val isolateExternalVideo = shouldIsolateExternalVideo(currentMode, caps)
            val assetsInvalidated = syncRendererConfig(caps)
            val procedural = full != null && isProceduralTheme(full, caps)
            val state = sample?.state ?: placeholder
            val safetyEpoch = sample?.safetyEpoch ?: adapter.currentSafetyStatus().safetyEpoch
            val l31Prefs = l31VisualPrefsRef.get()
            // 同帧原子读取一次导航快照，同时供指纹/调度判定与主题渲染消费，杜绝跨代撕裂
            val frameNavSnapshot = resolveFormalNavSnapshot(caps, link.port10010Connected)

            val samplePresent = sample != null
            val samplePresenceChanged = lastSamplePresent != null && samplePresent != lastSamplePresent
            val epochChanged = lastSafetyEpoch != null && safetyEpoch != lastSafetyEpoch
            val blinkDeadlineMs = lastBlinkDeadlineMs
            val blinkDue = blinkDeadlineMs != null && now >= blinkDeadlineMs
            val reset =
                assetsInvalidated ||
                    lastMode != currentMode ||
                    generation != sample?.generation ||
                    lastTheme !== active ||
                    (full != null && !procedural && live?.theme !== full)

            if (now < nextFrame && !blinkDue && !epochChanged && !samplePresenceChanged && !reset) {
                val earlyBlink = blinkDeadlineMs?.takeIf { it > now } ?: Long.MAX_VALUE
                return minOf(nextFrame, earlyBlink)
            }

            if (full != null && !procedural) {
                if (live?.theme !== full) {
                    renderer.clearCache()
                    live = LiveScene(full)
                }
            } else if (live != null) {
                renderer.clearCache()
                live = null
            }

            val navDeadlineMs =
                if (caps.usesNavProtocol) frameNavSnapshot.nextVisualDeadlineElapsedMs
                else Long.MAX_VALUE
            if (navDeadlineMs == Long.MAX_VALUE) {
                lastTriggeredNavDeadlineMs = Long.MIN_VALUE
            }
            val navDeadlineDue =
                navDeadlineMs < Long.MAX_VALUE &&
                    now >= navDeadlineMs &&
                    lastTriggeredNavDeadlineMs != navDeadlineMs
            val l31DynamicActive =
                currentMode == ClusterOutputMode.FULL_THEME &&
                    full != null &&
                    caps.supportsL31VisualPrefs &&
                    renderer.isL31DynamicTickNeeded(now)
            if (!l31DynamicActive) {
                lastL31DynamicTickMs = 0L
            }
            val l31TickDue =
                l31DynamicActive &&
                    (lastL31DynamicTickMs == 0L || (now - lastL31DynamicTickMs) >= L31_DYNAMIC_TICK_INTERVAL_MS)
            val inBackoff = isInSendBackoff(sending, now, nextRetryAllowedMs)
            val hasOutputConsumer = sending || previewWanted
            val allowOfflineFallback = !link.port10010Connected
            val allowSimSpeed = allowSimulationNavOnCluster || !link.port10010Connected
            val navRoadActive =
                isNavRoadTickActive(
                    mode = currentMode,
                    caps = caps,
                    roadAnimationActive =
                        renderer.isNavRoadAnimationActive(
                            theme = full,
                            state = state,
                            navSnapshot = frameNavSnapshot,
                            allowSimSpeed = allowSimSpeed,
                            allowOfflineFallback = allowOfflineFallback,
                        ),
                    hasOutputConsumer = hasOutputConsumer,
                    inBackoff = inBackoff,
                )
            val navRoadDegraded =
                jpegBudgetController.currentEffectiveQuality() < jpegBudgetController.currentBaseQuality() ||
                    jpegBudgetController.currentConsecutiveFailures() > 0 ||
                    lastFrameDurationMs >= JpegBudgetController.DEFAULT_RETRY_BUDGET_MS
            val navRoadIntervalMs = resolveNavRoadTickIntervalMs(targetFps, degraded = navRoadDegraded)
            if (!navRoadActive) {
                nextNavRoadTickMs = 0L
            } else if (nextNavRoadTickMs <= 0L) {
                nextNavRoadTickMs = now + navRoadIntervalMs
            }
            val navRoadTickDue = navRoadActive && nextNavRoadTickMs > 0L && now >= nextNavRoadTickMs

            // A background canvas can contain overdraw outside its last dirty region.
            // Never expose it to a newly attached preview before rebuilding the full image.
            val restorePreview = previewWanted && drawn.jpeg == null && pixels?.complete != true
            val revision = videoManager.revision
            val videoChanged = !isolateExternalVideo && videoRevision != revision
            val interval =
                if (sending) {
                    (1000L / targetFps.coerceIn(5, MAX_DYNAMIC_FPS)).coerceAtLeast(MIN_DYNAMIC_INTERVAL_MS)
                } else {
                    100L
                }

            val tickStartNs = System.nanoTime()
            var didWorkThisTick = false
            val scene = live

            if (procedural && full != null) {
                val fingerprint =
                    buildFingerprint(
                        activeTheme = active,
                        caps = caps,
                        isolateExternalVideo = isolateExternalVideo,
                        currentMode = currentMode,
                        state = state,
                        animDone = link.animDone,
                        allowDisp = link.allowDisp,
                        screenW = link.deviceInfo.screenWidth,
                        screenH = link.deviceInfo.screenHeight,
                        safetyEpoch = safetyEpoch,
                        nowMs = now,
                        l31Prefs = l31Prefs,
                        navSnapshot = frameNavSnapshot,
                    )
                val fingerprintChanged = fingerprint != lastFingerprint
                val motionActive =
                    !renderer.isFullscreenPreviewTheme(full) && renderer.isSmoothingActive()
                val needDraw =
                    fingerprintChanged ||
                        reset ||
                        restorePreview ||
                        blinkDue ||
                        motionActive ||
                        l31TickDue ||
                        navDeadlineDue ||
                        navRoadTickDue ||
                        videoChanged ||
                        epochChanged ||
                        samplePresenceChanged ||
                        pixels == null ||
                        !lastSafetyOk

                if (needDraw) {
                    didWorkThisTick = true
                    val begin = System.nanoTime()
                    val resetMotion =
                        generation != sample?.generation || lastTheme !== active || assetsInvalidated
                    if (resetMotion) {
                        navRoadResetToken++
                    }
                    val advanceNavRoadThisFrame = navRoadActive && navRoadTickDue && !resetMotion
                    if (navRoadActive) {
                        if (resetMotion) {
                            nextNavRoadTickMs = now + navRoadIntervalMs
                        } else if (navRoadTickDue) {
                            nextNavRoadTickMs =
                                advanceNavRoadTickDeadline(nextNavRoadTickMs, now, navRoadIntervalMs)
                        }
                    }
                    if (navDeadlineMs < Long.MAX_VALUE && now >= navDeadlineMs) {
                        lastTriggeredNavDeadlineMs = navDeadlineMs
                    }
                    if (l31DynamicActive) {
                        lastL31DynamicTickMs = now
                    }

                    damage.reset(true)
                    val snapshot =
                        if (isolateExternalVideo) emptyList()
                        else if (videoRevision == revision) layers
                        else videoManager.snapshot()
                    val buffer = ensurePixels()
                    if (lastMode != currentMode) buffer.releaseEncoder()
                    buffer.encoder?.invalidate(damage)

                    // 严格 4 步合成顺序：① 底图与业务主体 → ② 外部视频层（按隔离矩阵）→ ③ topSafety 车速保护 → ④ 强制 45 灯安全顶栏
                    var safetyResult: SafetyRenderResult
                    synchronized(latestBitmapLock) {
                        buffer.canvas.drawColor(Color.BLACK)
                        renderer.render(
                            canvas = buffer.canvas,
                            theme = full,
                            state = state,
                            safetyPassOnly = false,
                            showVideoSlotGuides = showSlotGuidesInPreview,
                            frozen = resetMotion,
                            elapsedMs = now,
                            navSnapshot = frameNavSnapshot,
                            nowElapsedMs = now,
                            navRoadAdvance = advanceNavRoadThisFrame,
                            navRoadResetToken = navRoadResetToken,
                            allowNavRoadSimSpeed = allowSimSpeed,
                            allowNavRoadOfflineFallback = allowOfflineFallback,
                        )
                        drawn =
                            if (isolateExternalVideo) {
                                ExternalVideoManager.DrawnLayers(0, null, null)
                            } else {
                                videoManager.compositeOnto(buffer.canvas, snapshot, damage)
                            }
                        renderer.render(
                            canvas = buffer.canvas,
                            theme = full,
                            state = state,
                            safetyPassOnly = true,
                            showVideoSlotGuides = false,
                            frozen = resetMotion,
                            elapsedMs = now,
                            protectSpeedBackdrop = drawn.count > 0,
                            navSnapshot = frameNavSnapshot,
                            nowElapsedMs = now,
                            navRoadAdvance = false,
                            navRoadResetToken = navRoadResetToken,
                        )
                        safetyResult =
                            try {
                                renderer.renderSafetyOverlay(
                                    canvas = buffer.canvas,
                                    state = state,
                                    elapsedMs = now,
                                    showAllIconsPreview =
                                        if (caps.usesL31SafetyTopBar) l31Prefs.inspectAll45Lamps
                                        else showAllIconsPreview,
                                )
                            } catch (t: Throwable) {
                                SafetyRenderResult(
                                    ok = false,
                                    activeCount = 0,
                                    activeLabels = emptyList(),
                                    errorReason = "SAFETY_RENDER_EXCEPTION:${t.message ?: t::class.java.simpleName}",
                                )
                            }
                        lastSafetyOk = safetyResult.ok
                        lastSafetyReason = safetyResult.errorReason
                        lastBlinkDeadlineMs = F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(state, now)
                        buffer.complete = true
                        latestBitmapReady = lastSafetyOk
                    }

                    layers = snapshot
                    lastFingerprint = fingerprint
                    lastSafetyTopBarKey = null
                    stats.draw(System.nanoTime() - begin)
                    if (lastSafetyOk) {
                        delivery.changed()
                        pendingPreview = previewWanted
                    } else {
                        onSafetyOverlayFailure(lastSafetyReason ?: "SAFETY_RENDER_FAIL", now)
                    }
                    nextFrame = now + interval
                    videoRevision = revision
                    lastMode = currentMode
                    lastSafety = safety
                    lastTheme = active
                    generation = sample?.generation
                    lastSafetyEpoch = safetyEpoch
                    lastSamplePresent = samplePresent
                }
            } else {
                val changed = scene?.update(state, now, reset) == true
                val safetyEnabled = scene != null && safety
                val safetyTopBarKey =
                    if (safetyEnabled) {
                        buildSafetyTopBarKey(
                            state = state,
                            showAllIcons = showAllIconsPreview,
                            iconProviderHash = System.identityHashCode(iconProviderRef),
                        )
                    } else {
                        null
                    }
                val safetyTopBarChanged = safetyEnabled && safetyTopBarKey != lastSafetyTopBarKey
                val safetyTopBarDirty = safetyEnabled && (safetyTopBarChanged || blinkDue)
                val needDraw =
                    changed ||
                        reset ||
                        restorePreview ||
                        lastSafety != safety ||
                        videoChanged ||
                        safetyTopBarDirty ||
                        epochChanged ||
                        samplePresenceChanged ||
                        (safetyEnabled && !lastSafetyOk)

                if (needDraw) {
                    didWorkThisTick = true
                    val begin = System.nanoTime()
                    // OEM_PIP 直通层仅在非 FULL_THEME 时启用
                    val direct =
                        if (currentMode == ClusterOutputMode.OEM_PIP) videoManager.directLayer()
                        else null
                    val forceFull =
                        reset ||
                            restorePreview ||
                            lastSafety != safety ||
                            direct != null ||
                            drawn.jpeg != null ||
                            pixels == null ||
                            (safetyEnabled && !lastSafetyOk)
                    if (scene != null) renderer.prepareLive(scene, state, damage, forceFull)
                    else damage.reset(forceFull)
                    val snapshot =
                        if (isolateExternalVideo) emptyList()
                        else if (videoRevision == revision) layers
                        else videoManager.snapshot()
                    damage.includeLayers(layers, snapshot)
                    // 仅当安全顶栏开启且自身变化/闪烁、或局部脏区与顶栏重叠时才标脏顶栏区域，保留上游局部重绘收益
                    val topBarOverlapped =
                        safetyEnabled &&
                            !damage.full &&
                            damage.intersects(0, 0, width, SAFETY_OVERLAY_DIRTY_HEIGHT)
                    val effectiveSafetyTopBarDirty =
                        safetyEnabled && (safetyTopBarDirty || topBarOverlapped || forceFull)
                    if (effectiveSafetyTopBarDirty && !damage.full) {
                        damage.add(0, 0, width, SAFETY_OVERLAY_DIRTY_HEIGHT)
                    }
                    if (damage.full || damage.count > 0 || layers != snapshot) {
                        if (damage.count == 0) damage.reset(true)
                        if (direct != null) {
                            if (!previewWanted) releasePixels() else pixels?.releaseEncoder()
                            drawn = direct
                            lastSafetyOk = true
                            lastSafetyReason = null
                            lastBlinkDeadlineMs = null
                        } else if (scene == null && !previewWanted && snapshot.isEmpty()) {
                            // No source in OEM PiP/HUD. Let the cluster display its own UI.
                            releasePixels()
                            drawn = ExternalVideoManager.DrawnLayers(0, null, null)
                            lastSafetyOk = true
                            lastSafetyReason = null
                            lastBlinkDeadlineMs = null
                        } else {
                            val buffer = ensurePixels()
                            if (lastMode != currentMode) buffer.releaseEncoder()
                            val scratch =
                                scene != null &&
                                    sending &&
                                    !previewWanted &&
                                    !damage.full &&
                                    buffer.encoder?.canUseScratch == true
                            // If an intermediate frame was never converted (e.g. waiting for
                            // START), neither cache is a valid source for another partial update.
                            if (!buffer.complete && !scratch) damage.reset(true)
                            val redrawSafetyTopBar =
                                shouldRedrawDeclarativeSafetyTopBar(
                                    showSafetyOverlay = safetyEnabled,
                                    damageFull = damage.full,
                                    safetyTopBarDirty = effectiveSafetyTopBarDirty,
                                    scratch = scratch,
                                )
                            if (redrawSafetyTopBar && !damage.full) {
                                damage.add(0, 0, width, SAFETY_OVERLAY_DIRTY_HEIGHT)
                            }
                            buffer.encoder?.invalidate(damage)
                            if (!damage.full) stats.partial++
                            synchronized(latestBitmapLock) {
                                if (scene == null) {
                                    clearVideoBackground(buffer.canvas)
                                    drawn = videoManager.compositeOnto(buffer.canvas, snapshot, damage)
                                    lastSafetyOk = true
                                    lastSafetyReason = null
                                    lastBlinkDeadlineMs = null
                                } else {
                                    // 传统/V2 声明式主题自身 topSafety 节点（车速/原生状态栏）保持在外部视频之上
                                    drawn =
                                        renderer.composeLive(
                                            buffer.canvas,
                                            scene,
                                            state,
                                            damage,
                                            safetyOverlay = true,
                                            scratchOnly = scratch,
                                        ) { target ->
                                            if (isolateExternalVideo) {
                                                ExternalVideoManager.DrawnLayers(0, null, null)
                                            } else {
                                                videoManager.compositeOnto(target, snapshot, damage)
                                            }
                                        }
                                    if (redrawSafetyTopBar) {
                                        val safetyResult =
                                            try {
                                                F510sSafetyOverlayRenderer.drawSafetyOverlay(
                                                    canvas = buffer.canvas,
                                                    state = state,
                                                    iconProvider = iconProviderRef,
                                                    elapsedMs = now,
                                                    showAllIconsPreview = showAllIconsPreview,
                                                )
                                            } catch (t: Throwable) {
                                                SafetyRenderResult(
                                                    ok = false,
                                                    activeCount = 0,
                                                    activeLabels = emptyList(),
                                                    errorReason = "SAFETY_RENDER_EXCEPTION:${t.message ?: t::class.java.simpleName}",
                                                )
                                            }
                                        lastSafetyOk = safetyResult.ok
                                        lastSafetyReason = safetyResult.errorReason
                                        lastBlinkDeadlineMs =
                                            F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(state, now)
                                    } else if (!safetyEnabled) {
                                        lastSafetyOk = true
                                        lastSafetyReason = null
                                        lastBlinkDeadlineMs = null
                                    }
                                }
                                buffer.complete = !scratch
                                latestBitmapReady = buffer.complete && lastSafetyOk
                            }
                        }
                        layers = snapshot
                        lastSafetyTopBarKey = safetyTopBarKey
                        lastFingerprint = null
                        stats.draw(System.nanoTime() - begin)
                        if (lastSafetyOk) {
                            delivery.changed()
                            pendingPreview = previewWanted
                        } else {
                            onSafetyOverlayFailure(lastSafetyReason ?: "SAFETY_RENDER_FAIL", now)
                        }
                        nextFrame = now + interval
                    }
                    videoRevision = revision
                    lastMode = currentMode
                    lastSafety = safety
                    lastTheme = active
                    generation = sample?.generation
                    lastSafetyEpoch = safetyEpoch
                    lastSamplePresent = samplePresent
                }
            }

            var next = scene?.nextBlink ?: Long.MAX_VALUE
            if (scene?.moving == true) next = minOf(next, now + interval)
            if (procedural && full != null && !renderer.isFullscreenPreviewTheme(full) && renderer.isSmoothingActive()) {
                next = minOf(next, now + interval)
            }
            lastBlinkDeadlineMs?.let { next = minOf(next, it) }
            if (l31DynamicActive) {
                val nextL31At =
                    if (lastL31DynamicTickMs == 0L) now + L31_DYNAMIC_TICK_INTERVAL_MS
                    else lastL31DynamicTickMs + L31_DYNAMIC_TICK_INTERVAL_MS
                next = minOf(next, nextL31At)
            }
            if (lastTriggeredNavDeadlineMs != navDeadlineMs) {
                computeNavDeadlineDelayMs(caps.usesNavProtocol, navDeadlineMs, now)?.let { delayMs ->
                    next = minOf(next, now + delayMs)
                }
            }
            if (navRoadActive && !inBackoff && nextNavRoadTickMs > 0L) {
                next = minOf(next, nextNavRoadTickMs)
            }

            // 防 TOCTOU：渲染期间若 10010 刚连接且本帧为模拟导航，严禁推流上车
            val simBlockedOn10010 =
                frameNavSnapshot.isSimulation &&
                    !allowSimulationNavOnCluster &&
                    adapter.currentLink().port10010Connected

            if (sending && sample != null && active === theme && currentMode == mode) {
                if (!lastSafetyOk) {
                    val retryAt = if (nextRetryAllowedMs > now) nextRetryAllowedMs else now + RETRY_BACKOFF_MS
                    next = minOf(next, retryAt)
                } else if (simBlockedOn10010) {
                    wake()
                    next = minOf(next, now + MIN_DYNAMIC_INTERVAL_MS)
                } else {
                    val window =
                        when (currentMode) {
                            ClusterOutputMode.FULL_THEME ->
                                full?.let { VideoWindow(currentMode, 0, 0, width, height) }
                            ClusterOutputMode.OEM_PIP -> drawn.top?.let(videoManager::pipWindow)
                            ClusterOutputMode.OEM_HUD ->
                                drawn.top?.let {
                                    VideoWindow(currentMode, 0, 0, width, height, hudThreshold)
                                }
                        }
                    if (window == null) {
                        adapter.stopSession()
                        delivery.invalidate()
                        lastAckSession = null
                        jpegBudgetController.resetFailureStreak()
                    } else {
                        didWorkThisTick = true
                        next =
                            minOf(
                                next,
                                output(
                                    window = window,
                                    sample = sample,
                                    active = active,
                                    frameNavSnapshot = frameNavSnapshot,
                                    caps = caps,
                                    frameStartNs = tickStartNs,
                                    now = now,
                                ),
                            )
                    }
                }
            }

            if (didWorkThisTick) {
                lastFrameDurationMs = (System.nanoTime() - tickStartNs) / 1_000_000L
            }

            if (
                pendingPreview &&
                    previewVisible &&
                    worker === thread &&
                    surface != null &&
                    lastSafetyOk &&
                    !simBlockedOn10010
            ) {
                if (now >= nextPreview) {
                    pendingPreview = !postPreview(surface)
                    nextPreview = now + 100L
                }
                if (pendingPreview) next = minOf(next, nextPreview)
            }
            return next
        }

        private fun onSafetyOverlayFailure(reason: String, now: Long) {
            adapter.triggerSafetyYield(reason)
            adapter.stopSession()
            delivery.invalidate()
            lastAckSession = null
            jpegBudgetController.resetFailureStreak()
            nextRetryAllowedMs = now + RETRY_BACKOFF_MS
        }

        private fun clearVideoBackground(canvas: Canvas) {
            if (damage.full) return canvas.drawColor(Color.BLACK)
            val rects = damage.coordinates
            for (i in 0 until damage.count * 4 step 4) {
                canvas.save()
                canvas.clipRect(rects[i], rects[i + 1], rects[i + 2], rects[i + 3])
                canvas.drawColor(Color.BLACK)
                canvas.restore()
            }
        }

        private fun postPreview(surface: Surface): Boolean {
            val buffer = ensurePixels()
            if (drawn.jpeg != null) {
                synchronized(latestBitmapLock) {
                    buffer.canvas.drawColor(Color.BLACK)
                    if (!videoManager.drawDirectPreview(buffer.canvas, drawn)) return false
                    buffer.complete = true
                    latestBitmapReady = lastSafetyOk
                }
            }
            if (!buffer.complete) return false
            synchronized(previewLock) {
                if (previewSurface !== surface || !surface.isValid) return false
                try {
                    val target = surface.lockCanvas(null)
                    try {
                        previewDst.set(0, 0, target.width, target.height)
                        synchronized(latestBitmapLock) {
                            if (buffer.bitmap.isRecycled) return false
                            target.drawBitmap(buffer.bitmap, null, previewDst, null)
                        }
                    } finally {
                        surface.unlockCanvasAndPost(target)
                    }
                } catch (_: Surface.OutOfResourcesException) {
                    return false
                } catch (_: RuntimeException) {
                    // A detached preview must not terminate cluster delivery.
                    return false
                }
            }
            stats.previews++
            return true
        }

        private fun sourceValid(window: VideoWindow, active: ThemePackage?) =
            worker === thread &&
                mode == window.mode &&
                theme === active &&
                (drawn.top == null || videoManager.stillActive(drawn))

        private fun output(
            window: VideoWindow,
            sample: VehicleSample,
            active: ThemePackage?,
            frameNavSnapshot: ClusterNavSnapshot,
            caps: ClusterThemeCapabilities,
            frameStartNs: Long,
            now: Long,
        ): Long {
            if (!sourceValid(window, active)) return now + 33L
            val session = adapter.prepareSession(window, sample)
            if (session == null) {
                delivery.invalidate()
                lastAckSession = null
                nextRetryAllowedMs = now + RETRY_BACKOFF_MS
                return now + 100L // ACK normally wakes us earlier
            }
            val requestedQuality = jpegQuality
            jpegBudgetController.syncBaseQuality(requestedQuality)
            val scheduleQuality = jpegBudgetController.currentEffectiveQuality()
            var deliveredQuality = scheduleQuality
            var action = delivery.action(session, scheduleQuality, now)

            if (action == FrameSchedule.Action.FRAME && drawn.jpeg == null) {
                val buffer = pixels ?: return now + 33L
                val encoder =
                    buffer.encoder ?: FrameEncoder(buffer.bitmap).also { buffer.encoder = it }
                val allowed = encoder.restartAvailable && adapter.mayEncodeRestart(sample)
                val probe = adapter.currentLink().restartSupport == RestartSupport.UNKNOWN
                val maxJpegBytesExclusive = resolveMaxJpegBytesExclusive(window.mode, caps)
                var convertFailed = false
                val encodeOutcome =
                    jpegBudgetController.encodeWithLength(
                        targetQuality = requestedQuality,
                        elapsedMsProvider = { (System.nanoTime() - frameStartNs) / 1_000_000L },
                        maxBytesExclusive = maxJpegBytesExclusive,
                        encodeOnce = { q ->
                            val encoded = encoder.encode(window, q, stats, allowed, probe)
                            if (encoded) {
                                convertFailed = false
                                encoder.length
                            } else {
                                convertFailed = true
                                -1
                            }
                        },
                    )
                if (!encodeOutcome.ok) {
                    if (convertFailed) {
                        // A conversion failure may leave only part of the RGBA surface valid.
                        lastMode = null
                    }
                    delivery.invalidate()
                    nextRetryAllowedMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    if (encodeOutcome.shouldTriggerSafetyYield) {
                        adapter.triggerSafetyYield(
                            encodeOutcome.yieldReason ?: JpegBudgetController.SAFETY_YIELD_REASON
                        )
                        adapter.stopSession()
                        lastAckSession = null
                        jpegBudgetController.resetFailureStreak()
                    }
                    return nextRetryAllowedMs
                }
                deliveredQuality = encodeOutcome.qualityUsed
                if (!sourceValid(window, active)) {
                    delivery.invalidate()
                    return SystemClock.elapsedRealtime() + 100L
                }
                if (encoder.duplicate && delivery.reuse(session, deliveredQuality)) {
                    stats.skipped++
                    action = delivery.action(session, deliveredQuality, SystemClock.elapsedRealtime())
                }
            }

            // 编码后二次防 TOCTOU + 发帧前复核安全纪元门禁
            val simBlockedBeforeSend =
                frameNavSnapshot.isSimulation &&
                    !allowSimulationNavOnCluster &&
                    adapter.currentLink().port10010Connected
            if (simBlockedBeforeSend) {
                delivery.invalidate()
                wake()
                return SystemClock.elapsedRealtime() + MIN_DYNAMIC_INTERVAL_MS
            }

            val ok =
                when (action) {
                    FrameSchedule.Action.WAIT -> return delivery.pingAt
                    FrameSchedule.Action.PING ->
                        if (adapter.isSafeToSend(sample.safetyEpoch)) {
                            adapter.keepAlive(session, sample).also { if (it) stats.pings++ }
                        } else {
                            false
                        }
                    FrameSchedule.Action.FRAME -> sendFrame(window, sample, active, session)
                }
            if (!ok) {
                delivery.invalidate()
                nextRetryAllowedMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                return nextRetryAllowedMs
            }
            nextRetryAllowedMs = 0L
            delivery.delivered(session, deliveredQuality, SystemClock.elapsedRealtime())
            return delivery.pingAt
        }

        private fun sendFrame(
            window: VideoWindow,
            sample: VehicleSample,
            active: ThemePackage?,
            session: Int,
        ): Boolean {
            if (!sourceValid(window, active)) return false
            if (!adapter.isSafeToSend(sample.safetyEpoch)) return false
            val start = System.nanoTime()
            val sendNowMs = SystemClock.elapsedRealtime()
            drawn.jpeg?.let { packet ->
                directSession = session
                directOwner = drawn.token
                val ok = adapter.sendVideoFrame(session, sample, packet, wantAck = true)
                if (ok) {
                    stats.sent(System.nanoTime() - start)
                    lastAckReqMs = sendNowMs
                    lastAckSession = session
                }
                return ok
            }
            val encoder = pixels?.encoder ?: return false
            val wantAck =
                (session != lastAckSession) || (sendNowMs - lastAckReqMs >= VIDEO_ACK_INTERVAL_MS)
            val ok =
                adapter.sendVideoFrame(
                    session = session,
                    sample = sample,
                    jpegBytes = encoder.bytes,
                    wantAck = wantAck,
                    length = encoder.length,
                    restart = encoder.restart,
                )
            if (ok) {
                stats.sent(System.nanoTime() - start)
                if (wantAck) {
                    lastAckReqMs = sendNowMs
                    lastAckSession = session
                }
            }
            return ok
        }
    }

    internal data class ScheduleDecision(
        val keepaliveDue: Boolean,
        val mustRender: Boolean,
        val idleSleepMs: Long,
    )

    companion object {
        const val DEFAULT_SHOW_SAFETY_OVERLAY = false
        private const val MAX_DYNAMIC_FPS = 20
        private const val MIN_DYNAMIC_INTERVAL_MS = 50L
        private const val SAFETY_OVERLAY_DIRTY_HEIGHT = F510sSafetyOverlayRenderer.BODY_TOP
        const val L31_DYNAMIC_TICK_INTERVAL_MS = 250L
        const val NAV_ROAD_TICK_INTERVAL_MS = 100L
        const val NAV_ROAD_DEGRADED_INTERVAL_MS = 125L
        const val NAV_STRICT_MAX_JPEG_BYTES_EXCLUSIVE = 384_000
        const val STATIC_KEEPALIVE_MS = 1000L
        const val RETRY_BACKOFF_MS = 250L
        private const val VIDEO_ACK_INTERVAL_MS = 1000L
        private const val IDLE_SLEEP_CAP_MS = 40L
        const val PREVIEW_MIN_INTERVAL_MS = 80L
        const val PREVIEW_FULL_MIN_INTERVAL_MS = 140L

        /** 构建声明式主题 45 灯安全顶栏输入指纹，屏蔽无关车速/电量/导航字段。 */
        internal fun buildSafetyTopBarKey(
            state: StandardVehicleState,
            showAllIcons: Boolean,
            iconProviderHash: Int = 0,
        ): SafetyTopBarKey =
            SafetyTopBarKey(
                showAllIconsPreview = showAllIcons,
                gear = state.gear,
                gearValid = state.gearValid,
                clockText = state.clockText,
                lampWord1 = state.lampWord1,
                lampWord2 = state.lampWord2,
                activeLamps = state.activeLamps,
                autoHighBeamMode = state.autoHighBeamMode,
                hdcState = state.hdcState,
                adasCollisionState = state.adasCollisionState,
                brakeRedActive = state.brakeRedActive,
                brakeYellowActive = state.brakeYellowActive,
                unknownLampState = state.unknownLampState,
                iconProviderHash = iconProviderHash,
            )

        /**
         * 声明式主题安全顶栏重绘判定：
         * - showSafetyOverlay == false 时恒不重绘；
         * - showSafetyOverlay == true 时，仅在全帧、顶栏输入/脏区变更或非 scratch 路径重绘，保留 scratch 增量收益。
         */
        internal fun shouldRedrawDeclarativeSafetyTopBar(
            showSafetyOverlay: Boolean,
            damageFull: Boolean,
            safetyTopBarDirty: Boolean,
            scratch: Boolean,
        ): Boolean = showSafetyOverlay && (damageFull || safetyTopBarDirty || !scratch)

        /** 预览帧最小节流间隔：半分辨率 80ms (~12.5fps)，全分辨率 140ms (~7fps)。 */
        internal fun previewMinIntervalMs(fullResolution: Boolean): Long =
            if (fullResolution) PREVIEW_FULL_MIN_INTERVAL_MS else PREVIEW_MIN_INTERVAL_MS

        /** 计算预览目标尺寸，半分辨率至少保持 1×1。 */
        internal fun resolvePreviewDimensions(
            sourceWidth: Int,
            sourceHeight: Int,
            fullResolution: Boolean,
        ): Pair<Int, Int> =
            if (fullResolution) {
                sourceWidth to sourceHeight
            } else {
                (sourceWidth / 2).coerceAtLeast(1) to (sourceHeight / 2).coerceAtLeast(1)
            }

        private fun hasDemoSource(snapshot: ClusterNavSnapshot): Boolean =
            snapshot.isDemo ||
                snapshot.guide?.source == NavChannelSource.DEMO ||
                snapshot.lanes?.source == NavChannelSource.DEMO ||
                snapshot.trafficLight?.source == NavChannelSource.DEMO ||
                snapshot.camera?.source == NavChannelSource.DEMO ||
                snapshot.safetyAlert?.source == NavChannelSource.DEMO ||
                snapshot.tmc?.source == NavChannelSource.DEMO ||
                snapshot.location?.source == NavChannelSource.DEMO ||
                snapshot.maneuverVector?.source == NavChannelSource.DEMO ||
                snapshot.routeOverview?.source == NavChannelSource.DEMO

        private fun computeSafetyAlertHash(alert: NavSafetyAlertData?, nowMs: Long): Int {
            if (alert == null || !alert.isValidAt(nowMs)) return 0
            var hash = 17
            hash = 31 * hash + 1
            hash = 31 * hash + alert.facilityType
            hash = 31 * hash + alert.distanceMeters
            hash = 31 * hash + alert.limitSpeed
            return hash
        }

        private fun computeTrafficLightItemsHash(light: NavTrafficLightData?, nowMs: Long): Int {
            if (light == null || light.isExpiredAt(nowMs)) return 0
            val items = light.items
            if (items.isEmpty()) return 0
            var hash = 0
            var activeCount = 0
            for (i in 0 until items.size) {
                val item = items[i]
                val rem = light.itemRemainingSec(item, nowMs)
                if (item.status == 3 || rem > 0) {
                    if (activeCount == 0) hash = 17
                    hash = 31 * hash + item.dir
                    hash = 31 * hash + item.status
                    hash = 31 * hash + rem
                    hash = 31 * hash + item.waitRound
                    activeCount++
                }
            }
            return if (activeCount == 0) 0 else 31 * hash + activeCount
        }

        /**
         * 过滤正式合成链导航快照：
         * - 非导航主题或空输入 -> EMPTY
         * - isDemo 或任一子域 source==DEMO -> 一律替换为 EMPTY（绝对禁止演示数据上车）
         * - isSimulation 且已连 10010 且未显式放行 -> EMPTY（仅离线本地预览透传）
         */
        internal fun filterFormalNavSnapshot(
            raw: ClusterNavSnapshot?,
            usesNavProtocol: Boolean,
            port10010Connected: Boolean,
            allowSimulationNavOnCluster: Boolean,
        ): ClusterNavSnapshot {
            if (!usesNavProtocol || raw == null) return ClusterNavSnapshot.EMPTY
            if (hasDemoSource(raw)) return ClusterNavSnapshot.EMPTY
            if (raw.isSimulation && port10010Connected && !allowSimulationNavOnCluster) {
                return ClusterNavSnapshot.EMPTY
            }
            return raw
        }

        /** 按主题能力构建可见指纹，严格隔离非导航/非飞屏主题字段并剔除诊断计数与收包时间戳。 */
        internal fun buildVisibleFingerprint(
            themeId: String,
            themeIdentityHash: Int,
            caps: ClusterThemeCapabilities,
            mode: ClusterOutputMode,
            showAllIconsPreview: Boolean,
            showSlotGuides: Boolean,
            hudThreshold: Int,
            jpegQuality: Int,
            state: StandardVehicleState,
            animDone: Boolean,
            allowDisp: Boolean,
            screenWidth: Int,
            screenHeight: Int,
            safetyEpoch: Long,
            layersSignature: String,
            mapGeneration: Int,
            mapFrameSeq: Int,
            mapStreamLive: Boolean,
            musicStateVersion: Long,
            l31Prefs: L31VisualPrefs,
            navSnapshot: ClusterNavSnapshot,
            nowMs: Long,
        ): VisibleFingerprint {
            val useNav = caps.usesNavProtocol
            return VisibleFingerprint(
                themeId = themeId,
                themeIdentityHash = themeIdentityHash,
                mode = mode,
                showAllIconsPreview = showAllIconsPreview,
                showSlotGuides = showSlotGuides,
                hudThreshold = hudThreshold,
                jpegQuality = jpegQuality,
                speedKmh = state.speedKmh,
                powerKw = state.powerKw,
                powerPct = state.powerPct,
                soc = state.soc,
                evRangeKm = state.evRangeKm,
                fuelRangeKm = state.fuelRangeKm,
                fuelBars = state.fuelBars,
                odoKm = state.odoKm,
                tripTenths = (state.tripKm * 10.0).roundToLong(),
                hevOdoKm = state.hevOdoKm,
                gear = state.gear,
                gearValid = state.gearValid,
                driveMode = state.driveMode,
                powertrain = state.powertrain,
                themeDark = state.themeDark,
                curPage = state.curPage,
                clockText = state.clockText,
                faultPopupId = state.faultPopupId,
                adasPopupId = state.adasPopupId,
                lampWord1 = state.lampWord1,
                lampWord2 = state.lampWord2,
                activeLamps = state.activeLamps,
                autoHighBeamMode = state.autoHighBeamMode,
                hdcState = state.hdcState,
                adasCollisionState = state.adasCollisionState,
                brakeRedActive = state.brakeRedActive,
                brakeYellowActive = state.brakeYellowActive,
                unknownLampState = state.unknownLampState,
                tireKpaHash = state.tireKpa.contentHashCode(),
                tireTempHash = state.tireTempC.contentHashCode(),
                tireAlertHash = state.tireAlert.contentHashCode(),
                animDone = animDone,
                allowDisp = allowDisp,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                safetyEpoch = safetyEpoch,
                layersSignature = layersSignature,
                mapGeneration = if (caps.requiresFlyScreen) mapGeneration else 0,
                mapFrameSeq = if (caps.requiresFlyScreen) mapFrameSeq else 0,
                mapStreamLive = if (caps.requiresFlyScreen) mapStreamLive else false,
                musicStateVersion = if (caps.supportsL31VisualPrefs) musicStateVersion else 0L,
                l31VisualPrefs = if (caps.supportsL31VisualPrefs) l31Prefs else L31VisualPrefs(),
                navVisibleVersion = if (useNav) navSnapshot.visibleVersion else 0L,
                navLightRemainingSec = if (useNav) navSnapshot.effectiveLightRemainingSec(nowMs) else 0,
                navSafetyAlertHash = if (useNav) computeSafetyAlertHash(navSnapshot.safetyAlert, nowMs) else 0,
                navTrafficLightItemsHash =
                    if (useNav) computeTrafficLightItemsHash(navSnapshot.trafficLight, nowMs) else 0,
            )
        }

        /** 计算导航视觉截止点唤醒延迟：仅导航主题且存在有限截止点时返回 max(50ms, deadline - nowMs)。 */
        internal fun computeNavDeadlineDelayMs(
            usesNavProtocol: Boolean,
            nextVisualDeadlineElapsedMs: Long,
            nowMs: Long,
        ): Long? {
            if (!usesNavProtocol || nextVisualDeadlineElapsedMs == Long.MAX_VALUE) return null
            return (nextVisualDeadlineElapsedMs - nowMs).coerceAtLeast(MIN_DYNAMIC_INTERVAL_MS)
        }

        /** 判定是否处于 10010 发送失败退避窗口内（纯本地离线预览不视作发送退避）。 */
        internal fun isInSendBackoff(
            canAttemptSend: Boolean,
            nowMs: Long,
            nextRetryAllowedMs: Long,
        ): Boolean = canAttemptSend && nowMs < nextRetryAllowedMs

        /** 判定是否允许导航道路节拍驱动合成唤醒。 */
        internal fun isNavRoadTickActive(
            mode: ClusterOutputMode,
            caps: ClusterThemeCapabilities,
            roadAnimationActive: Boolean,
            hasOutputConsumer: Boolean,
            inBackoff: Boolean,
        ): Boolean =
            mode == ClusterOutputMode.FULL_THEME &&
                caps.usesNavProtocol &&
                roadAnimationActive &&
                hasOutputConsumer &&
                !inBackoff

        /** 解析导航道路节拍间隔：常态 10fps(100ms)，降档 8fps(125ms)，若全局 FPS 更低则服从全局间隔。 */
        internal fun resolveNavRoadTickIntervalMs(
            targetFps: Int,
            degraded: Boolean,
        ): Long {
            val globalIntervalMs =
                (1000L / targetFps.coerceIn(5, MAX_DYNAMIC_FPS)).coerceAtLeast(MIN_DYNAMIC_INTERVAL_MS)
            val roadBaseIntervalMs = if (degraded) NAV_ROAD_DEGRADED_INTERVAL_MS else NAV_ROAD_TICK_INTERVAL_MS
            return maxOf(roadBaseIntervalMs, globalIntervalMs)
        }

        /** 按周期递推下一次道路节拍截止点；发生延误时直接跳过过期周期不补帧。 */
        internal fun advanceNavRoadTickDeadline(
            previousDeadlineMs: Long,
            nowMs: Long,
            intervalMs: Long,
        ): Long {
            val safeInterval = intervalMs.coerceAtLeast(1L)
            if (previousDeadlineMs <= 0L) return nowMs + safeInterval
            if (nowMs < previousDeadlineMs) return previousDeadlineMs
            val missedSteps = (nowMs - previousDeadlineMs) / safeInterval + 1L
            return previousDeadlineMs + missedSteps * safeInterval
        }

        /** 计算距下一次导航道路节拍的休眠延迟；非活跃或未初始化时返回 null。 */
        internal fun computeNavRoadDelayMs(
            navRoadActive: Boolean,
            nextNavRoadTickMs: Long,
            nowMs: Long,
        ): Long? {
            if (!navRoadActive || nextNavRoadTickMs <= 0L) return null
            return (nextNavRoadTickMs - nowMs).coerceAtLeast(1L)
        }

        /** 导航矢量主题推流施加 384,000 独占字节上限（最大 383,999B），其他主题维持既有协议上限。 */
        internal fun resolveMaxJpegBytesExclusive(
            mode: ClusterOutputMode,
            caps: ClusterThemeCapabilities,
        ): Int =
            if (mode == ClusterOutputMode.FULL_THEME && caps.usesNavProtocol) {
                NAV_STRICT_MAX_JPEG_BYTES_EXCLUSIVE
            } else {
                JpegBudgetController.DEFAULT_MAX_BYTES_EXCLUSIVE
            }

        /** OEM_PIP / OEM_HUD 依赖外部视频顶层建立输出窗口，与当前选中的主题无关。 */
        internal fun shouldIsolateExternalVideo(
            mode: ClusterOutputMode,
            caps: ClusterThemeCapabilities,
        ): Boolean = shouldIsolateExternalVideo(mode, caps.isolatesExternalVideoInFullTheme)

        internal fun shouldIsolateExternalVideo(
            mode: ClusterOutputMode,
            isMapPoweredTheme: Boolean,
        ): Boolean = mode == ClusterOutputMode.FULL_THEME && isMapPoweredTheme

        /**
         * 纯函数：评估按需渲染、保活与失败退避调度，确保退让/失败后不再受旧 lastSendMs 驱动空转，
         * 且退避期间严禁被道路节拍提前唤醒绕过。
         */
        internal fun evaluateRenderSchedule(
            nowMs: Long,
            hasPreviousFrame: Boolean,
            canAttemptSend: Boolean,
            samplePresenceChanged: Boolean,
            epochChanged: Boolean,
            blinkDue: Boolean,
            fingerprintChanged: Boolean,
            motionActive: Boolean,
            lastSendMs: Long,
            nextRetryAllowedMs: Long,
            staticKeepaliveMs: Long = STATIC_KEEPALIVE_MS,
            idleSleepCapMs: Long = IDLE_SLEEP_CAP_MS,
            l31TickDue: Boolean = false,
            navDeadlineDue: Boolean = false,
            navDeadlineDelayMs: Long? = null,
            navRoadTickDue: Boolean = false,
            navRoadDelayMs: Long? = null,
        ): ScheduleDecision {
            val retryAllowed = nowMs >= nextRetryAllowedMs
            val inBackoff = isInSendBackoff(canAttemptSend, nowMs, nextRetryAllowedMs)
            val keepaliveDue =
                canAttemptSend &&
                    ((lastSendMs > 0L && (nowMs - lastSendMs) >= staticKeepaliveMs) ||
                        (lastSendMs == 0L && retryAllowed))
            val effectiveNavRoadTickDue = navRoadTickDue && !inBackoff
            val mustRender =
                !hasPreviousFrame ||
                    samplePresenceChanged ||
                    epochChanged ||
                    blinkDue ||
                    fingerprintChanged ||
                    motionActive ||
                    l31TickDue ||
                    navDeadlineDue ||
                    effectiveNavRoadTickDue ||
                    keepaliveDue
            val untilWake =
                if (canAttemptSend) {
                    if (lastSendMs > 0L) (lastSendMs + staticKeepaliveMs - nowMs).coerceAtLeast(1L)
                    else (nextRetryAllowedMs - nowMs).coerceAtLeast(1L)
                } else {
                    idleSleepCapMs
                }
            val navWakeDelay = navDeadlineDelayMs ?: Long.MAX_VALUE
            val navRoadWakeDelay =
                if (inBackoff) {
                    Long.MAX_VALUE
                } else {
                    navRoadDelayMs?.coerceAtLeast(1L) ?: Long.MAX_VALUE
                }
            return ScheduleDecision(
                keepaliveDue = keepaliveDue,
                mustRender = mustRender,
                idleSleepMs = minOf(idleSleepCapMs, untilWake, navWakeDelay, navRoadWakeDelay),
            )
        }
    }
}
