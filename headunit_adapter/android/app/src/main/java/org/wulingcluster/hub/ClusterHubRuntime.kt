package org.wulingcluster.hub

import android.content.Context
import android.content.Intent
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.Executors
import org.wulingcluster.protocol.ClientWriter
import org.wulingcluster.protocol.TopicFilter
import org.wulingcluster.protocol.VehicleSnapshot
import android.view.Surface
import org.wulingcluster.hub.flyscreen.AmapFlyScreenManager
import org.wulingcluster.hub.flyscreen.FlyScreenStatus
import org.wulingcluster.hub.flyscreen.FlyState
import org.wulingcluster.hub.music.LauncherMusicBridgeClient
import org.wulingcluster.hub.nav.AmapNavBridgeClient
import org.wulingcluster.hub.nav.NavDemoFixtures
import org.wulingcluster.hub.nav.NavDemoPreset
import org.wulingcluster.hub.nav.toPreset
import org.wulingcluster.protocol.ClusterLinkSnapshot
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.ExternalVideoTcpServer
import org.wulingcluster.protocol.SafetyStatus
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.theme.forDisplay
import org.wulingcluster.theme.BuiltInPresets
import org.wulingcluster.protocol.TelemetryWsServer
import org.wulingcluster.protocol.VehicleAdapterListener
import org.wulingcluster.protocol.Xg10Protocol
import org.wulingcluster.renderer.ClusterCompositorEngine
import org.wulingcluster.renderer.ExternalVideoManager
import org.wulingcluster.renderer.RenderStats
import org.wulingcluster.sdk.ClusterHubConstants
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.ClusterTopics
import org.wulingcluster.sdk.FlyFrameProfile
import org.wulingcluster.sdk.IClusterDataCallback
import org.wulingcluster.sdk.L31ColorTone
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.L31MusicSnapshot
import org.wulingcluster.sdk.L31SubPanelMode
import org.wulingcluster.sdk.L31VisualPrefs
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.sdk.NavDemoScenario
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.sdk.resolveThemeCapabilities
import org.wulingcluster.theme.ClusterIconProvider
import org.wulingcluster.theme.ThemePackage
import org.wulingcluster.theme.ThemeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** 基于 APK assets 目录的原厂 PNG 图标加载器（带内存缓存与失败记忆，避免每帧重复 IO）。 */
class AssetClusterIconProvider(
    private val assets: AssetManager,
    private val dir: String = "f510s_icons",
) : ClusterIconProvider {
    private val cache = ConcurrentHashMap<String, Bitmap>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    override fun loadIcon(fileName: String): Bitmap? {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        cache[fileName]?.let { cached ->
            if (!cached.isRecycled) return cached
            cache.remove(fileName, cached)
        }
        if (fileName in missing) return null
        val decoded = runCatching {
            assets.open("$dir/$fileName").use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }.getOrNull()
        if (decoded == null) {
            missing.add(fileName)
            return null
        }
        val prev = cache.putIfAbsent(fileName, decoded)
        if (prev != null && !prev.isRecycled) {
            decoded.recycle()
            return prev
        }
        return decoded
    }
}

data class LogEntry(val time: String, val level: String, val message: String)

private class DataSubscriberInfo(
    val clientPackage: String,
    val topicMask: Int,
    val maxHz: Int,
    val callback: IClusterDataCallback,
    executor: java.util.concurrent.Executor,
    remove: (DataSubscriberInfo) -> Unit,
) {
    val filter = TopicFilter(topicMask, maxHz)
    val writer = ClientWriter(executor) { remove(this) }
    val death = IBinder.DeathRecipient { remove(this) }
}

/**
 * 车机聚合基座全局运行时单实例：
 * 统一管理 F510sAdapter(10010/10011)、主题仓库、30fps 合成引擎、AIDL 开放数据/视频总线及本地 WS/TCP 服务。
 */
object ClusterHubRuntime {

    private lateinit var appContext: Context
    lateinit var themeRepo: ThemeRepository
        private set
    lateinit var platform: PlatformAdapter
        private set
    lateinit var adapter: VehicleAdapter
        private set
    lateinit var videoManager: ExternalVideoManager
        private set
    lateinit var compositor: ClusterCompositorEngine
        private set
    lateinit var flyScreenManager: AmapFlyScreenManager
        private set
    lateinit var musicClient: LauncherMusicBridgeClient
        private set
    lateinit var navBridgeClient: AmapNavBridgeClient
        private set
    private lateinit var telemetryWs: TelemetryWsServer
    private lateinit var videoTcp: ExternalVideoTcpServer

    private const val L31_PREFS_FILE = "cluster_l31_prefs"
    private const val KEY_L31_COLOR_TONE = "color_tone"
    private const val KEY_L31_FOLLOW_DAY_NIGHT = "follow_vehicle_day_night"
    private const val KEY_L31_MANUAL_DAY = "manual_day_mode"
    private const val KEY_L31_SUB_PANEL = "sub_panel_mode"
    private const val KEY_FULLSCREEN_TOP_SCRIM_PCT = "fullscreen_top_scrim_pct"
    private const val KEY_FULLSCREEN_SIDE_SCRIM_PCT = "fullscreen_side_scrim_pct"
    private const val KEY_FLY_SCREEN_ENABLED = "fly_screen_enabled"

    @Volatile private var initialized = false
    @Volatile private var started = false
    @Volatile private var userFlyEnabled = false
    @Volatile private var lastFlyAllowedLogged: Boolean? = null
    @Volatile private var navPreviewActive = false
    @Volatile private var navBridgeStarted = false
    @Volatile private var lastThemeDark: Boolean? = null
    @Volatile private var lastLampWords: Pair<Long, Long> = 0L to 0L

    private const val DEMO_FRAME_INTERVAL_MS = 125L

    private val demoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val demoSessionSeq = AtomicLong(0L)
    @Volatile private var demoJob: Job? = null
    @Volatile private var demoOriginMs: Long = 0L
    @Volatile private var demoBaseSnapshot: ClusterNavSnapshot? = null
    @Volatile private var demoBaseVehicle: StandardVehicleState? = null
    @Volatile private var demoLoopExplicitActive = false

    private val clientPool = Executors.newCachedThreadPool()
    private val subscribers = CopyOnWriteArrayList<DataSubscriberInfo>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _link = MutableStateFlow(ClusterLinkSnapshot())
    val link: StateFlow<ClusterLinkSnapshot> = _link.asStateFlow()

    private val _vehicle = MutableStateFlow(StandardVehicleState())
    val vehicle: StateFlow<StandardVehicleState> = _vehicle.asStateFlow()

    private val _themes = MutableStateFlow<List<ThemePackage>>(emptyList())
    val themes: StateFlow<List<ThemePackage>> = _themes.asStateFlow()

    private val _previousThemeId = MutableStateFlow<String?>(null)
    val previousThemeId = _previousThemeId.asStateFlow()

    private val _activeTheme = MutableStateFlow<ThemePackage?>(null)
    val activeTheme: StateFlow<ThemePackage?> = _activeTheme.asStateFlow()

    private val _outputMode = MutableStateFlow(ClusterOutputMode.FULL_THEME)
    val outputMode: StateFlow<ClusterOutputMode> = _outputMode.asStateFlow()

    // Short, in-memory history. No vehicle payloads, locations or bitmaps.
    private val _renderStats = MutableStateFlow<List<RenderStats>>(emptyList())
    val renderStats = _renderStats.asStateFlow()

    private val _videoLayers = MutableStateFlow<List<LayerSpec>>(emptyList())
    val videoLayers: StateFlow<List<LayerSpec>> = _videoLayers.asStateFlow()

    private val _subscriberNames = MutableStateFlow<List<String>>(emptyList())
    val subscriberNames: StateFlow<List<String>> = _subscriberNames.asStateFlow()

    private val _wsClientCount = MutableStateFlow(0)
    val wsClientCount: StateFlow<Int> = _wsClientCount.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _persistEnabled = MutableStateFlow(true)
    val persistEnabled: StateFlow<Boolean> = _persistEnabled.asStateFlow()

    private val _restoreSplash = MutableStateFlow(true)
    val restoreSplash: StateFlow<Boolean> = _restoreSplash.asStateFlow()

    private val _safetyOverlay = MutableStateFlow(false)
    val safetyOverlay: StateFlow<Boolean> = _safetyOverlay.asStateFlow()

    private val _showAllIconsPreview = MutableStateFlow(false)
    val showAllIconsPreview: StateFlow<Boolean> = _showAllIconsPreview.asStateFlow()

    private val _whitelistEnabled = MutableStateFlow(true)
    val whitelistEnabled: StateFlow<Boolean> = _whitelistEnabled.asStateFlow()

    private val _debugOpenServersEnabled = MutableStateFlow(false)
    val debugOpenServersEnabled: StateFlow<Boolean> = _debugOpenServersEnabled.asStateFlow()

    private val _l31VisualPrefs = MutableStateFlow(L31VisualPrefs())
    val l31VisualPrefs: StateFlow<L31VisualPrefs> = _l31VisualPrefs.asStateFlow()

    private val _flyScreenEnabled = MutableStateFlow(false)
    val flyScreenEnabled: StateFlow<Boolean> = _flyScreenEnabled.asStateFlow()

    private val _flyScreenEffectiveAllowed = MutableStateFlow(false)
    val flyScreenEffectiveAllowed: StateFlow<Boolean> = _flyScreenEffectiveAllowed.asStateFlow()

    private val _navSnapshot = MutableStateFlow(ClusterNavSnapshot.EMPTY)
    val navSnapshot: StateFlow<ClusterNavSnapshot> = _navSnapshot.asStateFlow()

    private val _navDemoScenario = MutableStateFlow(NavDemoScenario.OFF)
    val navDemoScenario: StateFlow<NavDemoScenario> = _navDemoScenario.asStateFlow()

    private val _navDemoPreset = MutableStateFlow(NavDemoPreset.OFF)
    val navDemoPreset: StateFlow<NavDemoPreset> = _navDemoPreset.asStateFlow()

    private val _fullWidthNavPreview = MutableStateFlow(false)
    val fullWidthNavPreview: StateFlow<Boolean> = _fullWidthNavPreview.asStateFlow()

    private val _isolatedDemoBitmap = MutableStateFlow<Bitmap?>(null)
    val isolatedDemoBitmap: StateFlow<Bitmap?> = _isolatedDemoBitmap.asStateFlow()

    val flyScreenState: StateFlow<FlyState>
        get() = flyScreenManager.state

    val flyScreenStatus: StateFlow<String>
        get() = flyScreenManager.statusSummary

    val flyScreenDetail: StateFlow<FlyScreenStatus>
        get() = flyScreenManager.status

    val musicSnapshot: StateFlow<L31MusicSnapshot>
        get() = musicClient.snapshotFlow

    private val _allowedPackages = MutableStateFlow(
        setOf(
            "org.wulingcluster.demo",
            "org.wulingcluster.demo.staticcard",
            "org.wulingcluster.hub",
        ),
    )
    val allowedPackages: StateFlow<Set<String>> = _allowedPackages.asStateFlow()

    @Synchronized
    fun init(context: Context, device: PlatformAdapter = AndroidHeadUnit(context.applicationContext)) {
        if (initialized) return
        appContext = context.applicationContext
        themeRepo = ThemeRepository(appContext, device.profile)
        platform = device
        val profile = platform.profile

        videoManager = ExternalVideoManager(profile.width, profile.height,
            onLayersChanged = { list -> _videoLayers.value = list },
            onLog = { lvl, msg -> addLog(lvl, msg) },
        )

        adapter = platform.connect(
            object : VehicleAdapterListener {
                override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {
                    val old = _link.value
                    _link.value = snapshot
                    compositor.wake()
                    if (old.port10010Connected != snapshot.port10010Connected ||
                        old.vehicleFresh != snapshot.vehicleFresh || old.deviceInfo.modelId != snapshot.deviceInfo.modelId)
                        notifySubscribersConn(snapshot)
                }

                override fun onVehicleState(state: StandardVehicleState) {
                    compositor.onVehicleSample()
                    _vehicle.value = state
                    dispatchVehicleStateToOpenBus(state)
                }

                override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {
                    addLog("info", "方向盘分页键: $prevPage -> $newPage (${if (direction > 0) "下翻" else "上翻"})")
                    dispatchPageKeyToOpenBus(prevPage, newPage, direction)
                }

                override fun onProtocolLog(level: String, message: String) {
                    addLog(level, message)
                }
            },
        )

        val savedL31Prefs = loadL31Prefs(appContext)
        _l31VisualPrefs.value = savedL31Prefs.first
        userFlyEnabled = savedL31Prefs.second
        _flyScreenEnabled.value = userFlyEnabled

        flyScreenManager = AmapFlyScreenManager(appContext) { msg ->
            addLog("info", "[飞屏] $msg")
        }

        musicClient = LauncherMusicBridgeClient(appContext) { lvl, msg ->
            addLog(lvl, msg)
        }

        navBridgeClient = AmapNavBridgeClient(
            context = appContext,
            onSnapshotChanged = { snapshot ->
                _navSnapshot.value = snapshot
                if (initialized) {
                    compositor.notifyNavStateChanged()
                }
            },
            onLog = { level, msg ->
                addLog(level, msg)
            },
        )

        compositor = ClusterCompositorEngine(profile.width, profile.height,
            adapter = adapter,
            videoManager = videoManager,
            onStats = { stats ->
                _renderStats.value = _renderStats.value.takeLast(59) + stats
                _wsClientCount.value = if (_debugOpenServersEnabled.value) telemetryWs.clientCount() else 0
            },
        ).apply {
            setIconProvider(AssetClusterIconProvider(appContext.assets, "f510s_icons"))
            showSafetyOverlay = _safetyOverlay.value
            showAllIconsPreview = _showAllIconsPreview.value
            setInternalMapFrameSource(flyScreenManager)
            setL31MusicDataSource(musicClient)
            setNavDataSource(navBridgeClient)
            setL31VisualPrefs(_l31VisualPrefs.value)
            setPreviewVisible(false)
        }

        telemetryWs = TelemetryWsServer(
            port = 10021,
            bindHost = "127.0.0.1",
            snapshotProvider = { _vehicle.value },
            onLog = { lvl, msg -> addLog(lvl, msg) },
        )

        videoTcp = ExternalVideoTcpServer(
            port = 10020,
            bindHost = "127.0.0.1",
            onFrame = { source, spec, jpeg -> videoManager.ingestTcpJpegFrame(source, spec, jpeg, _activeTheme.value) },
            onLayerClosed = videoManager::closeTcpLayer,
            onLog = { lvl, msg -> addLog(lvl, msg) },
        )

        // 自动扫描外部侧载目录（便于通过 adb push 直接加载原车 1:1 复刻 .wctheme.zip）
        autoImportSideLoadedThemes()
        refreshThemes()
        val active = runCatching {
            val preferredId = themeRepo.getActiveThemeId()
            val pkg = runCatching { themeRepo.getTheme(preferredId) }
                .getOrElse { BuiltInPresets.f510sOemClean() }
                .forDisplay(profile)
            themeRepo.check(pkg)
            pkg
        }.getOrElse {
            addLog("warn", "主题校验失败，使用内置主题：${it.message}")
            BuiltInPresets.f510sOemClean()
        }
        _activeTheme.value = active
        compositor.setTheme(active)
        initialized = true
        reconcileFlyScreen("init")
        reconcileNavBridge("init")
        val initCaps = resolveThemeCapabilities(active.manifest.id)
        val initFlyProfile = desiredFlyProfileFor(active)
        addLog(
            "ok",
            "Wuling Cluster Hub 初始化完成，当前主题: ${active.manifest.name} " +
                "(flyProfile=${initFlyProfile.wireToken}, flyAllowed=${_flyScreenEffectiveAllowed.value}, " +
                "usesNav=${initCaps.usesNavProtocol})",
        )
    }

    @Synchronized
    fun startServices() {
        if (!initialized || started) return
        started = true
        adapter.setPersistEnabled(_persistEnabled.value, _restoreSplash.value)
        adapter.start()
        musicClient.start()
        reconcileFlyScreen("start_services")
        reconcileNavBridge("start_services")
        if (_debugOpenServersEnabled.value) {
            telemetryWs.start()
            videoTcp.start()
        }
        compositor.start()
    }

    @Synchronized
    fun stopServices() {
        if (!started) return
        started = false
        setNavDemoScenario(NavDemoScenario.OFF)
        setFullWidthNavPreview(false)
        compositor.setPreviewVisible(false)
        compositor.stop()
        musicClient.stop()
        reconcileFlyScreen("stop_services")
        reconcileNavBridge("stop_services")
        videoTcp.stop()
        telemetryWs.stop()
        adapter.stop()
    }

    fun autoImportSideLoadedThemes() {
        val dirs = listOfNotNull(
            appContext.getExternalFilesDir("import_themes"),
            File(android.os.Environment.getExternalStorageDirectory(), "WulingCluster/themes"),
        )
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }?.forEach { zip ->
                val marker = File(appContext.filesDir, "imported_${zip.name}_${zip.lastModified()}.flag")
                if (!marker.exists()) {
                    runCatching {
                        FileInputStream(zip).use { fis ->
                            val imported = themeRepo.importThemeZip(fis)
                            marker.writeText(imported.manifest.id)
                            addLog("ok", "已自动导入本地主题包: ${imported.manifest.name} (${zip.name})")
                        }
                    }.onFailure { e ->
                        addLog("warn", "导入主题包失败 ${zip.name}: ${e.message}")
                    }
                }
            }
        }
    }

    fun refreshThemes() {
        val list = themeRepo.listThemes()
        _themes.value = list
        _previousThemeId.value = themeRepo.previous()
    }

    @Synchronized fun selectThemeById(themeId: String) {
        selectTheme(themeId, rollback = false)
    }

    @Synchronized fun selectTheme(themeId: String, rollback: Boolean = false) {
        if (rollback) check(themeRepo.previous() == themeId) { "回退目标已变化，请重新选择" }
        val profile = platform.profile
        val link = adapter.currentLink()
        if (link.port10010Connected && link.animDone) {
            require(link.deviceInfo.screenWidth == profile.width && link.deviceInfo.screenHeight == profile.height) {
                "仪表尺寸与当前驱动不匹配"
            }
        }
        val pkg = themeRepo.getTheme(themeId).forDisplay(profile)
        themeRepo.check(pkg)
        themeRepo.activate(themeId)
        videoManager.updateSlots(pkg)
        _activeTheme.value = pkg
        compositor.setTheme(pkg)
        val caps = resolveThemeCapabilities(pkg.manifest.id)
        if (!caps.usesNavProtocol && _navDemoPreset.value != NavDemoPreset.OFF) {
            setNavDemoPreset(NavDemoPreset.OFF)
        }
        reconcileFlyScreen("select_theme")
        reconcileNavBridge("select_theme")
        refreshThemes()
        val targetFlyProfile = desiredFlyProfileFor(pkg)
        addLog(
            "ok",
            "已应用主题：${pkg.manifest.name} " +
                "(flyProfile=${targetFlyProfile.wireToken}, flyAllowed=${_flyScreenEffectiveAllowed.value}, " +
                "usesNav=${caps.usesNavProtocol})",
        )
    }

    fun importThemeFromStream(input: InputStream): ThemePackage {
        val pkg = themeRepo.importThemeZip(input)
        refreshThemes()
        addLog("ok", "已导入主题：${pkg.manifest.name}")
        return pkg
    }

    fun exportThemeToExternal(themeId: String): File {
        val exportDir = appContext.getExternalFilesDir("exports") ?: File(appContext.filesDir, "exports")
        val outFile = File(exportDir, "${themeId}.wctheme.zip")
        themeRepo.exportThemeZip(themeId, outFile)
        addLog("ok", "主题已导出: ${outFile.absolutePath}")
        return outFile
    }

    fun setOutputMode(mode: ClusterOutputMode) {
        _outputMode.value = mode
        compositor.setOutputMode(mode)
        addLog("info", "切换输出模式: ${mode.label}")
    }

    @JvmOverloads
    fun toggleGate(enable: Boolean, playSplash: Boolean = enable && _restoreSplash.value) {
        if (!initialized) return
        adapter.requestGate(enable = enable, playSplash = playSplash)
    }

    fun setPersistence(enabled: Boolean, splash: Boolean) {
        _persistEnabled.value = enabled
        _restoreSplash.value = splash
        adapter.setPersistEnabled(enabled, splash)
    }

    fun currentSafetyStatus(): SafetyStatus =
        if (initialized) adapter.currentSafetyStatus() else SafetyStatus()

    fun setSafetyOverlay(enabled: Boolean) {
        _safetyOverlay.value = enabled
        if (initialized) {
            compositor.showSafetyOverlay = enabled
        }
        addLog("info", "传统/V2 主题 45 灯安全顶栏叠加: ${if (enabled) "开启" else "关闭"}")
    }

    fun setShowAllIconsPreview(enabled: Boolean) {
        _showAllIconsPreview.value = enabled
        val nextPrefs = _l31VisualPrefs.value.copy(inspectAll45Lamps = enabled)
        _l31VisualPrefs.value = nextPrefs
        if (initialized) {
            compositor.showAllIconsPreview = enabled
            compositor.setL31VisualPrefs(nextPrefs)
        }
        addLog("info", "全图标暗底预览: ${if (enabled) "开启" else "关闭"}")
    }

    @Synchronized
    fun setPreviewListenerActive(active: Boolean) {
        navPreviewActive = active
        if (!active) {
            setFullWidthNavPreview(false)
        } else if (initialized) {
            val activePreset = _navDemoPreset.value
            if (activePreset != NavDemoPreset.OFF && demoJob?.isActive != true) {
                val sessionId = demoSessionSeq.incrementAndGet()
                val originMs = demoOriginMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
                val baseSnapshot = demoBaseSnapshot ?: NavDemoFixtures.buildSnapshot(activePreset, originMs)
                val baseVehicle = demoBaseVehicle ?: NavDemoFixtures.buildDemoVehicleState(activePreset, _vehicle.value)
                demoOriginMs = originMs
                demoBaseSnapshot = baseSnapshot
                demoBaseVehicle = baseVehicle
                launchDemoPreviewLoopLocked(sessionId, activePreset, originMs, baseSnapshot, baseVehicle)
            }
        }
        if (initialized) {
            compositor.setPreviewVisible(active)
            reconcileNavBridge(if (active) "preview_enter" else "preview_exit")
        }
    }

    @Synchronized
    fun setDebugOpenServersEnabled(enabled: Boolean) {
        if (_debugOpenServersEnabled.value == enabled) return
        _debugOpenServersEnabled.value = enabled
        if (!initialized) return
        if (enabled && started) {
            telemetryWs.start()
            videoTcp.start()
            addLog("warn", "已手动开启本机调试端口 (127.0.0.1:10020 / 10021)")
        } else if (!enabled) {
            videoTcp.stop()
            telemetryWs.stop()
            _wsClientCount.value = 0
            addLog("info", "已关闭本机调试端口 (10020 / 10021)")
        }
    }

    fun setL31ColorTone(tone: L31ColorTone) {
        updateL31VisualPrefs(persist = true) { it.copy(colorTone = tone) }
        addLog("info", "L3.1 色调切换为: ${if (tone == L31ColorTone.GOLD) "流光金" else "极光蓝"}")
    }

    fun setL31DayNightMode(
        followVehicle: Boolean,
        manualDay: Boolean = _l31VisualPrefs.value.manualDayMode,
    ) {
        updateL31VisualPrefs(persist = true) {
            it.copy(followVehicleDayNight = followVehicle, manualDayMode = manualDay)
        }
        val modeLabel = when {
            followVehicle -> "跟随原车"
            manualDay -> "强制日间"
            else -> "强制夜间"
        }
        addLog("info", "L3.1 昼夜模式切换为: $modeLabel")
    }

    fun setL31SubPanelMode(mode: L31SubPanelMode) {
        updateL31VisualPrefs(persist = true) { it.copy(subPanelMode = mode) }
        val label = when (mode) {
            L31SubPanelMode.AUTO -> "自动"
            L31SubPanelMode.MUSIC -> "音乐"
            L31SubPanelMode.TRIP -> "行程"
            L31SubPanelMode.TPMS -> "胎压"
        }
        addLog("info", "L3.1 副舱模式切换为: $label")
    }

    fun setFullscreenTopScrimAlphaPercent(pct: Int) {
        updateL31VisualPrefs(persist = true) {
            it.copy(fullscreenTopScrimAlphaPercent = pct.coerceIn(0, 100))
        }
    }

    fun setFullscreenSideScrimAlphaPercent(pct: Int) {
        updateL31VisualPrefs(persist = true) {
            it.copy(fullscreenSideScrimAlphaPercent = pct.coerceIn(0, 100))
        }
    }

    fun resetFullscreenScrimAlpha() {
        updateL31VisualPrefs(persist = true) {
            it.copy(
                fullscreenTopScrimAlphaPercent = L31Constants.DEFAULT_FULLSCREEN_TOP_SCRIM_PERCENT,
                fullscreenSideScrimAlphaPercent = L31Constants.DEFAULT_FULLSCREEN_SIDE_SCRIM_PERCENT,
            )
        }
    }

    fun isFullscreenAmapTheme(theme: ThemePackage): Boolean =
        theme.manifest.id == L31Constants.FULLSCREEN_NAV_THEME_ID

    fun isMapPoweredTheme(theme: ThemePackage): Boolean =
        theme.manifest.id == L31Constants.THEME_ID || isFullscreenAmapTheme(theme)

    fun isNavVectorTheme(theme: ThemePackage): Boolean =
        resolveThemeCapabilities(theme.manifest.id).usesNavProtocol

    fun supportsL31VisualPrefs(theme: ThemePackage): Boolean =
        resolveThemeCapabilities(theme.manifest.id).supportsL31VisualPrefs

    private fun desiredFlyProfileFor(theme: ThemePackage): FlyFrameProfile =
        if (isFullscreenAmapTheme(theme)) {
            FlyFrameProfile.FULL_1280X480
        } else {
            FlyFrameProfile.EMBED_496X288
        }

    /** 统一飞屏运行许可仲裁：服务运行、用户偏好与当前主题能力矩阵三者同时满足才允许飞屏。 */
    private fun computeFlyScreenEffectiveAllowed(): Boolean {
        val activeTheme = _activeTheme.value ?: return false
        return started && userFlyEnabled && resolveThemeCapabilities(activeTheme.manifest.id).requiresFlyScreen
    }

    /** 收口飞屏启停与档位同步；停用一律走 flyScreenManager.stop() 以保留 MockOffsetOwnershipStore 恢复责任。 */
    private fun reconcileFlyScreen(reason: String, forceReconnect: Boolean = false) {
        if (!initialized) return
        _activeTheme.value?.let { flyScreenManager.setRequestedProfile(desiredFlyProfileFor(it)) }
        val allowed = computeFlyScreenEffectiveAllowed()
        _flyScreenEffectiveAllowed.value = allowed
        if (lastFlyAllowedLogged != allowed) {
            lastFlyAllowedLogged = allowed
            addLog(
                "info",
                "飞屏运行仲裁: allowed=$allowed (reason=$reason, started=$started, " +
                    "userEnabled=$userFlyEnabled, theme=${_activeTheme.value?.manifest?.id ?: "-"})",
            )
        }
        if (allowed) {
            if (forceReconnect) {
                flyScreenManager.reconnectNow()
            } else {
                flyScreenManager.start()
            }
        } else {
            flyScreenManager.stop()
        }
    }

    /** 仅当服务运行或预览页激活且当前主题依赖导航协议时保持真实导航桥接运行。 */
    private fun computeNavBridgeDesired(): Boolean {
        val activeTheme = _activeTheme.value ?: return false
        return (started || navPreviewActive) && resolveThemeCapabilities(activeTheme.manifest.id).usesNavProtocol
    }

    private fun reconcileNavBridge(reason: String) {
        if (!initialized) return
        val desired = computeNavBridgeDesired()
        if (desired && !navBridgeStarted) {
            navBridgeStarted = true
            navBridgeClient.start()
            addLog("info", "高德导航协议桥已启动 ($reason)")
        } else if (!desired && navBridgeStarted) {
            navBridgeStarted = false
            navBridgeClient.stop()
            _navSnapshot.value = navBridgeClient.snapshot()
            compositor.notifyNavStateChanged()
            addLog("info", "高德导航协议桥已停止 ($reason)")
        }
    }

    @Synchronized
    fun setFlyScreenEnabled(enabled: Boolean) {
        userFlyEnabled = enabled
        _flyScreenEnabled.value = enabled
        if (initialized) {
            appContext.getSharedPreferences(L31_PREFS_FILE, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FLY_SCREEN_ENABLED, enabled)
                .apply()
            reconcileFlyScreen("user_toggle")
        }
        val effective = _flyScreenEffectiveAllowed.value
        val activeRequiresFly = _activeTheme.value?.let {
            resolveThemeCapabilities(it.manifest.id).requiresFlyScreen
        } == true
        val hint = if (enabled && !activeRequiresFly) "（当前主题已禁用飞屏，切回飞屏主题后生效）" else ""
        addLog("info", "高德飞屏偏好: ${if (enabled) "启用" else "停用"} effective=$effective$hint")
    }

    @Synchronized
    fun reconnectFlyScreenNow() {
        val activeRequiresFly = _activeTheme.value?.let {
            resolveThemeCapabilities(it.manifest.id).requiresFlyScreen
        } == true
        if (!activeRequiresFly) {
            reconcileFlyScreen("reconnect_blocked")
            addLog("info", "当前主题已禁用高德飞屏，忽略手动重连请求")
            return
        }
        userFlyEnabled = true
        _flyScreenEnabled.value = true
        if (!initialized) return
        appContext.getSharedPreferences(L31_PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLY_SCREEN_ENABLED, true)
            .apply()
        reconcileFlyScreen("manual_reconnect", forceReconnect = true)
        addLog("info", "已请求立即重连高德飞屏 (effective=${_flyScreenEffectiveAllowed.value})")
    }

    @Synchronized
    fun setFullWidthNavPreview(enabled: Boolean) {
        _fullWidthNavPreview.value = enabled
        if (initialized) {
            compositor.wake()
        }
        if (!enabled) {
            setNavDemoScenario(NavDemoScenario.OFF)
        }
    }

    /**
     * 切换物理隔离的本地演示场景（兼容既有 SDK 4 态入口）：透传至 [setNavDemoPreset]。
     */
    @JvmOverloads
    @Synchronized
    fun setNavDemoScenario(
        scenario: NavDemoScenario,
        explicitActive: Boolean = false,
    ) {
        setNavDemoPreset(scenario.toPreset(), explicitActive = explicitActive)
    }

    /**
     * 切换物理隔离的本地演示预设：仅渲染独立 preview 位图（8fps 动态推进），
     * 绝不替换真实 navBridgeClient 或 10010 正式推流源。
     */
    @JvmOverloads
    @Synchronized
    fun setNavDemoPreset(
        preset: NavDemoPreset,
        explicitActive: Boolean = false,
    ) {
        val previousPreset = _navDemoPreset.value
        demoJob?.cancel()
        demoJob = null
        val sessionId = demoSessionSeq.incrementAndGet()
        _navDemoPreset.value = preset
        _navDemoScenario.value = preset.toSdkScenario()
        if (preset == NavDemoPreset.OFF || preset != previousPreset) {
            _isolatedDemoBitmap.value = null
        }
        if (preset == NavDemoPreset.OFF) {
            demoLoopExplicitActive = false
            demoOriginMs = 0L
            demoBaseSnapshot = null
            demoBaseVehicle = null
            return
        }
        demoLoopExplicitActive = explicitActive
        if (!initialized) {
            demoOriginMs = 0L
            demoBaseSnapshot = null
            demoBaseVehicle = null
            return
        }
        val originMs = SystemClock.elapsedRealtime()
        val baseSnapshot = NavDemoFixtures.buildSnapshot(preset, originMs)
        val baseVehicle = NavDemoFixtures.buildDemoVehicleState(preset, _vehicle.value)
        demoOriginMs = originMs
        demoBaseSnapshot = baseSnapshot
        demoBaseVehicle = baseVehicle
        if (navPreviewActive || demoLoopExplicitActive) {
            launchDemoPreviewLoopLocked(sessionId, preset, originMs, baseSnapshot, baseVehicle)
        }
    }

    private fun launchDemoPreviewLoopLocked(
        sessionId: Long,
        preset: NavDemoPreset,
        originMs: Long,
        baseSnapshot: ClusterNavSnapshot,
        baseVehicle: StandardVehicleState,
    ) {
        demoJob?.cancel()
        demoJob = demoScope.launch {
            var isFirstFrame = true
            var lastFrameTimeMs = originMs
            while (isActive && demoSessionSeq.get() == sessionId && _navDemoPreset.value == preset) {
                val tickStartMs = SystemClock.elapsedRealtime()
                val frameTimeMs = if (isFirstFrame) {
                    originMs
                } else {
                    tickStartMs.coerceAtLeast(lastFrameTimeMs + 1L)
                }
                lastFrameTimeMs = frameTimeMs
                val bmp = runCatching {
                    compositor.renderIsolatedNavPreview(
                        baseSnapshot,
                        baseVehicle,
                        frameTimeMs,
                        roadPhase = null,
                        frozenRoad = false,
                        resetMotion = isFirstFrame,
                    )
                }.onFailure { err ->
                    addLog("warn", "生成本地导航演示帧失败: ${err.message}")
                }.getOrNull()
                isFirstFrame = false
                if (isActive &&
                    demoSessionSeq.get() == sessionId &&
                    _navDemoPreset.value == preset &&
                    bmp != null &&
                    !bmp.isRecycled
                ) {
                    _isolatedDemoBitmap.value = bmp
                }
                val elapsed = SystemClock.elapsedRealtime() - tickStartMs
                val sleepMs = (DEMO_FRAME_INTERVAL_MS - elapsed).coerceAtLeast(16L)
                delay(sleepMs)
            }
        }
    }

    @Synchronized
    fun requestNavInitialSync() {
        if (!initialized) return
        val usesNav = _activeTheme.value?.let {
            resolveThemeCapabilities(it.manifest.id).usesNavProtocol
        } == true
        if (!usesNav) {
            addLog("info", "当前主题不使用高德导航协议，跳过主动拉取")
            return
        }
        if (!navBridgeStarted) {
            reconcileNavBridge("manual_sync")
        }
        if (navBridgeStarted) {
            navBridgeClient.requestInitialSync()
            addLog("info", "已请求主动拉取高德导航协议")
        } else {
            addLog("warn", "高德导航协议桥未激活，无法主动拉取")
        }
    }

    fun reconnectMusicBridgeNow() {
        if (!initialized) return
        musicClient.reconnectNow()
        addLog("info", "已请求立即重连桌面音乐桥")
    }

    private fun updateL31VisualPrefs(
        persist: Boolean,
        transform: (L31VisualPrefs) -> L31VisualPrefs,
    ) {
        val current = _l31VisualPrefs.value
        val next = transform(current)
        if (next == current) return
        _l31VisualPrefs.value = next
        if (initialized) {
            compositor.setL31VisualPrefs(next)
            if (persist) {
                saveL31Prefs(appContext, next)
            }
        }
    }

    private fun loadL31Prefs(context: Context): Pair<L31VisualPrefs, Boolean> {
        val sp = context.getSharedPreferences(L31_PREFS_FILE, Context.MODE_PRIVATE)
        val tone = runCatching {
            L31ColorTone.valueOf(sp.getString(KEY_L31_COLOR_TONE, L31ColorTone.GOLD.name)!!)
        }.getOrDefault(L31ColorTone.GOLD)
        val subPanel = runCatching {
            L31SubPanelMode.valueOf(sp.getString(KEY_L31_SUB_PANEL, L31SubPanelMode.AUTO.name)!!)
        }.getOrDefault(L31SubPanelMode.AUTO)
        val prefs = L31VisualPrefs(
            colorTone = tone,
            followVehicleDayNight = sp.getBoolean(KEY_L31_FOLLOW_DAY_NIGHT, true),
            manualDayMode = sp.getBoolean(KEY_L31_MANUAL_DAY, false),
            subPanelMode = subPanel,
            fullscreenTopScrimAlphaPercent = sp.getInt(
                KEY_FULLSCREEN_TOP_SCRIM_PCT, L31Constants.DEFAULT_FULLSCREEN_TOP_SCRIM_PERCENT,
            ).coerceIn(0, 100),
            fullscreenSideScrimAlphaPercent = sp.getInt(
                KEY_FULLSCREEN_SIDE_SCRIM_PCT, L31Constants.DEFAULT_FULLSCREEN_SIDE_SCRIM_PERCENT,
            ).coerceIn(0, 100),
            inspectAll45Lamps = false,
        )
        val flyEnabled = sp.getBoolean(KEY_FLY_SCREEN_ENABLED, false)
        return prefs to flyEnabled
    }

    private fun saveL31Prefs(context: Context, prefs: L31VisualPrefs) {
        context.getSharedPreferences(L31_PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_L31_COLOR_TONE, prefs.colorTone.name)
            .putBoolean(KEY_L31_FOLLOW_DAY_NIGHT, prefs.followVehicleDayNight)
            .putBoolean(KEY_L31_MANUAL_DAY, prefs.manualDayMode)
            .putString(KEY_L31_SUB_PANEL, prefs.subPanelMode.name)
            .putInt(KEY_FULLSCREEN_TOP_SCRIM_PCT, prefs.fullscreenTopScrimAlphaPercent.coerceIn(0, 100))
            .putInt(KEY_FULLSCREEN_SIDE_SCRIM_PCT, prefs.fullscreenSideScrimAlphaPercent.coerceIn(0, 100))
            .apply()
    }

    fun isShowAllIconsPreview(): Boolean = _showAllIconsPreview.value

    const val DEFAULT_CAPTURE_FILE_NAME = "last_frame.png"
    private const val CAPTURE_SUBDIR = "cluster_captures"
    private val CAPTURE_FILE_NAME_REGEX = Regex("^[A-Za-z0-9._-]{1,64}\\.png$")

    fun isValidCaptureFileName(fileName: String): Boolean =
        CAPTURE_FILE_NAME_REGEX.matches(fileName) &&
            !fileName.contains("..") &&
            !fileName.startsWith('.')

    /** 仅允许写入应用专属 cluster_captures 目录内的 .png 文件，返回最终写入的安全 File，失败返回 null。 */
    fun dumpLatestFramePng(fileName: String = DEFAULT_CAPTURE_FILE_NAME): File? {
        if (!isValidCaptureFileName(fileName)) {
            if (initialized) addLog("warn", "拒绝非法截图文件名: $fileName")
            return null
        }
        if (!initialized) return null
        val bmp = compositor.captureLatestRenderedBitmap() ?: return null
        return saveBitmapToCaptureDir(bmp, fileName, recycleAfter = true)
    }

    /**
     * 导出当前全宽 1280×480 导航预览原图：
     * - 演示态默认经 7 参隔离渲染重载冻结路面相位并复位动效，产出逐像素确定的 1280×480 PNG；
     * - 当 captureDynamic=true 且未指定冻结参数/场景覆盖时，导出当前 8fps 动态预览帧（不回收 UI 持有位图）；
     * - 实时模式导出最新合成帧副本。
     */
    @JvmOverloads
    fun dumpCurrentNavPreviewPng(
        fileName: String? = null,
        frozenPhase: Float? = null,
        fixedDateText: String? = null,
        presetOverride: NavDemoPreset? = null,
        captureDynamic: Boolean = false,
    ): File? {
        if (!initialized) return null
        val effectivePreset = presetOverride ?: _navDemoPreset.value
        if (effectivePreset == NavDemoPreset.OFF) {
            val targetName = fileName ?: "amap_nav_vector_1280x480.png"
            if (!isValidCaptureFileName(targetName)) {
                addLog("warn", "拒绝非法截图文件名: $targetName")
                return null
            }
            val liveBmp = compositor.captureLatestRenderedBitmap() ?: return null
            return saveBitmapToCaptureDir(liveBmp, targetName, recycleAfter = true)
        }
        val targetName = fileName ?: "amap_nav_demo_${effectivePreset.name.lowercase(Locale.US)}_1280x480.png"
        if (!isValidCaptureFileName(targetName)) {
            addLog("warn", "拒绝非法截图文件名: $targetName")
            return null
        }
        if (captureDynamic && frozenPhase == null && fixedDateText == null && presetOverride == null) {
            val demoBmp = _isolatedDemoBitmap.value?.takeIf { !it.isRecycled } ?: return null
            return saveBitmapToCaptureDir(demoBmp, targetName, recycleAfter = false)
        }
        val (originMs, snapshot, vehicle) = resolveDemoCaptureContext(effectivePreset)
        val safePhase = frozenPhase?.takeIf { it.isFinite() } ?: 0f
        val deterministicBmp = runCatching {
            compositor.renderIsolatedNavPreview(
                snapshot,
                vehicle,
                originMs,
                roadPhase = safePhase,
                frozenRoad = true,
                resetMotion = true,
                fixedDateText = fixedDateText,
            )
        }.onFailure { err ->
            addLog("warn", "生成确定性导航演示帧失败: ${err.message}")
        }.getOrNull() ?: return null
        return saveBitmapToCaptureDir(deterministicBmp, targetName, recycleAfter = true)
    }

    @Synchronized
    private fun resolveDemoCaptureContext(
        preset: NavDemoPreset,
    ): Triple<Long, ClusterNavSnapshot, StandardVehicleState> {
        if (preset == _navDemoPreset.value) {
            val cachedSnap = demoBaseSnapshot
            val cachedVehicle = demoBaseVehicle
            if (cachedSnap != null && cachedVehicle != null && demoOriginMs > 0L) {
                return Triple(demoOriginMs, cachedSnap, cachedVehicle)
            }
        }
        val originMs = SystemClock.elapsedRealtime()
        return Triple(
            originMs,
            NavDemoFixtures.buildSnapshot(preset, originMs),
            NavDemoFixtures.buildDemoVehicleState(preset, _vehicle.value),
        )
    }

    private fun saveBitmapToCaptureDir(
        bmp: Bitmap,
        fileName: String,
        recycleAfter: Boolean,
    ): File? {
        if (!isValidCaptureFileName(fileName)) {
            if (initialized) addLog("warn", "拒绝非法截图文件名: $fileName")
            if (recycleAfter && !bmp.isRecycled) bmp.recycle()
            return null
        }
        var tmpRef: File? = null
        return try {
            val captureDir = File(appContext.getExternalFilesDir(null) ?: appContext.cacheDir, CAPTURE_SUBDIR)
            if (!captureDir.exists() && !captureDir.mkdirs()) return null
            val dirCanonical = captureDir.canonicalFile
            val dirPrefix =
                if (dirCanonical.path.endsWith(File.separator)) dirCanonical.path
                else dirCanonical.path + File.separator
            val targetRaw = File(dirCanonical, fileName)
            if (Files.isSymbolicLink(targetRaw.toPath())) {
                addLog("warn", "拒绝写入符号链接: ${targetRaw.path}")
                return null
            }
            val target = targetRaw.canonicalFile
            if (!target.path.startsWith(dirPrefix) ||
                target.parentFile != dirCanonical ||
                !target.name.endsWith(".png")
            ) {
                addLog("warn", "拒绝越界导出路径: ${target.path}")
                return null
            }
            val tmpRaw = File(dirCanonical, ".${fileName}.tmp")
            if (Files.isSymbolicLink(tmpRaw.toPath())) {
                addLog("warn", "拒绝写入临时符号链接: ${tmpRaw.path}")
                return null
            }
            val tmp = tmpRaw.canonicalFile
            if (!tmp.path.startsWith(dirPrefix) || tmp.parentFile != dirCanonical) {
                return null
            }
            tmpRef = tmp
            FileOutputStream(tmp).use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                out.flush()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            addLog("ok", "已导出仪表帧: ${target.path}")
            target
        } catch (e: Exception) {
            addLog("warn", "导出仪表帧失败: ${e.message}")
            null
        } finally {
            tmpRef?.delete()
            if (recycleAfter && !bmp.isRecycled) bmp.recycle()
        }
    }

    fun getStatusSummary(): String {
        if (!initialized) return "initialized=false"
        val l = adapter.currentLink()
        val safety = adapter.currentSafetyStatus()
        val s = _vehicle.value
        val activeLabels = Xg10Protocol.F510S_LAMP_TABLE
            .filter { s.hasLamp(it.key) }
            .map { it.label }
        val extraKeys = s.activeLamps.filter { key -> Xg10Protocol.F510S_LAMP_TABLE.none { it.key == key } }
        val allLampText = (activeLabels + extraKeys).joinToString(",")
        val p = _l31VisualPrefs.value
        val m = musicClient.snapshotFlow.value
        val fs = flyScreenManager.status.value
        val ns = _navSnapshot.value
        val caps = resolveThemeCapabilities(_activeTheme.value?.manifest?.id)
        return "link(10010=${l.port10010Connected},10011=${l.port10011Connected},fresh=${l.vehicleFresh}," +
            "anim=${l.animDone},allow=${l.allowDisp},disp=${l.dispMode},session=${l.sessionReady}) " +
            "safety(state=${safety.state},reason=${safety.yieldReason ?: "-"},epoch=${safety.safetyEpoch}," +
            "lastAckMs=${safety.lastVideoAckMs},decodeErr=${safety.consecutiveDecodeErrors}) " +
            "vehicle(gear=${s.gear},gearValid=${s.gearValid},speed=${s.speedKmh}km/h,soc=${s.soc}%," +
            "page=${s.curPage},fault=${s.faultPopupId},adas=${s.adasPopupId}) " +
            "fps=${"%.1f".format(Locale.US, l.outputFps)} mode=${_outputMode.value.name} " +
            "safetyOverlay=${_safetyOverlay.value} previewAll=${_showAllIconsPreview.value} theme=${_activeTheme.value?.manifest?.id ?: "-"} " +
            "l31(tone=${p.colorTone.name},followDayNight=${p.followVehicleDayNight},manualDay=${p.manualDayMode},subPanel=${p.subPanelMode.name}) " +
            "music(avail=${m.bridgeAvailable},reason=${m.unavailableReason.ifBlank { "-" }},hasTrack=${m.hasTrack},state=${m.playbackState},epoch=${m.sourceEpoch},track=${m.trackRevision},seq=${m.seq}) " +
            "fly(userEnabled=$userFlyEnabled,allowed=${_flyScreenEffectiveAllowed.value},state=${fs.state.name}," +
            "reqProfile=${fs.requestedProfile.wireToken}," +
            "obsProfile=${fs.observedProfile?.wireToken ?: "-"}," +
            "summary=${fs.summary}) " +
            "nav(uses=${caps.usesNavProtocol},started=$navBridgeStarted,conn=${ns.diagnostics.connectionState.name}," +
            "mode=${ns.mode.name},aidl=${ns.diagnostics.aidlPackets},bcast=${ns.diagnostics.broadcastPackets}," +
            "demo=${_navDemoPreset.value.name},fullPreview=${_fullWidthNavPreview.value}) " +
            "whitelist=${_whitelistEnabled.value} dbgServers=${_debugOpenServersEnabled.value} " +
            "lamps(${activeLabels.size + extraKeys.size})=[$allLampText]"
    }

    fun setWhitelistEnabled(enabled: Boolean) {
        _whitelistEnabled.value = enabled
    }

    // ==================== AIDL 开放总线 ====================

    fun registerDataSubscriber(pkg: String, topicMask: Int, maxHz: Int, cb: IClusterDataCallback): Boolean {
        if (_whitelistEnabled.value && pkg !in _allowedPackages.value) {
            addLog("warn", "拒绝未授权包订阅数据通道: $pkg")
            return false
        }
        unregisterDataSubscriber(cb)
        val info = DataSubscriberInfo(pkg, topicMask, maxHz.coerceIn(1, 20), cb, clientPool, ::removeSubscriber)
        subscribers.add(info)
        try {
            cb.asBinder().linkToDeath(info.death, 0)
        } catch (_: android.os.RemoteException) {
            removeSubscriber(info)
            return false
        }
        syncSubscriberNames()
        addLog("ok", "开放数据订阅成功: $pkg (mask=0x${topicMask.toString(16)}, ${info.maxHz}Hz)")
        info.writer.post {
            val snapshot = _vehicle.value
            info.filter.accepts(snapshot,SystemClock.elapsedRealtime())
            cb.onVehicleStateJson(snapshot.toJson().toString())
            val l = _link.value
            cb.onConnectionChanged(l.port10010Connected, l.vehicleFresh, l.deviceInfo.modelId)
        }
        return true
    }

    private fun removeSubscriber(info: DataSubscriberInfo) {
        if (!subscribers.remove(info)) return
        info.writer.close()
        runCatching { info.callback.asBinder().unlinkToDeath(info.death, 0) }
        syncSubscriberNames()
    }

    fun unregisterDataSubscriber(cb: IClusterDataCallback) {
        val binder = cb.asBinder()
        for (sub in subscribers) if (sub.callback.asBinder() == binder) removeSubscriber(sub)
    }

    fun openExternalSurface(spec: LayerSpec, owner: IBinder? = null): Surface? {
        if (_whitelistEnabled.value && spec.clientPackage.isNotEmpty() && spec.clientPackage !in _allowedPackages.value) {
            addLog("warn", "拒绝未授权包注入视频层: ${spec.clientPackage}")
            return null
        }
        return videoManager.openSurfaceLayer(spec, _activeTheme.value, owner)
    }

    fun updateExternalLayer(spec: LayerSpec): Boolean =
        videoManager.updateLayer(spec, _activeTheme.value)

    fun closeExternalLayer(layerId: String) {
        videoManager.closeLayer(layerId)
    }

    private fun syncSubscriberNames() {
        _subscriberNames.value = subscribers.map { "${it.clientPackage} (${it.maxHz}Hz)" }
    }

    private fun dispatchVehicleStateToOpenBus(state: StandardVehicleState) {
        val wsActive = _debugOpenServersEnabled.value && telemetryWs.clientCount() != 0
        if (wsActive || subscribers.isNotEmpty()) {
            val snapshot = VehicleSnapshot(state)
            if (wsActive) {
                telemetryWs.broadcastState(snapshot)
            }
            for (sub in subscribers) sub.writer.post(snapshot = true) {
                if (sub.filter.accepts(state, SystemClock.elapsedRealtime()))
                    sub.callback.onVehicleStateJson(snapshot.json)
            }
        }

        // 低频标准广播：主题变化 / 故障灯位变化
        if (lastThemeDark != null && lastThemeDark != state.themeDark) {
            appContext.sendBroadcast(Intent(ClusterHubConstants.BROADCAST_THEME_CHANGED).apply {
                putExtra(ClusterHubConstants.EXTRA_THEME_DARK, state.themeDark)
            })
        }
        lastThemeDark = state.themeDark

        val lw = state.lampWord1 to state.lampWord2
        if (lw != lastLampWords) {
            lastLampWords = lw
            appContext.sendBroadcast(Intent(ClusterHubConstants.BROADCAST_FAULT_ALERT).apply {
                putExtra(ClusterHubConstants.EXTRA_LAMP_W1, state.lampWord1)
                putExtra(ClusterHubConstants.EXTRA_LAMP_W2, state.lampWord2)
            })
        }
    }

    private fun dispatchPageKeyToOpenBus(prevPage: Int, newPage: Int, direction: Int) {
        if (_debugOpenServersEnabled.value) {
            telemetryWs.broadcastPageKey(prevPage, newPage, direction)
        }
        for (sub in subscribers) {
            if ((sub.topicMask and ClusterTopics.CLUSTER_EVENTS) == 0) continue
            sub.writer.post { sub.callback.onPageKeyEvent(prevPage, newPage, direction) }
        }
        appContext.sendBroadcast(Intent(ClusterHubConstants.BROADCAST_PAGE_KEY).apply {
            putExtra(ClusterHubConstants.EXTRA_PREV_PAGE, prevPage)
            putExtra(ClusterHubConstants.EXTRA_NEW_PAGE, newPage)
            putExtra(ClusterHubConstants.EXTRA_DIRECTION, direction)
        })
    }

    private fun notifySubscribersConn(snap: ClusterLinkSnapshot) {
        for (sub in subscribers) {
            sub.writer.post {
                sub.filter.reset()
                sub.callback.onConnectionChanged(snap.port10010Connected, snap.vehicleFresh, snap.deviceInfo.modelId)
            }
        }
    }

    fun addLog(level: String, msg: String) {
        val entry = LogEntry(timeFmt.format(Date()), level, msg)
        val cur = _logs.value
        val next = if (cur.size >= 150) cur.drop(cur.size - 149) + entry else cur + entry
        _logs.value = next
    }
}
