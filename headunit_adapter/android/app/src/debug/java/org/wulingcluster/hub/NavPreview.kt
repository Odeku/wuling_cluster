package org.wulingcluster.hub

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.wulingcluster.hub.ClusterHubRuntime as Hub
import org.wulingcluster.hub.nav.NavDemoFixtures
import org.wulingcluster.hub.nav.NavDemoPreset
import org.wulingcluster.hub.ui.BizColors
import org.wulingcluster.hub.ui.CompactChip
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.StandardVehicleState

/** Debug-only preview. Its source never replaces the live vehicle or navigation feed. */
internal object NavPreview {
    private const val DEMO_FRAME_INTERVAL_MS = 125L

    private val demoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val demoSessionSeq = AtomicLong(0L)
    @Volatile private var demoJob: Job? = null
    @Volatile private var demoOriginMs: Long = 0L
    @Volatile private var demoBaseSnapshot: ClusterNavSnapshot? = null
    @Volatile private var demoBaseVehicle: StandardVehicleState? = null
    private val _navDemoPreset = MutableStateFlow(NavDemoPreset.OFF)
    val navDemoPreset: StateFlow<NavDemoPreset> = _navDemoPreset.asStateFlow()
    private val _isolatedDemoBitmap = MutableStateFlow<Bitmap?>(null)

    fun stop() = setNavDemoPreset(NavDemoPreset.OFF)

    @Synchronized
    fun resume() {
        val activePreset = _navDemoPreset.value
        if (activePreset != NavDemoPreset.OFF && demoJob?.isActive != true) {
            val sessionId = demoSessionSeq.incrementAndGet()
            val originMs = demoOriginMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
            val baseSnapshot = demoBaseSnapshot ?: NavDemoFixtures.buildSnapshot(activePreset, originMs)
            val baseVehicle = demoBaseVehicle ?: NavDemoFixtures.buildDemoVehicleState(activePreset, Hub.vehicle.value)
            demoOriginMs = originMs
            demoBaseSnapshot = baseSnapshot
            demoBaseVehicle = baseVehicle
            launchDemoPreviewLoopLocked(sessionId, activePreset, originMs, baseSnapshot, baseVehicle)
        }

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
        if (preset == NavDemoPreset.OFF || preset != previousPreset) {
            _isolatedDemoBitmap.value = null
        }
        if (preset == NavDemoPreset.OFF) {
            demoOriginMs = 0L
            demoBaseSnapshot = null
            demoBaseVehicle = null
            return
        }
        val originMs = SystemClock.elapsedRealtime()
        val baseSnapshot = NavDemoFixtures.buildSnapshot(preset, originMs)
        val baseVehicle = NavDemoFixtures.buildDemoVehicleState(preset, Hub.vehicle.value)
        demoOriginMs = originMs
        demoBaseSnapshot = baseSnapshot
        demoBaseVehicle = baseVehicle
        if (Hub.navPreviewActive || explicitActive) {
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
                    Hub.compositor.renderIsolatedNavPreview(
                        baseSnapshot,
                        baseVehicle,
                        frameTimeMs,
                        roadPhase = null,
                        frozenRoad = false,
                        resetMotion = isFirstFrame,
                    )
                }.onFailure { err ->
                    Hub.addLog("warn", "生成本地导航演示帧失败: ${err.message}")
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

    /**
     * 导出当前全宽 1280×480 导航预览原图：
     * - 演示态默认经 7 参隔离渲染重载冻结路面相位并复位动效，产出逐像素确定的 1280×480 PNG；
     * - 当 captureDynamic=true 且未指定冻结参数/场景覆盖时，导出当前 8fps 动态预览帧（不回收 UI 持有位图）；
     * - 实时模式导出最新合成帧副本。
     */
    @JvmOverloads
    fun capture(
        fileName: String? = null,
        frozenPhase: Float? = null,
        fixedDateText: String? = null,
        presetOverride: NavDemoPreset? = null,
        captureDynamic: Boolean = false,
    ): File? {
        val effectivePreset = presetOverride ?: _navDemoPreset.value
        if (effectivePreset == NavDemoPreset.OFF) {
            return Hub.dumpLatestFramePng(fileName ?: "amap_nav_vector_1280x480.png")
        }
        val targetName = fileName ?: "amap_nav_demo_${effectivePreset.name.lowercase(Locale.US)}_1280x480.png"
        if (!Hub.isValidCaptureFileName(targetName)) {
            Hub.addLog("warn", "拒绝非法截图文件名: $targetName")
            return null
        }
        if (captureDynamic && frozenPhase == null && fixedDateText == null && presetOverride == null) {
            val demoBmp = _isolatedDemoBitmap.value?.takeIf { !it.isRecycled } ?: return null
            return Hub.saveBitmapToCaptureDir(demoBmp, targetName, recycleAfter = false)
        }
        val (originMs, snapshot, vehicle) = resolveDemoCaptureContext(effectivePreset)
        val safePhase = frozenPhase?.takeIf { it.isFinite() } ?: 0f
        val deterministicBmp = runCatching {
            Hub.compositor.renderIsolatedNavPreview(
                snapshot,
                vehicle,
                originMs,
                roadPhase = safePhase,
                frozenRoad = true,
                resetMotion = true,
                fixedDateText = fixedDateText,
            )
        }.onFailure { err ->
            Hub.addLog("warn", "生成确定性导航演示帧失败: ${err.message}")
        }.getOrNull() ?: return null
        return Hub.saveBitmapToCaptureDir(deterministicBmp, targetName, recycleAfter = true)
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
            NavDemoFixtures.buildDemoVehicleState(preset, Hub.vehicle.value),
        )
    }

    @Composable
    fun Content(live: @Composable () -> Unit) {
        val preset by navDemoPreset.collectAsState()
        if (preset == NavDemoPreset.OFF) {
            live()
            return
        }
        val isolatedDemoBitmap by _isolatedDemoBitmap.collectAsState()
        val bitmap = isolatedDemoBitmap
        val aspectRatio = 1280f / 480f
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (bitmap != null && !bitmap.isRecycled) {
                Image(
                    bitmap.asImageBitmap(),
                    "本地演示仪表预览",
                    Modifier.aspectRatio(aspectRatio),
                    contentScale = ContentScale.Inside,
                )
            } else {
                Text(
                    "正在生成本地 1280×480 演示帧…",
                    color = BizColors.TextSecondary,
                    fontSize = 16.sp,
                )
            }
            Surface(
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 10.dp),
                color = Color(0xE6D4882A),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, Color(0xFFFFD699)),
            ) {
                Text(
                    "本地演示 · 不上实车",
                    color = Color(0xFF1A1000),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                )
            }
        }
    }

    @Composable
    fun Controls() {
        val demoPreset by navDemoPreset.collectAsState()
        CompactChip("官方9.5实时", selected = demoPreset == NavDemoPreset.OFF) {
            setNavDemoPreset(NavDemoPreset.OFF)
        }
        CompactChip("演示:巡航", selected = demoPreset == NavDemoPreset.CRUISE) {
            setNavDemoPreset(NavDemoPreset.CRUISE)
        }
        CompactChip("演示:城市导航", selected = demoPreset == NavDemoPreset.CITY_NAV) {
            setNavDemoPreset(NavDemoPreset.CITY_NAV)
        }
        CompactChip("演示:城市左转", selected = demoPreset == NavDemoPreset.CITY_LEFT_TURN) {
            setNavDemoPreset(NavDemoPreset.CITY_LEFT_TURN)
        }
        CompactChip("演示:左掉头", selected = demoPreset == NavDemoPreset.U_TURN_LEFT) {
            setNavDemoPreset(NavDemoPreset.U_TURN_LEFT)
        }
        CompactChip("演示:右掉头", selected = demoPreset == NavDemoPreset.U_TURN_RIGHT) {
            setNavDemoPreset(NavDemoPreset.U_TURN_RIGHT)
        }
        CompactChip("演示:8车道", selected = demoPreset == NavDemoPreset.MULTI_LANE_8) {
            setNavDemoPreset(NavDemoPreset.MULTI_LANE_8)
        }
        CompactChip("演示:高速服务区", selected = demoPreset == NavDemoPreset.HIGHWAY_NAV) {
            setNavDemoPreset(NavDemoPreset.HIGHWAY_NAV)
        }
        CompactChip("演示:巡航急弯", selected = demoPreset == NavDemoPreset.SAFETY_CRUISE) {
            setNavDemoPreset(NavDemoPreset.SAFETY_CRUISE)
        }
        CompactChip("演示:16车道", selected = demoPreset == NavDemoPreset.COMPLEX_LANES_16) {
            setNavDemoPreset(NavDemoPreset.COMPLEX_LANES_16)
        }
        CompactChip("演示:收费充电", selected = demoPreset == NavDemoPreset.TOLL_TUNNEL_CHARGE) {
            setNavDemoPreset(NavDemoPreset.TOLL_TUNNEL_CHARGE)
        }
        CompactChip("演示:边界状态", selected = demoPreset == NavDemoPreset.EDGE_STATES) {
            setNavDemoPreset(NavDemoPreset.EDGE_STATES)
        }
    }
}
