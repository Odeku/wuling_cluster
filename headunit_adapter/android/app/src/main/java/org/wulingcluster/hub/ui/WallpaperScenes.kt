package org.wulingcluster.hub.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import org.wulingcluster.theme.WallpaperRule
import org.wulingcluster.theme.WallpaperStyle

private val mainScenes = listOf("default", "day", "night", "charging", "parked", "driving", "navigation", "cruise")
private val modes = listOf("eco", "eco_plus", "normal", "sport")

@Composable
private fun Swatch(root: String, style: WallpaperStyle?) {
    val shape = RoundedCornerShape(6.dp)
    Box(Modifier.size(80.dp, 52.dp).clip(shape).background(BizColors.Bg), contentAlignment = Alignment.Center) {
        when (style?.kind) {
            "image", "video" -> {
                val path = if (style.kind == "video") style.poster else style.asset
                if (path.isNotBlank()) AssetThumb(File(root, path), false)
                if (style.kind == "video") Text(" MP4 ", Modifier.align(Alignment.BottomStart)
                    .background(BizColors.Bg), fontSize = 11.sp, color = BizColors.Accent)
            }
            "solid", "gradient" -> {
                val first = Color(android.graphics.Color.parseColor(style.color))
                val last = if (style.kind == "solid") first else Color(android.graphics.Color.parseColor(style.endColor))
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(first, last))))
            }
            else -> Text("＋", fontSize = 22.sp, color = BizColors.TextSecondary)
        }
    }
}

private fun WallpaperRule.description() = when {
    styles.size > 1 -> "轮播 ${styles.size} 项 · ${intervalSeconds} 秒"
    style.kind == "video" -> if (style.loop) "视频 · 循环" else "视频 · 单次"
    style.kind == "image" -> "图片"
    style.kind == "solid" -> "纯色"
    else -> "渐变"
}

@Composable
internal fun SceneCards(
    draft: WallpaperDraft, root: String, pick: (String) -> Unit, adjust: (String) -> Unit, advanced: () -> Unit,
) {
    var more by remember { mutableStateOf(false) }
    Action("批量选图或视频 · 分配场景 / 轮播", Modifier.fillMaxWidth(), primary = true) { pick("") }
    Text("点右侧选素材，点缩略图调节画面。", color = BizColors.TextSecondary, fontSize = 14.sp)
    val dayNight = draft.configured("day") != null && draft.configured("night") != null
    val scenes = mainScenes + modes + wallpaperConditions.keys.filter { '+' in it && (more || draft.configured(it) != null) }
    for (key in scenes) {
        if (key == "charging") Title("车辆状态")
        if (key == "eco") Title("驾驶模式")
        val rule = draft.configured(key)
        val active = draft.key == key
        val shape = RoundedCornerShape(10.dp)
        val fallback = when {
            key == "default" -> "保留原背景"
            key == "day" || key == "night" -> if (draft.configured("default") != null) "跟随默认" else "使用原背景"
            else -> "未单独设置"
        }
        Row(Modifier.fillMaxWidth().clip(shape)
            .background(if (active) BizColors.AccentSoft else BizColors.Rail)
            .clickable { if (rule == null) pick(key) else adjust(key) }
            .padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Swatch(root, rule?.style)
            Column(Modifier.weight(1f)) {
                Text(wallpaperConditions.getValue(key), color = if (active) BizColors.Accent else BizColors.TextPrimary)
                Text(rule?.description() ?: fallback, color = BizColors.TextSecondary, fontSize = 13.sp)
            }
            Action(if (rule == null) "设置" else "更换") { pick(key) }
        }
        if (key == "default" && dayNight) {
            Text("白天和夜间已单独设置，优先显示各自的壁纸。",
                fontSize = 14.sp, color = BizColors.Warn)
            if (rule != null) {
                var confirm by remember { mutableStateOf(false) }
                Action("白天和夜间都用默认壁纸", Modifier.fillMaxWidth()) { confirm = true }
                if (confirm) Confirm("使用默认壁纸？", "清除白天和夜间的单独设置，保留车辆状态和驾驶模式。", { confirm = false }) {
                    draft.select("default")
                    draft.shareAcrossDayAndNight()
                }
            }
        }
        if (key == "sport") Action(if (more) "收起更多场景" else "更多场景 · 例如充电时的夜间壁纸",
            Modifier.fillMaxWidth()) { more = !more }
    }
    Action("高级设置 · 场景优先级", Modifier.fillMaxWidth(), click = advanced)
}

/** Selected in one transaction so undo never leaves a half-assigned day/night pair. */
internal fun initialTargets(count: Int, target: String): List<String> {
    if (target.isEmpty() && count == 2) return listOf("day", "night")
    val first = target.ifEmpty { "default" }
    val second = when (first) {
        "day" -> "night"
        "night" -> "day"
        "parked" -> "driving"
        "driving" -> "parked"
        else -> ""
    }
    // Do not guess which driving modes or vehicle states a large batch should overwrite.
    return List(count) { if (it == 0) first else if (it == 1) second else "" }
}

internal fun groupMedia(targets: List<String>, media: List<WallpaperStyle>): Map<String, List<WallpaperStyle>> {
    require(targets.size == media.size && targets.all { it in wallpaperConditions })
    return media.indices.groupBy({ targets[it] }, { media[it] })
}

@Composable
internal fun AssignMedia(
    root: String, draft: WallpaperDraft, picked: List<WallpaperStyle>, target: String, close: () -> Unit,
    apply: (Map<String, List<WallpaperStyle>>) -> Unit,
) {
    var distribute by remember { mutableStateOf(picked.size == 1 || (target.isEmpty() && picked.size == 2)) }
    val targets = remember { initialTargets(picked.size, target).toMutableStateList() }
    var shared by remember { mutableStateOf(target.ifEmpty { "default" }) }
    val destinations = if (distribute) targets.toList() else List(picked.size) { shared }
    val complete = destinations.all { it.isNotEmpty() }
    val groups = if (complete) groupMedia(destinations, picked) else emptyMap()
    val changes = groups.keys.filter { draft.configured(it) != null }
    val current = draft.configured(shared)
    var append by remember(shared, distribute) { mutableStateOf(false) }
    StudioDialog("为 ${picked.size} 项素材选择使用场景", close) {
        if (picked.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("分别设置场景", Modifier.weight(1f), selected = distribute) { distribute = true }
            Action("在同一场景轮播", Modifier.weight(1f), selected = !distribute) { distribute = false }
        }
        key(distribute) {
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!distribute) item {
                    Pick("使用场景", shared, wallpaperConditions) { shared = it }
                    if (current != null && current.style.asset.isNotEmpty() &&
                        current.styles.size + picked.size <= WallpaperRule.MAX_ITEMS) {
                        Toggle("保留原有 ${current.styles.size} 项，接着轮播", append) { append = it }
                    }
                }
                item {
                    Text(if (picked.size == 1) "点场景名称选择这张壁纸何时显示。"
                        else if (distribute) "同一场景选多项会自动轮播。点场景名称可以改分配。"
                        else "按选择顺序循环切换。可以在「画面」调整间隔和顺序。",
                        fontSize = 14.sp, color = BizColors.TextSecondary)
                }
                itemsIndexed(picked) { i, media ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("${i + 1}", color = BizColors.TextSecondary)
                        Swatch(root, media)
                        if (distribute) Box(Modifier.weight(1f)) {
                            Pick("用于", targets[i], wallpaperConditions + ("" to "请选择")) { targets[i] = it }
                        } else Text(if (media.kind == "video") "视频" else "图片")
                    }
                }
            }
        }
        if (changes.isNotEmpty() && !append) Text(
            "将替换 " + changes.joinToString("、") { wallpaperConditions.getValue(it) } + " 的已有画面，可撤销。",
            fontSize = 14.sp, color = BizColors.Warn, maxLines = 2)
        Action(if (!complete) "还有 ${destinations.count { it.isEmpty() }} 项待分配"
            else if (distribute) "确认分配" else "确认轮播",
            Modifier.fillMaxWidth(), enabled = complete, primary = true) {
            apply(if (append && !distribute && current != null) mapOf(shared to current.styles + picked) else groups)
        }
    }
}

@Composable
internal fun PlaylistControls(draft: WallpaperDraft, root: String, add: () -> Unit) {
    val rule = draft.rule
    if (rule.styles.size > 1) {
        val intervals = (listOf(5, 10, 15, 30, 60, 120, 300, 600, 1800, 3600) + rule.intervalSeconds)
            .distinct().sorted().associate { it.toString() to if (it % 60 == 0) "${it / 60} 分钟" else "$it 秒" }
        Pick("每项显示", rule.intervalSeconds.toString(), intervals) { draft.interval(it.toInt()) }
        Text("按顺序循环，视频到时也会切换。点缩略图单独调节。", fontSize = 14.sp, color = BizColors.TextSecondary)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            rule.styles.forEachIndexed { i, media ->
                Column(Modifier.clickable { draft.selectItem(i) }
                    .background(if (draft.item == i) BizColors.AccentSoft else BizColors.Rail).padding(5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Swatch(root, media)
                    Text(if (draft.item == i) "正在调节 ${i + 1}" else "第 ${i + 1} 项",
                        fontSize = 13.sp, color = if (draft.item == i) BizColors.Accent else BizColors.TextSecondary)
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Action("前移", enabled = draft.item > 0) { draft.moveItem(-1) }
            Action("后移", enabled = draft.item < rule.styles.lastIndex) { draft.moveItem(1) }
            Action("移除此项") { draft.removeItem() }
        }
    }
    if (draft.style.asset.isNotEmpty() && rule.styles.size < WallpaperRule.MAX_ITEMS) {
        Action("＋ 添加到轮播", Modifier.fillMaxWidth(), click = add)
    }
}
