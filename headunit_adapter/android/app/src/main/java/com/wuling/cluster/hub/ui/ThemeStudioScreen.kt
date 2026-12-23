package com.wuling.cluster.hub.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wuling.cluster.hub.ClusterHubRuntime
import com.wuling.cluster.theme.ThemeCanvasRenderer
import com.wuling.cluster.theme.ThemePackage
import com.wuling.cluster.theme.ThemeWidget

/**
 * 阶段 4：资产主题库与可视化主题编辑器
 * - 左侧：主题包管理（切换、克隆、导入 .wctheme.zip、导出 .wctheme.zip、删除）
 * - 右侧：1280×480 交互式拖拽画布 + 组件属性面板（背景/图标图片替换、坐标尺寸微调、显隐、安全置顶、视频槽位编辑）
 */
@Composable
fun ThemeStudioScreen() {
    val context = LocalContext.current
    val themes by ClusterHubRuntime.themes.collectAsState()
    val activeTheme by ClusterHubRuntime.activeTheme.collectAsState()
    val vehicle by ClusterHubRuntime.vehicle.collectAsState()

    var editingTheme by remember { mutableStateOf(activeTheme) }
    var selectedWidgetId by remember { mutableStateOf(activeTheme?.widgets?.firstOrNull()?.id) }
    var statusTip by remember { mutableStateOf("") }
    var previewDarkOverride by remember { mutableStateOf<Boolean?>(null) }
    var canvasBoxSize by remember { mutableStateOf(IntSize(1, 1)) }
    var assetReplaceDark by remember { mutableStateOf(true) }

    val editorRenderer = remember { ThemeCanvasRenderer() }

    LaunchedEffect(activeTheme?.manifest?.id) {
        if (editingTheme == null && activeTheme != null) {
            editingTheme = activeTheme
            selectedWidgetId = activeTheme?.widgets?.firstOrNull()?.id
        }
    }

    // 导入 .wctheme.zip 文件选择器
    val importZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    val imported = ClusterHubRuntime.importThemeFromStream(inp)
                    editingTheme = imported
                    selectedWidgetId = imported.widgets.firstOrNull()?.id
                    statusTip = "已导入主题包：${imported.manifest.name}"
                }
            }.onFailure { e -> statusTip = "导入失败：${e.message}" }
        }
    }

    // 替换单个组件的背景或图标图片
    val replaceImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val cur = editingTheme ?: return@rememberLauncherForActivityResult
        val wid = selectedWidgetId ?: return@rememberLauncherForActivityResult
        if (uri != null) {
            runCatching {
                val editable = ensureEditable(cur)
                val relPath = context.contentResolver.openInputStream(uri)?.use { inp ->
                    ClusterHubRuntime.themeRepo.importAssetIntoTheme(editable.manifest.id, "asset.png", inp)
                } ?: return@runCatching
                val nextWidgets = editable.widgets.map { w ->
                    if (w.id != wid) w
                    else if (assetReplaceDark) w.copy(assetDark = relPath) else w.copy(assetLight = relPath)
                }
                val saved = ClusterHubRuntime.saveAndApplyTheme(editable.copy(widgets = nextWidgets))
                editorRenderer.clearCache()
                editingTheme = saved
                statusTip = "已替换 ${if (assetReplaceDark) "夜间" else "白天"} 资产图：$relPath"
            }.onFailure { e -> statusTip = "替换图片失败：${e.message}" }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 左栏：主题资产库（320dp）
        BizCard(modifier = Modifier.width(340.dp).fillMaxHeight()) {
            Column(modifier = Modifier.padding(16.dp).fillMaxSize()) {
                Text("资产主题库 (.wctheme)", color = BizColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text("支持 1:1 原车复刻主题及任意自定义包", color = BizColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    BizPrimaryButton(
                        text = "+ 导入主题包",
                        onClick = { importZipLauncher.launch("application/zip") },
                        modifier = Modifier.weight(1f),
                    )
                    BizOutlineButton(
                        text = "扫描本地",
                        onClick = {
                            ClusterHubRuntime.autoImportSideLoadedThemes()
                            ClusterHubRuntime.refreshThemes()
                            statusTip = "已重新扫描 /sdcard/WulingCluster/themes"
                        },
                    )
                }

                Spacer(Modifier.height(12.dp))

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(themes, key = { it.manifest.id }) { pkg ->
                        val isActive = pkg.manifest.id == activeTheme?.manifest?.id
                        val isEditing = pkg.manifest.id == editingTheme?.manifest?.id
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isEditing) BizColors.AccentSoft else BizColors.CardSub)
                                .border(1.dp, if (isActive) BizColors.Accent else BizColors.Border, RoundedCornerShape(12.dp))
                                .clickable {
                                    editingTheme = pkg
                                    selectedWidgetId = pkg.widgets.firstOrNull()?.id
                                }
                                .padding(12.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        pkg.manifest.name,
                                        color = BizColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isActive) {
                                        BizPill("使用中", fg = BizColors.Ok, bg = BizColors.OkSoft, border = BizColors.Ok)
                                    }
                                }
                                Text(
                                    pkg.manifest.description.ifBlank { "${pkg.manifest.width}×${pkg.manifest.height} · ${pkg.widgets.size} 组件" },
                                    color = BizColors.TextSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 2,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    BizOutlineButton("启用", active = isActive, onClick = {
                                        ClusterHubRuntime.selectTheme(pkg.manifest.id)
                                        editingTheme = pkg
                                    })
                                    BizOutlineButton("克隆", onClick = {
                                        val cloned = ClusterHubRuntime.themeRepo.cloneTheme(pkg.manifest.id, "${pkg.manifest.name} 自定义")
                                        ClusterHubRuntime.refreshThemes()
                                        ClusterHubRuntime.selectTheme(cloned.manifest.id)
                                        editingTheme = cloned
                                        selectedWidgetId = cloned.widgets.firstOrNull()?.id
                                        statusTip = "已克隆可编辑主题：${cloned.manifest.name}"
                                    })
                                    BizOutlineButton("导出", onClick = {
                                        val f = ClusterHubRuntime.exportThemeToExternal(pkg.manifest.id)
                                        statusTip = "已导出：${f.name}"
                                    })
                                    if (!pkg.manifest.builtIn) {
                                        BizOutlineButton("删", onClick = {
                                            ClusterHubRuntime.themeRepo.deleteTheme(pkg.manifest.id)
                                            ClusterHubRuntime.refreshThemes()
                                            editingTheme = ClusterHubRuntime.activeTheme.value
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 右栏：可视化主题编辑器
        val curTheme = editingTheme
        BizCard(modifier = Modifier.weight(1f).fillMaxHeight()) {
            if (curTheme == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("请在左侧选择一个主题开始编辑", color = BizColors.TextSecondary)
                }
            } else {
                val previewState = vehicle.copy(themeDark = previewDarkOverride ?: vehicle.themeDark)
                val selectedWidget = curTheme.widgets.firstOrNull { it.id == selectedWidgetId }

                // 实时渲染编辑预览画布
                val editorBmp = remember(curTheme, previewState, selectedWidgetId) {
                    Bitmap.createBitmap(1280, 480, Bitmap.Config.ARGB_8888).also { bmp ->
                        val c = Canvas(bmp)
                        editorRenderer.render(
                            canvas = c,
                            theme = curTheme,
                            state = previewState,
                            safetyPassOnly = false,
                            showVideoSlotGuides = true,
                            selectedWidgetId = selectedWidgetId,
                        )
                        editorRenderer.render(
                            canvas = c,
                            theme = curTheme,
                            state = previewState,
                            safetyPassOnly = true,
                            showVideoSlotGuides = true,
                            selectedWidgetId = selectedWidgetId,
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 编辑器顶栏
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                "可视化编辑器 · ${curTheme.manifest.name}",
                                color = BizColors.TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                statusTip.ifBlank { "直接点击或拖拽画布内组件即可调整位置（保存内置主题时将自动生成个人副本）" },
                                color = BizColors.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BizOutlineButton(
                                text = if (previewState.themeDark) "预览: 夜间黑" else "预览: 白天白",
                                onClick = { previewDarkOverride = !previewState.themeDark },
                            )
                            BizPrimaryButton(
                                text = "保存并应用到仪表",
                                onClick = {
                                    val editable = ensureEditable(curTheme)
                                    val saved = ClusterHubRuntime.saveAndApplyTheme(editable)
                                    editorRenderer.clearCache()
                                    editingTheme = saved
                                    statusTip = "已保存并实时推送到仪表：${saved.manifest.name}"
                                },
                            )
                        }
                    }

                    // 交互式拖拽画布 (1280x480)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1280f / 480f)
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, BizColors.Border, RoundedCornerShape(10.dp))
                            .onSizeChanged { canvasBoxSize = it }
                            .pointerInput(curTheme.manifest.id, curTheme.widgets.size) {
                                detectTapGestures { offset ->
                                    val sx = 1280f / canvasBoxSize.width.coerceAtLeast(1)
                                    val sy = 480f / canvasBoxSize.height.coerceAtLeast(1)
                                    val tx = (offset.x * sx).toInt()
                                    val ty = (offset.y * sy).toInt()
                                    val hit = curTheme.widgets
                                        .filter { it.visible }
                                        .sortedByDescending { it.zIndex }
                                        .firstOrNull { tx in it.x..(it.x + it.width) && ty in it.y..(it.y + it.height) }
                                    if (hit != null) selectedWidgetId = hit.id
                                }
                            }
                            .pointerInput(curTheme.manifest.id, selectedWidgetId) {
                                detectDragGestures { change, dragAmount ->
                                    val wid = selectedWidgetId ?: return@detectDragGestures
                                    change.consume()
                                    val sx = 1280f / canvasBoxSize.width.coerceAtLeast(1)
                                    val sy = 480f / canvasBoxSize.height.coerceAtLeast(1)
                                    val dx = (dragAmount.x * sx).toInt()
                                    val dy = (dragAmount.y * sy).toInt()
                                    val latest = editingTheme ?: return@detectDragGestures
                                    val updated = latest.widgets.map { w ->
                                        if (w.id != wid) w
                                        else w.copy(
                                            x = (w.x + dx).coerceIn(0, (1280 - w.width).coerceAtLeast(0)),
                                            y = (w.y + dy).coerceIn(0, (480 - w.height).coerceAtLeast(0)),
                                        )
                                    }
                                    editingTheme = latest.copy(widgets = updated)
                                }
                            },
                    ) {
                        Image(
                            bitmap = editorBmp.asImageBitmap(),
                            contentDescription = "主题编辑画布",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.FillBounds,
                        )
                    }

                    // 下部：左组件列表 + 右精细属性编辑
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        // 组件列表
                        LazyColumn(
                            modifier = Modifier
                                .width(260.dp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(10.dp))
                                .background(BizColors.CardSub)
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(curTheme.widgets, key = { it.id }) { w ->
                                val sel = w.id == selectedWidgetId
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (sel) BizColors.AccentSoft else Color.Transparent)
                                        .clickable { selectedWidgetId = w.id }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        w.label,
                                        color = if (sel) Color.White else BizColors.TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                    Text(w.type.name, color = BizColors.TextSecondary, fontSize = 10.sp)
                                }
                            }
                        }

                        // 组件属性面板
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(10.dp))
                                .background(BizColors.CardSub)
                                .verticalScroll(rememberScrollState())
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (selectedWidget == null) {
                                Text("点击组件以编辑坐标、尺寸、图标与样式", color = BizColors.TextSecondary)
                            } else {
                                fun mutateWidget(block: (ThemeWidget) -> ThemeWidget) {
                                    val next = curTheme.widgets.map { if (it.id == selectedWidget.id) block(it) else it }
                                    editingTheme = curTheme.copy(widgets = next)
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${selectedWidget.label} (${selectedWidget.type.name})",
                                        color = BizColors.TextPrimary,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        BizOutlineButton("替换夜间图", onClick = {
                                            assetReplaceDark = true
                                            replaceImageLauncher.launch("image/*")
                                        })
                                        BizOutlineButton("替换白天图", onClick = {
                                            assetReplaceDark = false
                                            replaceImageLauncher.launch("image/*")
                                        })
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    EditorSlider("X 坐标", selectedWidget.x, 0, 1240, Modifier.weight(1f)) { v ->
                                        mutateWidget { it.copy(x = v) }
                                    }
                                    EditorSlider("Y 坐标", selectedWidget.y, 0, 460, Modifier.weight(1f)) { v ->
                                        mutateWidget { it.copy(y = v) }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    EditorSlider("宽度 W", selectedWidget.width, 16, 1280, Modifier.weight(1f)) { v ->
                                        mutateWidget { it.copy(width = v) }
                                    }
                                    EditorSlider("高度 H", selectedWidget.height, 16, 480, Modifier.weight(1f)) { v ->
                                        mutateWidget { it.copy(height = v) }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    EditorSlider("层级 Z", selectedWidget.zIndex, 0, 60, Modifier.weight(1f)) { v ->
                                        mutateWidget { it.copy(zIndex = v) }
                                    }
                                    EditorSlider("字号 / 圆角", selectedWidget.fontSize.toInt(), 10, 96, Modifier.weight(1f)) { v ->
                                        mutateWidget { it.copy(fontSize = v.toFloat()) }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("显示组件", color = BizColors.TextPrimary, fontSize = 13.sp)
                                        Spacer(Modifier.width(8.dp))
                                        Switch(checked = selectedWidget.visible, onCheckedChange = { v -> mutateWidget { it.copy(visible = v) } })
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("安全置顶（高于外部视频）", color = BizColors.TextPrimary, fontSize = 13.sp)
                                        Spacer(Modifier.width(8.dp))
                                        Switch(checked = selectedWidget.topSafety, onCheckedChange = { v -> mutateWidget { it.copy(topSafety = v) } })
                                    }
                                }

                                // 快捷商务配色点选
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("强调色:", color = BizColors.TextSecondary, fontSize = 12.sp)
                                    listOf("#2E73EA", "#18A979", "#E67E22", "#DC4446", "#E8EDF4", "#8D9DB4").forEach { hex ->
                                        Box(
                                            modifier = Modifier
                                                .width(26.dp)
                                                .height(26.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(Color(android.graphics.Color.parseColor(hex)))
                                                .border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                                                .clickable { mutateWidget { it.copy(accentColor = hex, colorDark = hex) } },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ensureEditable(pkg: ThemePackage): ThemePackage {
    return if (pkg.manifest.builtIn || pkg.rootDirPath.isEmpty()) {
        val cloned = ClusterHubRuntime.themeRepo.cloneTheme(pkg.manifest.id, "${pkg.manifest.name} (已编辑)")
        cloned.copy(widgets = pkg.widgets)
    } else {
        pkg
    }
}

@Composable
private fun EditorSlider(
    label: String,
    value: Int,
    minVal: Int,
    maxVal: Int,
    modifier: Modifier = Modifier,
    onChange: (Int) -> Unit,
) {
    Column(modifier = modifier) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = BizColors.TextSecondary, fontSize = 12.sp)
            Text("$value", color = BizColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloat().coerceIn(minVal.toFloat(), maxVal.toFloat()),
            onValueChange = { onChange(it.toInt()) },
            valueRange = minVal.toFloat()..maxVal.toFloat(),
            colors = SliderDefaults.colors(thumbColor = BizColors.Accent, activeTrackColor = BizColors.Accent),
        )
    }
}
