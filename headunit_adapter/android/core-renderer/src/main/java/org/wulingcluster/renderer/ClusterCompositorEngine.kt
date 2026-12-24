package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.ThemeCanvasRenderer
import org.wulingcluster.theme.ThemePackage
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 30fps 仪表合成与编码推流主引擎：
 * 1. Layer 0-1：渲染当前激活的 .wctheme 资产主题（黑/白双模式 + 五分页 + 指示灯 + 平滑插值）
 * 2. Layer 2：叠入所有注册的第三方外部视频层（AIDL Surface + TCP WCV1）
 * 3. Layer 3：叠加安全置顶层（转向灯/车速/顶部告警，保证不被第三方视频遮挡）
 * 4. 原生 C++ 零拷贝 RGBA→NV21 + 系统 libjpeg-turbo 编码严格 Baseline SOF0 YUV420 (4:2:0) JPEG 推送到 10010
 */
class ClusterCompositorEngine(
    private val width: Int,
    private val height: Int,
    private val adapter: VehicleAdapter,
    private val videoManager: ExternalVideoManager,
    private val onPreviewFrame: (Bitmap) -> Unit,
    private val onStats: (encodeMs: Float, jpegKb: Float, compositedLayers: Int) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val themeRenderer = ThemeCanvasRenderer()
    private val activeThemeRef = AtomicReference<ThemePackage?>()
    private val outputModeRef = AtomicReference(ClusterOutputMode.FULL_THEME)

    @Volatile var targetFps: Int = 30
    @Volatile var jpegQuality: Int = 78
    @Volatile var hudThreshold: Int = 24
    @Volatile var showSafetyOverlay: Boolean = true
    @Volatile var showSlotGuidesInPreview: Boolean = false

    private var workerThread: Thread? = null
    private var frameCounter = 0L

    fun setTheme(theme: ThemePackage) {
        activeThemeRef.set(theme)
    }

    fun invalidateThemeAssets() {
        themeRenderer.clearCache()
    }

    fun setOutputMode(mode: ClusterOutputMode) {
        outputModeRef.set(mode)
        applySessionForMode(mode)
    }

    fun getOutputMode(): ClusterOutputMode = outputModeRef.get()

    private fun applySessionForMode(mode: ClusterOutputMode) {
        when (mode) {
            ClusterOutputMode.FULL_THEME -> {
                adapter.configureSession(0, 0, ClusterOutputMode.FULL_THEME)
            }
            ClusterOutputMode.OEM_PIP -> {
                val active = videoManager.firstActiveLayer()
                val slot = activeThemeRef.get()?.findVideoSlot("center")
                val x = ((active?.x ?: slot?.x ?: width / 4) and 0xFFFE).coerceIn(0, width - 32)
                val y = ((active?.y ?: slot?.y ?: height / 10) and 0xFFFE).coerceIn(0, height - 32)
                adapter.configureSession(x, y, ClusterOutputMode.OEM_PIP)
            }
            ClusterOutputMode.OEM_HUD -> {
                adapter.configureSession(0, 0, ClusterOutputMode.OEM_HUD, hudThreshold)
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({ runLoop() }, "ClusterCompositor30fps").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    fun stop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        themeRenderer.clearCache()
    }

    private fun runLoop() {
        val canvasBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val previewBitmap = Bitmap.createBitmap(width / 2, height / 2, Bitmap.Config.ARGB_8888)
        val mainCanvas = Canvas(canvasBitmap)
        val previewCanvas = Canvas(previewBitmap)
        val previewSrc = Rect(0, 0, width, height)
        val previewDst = Rect(0, 0, width / 2, height / 2)

        val nv21Buf = ByteArray(width * height * 3 / 2)
        val jpegBaos = ByteArrayOutputStream(96 * 1024)
        var lastPreviewMs = 0L
        var lastPingMs = 0L

        while (running.get()) {
            val frameStartNs = System.nanoTime()
            val frameBudgetMs = (1000L / targetFps.coerceIn(5, 30)).coerceAtLeast(33L)

            val theme = activeThemeRef.get()
            val state: StandardVehicleState = adapter.currentState()
            val mode = outputModeRef.get()

            var extLayers = 0
            if (theme != null) {
                when (mode) {
                    ClusterOutputMode.FULL_THEME -> {
                        mainCanvas.drawColor(Color.BLACK)
                        // Layer 0-1: 资产主题底图与仪表组件
                        themeRenderer.render(
                            canvas = mainCanvas,
                            theme = theme,
                            state = state,
                            safetyPassOnly = false,
                            showVideoSlotGuides = showSlotGuidesInPreview,
                        )
                        if (!showSafetyOverlay) themeRenderer.render(mainCanvas, theme, state, safetyPassOnly = true)
                        // Layer 2: 第三方外部视频层合成
                        extLayers = videoManager.compositeOnto(mainCanvas)
                        // Layer 3: 安全置顶层（转向灯/车速/顶部告警防遮挡）
                        if (showSafetyOverlay) {
                            themeRenderer.render(
                                canvas = mainCanvas,
                                theme = theme,
                                state = state,
                                safetyPassOnly = true,
                            )
                        }
                    }
                    ClusterOutputMode.OEM_PIP -> {
                        mainCanvas.drawColor(Color.BLACK)
                        extLayers = videoManager.compositeOnto(mainCanvas)
                    }
                    ClusterOutputMode.OEM_HUD -> {
                        mainCanvas.drawColor(Color.BLACK)
                        extLayers = videoManager.compositeOnto(mainCanvas)
                    }
                }
            } else {
                mainCanvas.drawColor(Color.BLACK)
            }

            // 推流编码（仅当 10010 会话就绪时编码推送，未连接时仍保持 UI 实时预览）
            val link = adapter.currentLink()
            if (link.animDone && (link.deviceInfo.screenWidth != width || link.deviceInfo.screenHeight != height)) {
                if (link.sessionReady) adapter.requestGate(false, false)
                Thread.sleep(100)
                continue
            }
            var encodeMs = 0f
            var jpegKb = 0f
            if (link.port10010Connected && link.allowDisp && link.animDone) {
                if (mode == ClusterOutputMode.OEM_PIP && link.sessionReady) {
                    val box = computeEncodeRegion(mode, theme)
                    adapter.configureSession(box[0], box[1], mode)
                }
                if (!link.sessionReady) {
                    applySessionForMode(mode)
                } else {
                    val encStartNs = System.nanoTime()
                    val (cropX, cropY, cropW, cropH) = computeEncodeRegion(mode, theme)
                    val ok = NativeYuvConverter.bitmapRgbaToNv21(canvasBitmap, cropX, cropY, cropW, cropH, nv21Buf)
                    if (ok) {
                        jpegBaos.reset()
                        val yuv = YuvImage(nv21Buf, ImageFormat.NV21, cropW, cropH, null)
                        yuv.compressToJpeg(Rect(0, 0, cropW, cropH), jpegQuality.coerceIn(50, 92), jpegBaos)
                        val jpegBytes = jpegBaos.toByteArray()
                        encodeMs = (System.nanoTime() - encStartNs) / 1_000_000f
                        jpegKb = jpegBytes.size / 1024f
                        val wantAck = (frameCounter % 90L == 0L)
                        adapter.sendVideoFrame(jpegBytes, wantAck = wantAck)
                        frameCounter++
                    }
                }
            } else if (link.port10010Connected && System.currentTimeMillis() - lastPingMs > 2000L) {
                lastPingMs = System.currentTimeMillis()
                adapter.sendPing()
            }

            // 节流刷新 App UI 镜像预览（~12 fps，降低 Compose 重绘压力）
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastPreviewMs >= 80L) {
                lastPreviewMs = nowMs
                previewCanvas.drawBitmap(canvasBitmap, previewSrc, previewDst, null)
                onPreviewFrame(previewBitmap.copy(Bitmap.Config.ARGB_8888, false))
                onStats(encodeMs, jpegKb, extLayers)
            }

            val elapsedMs = (System.nanoTime() - frameStartNs) / 1_000_000L
            val sleepMs = frameBudgetMs - elapsedMs
            if (sleepMs > 1L) {
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        canvasBitmap.recycle()
        previewBitmap.recycle()
    }

    private fun computeEncodeRegion(mode: ClusterOutputMode, theme: ThemePackage?): IntArray {
        if (mode != ClusterOutputMode.OEM_PIP) {
            return intArrayOf(0, 0, width, height)
        }
        val active = videoManager.firstActiveLayer()
        val slot = theme?.findVideoSlot("center")
        val x = ((active?.x ?: slot?.x ?: width / 4) and 0xFFFE).coerceIn(0, width - 32)
        val y = ((active?.y ?: slot?.y ?: height / 10) and 0xFFFE).coerceIn(0, height - 32)
        val rawW = (active?.width ?: slot?.width ?: width / 2).coerceAtMost(width - x)
        val rawH = (active?.height ?: slot?.height ?: height * 4 / 5).coerceAtMost(height - y)
        // 对齐 16 像素（符合实车硬解最佳规范）
        val w = (rawW and 0xFFF0).coerceAtLeast(32)
        val h = (rawH and 0xFFF0).coerceAtLeast(32)
        return intArrayOf(x, y, w, h)
    }
}
