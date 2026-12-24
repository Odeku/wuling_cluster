package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.protocol.VehicleSample
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.DirtyRects
import org.wulingcluster.theme.LiveScene
import org.wulingcluster.theme.ThemeCanvasRenderer
import org.wulingcluster.theme.ThemePackage

/** One owner for drawing, JPEG output and watchdog renewal. No queue of stale images. */
class ClusterCompositorEngine(
    private val width: Int,
    private val height: Int,
    private val adapter: VehicleAdapter,
    private val videoManager: ExternalVideoManager,
    private val onStats: (RenderStats) -> Unit,
) {
    @Volatile private var theme: ThemePackage? = null
    @Volatile private var mode = ClusterOutputMode.FULL_THEME
    @Volatile private var worker: Thread? = null
    @Volatile private var previewVisible = false
    @Volatile private var previewSurface: Surface? = null
    private val previewLock = Any()

    // Android's BufferQueue owns the preview buffers. Never mutate a Bitmap in a display list.
    fun attachPreview(surface: Surface) {
        synchronized(previewLock) { previewSurface = surface }
        wake()
    }

    fun detachPreview(surface: Surface) {
        synchronized(previewLock) {
            if (previewSurface === surface) previewSurface = null
            surface.release()
        }
        wake()
    }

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

    private inner class Worker {
        private val thread = Thread.currentThread()
        private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(bitmap)
        private var previousSurface: Surface? = null
        private val previewDst = Rect()
        private val damage = DirtyRects(width, height)
        private val encoder = FrameEncoder(bitmap)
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
        private var directSession: Int? = null
        private var directOwner: Any? = null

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
            }
        }

        private fun tick(now: Long): Long {
            val sample = adapter.currentSample()
            val link = adapter.currentLink()
            if (directSession != null && directSession == link.rejectedSession) {
                directOwner?.let(videoManager::disableDirect)
                directSession = null
                directOwner = null
            }
            val sending =
                sample != null &&
                    link.vehicleFresh &&
                    link.port10010Connected &&
                    link.animDone &&
                    link.allowDisp &&
                    link.deviceInfo.screenWidth == width &&
                    link.deviceInfo.screenHeight == height
            val surface = previewSurface
            val previewWanted =
                previewVisible && surface != null && (!link.port10010Connected || sample != null)
            if (!sending) {
                delivery.invalidate()
                if (link.sessionReady) adapter.stopSession()
            }
            if (previewWanted != previewing || previousSurface !== surface) {
                previousSurface = surface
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
                val forceFull =
                    reset ||
                        lastSafety != safety ||
                        videoRevision != revision ||
                        drawn.count != 0 ||
                        videoManager.hasLayers()
                if (scene != null) renderer.prepareLive(scene, state, damage, forceFull)
                else damage.reset(true)
                encoder.invalidate(damage)
                val direct =
                    if (currentMode == ClusterOutputMode.OEM_PIP) videoManager.directLayer()
                    else null
                if (direct != null) {
                    drawn = direct
                } else if (scene != null && !damage.full) {
                    renderer.repaint(canvas, scene, state, damage)
                } else {
                    if (scene != null) {
                        renderer.renderLive(canvas, scene, state, safety = false)
                        if (!safety) renderer.renderLive(canvas, scene, state, safety = true)
                    } else canvas.drawColor(Color.BLACK)
                    drawn = videoManager.compositeOnto(canvas)
                    if (scene != null && safety)
                        renderer.renderLive(canvas, scene, state, safety = true)
                }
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

            if (pendingPreview && previewVisible && worker === thread && surface != null) {
                if (now >= nextPreview) {
                    pendingPreview = !postPreview(surface)
                    nextPreview = now + 100L
                }
                if (pendingPreview) next = minOf(next, nextPreview)
            }
            return next
        }

        private fun postPreview(surface: Surface): Boolean {
            val direct = drawn.jpeg != null
            if (direct) {
                canvas.drawColor(Color.BLACK)
                if (!videoManager.drawDirectPreview(canvas, drawn)) return false
            }
            synchronized(previewLock) {
                if (previewSurface !== surface || !surface.isValid) return false
                try {
                    val target = surface.lockCanvas(null)
                    try {
                        previewDst.set(0, 0, target.width, target.height)
                        target.drawBitmap(bitmap, null, previewDst, null)
                    } finally {
                        surface.unlockCanvasAndPost(target)
                    }
                } catch (_: Surface.OutOfResourcesException) {
                    return false
                } catch (_: RuntimeException) {
                    // A detached preview must not terminate cluster delivery.
                    return false
                }
            }
            stats.previews++
            return true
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
            drawn.jpeg?.let { packet ->
                if (!sourceValid(window, active)) return false
                directSession = session
                directOwner = drawn.token
                val ok = adapter.sendVideoFrame(session, sample, packet, wantAck = true)
                if (ok) stats.sent(System.nanoTime() - start)
                return ok
            }
            if (!encoder.encode(window, quality, damage, stats)) return false
            val encoded = System.nanoTime()
            if (!sourceValid(window, active)) return false
            val ok =
                adapter.sendVideoFrame(
                    session,
                    sample,
                    encoder.bytes,
                    wantAck = sentFrames++ % 90L == 0L,
                    length = encoder.length,
                )
            if (ok) stats.sent(System.nanoTime() - encoded)
            return ok
        }
    }
}
