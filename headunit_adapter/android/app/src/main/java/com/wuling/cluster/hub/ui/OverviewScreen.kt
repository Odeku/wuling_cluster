package com.wuling.cluster.hub.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wuling.cluster.hub.ClusterHubRuntime
import com.wuling.cluster.protocol.ClusterOutputMode

@Composable
fun OverviewScreen(onOpenThemeEditor: () -> Unit) {
    val link by ClusterHubRuntime.link.collectAsState()
    val vehicle by ClusterHubRuntime.vehicle.collectAsState()
    val activeTheme by ClusterHubRuntime.activeTheme.collectAsState()
    val outputMode by ClusterHubRuntime.outputMode.collectAsState()
    val preview by ClusterHubRuntime.previewBitmap.collectAsState()
    val stats by ClusterHubRuntime.renderStats.collectAsState()
    val videoLayers by ClusterHubRuntime.videoLayers.collectAsState()
    val subscribers by ClusterHubRuntime.subscriberNames.collectAsState()
    val wsCount by ClusterHubRuntime.wsClientCount.collectAsState()
    val persistEnabled by ClusterHubRuntime.persistEnabled.collectAsState()
    val restoreSplash by ClusterHubRuntime.restoreSplash.collectAsState()
    val safetyOverlay by ClusterHubRuntime.safetyOverlay.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 顶部实时仪表镜像 + 商务主控区
        BizCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "实时仪表合成输出镜像",
                            color = BizColors.TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${link.deviceInfo.screenWidth}×${link.deviceInfo.screenHeight} · Baseline YUV420 · 编码 ${"%.1f".format(stats.encodeMs)} ms · ${"%.1f".format(stats.jpegKb)} KB",
                            color = BizColors.TextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BizPill(
                            text = if (link.sessionReady) "推流中 ${"%.1f".format(link.outputFps)} fps" else "待机预览",
                            fg = if (link.sessionReady) BizColors.Ok else BizColors.TextSecondary,
                            bg = if (link.sessionReady) BizColors.OkSoft else BizColors.CardSub,
                            border = if (link.sessionReady) BizColors.Ok else BizColors.Border,
                        )
                        BizPill(text = "外部视频层: ${stats.activeVideoLayers}")
                    }
                }

                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    // 1280x480 实时预览画布
                    Box(
                        modifier = Modifier
                            .weight(1.75f)
                            .aspectRatio(1280f / 480f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black)
                            .border(1.dp, BizColors.Border, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = preview
                        if (bmp != null && !bmp.isRecycled) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "实时仪表画面",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.FillBounds,
                            )
                        } else {
                            Text("渲染引擎初始化中...", color = BizColors.TextSecondary, fontSize = 14.sp)
                        }
                    }

                    // 右侧主控列
                    Column(
                        modifier = Modifier.weight(0.85f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(BizColors.CardSub)
                                .border(1.dp, BizColors.Border, RoundedCornerShape(10.dp))
                                .padding(12.dp),
                        ) {
                            Column {
                                Text("当前仪表主题", color = BizColors.TextSecondary, fontSize = 12.sp)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = activeTheme?.manifest?.name ?: "默认主题",
                                    color = BizColors.TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "机型: ${link.deviceInfo.modelId} · ${if (vehicle.themeDark) "夜间深色" else "白天浅色"}",
                                    color = BizColors.TextSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            BizPrimaryButton(
                                text = if (link.allowDisp) "关闭仪表投屏" else "开启仪表投屏",
                                containerColor = if (link.allowDisp) BizColors.Danger else BizColors.Accent,
                                onClick = { ClusterHubRuntime.toggleGate(!link.allowDisp) },
                                modifier = Modifier.weight(1f),
                            )
                            BizOutlineButton(
                                text = "编辑主题",
                                onClick = onOpenThemeEditor,
                                active = true,
                            )
                        }

                        // 输出模式切换
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("输出合成模式", color = BizColors.TextSecondary, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ClusterOutputMode.entries.forEach { mode ->
                                    BizOutlineButton(
                                        text = when (mode) {
                                            ClusterOutputMode.FULL_THEME -> "全屏主题"
                                            ClusterOutputMode.OEM_PIP -> "局部开窗"
                                            ClusterOutputMode.OEM_HUD -> "HUD抠底"
                                        },
                                        active = outputMode == mode,
                                        onClick = { ClusterHubRuntime.setOutputMode(mode) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }

                        // 关键开关
                        SwitchRow("上电自动恢复 + 2秒水印", persistEnabled) {
                            ClusterHubRuntime.setPersistence(it, restoreSplash)
                        }
                        SwitchRow("转向/车速安全置顶护栏", safetyOverlay) {
                            ClusterHubRuntime.setSafetyOverlay(it)
                        }
                    }
                }
            }
        }

        // 下半部分 3 张商务信息概览卡
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BizCard(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("外部视频合成层", color = BizColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("开放接口：AIDL Surface / TCP 10020", color = BizColors.TextSecondary, fontSize = 12.sp)
                    if (videoLayers.isEmpty()) {
                        Text("暂无外部应用注入视频，当前仅渲染仪表主题基底。", color = BizColors.TextSecondary, fontSize = 13.sp)
                    } else {
                        videoLayers.take(3).forEach { sp ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(BizColors.CardSub)
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column {
                                    Text(sp.title.ifBlank { sp.layerId }, color = BizColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                    Text("(${sp.x},${sp.y}) ${sp.width}×${sp.height} · Z=${sp.zIndex}", color = BizColors.TextSecondary, fontSize = 11.sp)
                                }
                                BizPill(if (sp.visible) "显示中" else "隐藏", fg = BizColors.Ok, bg = BizColors.OkSoft, border = BizColors.Ok)
                            }
                        }
                    }
                }
            }

            BizCard(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("开放车身数据总线", color = BizColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("只读开放：AIDL 订阅 / WS :10021", color = BizColors.TextSecondary, fontSize = 12.sp)
                    KeyVal("AIDL 订阅应用", "${subscribers.size} 个")
                    KeyVal("WebSocket 客户端", "$wsCount 个")
                    KeyVal("机型识别来源", link.deviceInfo.detectedBy)
                    if (subscribers.isNotEmpty()) {
                        Text(subscribers.joinToString(" · "), color = BizColors.Accent, fontSize = 12.sp)
                    }
                }
            }

            BizCard(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("实时车况速览", color = BizColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("同步自 10011 通道（≤ 50 ms）", color = BizColors.TextSecondary, fontSize = 12.sp)
                    KeyVal("车速 / 挡位", "${vehicle.speedKmh} km/h  ·  ${vehicle.gear} 挡")
                    KeyVal("功率 / 电量", "${vehicle.powerKw} kW (${vehicle.powerPct}%)  ·  SOC ${vehicle.soc}%")
                    KeyVal("纯电 / 燃油续航", "${vehicle.evRangeKm} km / ${vehicle.fuelRangeKm} km")
                    KeyVal("当前分页 / 指示灯", "Page ${vehicle.curPage}  ·  ${vehicle.activeLamps.size} 项激活")
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = BizColors.TextPrimary, fontSize = 13.sp)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = BizColors.Accent),
        )
    }
}

@Composable
internal fun KeyVal(k: String, v: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(k, color = BizColors.TextSecondary, fontSize = 13.sp)
        Spacer(Modifier.width(8.dp))
        Text(v, color = BizColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
