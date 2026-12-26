package org.wulingcluster.hub.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface as OutputSurface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.wulingcluster.hub.ClusterHubRuntime as Hub
import org.wulingcluster.hub.flyscreen.FlyState
import org.wulingcluster.hub.nav.NavDemoPreset
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.SafetyStatus
import org.wulingcluster.protocol.SafetyTakeoverState
import org.wulingcluster.protocol.Xg10Protocol
import java.util.Locale
import org.wulingcluster.sdk.FlyFrameProfile
import org.wulingcluster.sdk.L31ColorTone
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.L31SubPanelMode
import org.wulingcluster.sdk.NavConnectionState
import org.wulingcluster.sdk.NavMode
import org.wulingcluster.sdk.NavTrafficLightData
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.*

@Composable
internal fun Action(
    title: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    selected: Boolean = false,
    enabled: Boolean = true,
    click: () -> Unit,
) {
    val bg =
        if (primary) BizColors.Accent else if (selected) Color(0xFF1D403F) else BizColors.CardSub
    val fg =
        if (primary) Color(0xFF092725)
        else if (selected) BizColors.Accent else BizColors.TextPrimary
    Surface(
        onClick = click,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(10.dp),
        color = if (enabled) bg else BizColors.Card,
        contentColor = if (enabled) fg else BizColors.TextSecondary.copy(.45f),
    ) {
        Box(
            Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                title,
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
internal fun Bar(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(BizColors.Rail)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun Title(value: String, modifier: Modifier = Modifier) {
    Text(
        value,
        modifier,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        color = BizColors.TextPrimary,
    )
}

@Composable
internal fun KeyVal(k: String, v: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(k, color = BizColors.TextSecondary, fontSize = 15.sp)
        Spacer(Modifier.width(8.dp))
        Text(v, color = BizColors.TextPrimary, fontSize = 15.sp)
    }
}

@Composable
internal fun Confirm(title: String, detail: String, close: () -> Unit, ok: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Title(title) },
        text = { Text(detail) },
        confirmButton = {
            Action("确认", primary = true) {
                close()
                ok()
            }
        },
        dismissButton = { Action("取消", click = close) },
    )
}

@Composable
internal fun rememberNotice(): (String) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        { text ->
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
fun HubRootShell() {
    var route by rememberSaveable { mutableStateOf("home") }
    var project by rememberSaveable { mutableStateOf("") }
    val prefs = LocalContext.current.getSharedPreferences("studio_display", 0)
    var top by remember { mutableIntStateOf(prefs.getInt("top", Hub.platform.topOverlayDp)) }
    val repo = Hub.themeRepo
    val scope = rememberCoroutineScope()
    val notify = rememberNotice()
    var waiting by remember { mutableStateOf(false) }

    fun open(pkg: ThemePackage, copy: Boolean) {
        if (waiting) return
        waiting = true
        scope.launch {
            try {
                project =
                    withContext(Dispatchers.IO) {
                        val source =
                            if (pkg.manifest.id.isEmpty()) pkg else repo.getTheme(pkg.manifest.id)
                        val working =
                            if (
                                copy ||
                                    repo.protected(source.manifest.id) ||
                                    source.manifest.schemaVersion < 2
                            )
                                repo.cloneTheme(
                                    source,
                                    if (source.manifest.id.isEmpty()) source.manifest.name
                                    else source.manifest.name + " · 副本",
                                )
                            else source
                        Hub.refreshThemes()
                        working.manifest.id
                    }
                route = "studio"
            } catch (e: Exception) {
                notify("打开失败 · ${e.message}")
            } finally {
                waiting = false
            }
        }
    }
    BackHandler(route != "home") { if (!waiting) route = "home" }
    Box(
        Modifier.fillMaxSize()
            .background(BizColors.Bg)
            .padding(start = Hub.platform.leftOverlayDp.dp, top = top.dp)
            .imePadding()
    ) {
        when (route) {
            "home" ->
                OverviewScreen({ route = "library" }, { route = "settings" }) { open(it, false) }
            "library" -> ThemeLibrary({ route = "home" }, ::open)
            "studio" -> {
                val list by Hub.themes.collectAsState()
                val initial = list.find { it.manifest.id == project }
                if (initial != null && !repo.protected(project))
                    key(project) {
                        ThemeStudioScreen(initial, { route = "library" }, { route = "home" })
                    }
                else LaunchedEffect(project) { route = "library" }
            }
            else ->
                SettingsHub({ route = "home" }, top) {
                    top = it
                    prefs.edit().putInt("top", it).apply()
                }
        }
        if (waiting) CircularProgressIndicator(Modifier.align(Alignment.Center))
    }
}

@Composable
private fun CompactChip(
    title: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    click: () -> Unit,
) {
    val bg = if (selected) Color(0xFF1D403F) else BizColors.CardSub
    val fg = if (selected) BizColors.Accent else BizColors.TextPrimary
    Surface(
        onClick = click,
        enabled = enabled,
        modifier = Modifier.heightIn(min = 34.dp),
        shape = RoundedCornerShape(8.dp),
        color = if (enabled) bg else BizColors.Card,
        contentColor = if (enabled) fg else BizColors.TextSecondary.copy(.45f),
        border = BorderStroke(1.dp, if (selected) BizColors.Accent else BizColors.Border),
    ) {
        Box(
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                title,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

@Composable
private fun RowScope.ScrimAlphaSlider(label: String, percent: Int, onChange: (Int) -> Unit) {
    Text(
        "$label $percent%",
        modifier = Modifier.widthIn(min = 96.dp),
        color = BizColors.TextSecondary,
        fontSize = 13.sp,
        maxLines = 1,
    )
    Slider(
        value = percent.toFloat(),
        onValueChange = { onChange(it.roundToInt()) },
        modifier = Modifier.weight(1f).height(34.dp),
        valueRange = 0f..100f,
        steps = 19,
        colors = SliderDefaults.colors(
            thumbColor = BizColors.Accent,
            activeTrackColor = BizColors.Accent,
            inactiveTrackColor = BizColors.Border,
        ),
    )
}

@Composable
private fun OverviewScreen(
    library: () -> Unit,
    settings: () -> Unit,
    edit: (ThemePackage) -> Unit,
) {
    val active by Hub.activeTheme.collectAsState()
    val link by Hub.link.collectAsState()
    val vehicle by Hub.vehicle.collectAsState()
    val mode by Hub.outputMode.collectAsState()
    val layers by Hub.videoLayers.collectAsState()
    val isolatedDemoBitmap by Hub.isolatedDemoBitmap.collectAsState()
    val navSnapshot by Hub.navSnapshot.collectAsState()
    val navDemoPreset by Hub.navDemoPreset.collectAsState()
    val fullWidthNavPreview by Hub.fullWidthNavPreview.collectAsState()
    val showAllIconsPreview by Hub.showAllIconsPreview.collectAsState()
    val l31Prefs by Hub.l31VisualPrefs.collectAsState()
    val flyEnabled by Hub.flyScreenEnabled.collectAsState()
    val flyDetail by Hub.flyScreenDetail.collectAsState()
    val music by Hub.musicSnapshot.collectAsState()
    val isFullscreenAmap = active?.let { Hub.isFullscreenAmapTheme(it) } == true
    val isNavVector = active?.let { Hub.isNavVectorTheme(it) } == true
    val showL31Panel = active?.let { Hub.supportsL31VisualPrefs(it) } == true
    var safetyStatus by remember { mutableStateOf(Hub.currentSafetyStatus()) }
    var nowElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    BackHandler(fullWidthNavPreview) { Hub.setFullWidthNavPreview(false) }
    DisposableEffect(Unit) {
        Hub.setPreviewListenerActive(true)
        onDispose {
            Hub.setNavDemoPreset(NavDemoPreset.OFF)
            Hub.setFullWidthNavPreview(false)
            Hub.setPreviewListenerActive(false)
        }
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { source, _ ->
            Hub.compositor.setPreviewVisible(
                source.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            )
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            Hub.compositor.setPreviewVisible(false)
        }
    }
    LaunchedEffect(fullWidthNavPreview, navSnapshot.trafficLight) {
        if (!fullWidthNavPreview || navSnapshot.trafficLight == null) return@LaunchedEffect
        while (isActive) {
            nowElapsedMs = SystemClock.elapsedRealtime()
            delay(1000L)
        }
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            safetyStatus = Hub.currentSafetyStatus()
            delay(400L)
        }
    }
    val activeLampEntries =
        remember(vehicle.activeLamps, vehicle.lampWord1, vehicle.lampWord2, vehicle.adasCollisionState, vehicle.hdcState) {
            val known =
                Xg10Protocol.F510S_LAMP_TABLE.filter { vehicle.hasLamp(it.key) }
                    .map { it.label to it.critical }
            val extra =
                vehicle.activeLamps
                    .filter { key -> Xg10Protocol.F510S_LAMP_TABLE.none { it.key == key } }
                    .map { it to false }
            known + extra
        }
    val scope = rememberCoroutineScope()
    val notice = rememberNotice()
    val profile = Hub.platform.profile
    val status =
        when {
            !link.port10010Connected -> "等待仪表"
            !link.animDone -> "仪表启动中"
            !link.vehicleFresh -> "车况失效 · 已暂停投屏"
            mode != ClusterOutputMode.FULL_THEME && layers.none { it.visible && it.alpha > 0 } ->
                "等待视频 · 原车仪表"
            link.dispMode == 1 -> "欢迎画面"
            link.dispMode in 2..4 -> "投屏中"
            else -> "原车仪表"
        }
    val (safetyLabel, safetyFg, safetyBg) =
        when (safetyStatus.state) {
            SafetyTakeoverState.ACTIVE -> Triple("ACTIVE 安全接管", BizColors.Ok, BizColors.OkSoft)
            SafetyTakeoverState.ARMING -> Triple("ARMING 恢复确认", BizColors.Accent, BizColors.AccentSoft)
            SafetyTakeoverState.STARTING -> Triple("STARTING 启动中", BizColors.Accent, BizColors.AccentSoft)
            SafetyTakeoverState.YIELDING -> Triple("YIELDING 退让中", BizColors.Danger, BizColors.DangerSoft)
            SafetyTakeoverState.COOLDOWN -> Triple("COOLDOWN 冷却中", BizColors.Warn, BizColors.WarnSoft)
            SafetyTakeoverState.OEM -> Triple("OEM 原车模式", BizColors.TextSecondary, BizColors.CardSub)
        }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(BizColors.Rail).padding(22.dp, 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Title(link.deviceInfo.displayName, Modifier.weight(1f))
            CompactChip("官方导航 · 矢量仪表", selected = isNavVector) {
                scope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching { Hub.selectThemeById(L31Constants.AMAP_NAV_VECTOR_THEME_ID) }.exceptionOrNull()
                    }
                    notice(if (err == null) "已切换至官方导航 · 矢量仪表" else "切换失败 · ${err.message}")
                }
            }
            CompactChip(
                if (fullWidthNavPreview) "退出全宽 1:1" else "全宽 1:1 仪表预览",
                selected = fullWidthNavPreview,
            ) {
                Hub.setFullWidthNavPreview(!fullWidthNavPreview)
            }
            Text(status, color = BizColors.Accent, maxLines = 1)
            Action("设置", click = settings)
        }
        if (fullWidthNavPreview) {
            FullWidthNavPreviewContent(
                previewWidth = profile.width,
                previewHeight = profile.height,
                isolatedDemoBitmap = isolatedDemoBitmap,
                navSnapshot = navSnapshot,
                demoPreset = navDemoPreset,
                nowElapsedMs = nowElapsedMs,
                linkVehicleBlocked = link.port10010Connected && !link.vehicleFresh,
                waitingExternalVideo =
                    mode != ClusterOutputMode.FULL_THEME &&
                        layers.none { it.visible && it.alpha > 0 },
                onSelectDemo = { Hub.setNavDemoPreset(it) },
                onRequestSync = {
                    Hub.requestNavInitialSync()
                    notice("已请求主动拉取官方高德 9.5 协议")
                },
                onDumpPng = {
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            Hub.dumpCurrentNavPreviewPng()
                        }
                        notice(
                            if (saved != null) "已保存 1280×480 原图：${saved.absolutePath}"
                            else "保存原图失败：暂无可用 1280×480 帧",
                        )
                    }
                },
                onExit = { Hub.setFullWidthNavPreview(false) },
            )
            return@Column
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 36.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("当前主题  /  车机预览", color = BizColors.TextSecondary)
                    Title(active?.manifest?.name ?: "等待载入")
                }
                Action("编辑主题") { active?.let(edit) }
                Action("更换主题", primary = true, click = library)
            }
            BizCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("安全接管", color = BizColors.TextSecondary, fontSize = 13.sp)
                            BizPill(safetyLabel, fg = safetyFg, bg = safetyBg, border = safetyFg)
                            if (!safetyStatus.yieldReason.isNullOrBlank()) {
                                Text(
                                    "原因: ${safetyStatus.yieldReason}",
                                    color = BizColors.Warn,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                "epoch=${safetyStatus.safetyEpoch}",
                                color = BizColors.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "实时点亮灯 (${activeLampEntries.size})",
                                color = BizColors.TextSecondary,
                                fontSize = 13.sp,
                            )
                            if (activeLampEntries.isEmpty()) {
                                Text("当前无活跃指示灯", color = BizColors.TextSecondary, fontSize = 13.sp)
                            } else {
                                activeLampEntries.forEach { (label, critical) ->
                                    val fg = if (critical) BizColors.Danger else BizColors.Ok
                                    val bg = if (critical) BizColors.DangerSoft else BizColors.OkSoft
                                    BizPill(label, fg = fg, bg = bg, border = fg)
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.clickable { Hub.setShowAllIconsPreview(!showAllIconsPreview) }
                            .padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "全图标暗底预览\n（${Xg10Protocol.F510S_LAMP_TABLE.size} 图标全览）",
                            color = BizColors.TextPrimary,
                            fontSize = 13.sp,
                            lineHeight = 16.sp,
                        )
                        Switch(
                            checked = showAllIconsPreview,
                            onCheckedChange = { Hub.setShowAllIconsPreview(it) },
                        )
                    }
                }
            }
            if (showL31Panel) {
                BizCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                when {
                                    isNavVector -> "矢量导航"
                                    isFullscreenAmap -> "全屏视觉"
                                    else -> "L3.1 视觉"
                                },
                                color = BizColors.TextSecondary,
                                fontSize = 13.sp,
                            )
                            CompactChip("流光金", selected = l31Prefs.colorTone == L31ColorTone.GOLD) {
                                Hub.setL31ColorTone(L31ColorTone.GOLD)
                            }
                            CompactChip("极光蓝", selected = l31Prefs.colorTone == L31ColorTone.BLUE) {
                                Hub.setL31ColorTone(L31ColorTone.BLUE)
                            }
                            Spacer(Modifier.width(6.dp))
                            Text("昼夜", color = BizColors.TextSecondary, fontSize = 13.sp)
                            CompactChip("自动", selected = l31Prefs.followVehicleDayNight) {
                                Hub.setL31DayNightMode(followVehicle = true)
                            }
                            CompactChip(
                                "日间",
                                selected = !l31Prefs.followVehicleDayNight && l31Prefs.manualDayMode,
                            ) {
                                Hub.setL31DayNightMode(followVehicle = false, manualDay = true)
                            }
                            CompactChip(
                                "夜间",
                                selected = !l31Prefs.followVehicleDayNight && !l31Prefs.manualDayMode,
                            ) {
                                Hub.setL31DayNightMode(followVehicle = false, manualDay = false)
                            }
                            Spacer(Modifier.width(6.dp))
                            Text("副舱", color = BizColors.TextSecondary, fontSize = 13.sp)
                            CompactChip("自动", selected = l31Prefs.subPanelMode == L31SubPanelMode.AUTO) {
                                Hub.setL31SubPanelMode(L31SubPanelMode.AUTO)
                            }
                            CompactChip("音乐", selected = l31Prefs.subPanelMode == L31SubPanelMode.MUSIC) {
                                Hub.setL31SubPanelMode(L31SubPanelMode.MUSIC)
                            }
                            CompactChip("行程", selected = l31Prefs.subPanelMode == L31SubPanelMode.TRIP) {
                                Hub.setL31SubPanelMode(L31SubPanelMode.TRIP)
                            }
                            CompactChip("胎压", selected = l31Prefs.subPanelMode == L31SubPanelMode.TPMS) {
                                Hub.setL31SubPanelMode(L31SubPanelMode.TPMS)
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isNavVector) {
                                Text("高德飞屏", color = BizColors.TextSecondary, fontSize = 13.sp)
                                BizPill(
                                    "矢量导航模式已自动关闭高德飞屏（零双屏负载）",
                                    fg = BizColors.Accent,
                                    bg = BizColors.AccentSoft,
                                    border = BizColors.Accent,
                                )
                                CompactChip(
                                    if (flyEnabled) "偏好:开" else "偏好:关",
                                    selected = flyEnabled,
                                ) {
                                    Hub.setFlyScreenEnabled(!flyEnabled)
                                }
                                CompactChip("重连飞屏", enabled = false) {
                                    Hub.reconnectFlyScreenNow()
                                }
                            } else {
                                val flyFg = when (flyDetail.state) {
                                    FlyState.LIVE -> BizColors.Ok
                                    FlyState.STARTING, FlyState.WAIT_FRAME -> BizColors.Accent
                                    FlyState.BACKOFF -> BizColors.Warn
                                    FlyState.OFF, FlyState.STOPPING -> BizColors.TextSecondary
                                }
                                val flyBg = when (flyDetail.state) {
                                    FlyState.LIVE -> BizColors.OkSoft
                                    FlyState.STARTING, FlyState.WAIT_FRAME -> BizColors.AccentSoft
                                    FlyState.BACKOFF -> BizColors.WarnSoft
                                    FlyState.OFF, FlyState.STOPPING -> BizColors.CardSub
                                }
                                val activeFlyProfile = flyDetail.observedProfile ?: flyDetail.requestedProfile
                                val profileLabel = when (activeFlyProfile) {
                                    FlyFrameProfile.EMBED_496X288 -> "EMBED 496×288"
                                    FlyFrameProfile.FULL_1280X480 -> "FULL 1280×480"
                                }
                                val flyPillText = buildString {
                                    append(flyDetail.summary)
                                    append(" · ")
                                    append(profileLabel)
                                    if (flyDetail.observedProfile != null &&
                                        flyDetail.observedProfile != flyDetail.requestedProfile
                                    ) {
                                        append("→")
                                        append(flyDetail.requestedProfile.wireToken)
                                    }
                                    append(" · ")
                                    append(String.format(Locale.US, "输出 %.1f FPS", link.outputFps))
                                }
                                Text("高德飞屏", color = BizColors.TextSecondary, fontSize = 13.sp)
                                BizPill(flyPillText, fg = flyFg, bg = flyBg, border = flyFg)
                                CompactChip(if (flyEnabled) "停用飞屏" else "启用飞屏", selected = flyEnabled) {
                                    Hub.setFlyScreenEnabled(!flyEnabled)
                                }
                                CompactChip("重连飞屏") {
                                    Hub.reconnectFlyScreenNow()
                                }
                            }
                            CompactChip("存原图") {
                                val captureName =
                                    when {
                                        isNavVector -> "amap_nav_vector_1280x480.png"
                                        isFullscreenAmap -> "fullscreen_amap_1280x480.png"
                                        else -> "l31_cluster_1280x480.png"
                                    }
                                scope.launch {
                                    val saved =
                                        withContext(Dispatchers.IO) {
                                            if (isNavVector) {
                                                Hub.dumpCurrentNavPreviewPng(captureName)
                                            } else {
                                                Hub.dumpLatestFramePng(captureName)
                                            }
                                        }
                                    notice(
                                        if (saved != null) "已保存原图：${saved.absolutePath}"
                                        else "保存原图失败：暂无可用仪表帧",
                                    )
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            val musicLabel = when {
                                music.bridgeAvailable && music.hasTrack -> music.title.ifBlank { "已连接" }
                                music.bridgeAvailable -> "已连接 · 无曲目"
                                music.unavailableReason == "signature_mismatch" -> "签名不匹配"
                                music.unavailableReason == "protocol_mismatch" -> "协议不匹配"
                                music.unavailableReason == "permission_denied" -> "权限被拒"
                                else -> "未连接"
                            }
                            val musicFg = when {
                                music.bridgeAvailable -> BizColors.Ok
                                music.unavailableReason == "signature_mismatch" ||
                                    music.unavailableReason == "permission_denied" -> BizColors.Danger
                                else -> BizColors.TextSecondary
                            }
                            val musicBg = when {
                                music.bridgeAvailable -> BizColors.OkSoft
                                music.unavailableReason == "signature_mismatch" ||
                                    music.unavailableReason == "permission_denied" -> BizColors.DangerSoft
                                else -> BizColors.CardSub
                            }
                            Text("音乐桥", color = BizColors.TextSecondary, fontSize = 13.sp)
                            BizPill(musicLabel, fg = musicFg, bg = musicBg, border = musicFg)
                            if (!music.bridgeAvailable) {
                                CompactChip("重连音乐") {
                                    Hub.reconnectMusicBridgeNow()
                                }
                            }
                        }
                        if (isFullscreenAmap) {
                            Row(
                                Modifier.fillMaxWidth().height(34.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ScrimAlphaSlider("顶栏背景", l31Prefs.fullscreenTopScrimAlphaPercent) {
                                    Hub.setFullscreenTopScrimAlphaPercent(it)
                                }
                                ScrimAlphaSlider("两侧背景", l31Prefs.fullscreenSideScrimAlphaPercent) {
                                    Hub.setFullscreenSideScrimAlphaPercent(it)
                                }
                                CompactChip("默认") { Hub.resetFullscreenScrimAlpha() }
                            }
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (link.port10010Connected && !link.vehicleFresh) Title("等待新车况，仪表暂停投屏")
                else if (
                    mode != ClusterOutputMode.FULL_THEME &&
                        layers.none { it.visible && it.alpha > 0 }
                )
                    Title("等待外部视频，收到新画面后自动恢复")
                else {
                    LivePreview(profile.width, profile.height)
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ClusterOutputMode.entries.forEach { option ->
                    Action(
                        listOf("全屏主题", "局部开窗", "HUD 叠加")[option.ordinal],
                        selected = mode == option,
                    ) {
                        if (option != ClusterOutputMode.FULL_THEME && layers.none { it.visible })
                            notice("请先在「设置 · 外部应用」接入视频")
                        else scope.launch(Dispatchers.IO) { Hub.setOutputMode(option) }
                    }
                }
                Spacer(Modifier.width(16.dp))
                Action(
                    if (link.allowDisp) "关闭全屏仪表投送" else "开启全屏仪表投送",
                    primary = !link.allowDisp,
                    enabled =
                        link.port10010Connected &&
                            link.animDone &&
                            (link.vehicleFresh || link.allowDisp),
                ) {
                    scope.launch(Dispatchers.IO) {
                        if (!link.allowDisp && mode != ClusterOutputMode.FULL_THEME) {
                            Hub.setOutputMode(ClusterOutputMode.FULL_THEME)
                        }
                        Hub.toggleGate(!link.allowDisp)
                    }
                }
            }
        }
    }
}

@Composable
private fun FullWidthNavPreviewContent(
    previewWidth: Int,
    previewHeight: Int,
    isolatedDemoBitmap: Bitmap?,
    navSnapshot: org.wulingcluster.sdk.ClusterNavSnapshot,
    demoPreset: NavDemoPreset,
    nowElapsedMs: Long,
    linkVehicleBlocked: Boolean,
    waitingExternalVideo: Boolean,
    onSelectDemo: (NavDemoPreset) -> Unit,
    onRequestSync: () -> Unit,
    onDumpPng: () -> Unit,
    onExit: () -> Unit,
) {
    val isDemo = demoPreset != NavDemoPreset.OFF
    val aspectRatio = previewWidth.toFloat() / previewHeight
    val diag = navSnapshot.diagnostics
    val (connFg, connBg) = when (diag.connectionState) {
        NavConnectionState.READY -> BizColors.Ok to BizColors.OkSoft
        NavConnectionState.BINDING, NavConnectionState.REGISTERING -> BizColors.Accent to BizColors.AccentSoft
        NavConnectionState.BACKOFF -> BizColors.Warn to BizColors.WarnSoft
        NavConnectionState.STOPPED -> BizColors.TextSecondary to BizColors.CardSub
    }
    val guide = navSnapshot.guide
    val roadText = guide?.curRoadName?.ifBlank { "-" } ?: "-"
    val nextDistText = formatNavDistance(guide?.segRemainDis ?: 0)
    val laneCount = if (navSnapshot.lanes?.enabled == true) navSnapshot.lanes?.items?.size ?: 0 else 0
    val lightText = formatTrafficLightSummary(navSnapshot.trafficLight, nowElapsedMs)
    val safetyText = navSnapshot.safetyAlert?.takeIf { it.isValidAt(nowElapsedMs) }?.let {
        formatNavDistance(it.distanceMeters)
    }
    val modeText = when (navSnapshot.mode) {
        NavMode.NAVIGATING -> "NAVIGATING"
        NavMode.CRUISE -> "CRUISE"
        NavMode.STANDBY -> "STANDBY"
    }
    val protoSummaryText = formatCoreProtocolSummary(diag.seenProtocolIds)

    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .border(1.dp, BizColors.Border, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (!isDemo) {
                if (linkVehicleBlocked) {
                    Title("等待新车况，仪表暂停投屏")
                } else if (waitingExternalVideo) {
                    Title("等待外部视频，收到新画面后自动恢复")
                } else {
                    LivePreview(previewWidth, previewHeight, fullResolution = true)
                }
            } else if (isolatedDemoBitmap != null && !isolatedDemoBitmap.isRecycled) {
                Image(
                    isolatedDemoBitmap.asImageBitmap(),
                    "本地演示仪表预览",
                    Modifier.aspectRatio(aspectRatio),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(
                    "正在生成本地 1280×480 演示帧…",
                    color = BizColors.TextSecondary,
                    fontSize = 16.sp,
                )
            }
            if (isDemo) {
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
        BizCard(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("官方高德 9.5", color = BizColors.TextSecondary, fontSize = 13.sp)
                    BizPill("AIDL ${diag.connectionState.name}", fg = connFg, bg = connBg, border = connFg)
                    BizPill("AIDL ${diag.aidlPackets} / 广播 ${diag.broadcastPackets}")
                    BizPill(protoSummaryText)
                    BizPill(
                        if (navSnapshot.isSimulation) "$modeText · 模拟" else modeText,
                        fg = if (navSnapshot.mode == NavMode.NAVIGATING) BizColors.Accent else BizColors.TextPrimary,
                        bg = if (navSnapshot.mode == NavMode.NAVIGATING) BizColors.AccentSoft else BizColors.CardSub,
                        border = if (navSnapshot.mode == NavMode.NAVIGATING) BizColors.Accent else BizColors.Border,
                    )
                    Text("路名 $roadText", color = BizColors.TextPrimary, fontSize = 13.sp, maxLines = 1)
                    Text("下转 $nextDistText", color = BizColors.TextPrimary, fontSize = 13.sp, maxLines = 1)
                    Text("车道 $laneCount", color = BizColors.TextPrimary, fontSize = 13.sp, maxLines = 1)
                    Text("红绿灯 $lightText", color = BizColors.TextPrimary, fontSize = 13.sp, maxLines = 1)
                    if (safetyText != null) {
                        Text("设施 $safetyText", color = BizColors.Warn, fontSize = 13.sp, maxLines = 1)
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CompactChip("官方9.5实时", selected = demoPreset == NavDemoPreset.OFF) {
                            onSelectDemo(NavDemoPreset.OFF)
                        }
                        CompactChip("演示:巡航", selected = demoPreset == NavDemoPreset.CRUISE) {
                            onSelectDemo(NavDemoPreset.CRUISE)
                        }
                        CompactChip("演示:城市导航", selected = demoPreset == NavDemoPreset.CITY_NAV) {
                            onSelectDemo(NavDemoPreset.CITY_NAV)
                        }
                        CompactChip("演示:城市左转", selected = demoPreset == NavDemoPreset.CITY_LEFT_TURN) {
                            onSelectDemo(NavDemoPreset.CITY_LEFT_TURN)
                        }
                        CompactChip("演示:左掉头", selected = demoPreset == NavDemoPreset.U_TURN_LEFT) {
                            onSelectDemo(NavDemoPreset.U_TURN_LEFT)
                        }
                        CompactChip("演示:右掉头", selected = demoPreset == NavDemoPreset.U_TURN_RIGHT) {
                            onSelectDemo(NavDemoPreset.U_TURN_RIGHT)
                        }
                        CompactChip("演示:8车道", selected = demoPreset == NavDemoPreset.MULTI_LANE_8) {
                            onSelectDemo(NavDemoPreset.MULTI_LANE_8)
                        }
                        CompactChip("演示:高速服务区", selected = demoPreset == NavDemoPreset.HIGHWAY_NAV) {
                            onSelectDemo(NavDemoPreset.HIGHWAY_NAV)
                        }
                        CompactChip("演示:巡航急弯", selected = demoPreset == NavDemoPreset.SAFETY_CRUISE) {
                            onSelectDemo(NavDemoPreset.SAFETY_CRUISE)
                        }
                        CompactChip("演示:16车道", selected = demoPreset == NavDemoPreset.COMPLEX_LANES_16) {
                            onSelectDemo(NavDemoPreset.COMPLEX_LANES_16)
                        }
                        CompactChip("演示:收费充电", selected = demoPreset == NavDemoPreset.TOLL_TUNNEL_CHARGE) {
                            onSelectDemo(NavDemoPreset.TOLL_TUNNEL_CHARGE)
                        }
                        CompactChip("演示:边界状态", selected = demoPreset == NavDemoPreset.EDGE_STATES) {
                            onSelectDemo(NavDemoPreset.EDGE_STATES)
                        }
                    }
                    CompactChip("主动拉取协议", click = onRequestSync)
                    CompactChip("存1280×480原图", click = onDumpPng)
                    CompactChip("退出全宽", click = onExit)
                }
            }
        }
    }
}

private val CORE_NAV_PROTOCOL_IDS = listOf(30407, 30424, 30425, 30426, 30435, 30005, 80189, 80105, 30200)

private fun formatTrafficLightSummary(
    light: NavTrafficLightData?,
    nowElapsedMs: Long,
): String {
    if (light == null || light.isExpiredAt(nowElapsedMs)) return "-"
    if (light.items.isNotEmpty()) {
        val parts = ArrayList<String>(light.items.size)
        for (i in 0 until light.items.size) {
            val item = light.items[i]
            val sec = light.itemRemainingSec(item, nowElapsedMs)
            if (item.status != 3 && sec <= 0) continue
            val dirPrefix = when (item.dir) {
                1 -> "左"
                2 -> "直"
                3 -> "右"
                4 -> "掉"
                else -> ""
            }
            val body = if (item.status == 3) "黄" else "${sec}s"
            parts.add("$dirPrefix$body")
        }
        return if (parts.isEmpty()) "-" else parts.joinToString("/")
    }
    if (light.status == 3) return "黄"
    val sec = light.effectiveLightRemainingSec(nowElapsedMs)
    return if (sec > 0) "${sec}s" else "-"
}

private fun formatCoreProtocolSummary(seenProtocolIds: List<Int>): String {
    if (seenProtocolIds.isEmpty()) return "协议 [-]"
    val uniqueSeen = seenProtocolIds.distinct()
    val seenSet = uniqueSeen.toHashSet()
    val coreMatched = CORE_NAV_PROTOCOL_IDS.filter { it in seenSet }.take(6)
    return if (coreMatched.isNotEmpty()) {
        "核心[${coreMatched.joinToString(",")}] 共${uniqueSeen.size}种"
    } else {
        "协议[${uniqueSeen.take(6).joinToString(",")}] 共${uniqueSeen.size}种"
    }
}

private fun formatNavDistance(meters: Int): String = when {
    meters <= 0 -> "-"
    meters >= 1000 -> String.format(Locale.US, "%.1fkm", meters / 1000f)
    else -> "${meters}m"
}

@Composable
private fun LivePreview(width: Int, height: Int, fullResolution: Boolean = false) {
    val bufferWidth = if (fullResolution) width else width / 2
    val bufferHeight = if (fullResolution) height else height / 2
    AndroidView(
        modifier =
            Modifier.aspectRatio(width.toFloat() / height)
                .clip(RoundedCornerShape(18.dp))
                .semantics { contentDescription = "车机合成预览" },
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener =
                    object : TextureView.SurfaceTextureListener {
                        private var output: OutputSurface? = null

                        override fun onSurfaceTextureAvailable(
                            texture: SurfaceTexture,
                            w: Int,
                            h: Int,
                        ) {
                            texture.setDefaultBufferSize(bufferWidth, bufferHeight)
                            output =
                                OutputSurface(texture).also { Hub.compositor.attachPreview(it) }
                        }

                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                            output?.let { Hub.compositor.detachPreview(it) }
                            output = null
                            return true
                        }

                        override fun onSurfaceTextureSizeChanged(
                            texture: SurfaceTexture,
                            w: Int,
                            h: Int,
                        ) {
                            texture.setDefaultBufferSize(bufferWidth, bufferHeight)
                        }

                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                    }
            }
        },
    )
}

@Composable
internal fun ThemeImage(
    pkg: ThemePackage,
    state: StandardVehicleState,
    modifier: Modifier,
    sampleVideo: Boolean = false,
) {
    val image by
        produceState<Bitmap?>(null, pkg, state, sampleVideo) {
            value =
                withContext(Dispatchers.Default) {
                    runCatching {
                            val m = pkg.manifest
                            val bmp =
                                Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888)
                            ThemeCanvasRenderer()
                                .preview(Canvas(bmp), pkg, state, sampleVideo = sampleVideo)
                            bmp
                        }
                        .getOrNull()
                }
        }
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        image?.let { Image(it.asImageBitmap(), pkg.manifest.name, Modifier.fillMaxSize()) }
    }
}

@Composable
private fun ThemeLibrary(back: () -> Unit, open: (ThemePackage, Boolean) -> Unit) {
    val themes by Hub.themes.collectAsState()
    val previous by Hub.previousThemeId.collectAsState()
    val active by Hub.activeTheme.collectAsState()
    var chosen by remember { mutableStateOf<ThemePackage?>(null) }
    var inspecting by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    var import by remember { mutableStateOf(false) }
    var dark by rememberSaveable { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val notice = rememberNotice()
    val repo = Hub.themeRepo
    val sample =
        remember(dark) {
            StandardVehicleState(
                themeDark = dark,
                speedKmh = 86,
                gear = "D",
                powerPct = 32,
                clockText = "09:21",
            )
        }
    fun job(block: () -> String) {
        scope.launch {
            notice(
                withContext(Dispatchers.IO) {
                    runCatching(block).getOrElse { "操作失败 · ${it.message}" }
                }
            )
        }
    }
    if (import)
        AssetPicker("themes", null, { import = false }) { src ->
            val pkg = Hub.importThemeFromStream(src)
            "已加入主题库 · ${pkg.manifest.name}"
        }
    Column {
        Bar {
            Action("‹ 首页", click = back)
            Title("我的主题")
            Action("＋ 空白主题", primary = true) {
                val p = Hub.platform.profile
                open(
                    ThemePackage(
                        ThemeManifest(
                            "",
                            "新主题",
                            modelId = p.id,
                            width = p.width,
                            height = p.height,
                        ),
                        emptyList(),
                    ),
                    true,
                )
            }
            Action("导入主题") { import = true }
            Action(if (dark) "夜间" else "日间") { dark = !dark }
            if (previous != null) {
                Action("回退上一版") {
                    val id = repo.previous()
                    val target = Hub.themes.value.find { it.manifest.id == id }
                    if (target == null) notice("上一版不可用")
                    else {
                        chosen = target
                        confirm = "回退"
                    }
                }
            }
        }
        LazyVerticalGrid(
            GridCells.Adaptive(360.dp),
            contentPadding = PaddingValues(24.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            items(themes, key = { it.manifest.id }) { pkg ->
                val m = pkg.manifest
                val using = active?.manifest?.id == m.id
                BizCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ThemeImage(
                            pkg,
                            sample,
                            Modifier.fillMaxWidth()
                                .aspectRatio(8f / 3)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { chosen = pkg },
                        )
                        Title(m.name)
                        Text(
                            (if (using) "使用中" else if (m.builtIn) "模板" else "我的主题") +
                                "   ·   ${m.width} × ${m.height}   ·   ${pkg.widgets.size} 节点",
                            color = BizColors.TextSecondary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Action(if (repo.protected(m.id)) "复制编辑" else "编辑", selected = true) {
                                open(pkg, false)
                            }
                            Action("预览与管理") { chosen = pkg }
                        }
                    }
                }
            }
        }
    }
    chosen?.let { pkg ->
        val id = pkg.manifest.id
        if (inspecting) {
            BakeDialog(pkg, sample) { inspecting = false }
        } else if (confirm.isNotBlank()) {
            val action = confirm
            Confirm(
                "$action · ${pkg.manifest.name}",
                if (action == "删除") "删除主题及其本地素材。" else "校验通过后切换，保留上一版。",
                {
                    confirm = ""
                    if (action == "回退") chosen = null
                },
            ) {
                chosen = null
                job {
                    if (action == "删除") {
                        check(repo.deleteTheme(id))
                        Hub.refreshThemes()
                        "已删除"
                    } else {
                        Hub.selectTheme(id, rollback = action == "回退")
                        "已应用 · ${pkg.manifest.name}"
                    }
                }
            }
        } else
            StudioDialog(pkg.manifest.name, { chosen = null }) {
                ThemeImage(pkg, sample, Modifier.fillMaxWidth().aspectRatio(8f / 3))
                Bar {
                    Action("应用", primary = true, enabled = active?.manifest?.id != id) {
                        confirm = "应用"
                    }
                    Action("复制") {
                        chosen = null
                        open(pkg, true)
                    }
                    Action("性能检查") { inspecting = true }
                    Action("导出") { job { "已导出 · ${Hub.exportThemeToExternal(id).absolutePath}" } }
                    Action("删除", enabled = !repo.protected(id)) { confirm = "删除" }
                }
            }
    }
}

@Composable
private fun SettingsHub(back: () -> Unit, top: Int, onTop: (Int) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val persist by Hub.persistEnabled.collectAsState()
    val splash by Hub.restoreSplash.collectAsState()
    val safetyOverlay by Hub.safetyOverlay.collectAsState()
    val debugOpenServers by Hub.debugOpenServersEnabled.collectAsState()
    Column {
        Bar {
            Action("‹ 首页", click = back)
            listOf("显示偏好", "外部应用", "车况数据", "连接诊断").forEachIndexed { i, name ->
                Action(name, selected = i == tab) { tab = i }
            }
        }
        when (tab) {
            1 -> VideoLayersScreen()
            2 -> DataBusScreen()
            3 -> SettingsScreen()
            else ->
                Column(
                    Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Toggle("上电恢复投屏", persist) { Hub.setPersistence(it, splash) }
                    Toggle("恢复时显示欢迎画面", splash) { Hub.setPersistence(persist, it) }
                    Toggle("开启本机调试端口 (127.0.0.1:10020 / 10021)", debugOpenServers) {
                        Hub.setDebugOpenServersEnabled(it)
                    }
                    Toggle("传统/V2 主题叠加 45 灯安全顶栏（L3.1/导航主题自带顶栏）", safetyOverlay) {
                        Hub.setSafetyOverlay(it)
                    }
                    Text("额外顶部留白 · $top dp", color = BizColors.TextPrimary)
                    Slider(
                        top.toFloat(),
                        { onTop(it.toInt()) },
                        valueRange = 0f..120f,
                        modifier = Modifier.widthIn(max = 480.dp),
                    )
                }
        }
    }
}
