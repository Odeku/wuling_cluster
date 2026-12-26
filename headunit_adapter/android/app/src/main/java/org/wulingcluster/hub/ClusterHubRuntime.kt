package org.wulingcluster.hub

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.Executors
import org.wulingcluster.protocol.TopicFilter
import org.wulingcluster.protocol.ClientWriter
import org.wulingcluster.protocol.VehicleSnapshot
import android.view.Surface
import org.wulingcluster.protocol.ClusterLinkSnapshot
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.ExternalVideoTcpServer
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.theme.forDisplay
import org.wulingcluster.theme.BuiltInPresets
import org.wulingcluster.protocol.TelemetryWsServer
import org.wulingcluster.protocol.VehicleAdapterListener
import org.wulingcluster.renderer.ClusterCompositorEngine
import org.wulingcluster.renderer.ExternalVideoManager
import org.wulingcluster.renderer.RenderStats
import org.wulingcluster.renderer.VideoLayerInfo
import org.wulingcluster.sdk.ClusterHubConstants
import org.wulingcluster.sdk.ClusterTopics
import org.wulingcluster.sdk.IClusterDataCallback
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.sdk.VideoChannel
import org.wulingcluster.theme.ThemePackage
import org.wulingcluster.theme.ThemeRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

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
    private lateinit var telemetryWs: TelemetryWsServer
    private lateinit var videoTcp: ExternalVideoTcpServer

    @Volatile private var initialized = false
    @Volatile private var started = false
    @Volatile private var lastThemeDark: Boolean? = null
    @Volatile private var lastLampWords: Pair<Long, Long> = 0L to 0L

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

    private val _videoLayers = MutableStateFlow<List<VideoLayerInfo>>(emptyList())
    val videoLayers: StateFlow<List<VideoLayerInfo>> = _videoLayers.asStateFlow()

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

    private val _safetyOverlay = MutableStateFlow(true)
    val safetyOverlay: StateFlow<Boolean> = _safetyOverlay.asStateFlow()

    private val _whitelistEnabled = MutableStateFlow(false)
    val whitelistEnabled: StateFlow<Boolean> = _whitelistEnabled.asStateFlow()

    private val _allowedPackages = MutableStateFlow(setOf("org.wulingcluster.demo", "org.wulingcluster.hub"))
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

        compositor = ClusterCompositorEngine(profile.width, profile.height,
            adapter = adapter,
            videoManager = videoManager,
            onStats = { stats ->
                _renderStats.value = _renderStats.value.takeLast(59) + stats
                _wsClientCount.value = telemetryWs.clientCount()
            },
        )

        telemetryWs = TelemetryWsServer(
            port = 10021,
            bindHost = "0.0.0.0",
            snapshotProvider = { _vehicle.value },
            onLog = { lvl, msg -> addLog(lvl, msg) },
        )

        videoTcp = ExternalVideoTcpServer(
            port = 10020,
            bindHost = "0.0.0.0",
            onFrame = { source, spec, jpeg -> videoManager.ingestTcpJpegFrame(source, spec, jpeg, _activeTheme.value) },
            onLayerClosed = videoManager::closeTcpLayer,
            onLog = { lvl, msg -> addLog(lvl, msg) },
        )

        // 自动扫描外部侧载目录（便于通过 adb push 直接加载原车 1:1 复刻 .wctheme.zip）
        autoImportSideLoadedThemes()
        refreshThemes()
        val active = runCatching {
            val pkg = themeRepo.getTheme(themeRepo.getActiveThemeId()).forDisplay(profile)
            themeRepo.check(pkg)
            pkg
        }.getOrElse {
            addLog("warn", "主题校验失败，使用内置主题：${it.message}")
            BuiltInPresets.f510sOemClean()
        }
        _activeTheme.value = active
        compositor.setTheme(active)

        initialized = true
        addLog("ok", "Wuling Cluster Hub 初始化完成，当前主题: ${active.manifest.name}")
    }

    @Synchronized
    fun startServices() {
        if (!initialized || started) return
        started = true
        adapter.setPersistEnabled(_persistEnabled.value, _restoreSplash.value)
        adapter.start()
        telemetryWs.start()
        videoTcp.start()
        compositor.start()
    }

    @Synchronized
    fun stopServices() {
        if (!started) return
        started = false
        compositor.stop()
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
        refreshThemes()
        addLog("ok", "已应用主题：${pkg.manifest.name}")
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

    fun toggleGate(enable: Boolean) {
        adapter.requestGate(enable = enable, playSplash = enable && _restoreSplash.value)
    }

    fun setPersistence(enabled: Boolean, splash: Boolean) {
        _persistEnabled.value = enabled
        _restoreSplash.value = splash
        adapter.setPersistEnabled(enabled, splash)
    }

    fun setSafetyOverlay(enabled: Boolean) {
        _safetyOverlay.value = enabled
        compositor.showSafetyOverlay = enabled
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

    fun openExternalSurface(
        spec: LayerSpec,
        owner: IBinder? = null,
        channel: VideoChannel = VideoChannel.NORMAL,
    ): Surface? {
        val uid = Binder.getCallingUid()
        val whitelist = _whitelistEnabled.value
        if (whitelist && spec.clientPackage !in _allowedPackages.value) {
            addLog("warn", "拒绝未授权包注入视频层: ${spec.clientPackage}")
            return null
        }
        if (channel == VideoChannel.TOP && owner == null) return null
        if (whitelist || channel == VideoChannel.TOP) {
            if (spec.clientPackage.isBlank()) return null
            try {
                @Suppress("DEPRECATION")
                appContext.getSystemService(AppOpsManager::class.java).checkPackage(uid, spec.clientPackage)
            } catch (_: SecurityException) {
                addLog("warn", "拒绝视频层，调用方与包名不匹配: ${spec.clientPackage}")
                return null
            }
        }
        return videoManager.openSurfaceLayer(spec, _activeTheme.value, owner, channel, uid)
    }

    fun updateExternalLayer(spec: LayerSpec, callerUid: Int? = null): Boolean =
        videoManager.updateLayer(spec, _activeTheme.value, callerUid)

    fun closeExternalLayer(layerId: String, callerUid: Int? = null) {
        videoManager.closeLayer(layerId, callerUid)
    }

    private fun syncSubscriberNames() {
        _subscriberNames.value = subscribers.map { "${it.clientPackage} (${it.maxHz}Hz)" }
    }

    private fun dispatchVehicleStateToOpenBus(state: StandardVehicleState) {
        if (telemetryWs.clientCount() != 0 || subscribers.isNotEmpty()) {
            val snapshot = VehicleSnapshot(state)
            telemetryWs.broadcastState(snapshot)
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
        telemetryWs.broadcastPageKey(prevPage, newPage, direction)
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
