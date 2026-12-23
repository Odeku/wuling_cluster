package com.wuling.cluster.demo

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wuling.cluster.sdk.ClusterHubClient
import com.wuling.cluster.sdk.ClusterTopics
import com.wuling.cluster.sdk.IClusterDataService
import com.wuling.cluster.sdk.IClusterVideoService
import com.wuling.cluster.sdk.LayerSpec
import com.wuling.cluster.sdk.StandardVehicleState
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.sin

/**
 * 独立第三方应用示例（独立 APK，进程与基座完全隔离）：
 * 1. 通过 ClusterHubClient.connectData() 订阅归一化车况、故障灯与方向盘分页键事件；
 * 2. 通过 ClusterHubClient.connectVideo() 申请零拷贝 Android Surface，30fps 绘制模拟导航画面并实时调整位置/大小/透明度。
 */
class DemoClientActivity : ComponentActivity() {

    private lateinit var hubClient: ClusterHubClient
    private val streaming = AtomicBoolean(false)
    private var drawThread: Thread? = null
    @Volatile private var activeSurface: Surface? = null

    private var dataConnected by mutableStateOf(false)
    private var videoConnected by mutableStateOf(false)
    private var vehicleState by mutableStateOf(StandardVehicleState())
    private var lastPageEvent by mutableStateOf("尚未收到方向盘分页键")
    private var isInjecting by mutableStateOf(false)
    private var sentFrames by mutableIntStateOf(0)

    private var layerX by mutableIntStateOf(320)
    private var layerY by mutableIntStateOf(48)
    private var layerW by mutableIntStateOf(640)
    private var layerH by mutableIntStateOf(384)
    private var layerAlpha by mutableFloatStateOf(0.96f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val autoStream = intent?.getBooleanExtra("auto_stream", false) ?: false

        hubClient = ClusterHubClient(this)
        hubClient.connectData(
            topicMask = ClusterTopics.ALL,
            maxHz = 15,
            listener = object : ClusterHubClient.DataListener {
                override fun onConnected(service: IClusterDataService) {
                    dataConnected = true
                    Log.i(TAG, "AIDL DataService connected")
                }

                override fun onDisconnected() {
                    dataConnected = false
                }

                override fun onVehicleState(state: StandardVehicleState) {
                    vehicleState = state
                }

                override fun onPageKey(prevPage: Int, newPage: Int, direction: Int) {
                    val dir = if (direction > 0) "下翻" else "上翻"
                    lastPageEvent = "分页键: $prevPage -> $newPage ($dir)"
                    Log.i(TAG, lastPageEvent)
                }
            },
        )

        hubClient.connectVideo(object : ClusterHubClient.VideoListener {
            override fun onConnected(service: IClusterVideoService) {
                videoConnected = true
                Log.i(TAG, "AIDL VideoService connected")
                if (autoStream && !isInjecting) {
                    startVideoInjection()
                }
            }

            override fun onDisconnected() {
                videoConnected = false
                stopVideoInjection()
            }
        })

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                DemoScreen()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVideoInjection()
        hubClient.disconnectAll()
    }

    private fun currentSpec() = LayerSpec(
        layerId = "demo_nav_layer",
        title = "第三方导航演示 (AIDL)",
        x = layerX,
        y = layerY,
        width = layerW,
        height = layerH,
        zIndex = 20,
        alpha = layerAlpha,
        cornerRadius = 16f,
        slotName = "",
        visible = true,
    )

    private fun startVideoInjection() {
        val surface = hubClient.openVideoLayer(currentSpec()) ?: run {
            Log.e(TAG, "openVideoLayer returned null")
            return
        }
        activeSurface = surface
        streaming.set(true)
        isInjecting = true
        sentFrames = 0

        drawThread = Thread({
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val roadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = Typeface.DEFAULT_BOLD
            }
            val path = Path()
            var idx = 0

            while (streaming.get()) {
                val sf = activeSurface ?: break
                if (!sf.isValid) break
                try {
                    val canvas = sf.lockCanvas(null)
                    val w = canvas.width.toFloat()
                    val h = canvas.height.toFloat()

                    // 深色商务地图底
                    canvas.drawColor(Color.parseColor("#0D1829"))
                    roadPaint.color = Color.parseColor("#1D304D")
                    roadPaint.strokeWidth = 6f
                    val scroll = (idx * 3) % 64
                    var gx = 32f
                    while (gx < w) {
                        canvas.drawLine(gx, 0f, gx - 36f, h, roadPaint)
                        gx += 64f
                    }
                    var gy = scroll.toFloat()
                    while (gy < h) {
                        canvas.drawLine(0f, gy, w, gy + 14f, roadPaint)
                        gy += 64f
                    }

                    // 动态主路线
                    path.reset()
                    val sway = sin(idx * 0.05) * 34f
                    path.moveTo(w * 0.5f, h)
                    path.quadTo(w * 0.5f + sway.toFloat(), h * 0.55f, w * 0.65f, 0f)
                    roadPaint.color = Color.parseColor("#1E6AE1")
                    roadPaint.strokeWidth = 18f
                    canvas.drawPath(path, roadPaint)
                    roadPaint.color = Color.parseColor("#56B4FF")
                    roadPaint.strokeWidth = 8f
                    canvas.drawPath(path, roadPaint)

                    // 自车箭头
                    val cx = w * 0.5f + (sway * 0.35f).toFloat()
                    val cy = h * 0.66f
                    bgPaint.color = Color.parseColor("#22D3EE")
                    canvas.drawCircle(cx, cy, 14f, bgPaint)

                    // 顶部导航引导卡（联动基座实时车速与电量！）
                    val st = vehicleState
                    bgPaint.color = Color.parseColor("#DC0B1320")
                    canvas.drawRoundRect(RectF(16f, 14f, w - 16f, 76f), 12f, 12f, bgPaint)
                    textPaint.textSize = 22f
                    textPaint.color = Color.WHITE
                    canvas.drawText("↗ 260 m 后右转 · 第三方导航合成层", 32f, 44f, textPaint)
                    textPaint.textSize = 14f
                    textPaint.color = Color.parseColor("#7DD3FC")
                    canvas.drawText(
                        "联动基座数据: ${st.speedKmh} km/h · ${st.gear}挡 · SOC ${st.soc}% · Frame #$idx",
                        32f,
                        66f,
                        textPaint,
                    )

                    sf.unlockCanvasAndPost(canvas)
                    idx++
                    if (idx % 10 == 0) sentFrames = idx
                } catch (_: Exception) {
                    break
                }
                try {
                    Thread.sleep(33)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "DemoSurfaceProducer").apply { start() }
    }

    private fun stopVideoInjection() {
        streaming.set(false)
        isInjecting = false
        drawThread?.interrupt()
        drawThread = null
        activeSurface = null
        hubClient.closeVideoLayer("demo_nav_layer")
    }

    private fun pushLayerUpdate() {
        if (isInjecting) {
            hubClient.updateVideoLayer(currentSpec())
        }
    }

    @Composable
    private fun DemoScreen() {
        ComposeSurface(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF0E1117))) {
            Column(
                modifier = Modifier.fillMaxSize().padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("五菱仪表开放协议 · 独立第三方 Demo App", fontSize = 24.sp)
                Text(
                    "AIDL 数据通道: ${if (dataConnected) "已连接" else "未连接"}  |  " +
                        "AIDL 视频通道: ${if (videoConnected) "已连接" else "未连接"}  |  已推送帧: $sentFrames",
                    fontSize = 14.sp,
                )
                Text(
                    "实时车况回调: 车型=${vehicleState.modelId}, 车速=${vehicleState.speedKmh} km/h, " +
                        "挡位=${vehicleState.gear}, SOC=${vehicleState.soc}%, 故障灯=${vehicleState.activeLamps.size} 项",
                    fontSize = 15.sp,
                )
                Text(lastPageEvent, fontSize = 14.sp)

                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Button(
                        enabled = videoConnected,
                        onClick = { if (isInjecting) stopVideoInjection() else startVideoInjection() },
                    ) {
                        Text(if (isInjecting) "停止外部视频合成" else "注入 AIDL Surface 视频层")
                    }
                    Button(
                        enabled = isInjecting,
                        onClick = {
                            layerX = 320; layerY = 48; layerW = 640; layerH = 384; layerAlpha = 0.96f
                            pushLayerUpdate()
                        },
                    ) {
                        Text("居中 640×384")
                    }
                    Button(
                        enabled = isInjecting,
                        onClick = {
                            layerX = 220; layerY = 28; layerW = 840; layerH = 424; layerAlpha = 0.92f
                            pushLayerUpdate()
                        },
                    ) {
                        Text("宽屏 840×424")
                    }
                }

                Spacer(Modifier.height(6.dp))
                Text("动态微调坐标 X=$layerX, Y=$layerY, 透明度=${(layerAlpha * 100).toInt()}%", fontSize = 14.sp)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("X 坐标 ($layerX)")
                        Slider(value = layerX.toFloat(), onValueChange = { layerX = it.toInt(); pushLayerUpdate() }, valueRange = 0f..640f)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Y 坐标 ($layerY)")
                        Slider(value = layerY.toFloat(), onValueChange = { layerY = it.toInt(); pushLayerUpdate() }, valueRange = 0f..160f)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("透明度 (${(layerAlpha * 100).toInt()}%)")
                        Slider(value = layerAlpha, onValueChange = { layerAlpha = it; pushLayerUpdate() }, valueRange = 0.25f..1.0f)
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "ClusterDemoClient"
    }
}
