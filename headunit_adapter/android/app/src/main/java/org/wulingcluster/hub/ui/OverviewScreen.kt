package org.wulingcluster.hub.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.SurfaceTexture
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
import kotlinx.coroutines.*
import org.wulingcluster.hub.ClusterHubRuntime as Hub
import org.wulingcluster.protocol.ClusterOutputMode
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
private fun OverviewScreen(
    library: () -> Unit,
    settings: () -> Unit,
    edit: (ThemePackage) -> Unit,
) {
    val active by Hub.activeTheme.collectAsState()
    val link by Hub.link.collectAsState()
    val mode by Hub.outputMode.collectAsState()
    val layers by Hub.videoLayers.collectAsState()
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
    val scope = rememberCoroutineScope()
    val notice = rememberNotice()
    val profile = Hub.platform.profile
    val status =
        when {
            !link.port10010Connected -> "等待仪表"
            !link.animDone -> "仪表启动中"
            !link.vehicleFresh -> "车况失效 · 已暂停投屏"
            mode != ClusterOutputMode.FULL_THEME && layers.none { it.spec.visible && it.spec.alpha > 0 } ->
                "等待视频 · 原车仪表"
            link.dispMode == 1 -> "欢迎画面"
            link.dispMode in 2..4 -> "投屏中"
            else -> "原车仪表"
        }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(BizColors.Rail).padding(22.dp, 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Title(link.deviceInfo.displayName, Modifier.weight(1f))
            Text(status, color = BizColors.Accent)
            Action("设置", click = settings)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 36.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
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
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (link.port10010Connected && !link.vehicleFresh) Title("等待新车况，仪表暂停投屏")
                else if (
                    mode != ClusterOutputMode.FULL_THEME &&
                        layers.none { it.spec.visible && it.spec.alpha > 0 }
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
                        if (option != ClusterOutputMode.FULL_THEME && layers.none { it.spec.visible })
                            notice("请先在「设置 · 外部应用」接入视频")
                        else scope.launch(Dispatchers.IO) { Hub.setOutputMode(option) }
                    }
                }
                Spacer(Modifier.width(16.dp))
                Action(
                    if (link.allowDisp) "恢复原车仪表" else "开启投屏",
                    enabled =
                        link.port10010Connected &&
                            link.animDone &&
                            (link.vehicleFresh || link.allowDisp),
                ) {
                    scope.launch(Dispatchers.IO) { Hub.toggleGate(!link.allowDisp) }
                }
            }
        }
    }
}

@Composable
private fun LivePreview(width: Int, height: Int) {
    val bufferWidth = width / 2
    val bufferHeight = height / 2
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
    val safety by Hub.safetyOverlay.collectAsState()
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
                    Toggle("车速和告警显示在普通视频上方", safety) { Hub.setSafetyOverlay(it) }
                    Text("顶层视频始终显示在车速和告警上方，不受此开关影响。", color = BizColors.TextSecondary)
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
