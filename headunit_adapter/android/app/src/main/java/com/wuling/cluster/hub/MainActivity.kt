package com.wuling.cluster.hub

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wuling.cluster.hub.ui.BizColors
import com.wuling.cluster.hub.ui.BizPill
import com.wuling.cluster.hub.ui.BusinessClusterTheme
import com.wuling.cluster.hub.ui.DataBusScreen
import com.wuling.cluster.hub.ui.OverviewScreen
import com.wuling.cluster.hub.ui.SettingsScreen
import com.wuling.cluster.hub.ui.ThemeStudioScreen
import com.wuling.cluster.hub.ui.VideoLayersScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startClusterHubService()
        setContent {
            BusinessClusterTheme {
                HubRootShell()
            }
        }
    }

    private fun startClusterHubService() {
        val intent = Intent(this, ClusterHubService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}

@Composable
private fun HubRootShell() {
    var tab by remember { mutableIntStateOf(0) }
    val link by ClusterHubRuntime.link.collectAsState()
    val layers by ClusterHubRuntime.videoLayers.collectAsState()

    val navItems = listOf(
        "仪表总览",
        "主题工坊与编辑",
        "视频合成层 (${layers.size})",
        "开放数据总线",
        "系统与诊断",
    )

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(BizColors.Bg)
            .padding(start = 88.dp, top = 64.dp),
    ) {
        // 简约商务左侧导航栏
        Column(
            modifier = Modifier
                .width(236.dp)
                .fillMaxHeight()
                .background(BizColors.Rail)
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Spacer(Modifier.height(6.dp))
                Text("Wuling Cluster", color = BizColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text("液晶仪表聚合基座", color = BizColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(26.dp))

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    navItems.forEachIndexed { idx, label ->
                        val active = tab == idx
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) BizColors.AccentSoft else Color.Transparent)
                                .border(1.dp, if (active) BizColors.Accent else Color.Transparent, RoundedCornerShape(10.dp))
                                .clickable { tab = idx }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = label,
                                color = if (active) Color.White else BizColors.TextSecondary,
                                fontSize = 14.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }

            // 底部精简设备状态卡
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(BizColors.Card)
                    .border(1.dp, BizColors.Border, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(link.deviceInfo.displayName, color = BizColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BizPill(
                        text = if (link.port10010Connected) "10010 在线" else "10010 等待",
                        fg = if (link.port10010Connected) BizColors.Ok else BizColors.TextSecondary,
                        bg = if (link.port10010Connected) BizColors.OkSoft else BizColors.CardSub,
                        border = if (link.port10010Connected) BizColors.Ok else BizColors.Border,
                    )
                    BizPill(
                        text = if (link.port10011Connected) "10011" else "10011-",
                        fg = if (link.port10011Connected) BizColors.Ok else BizColors.TextSecondary,
                        bg = if (link.port10011Connected) BizColors.OkSoft else BizColors.CardSub,
                        border = if (link.port10011Connected) BizColors.Ok else BizColors.Border,
                    )
                }
            }
        }

        // 竖向分隔线
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(BizColors.Border),
        )

        // 右侧内容主区
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            when (tab) {
                0 -> OverviewScreen(onOpenThemeEditor = { tab = 1 })
                1 -> ThemeStudioScreen()
                2 -> VideoLayersScreen()
                3 -> DataBusScreen()
                else -> SettingsScreen()
            }
        }
    }
}
