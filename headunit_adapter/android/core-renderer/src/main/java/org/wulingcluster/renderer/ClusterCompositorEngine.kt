package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.ThemeCanvasRenderer
import org.wulingcluster.theme.ThemePackage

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
    }

    fun getOutputMode(): ClusterOutputMode = outputModeRef.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread =
            Thread({ runLoop() }, "ClusterCompositor30fps").apply {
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
        var lastGeneration: Long? = null

        while (running.get()) {
            val frameStartNs = System.nanoTime()
            val frameBudgetMs = (1000L / targetFps.coerceIn(5, 30)).coerceAtLeast(33L)

            val theme = activeThemeRef.get()
            val sample = adapter.currentSample()
            val state = sample?.state ?: StandardVehicleState()
            val resetMotion = lastGeneration != sample?.generation
            lastGeneration = sample?.generation
            videoManager.expireStalledLayers()
            val mode = outputModeRef.get()

            // Use the geometry that was actually drawn, including a moving top video layer.
            mainCanvas.drawColor(Color.BLACK)
            val fullTheme = theme?.takeIf { mode == ClusterOutputMode.FULL_THEME }
            if (fullTheme != null) {
                themeRenderer.render(
                    mainCanvas,
                    fullTheme,
                    state,
                    safetyPassOnly = false,
                    showVideoSlotGuides = showSlotGuidesInPreview,
                    frozen = resetMotion,
                )
                if (!showSafetyOverlay)
                    themeRenderer.render(mainCanvas, fullTheme, state, safetyPassOnly = true)
            }
            val drawn = videoManager.compositeOnto(mainCanvas)
            if (fullTheme != null && showSafetyOverlay) {
                themeRenderer.render(mainCanvas, fullTheme, state, safetyPassOnly = true)
            }

            val link = adapter.currentLink()
            val window =
                when (mode) {
                    ClusterOutputMode.FULL_THEME ->
                        fullTheme?.let { VideoWindow(mode, 0, 0, width, height) }
                    ClusterOutputMode.OEM_PIP -> drawn.top?.let { videoManager.pipWindow(it) }
                    ClusterOutputMode.OEM_HUD ->
                        drawn.top?.let { VideoWindow(mode, 0, 0, width, height, hudThreshold) }
                }
            var encodeMs = 0f
            var jpegKb = 0f
            if (
                sample == null ||
                    window == null ||
                    !link.animDone ||
                    link.deviceInfo.screenWidth != width ||
                    link.deviceInfo.screenHeight != height
            ) {
                // No source: leave the factory display unobstructed. The next valid source can
                // resume.
                adapter.stopSession()
            } else if (mode == outputModeRef.get() && theme === activeThemeRef.get()) {
                val session = adapter.prepareSession(window, sample)
                if (session != null) {
                    val encStartNs = System.nanoTime()
                    val ok =
                        NativeYuvConverter.bitmapRgbaToNv21(
                            canvasBitmap,
                            window.x,
                            window.y,
                            window.width,
                            window.height,
                            nv21Buf,
                        )
                    if (ok) {
                        jpegBaos.reset()
                        val yuv =
                            YuvImage(nv21Buf, ImageFormat.NV21, window.width, window.height, null)
                        val encoded =
                            yuv.compressToJpeg(
                                Rect(0, 0, window.width, window.height),
                                jpegQuality.coerceIn(50, 92),
                                jpegBaos,
                            )
                        if (
                            encoded &&
                                mode == outputModeRef.get() &&
                                theme === activeThemeRef.get() &&
                                (mode == ClusterOutputMode.FULL_THEME ||
                                    videoManager.stillActive(drawn))
                        ) {
                            val bytes = jpegBaos.toByteArray()
                            encodeMs = (System.nanoTime() - encStartNs) / 1_000_000f
                            jpegKb = bytes.size / 1024f
                            adapter.sendVideoFrame(
                                session,
                                sample,
                                bytes,
                                wantAck = frameCounter++ % 90L == 0L,
                            )
                        }
                    }
                }
            }

            // 节流刷新 App UI 镜像预览（~12 fps，降低 Compose 重绘压力）
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastPreviewMs >= 80L) {
                lastPreviewMs = nowMs
                previewCanvas.drawBitmap(canvasBitmap, previewSrc, previewDst, null)
                onPreviewFrame(previewBitmap.copy(Bitmap.Config.ARGB_8888, false))
                onStats(encodeMs, jpegKb, drawn.count)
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
}
