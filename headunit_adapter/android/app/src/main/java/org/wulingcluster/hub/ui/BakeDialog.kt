package org.wulingcluster.hub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.wulingcluster.hub.ClusterHubRuntime
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.BakeReport
import org.wulingcluster.theme.ThemePackage

@Composable
internal fun BakeDialog(doc: ThemePackage, sample: StandardVehicleState, close: () -> Unit) {
    // Capture once on opening. Editor preview creates fresh array fields on every read.
    val snapshot = remember(doc) { sample }
    val result by
        produceState<Result<BakeReport>?>(null, doc) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching { ClusterHubRuntime.themeRepo.diagnose(doc, snapshot) }
                }
        }
    StudioDialog("性能检查", close) {
        val pending = result
        if (pending == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Spacer(Modifier.width(14.dp))
                Text("正在分析主题图层和素材")
            }
            return@StudioDialog
        }
        val report =
            pending.getOrElse {
                Text(it.message ?: "主题检查失败，请检查素材和节点设置。", color = BizColors.Warn)
                return@StudioDialog
            }
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val mode = if (snapshot.themeDark) "夜间" else "日间"
                Text(
                    "${doc.manifest.name}   ·   第 ${snapshot.curPage} 页   ·   $mode   ·   模拟 ${snapshot.gear} 挡",
                    Modifier.weight(1f),
                    color = BizColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val status =
                    when {
                        report.issues.isNotEmpty() -> "需检查"
                        report.cacheHit -> "已复用缓存"
                        else -> "已分析"
                    }
                BizPill(status, if (report.issues.isEmpty()) BizColors.Accent else BizColors.Warn)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                        "全部节点" to report.total,
                        "当前可见" to report.visible,
                        "并入底图" to report.baked,
                        "单独绘制" to report.live,
                    )
                    .forEach { (title, value) ->
                        Column(
                            Modifier.weight(1f)
                                .background(BizColors.CardSub, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text(title, color = BizColors.TextSecondary, fontSize = 14.sp)
                            Text(
                                value.toString(),
                                color = BizColors.Accent,
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
            }
            val inactive =
                report.total -
                    report.groups -
                    report.slots -
                    report.removed -
                    report.covered -
                    report.visible
            KeyVal("不参与本次绘制", "分组 ${report.groups}   视频槽 ${report.slots}   其他页或未触发 $inactive")
            KeyVal("运行时精简", "已剔除 ${report.removed} 项   本页遮挡 ${report.covered} 项")
            KeyVal(
                "单独绘制中",
                "高频 ${report.highFrequency} 项   事件 ${report.events} 项   安全置顶 ${report.safety} 项",
            )
            KeyVal("固定底弧", "${report.tracks} 条已并入底图")
            fun mib(bytes: Long) = String.format(Locale.ROOT, "%.2f MiB", bytes / 1048576.0)
            KeyVal(
                "画布 ${report.width} × ${report.height}",
                "图片约 ${mib(report.imageBytes)}   底图 ${mib(report.backdropBytes)}",
            )
            Text(
                "按模拟车况计算，单独绘制的节点只在相关区域变化时重画。图片按解码尺寸估算，不含视频、编码和系统内存。",
                color = BizColors.TextSecondary,
                fontSize = 14.sp,
            )
            if (report.issues.isEmpty() && report.notes.isEmpty()) {
                Text("当前未发现需处理的节点或大图。", color = BizColors.Accent)
            } else {
                Text("检查结果", color = BizColors.TextPrimary, fontWeight = FontWeight.Bold)
                for (issue in report.issues) Text(issue, color = BizColors.Warn)
                var limit by remember(report) { mutableIntStateOf(24) }
                for (note in report.notes.take(limit)) Text(note, color = BizColors.TextSecondary)
                if (report.notes.size > limit)
                    Action("查看更多 · 剩余 ${report.notes.size-limit} 项") { limit += 24 }
            }
        }
    }
}
