package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.protocol.VehicleSample
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.LiveScene
import org.wulingcluster.theme.ThemeCanvasRenderer
import org.wulingcluster.theme.ThemePackage

/** One owner for drawing, JPEG output and watchdog renewal. No queue of stale images. */
class ClusterCompositorEngine(
    private val width: Int,
    private val height: Int,
    private val adapter: VehicleAdapter,
    private val videoManager: ExternalVideoManager,
    private val onPreviewFrame: (Bitmap) -> Unit,
    private val onStats: (RenderStats) -> Unit,
) {
    @Volatile private var theme: ThemePackage? = null
    @Volatile private var mode = ClusterOutputMode.FULL_THEME
    @Volatile private var worker: Thread? = null
    @Volatile private var previewVisible = false
    private val inputs = AtomicInteger()

    @Volatile
    var targetFps = 30
        set(value) {
            field = value.coerceIn(5, 30)
            wake()
        }

    @Volatile
    var jpegQuality = 78
        set(value) {
            field = value.coerceIn(50, 92)
            wake()
        }

    @Volatile
    var hudThreshold = 24
        set(value) {
            field = value
            wake()
        }

    @Volatile
    var showSafetyOverlay = true
        set(value) {
            field = value
            wake()
        }

    fun setTheme(value: ThemePackage) {
        theme = value
        wake()
    }

    fun setOutputMode(value: ClusterOutputMode) {
        mode = value
        wake()
    }

    fun setPreviewVisible(visible: Boolean) {
        previewVisible = visible
        wake()
    }

    fun onVehicleSample() {
        inputs.incrementAndGet()
        wake()
    }

    // unpark retains a permit even when an event arrives just before the worker parks.
    fun wake() {
        LockSupport.unpark(worker)
    }

    @Synchronized
    fun start() {
        if (worker != null) return
        inputs.set(0)
        videoManager.onFrameAvailable = ::wake
        val thread = Thread({ Worker().run() }, "ClusterCompositor")
        thread.priority = Thread.MAX_PRIORITY - 1
        worker = thread
        thread.start()
    }

    @Synchronized
    fun stop() {
        videoManager.onFrameAvailable = {}
        val thread = worker
        worker = null
        LockSupport.unpark(thread)
    }

    private class JpegBuffer : ByteArrayOutputStream(96 * 1024) {
        val bytes
            get() = buf
    }

    private inner class Worker {
        private val thread = Thread.currentThread()
        private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(bitmap)
        private val preview = Bitmap.createBitmap(width / 2, height / 2, Bitmap.Config.ARGB_8888)
        private val previewCanvas = Canvas(preview)
        private val previewDst = Rect(0, 0, width / 2, height / 2)
        private val nv21 = ByteArray(width * height * 3 / 2)
        private val jpeg = JpegBuffer()
        private val renderer = ThemeCanvasRenderer()
        private val stats = Performance(inputs, SystemClock.elapsedRealtime())
        private val delivery = FrameSchedule()
        private val placeholder = StandardVehicleState()
        private var live: LiveScene? = null
        private var generation: Long? = null
        private var lastMode: ClusterOutputMode? = null
        private var lastSafety = false
        private var videoRevision = -1L
        private var drawn = ExternalVideoManager.DrawnLayers(0, null, null)
        private var nextFrame = 0L
        private var nextPreview = 0L
        private var pendingPreview = false
        private var previewing = false
        private var sentFrames = 0L

        fun run() {
            try {
                while (worker === thread) {
                    val now = SystemClock.elapsedRealtime()
                    if (now >= stats.deadline) onStats(stats.sample(now))
                    val expiry = videoManager.expireStalledLayers(now)
                    val deadline = minOf(expiry, stats.deadline, tick(now))
                    val delay = deadline - SystemClock.elapsedRealtime()
                    if (delay > 0 && worker === thread) LockSupport.parkNanos(delay * 1_000_000L)
                }
            } finally {
                renderer.clearCache()
                bitmap.recycle()
                preview.recycle()
            }
        }

        private fun tick(now: Long): Long {
            val sample = adapter.currentSample()
            val link = adapter.currentLink()
            val sending =
                sample != null &&
                    link.vehicleFresh &&
                    link.port10010Connected &&
                    link.animDone &&
                    link.allowDisp &&
                    link.deviceInfo.screenWidth == width &&
                    link.deviceInfo.screenHeight == height
            val previewWanted = previewVisible && (!link.port10010Connected || sample != null)
            if (!sending) {
                delivery.invalidate()
                if (link.sessionReady) adapter.stopSession()
            }
            if (previewWanted != previewing) {
                previewing = previewWanted
                pendingPreview = previewWanted
                nextPreview = 0L
            }
            if (!sending && !previewWanted) {
                lastMode = null
                nextFrame = 0L
                return Long.MAX_VALUE
            }
            if (now < nextFrame) return nextFrame

            val currentMode = mode
            val safety = showSafetyOverlay
            val active = theme
            val full = active?.takeIf { currentMode == ClusterOutputMode.FULL_THEME }
            val state = sample?.state ?: placeholder
            val reset =
                lastMode != currentMode || generation != sample?.generation || live?.theme !== full
            if (live?.theme !== full) {
                renderer.clearCache()
                live = full?.let(::LiveScene)
            }
            val scene = live
            val changed = scene?.update(state, now, reset) == true
            val revision = videoManager.revision
            val interval = if (sending) 1000L / targetFps else 100L
            if (changed || reset || lastSafety != safety || videoRevision != revision) {
                val begin = System.nanoTime()
                if (scene != null) {
                    renderer.renderLive(canvas, scene, state, safety = false)
                    if (!safety) renderer.renderLive(canvas, scene, state, safety = true)
                } else canvas.drawColor(Color.BLACK)
                drawn = videoManager.compositeOnto(canvas)
                if (scene != null && safety)
                    renderer.renderLive(canvas, scene, state, safety = true)
                stats.draw(System.nanoTime() - begin)
                videoRevision = revision
                lastMode = currentMode
                lastSafety = safety
                generation = sample?.generation
                delivery.invalidate()
                pendingPreview = previewWanted
                nextFrame = now + interval
            }

            var next = scene?.nextBlink ?: Long.MAX_VALUE
            if (scene?.moving == true) next = minOf(next, now + interval)
            if (sending && sample != null && active === theme && currentMode == mode) {
                val window =
                    when (currentMode) {
                        ClusterOutputMode.FULL_THEME ->
                            full?.let { VideoWindow(currentMode, 0, 0, width, height) }
                        ClusterOutputMode.OEM_PIP -> drawn.top?.let(videoManager::pipWindow)
                        ClusterOutputMode.OEM_HUD ->
                            drawn.top?.let {
                                VideoWindow(currentMode, 0, 0, width, height, hudThreshold)
                            }
                    }
                if (window == null) {
                    adapter.stopSession()
                    delivery.invalidate()
                } else {
                    next = minOf(next, output(window, sample, active, now))
                }
            }

            if (pendingPreview && previewVisible && worker === thread) {
                if (now >= nextPreview) {
                    previewCanvas.drawBitmap(bitmap, null, previewDst, null)
                    onPreviewFrame(preview.copy(Bitmap.Config.ARGB_8888, false))
                    stats.previews++
                    pendingPreview = false
                    nextPreview = now + 100L
                } else next = minOf(next, nextPreview)
            }
            return next
        }

        private fun sourceValid(window: VideoWindow, active: ThemePackage?) =
            worker === thread &&
                mode == window.mode &&
                theme === active &&
                (drawn.top == null || videoManager.stillActive(drawn))

        private fun output(
            window: VideoWindow,
            sample: VehicleSample,
            active: ThemePackage?,
            now: Long,
        ): Long {
            if (!sourceValid(window, active)) return now + 33
            val session = adapter.prepareSession(window, sample)
            if (session == null) {
                delivery.invalidate()
                return now + 100 // ACK normally wakes us earlier
            }
            val quality = jpegQuality
            val ok =
                when (delivery.action(session, quality, now)) {
                    FrameSchedule.Action.WAIT -> return delivery.pingAt
                    FrameSchedule.Action.PING ->
                        adapter.keepAlive(session, sample).also { if (it) stats.pings++ }
                    FrameSchedule.Action.FRAME ->
                        encodeAndSend(window, sample, active, session, quality)
                }
            if (!ok) {
                delivery.invalidate()
                return now + 100
            }
            delivery.delivered(session, quality, SystemClock.elapsedRealtime())
            return delivery.pingAt
        }

        private fun encodeAndSend(
            window: VideoWindow,
            sample: VehicleSample,
            active: ThemePackage?,
            session: Int,
            quality: Int,
        ): Boolean {
            val start = System.nanoTime()
            if (
                !NativeYuvConverter.bitmapRgbaToNv21(
                    bitmap,
                    window.x,
                    window.y,
                    window.width,
                    window.height,
                    nv21,
                )
            )
                return false
            val converted = System.nanoTime()
            jpeg.reset()
            val image = YuvImage(nv21, ImageFormat.NV21, window.width, window.height, null)
            if (!image.compressToJpeg(Rect(0, 0, window.width, window.height), quality, jpeg))
                return false
            val encoded = System.nanoTime()
            stats.encode(converted - start, encoded - converted)
            if (!sourceValid(window, active)) return false
            val ok =
                adapter.sendVideoFrame(
                    session,
                    sample,
                    jpeg.bytes,
                    wantAck = sentFrames++ % 90L == 0L,
                    length = jpeg.size(),
                )
            if (ok) stats.sent(System.nanoTime() - encoded)
            return ok
        }
    }
}
