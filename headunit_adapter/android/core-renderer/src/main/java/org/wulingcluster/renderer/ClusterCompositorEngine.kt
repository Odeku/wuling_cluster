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
import org.wulingcluster.protocol.RestartSupport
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
    private val trimRequested = AtomicInteger()

    /** UI/lifecycle callbacks never touch worker-owned bitmaps or thread-local JNI state. */
    fun trimMemory() {
        trimRequested.set(1)
        wake()
    }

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

        private inner class Pixels {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            var encoder: FrameEncoder? = null
            var complete = true

            fun releaseEncoder() {
                encoder?.releaseCompression()
                encoder = null
            }

            fun release() {
                releaseEncoder()
                canvas.setBitmap(null)
                bitmap.recycle()
            }
        }

        private var pixels: Pixels? = null
        private var idleAt = Long.MAX_VALUE

        private fun ensurePixels(): Pixels = pixels ?: Pixels().also { pixels = it }

        private fun releasePixels() {
            pixels?.release()
            pixels = null
        }

        private fun releaseIdle() {
            releasePixels()
            renderer.clearCache()
            live = null
            drawn = ExternalVideoManager.DrawnLayers(0, null, null)
            layers = emptyList()
            videoRevision = -1L
            directOwner = null
            directSession = null
            idleAt = Long.MAX_VALUE
        }

        private var previousSurface: Surface? = null
        private val previewDst = Rect()
        private val damage = DirtyRects(width, height)
        private val renderer = ThemeCanvasRenderer()
        private val stats = Performance(inputs, SystemClock.elapsedRealtime())
        private val delivery = FrameSchedule()
        private val placeholder = StandardVehicleState()
        private var live: LiveScene? = null
        private var generation: Long? = null
        private var lastMode: ClusterOutputMode? = null
        private var lastSafety = false
        private var videoRevision = -1L
        private var layers = emptyList<LayerStamp>()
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
                releaseIdle()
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
            val trim = trimRequested.getAndSet(0) != 0
            if (trim) {
                renderer.trimMemory()
                pixels?.encoder?.releaseCompression()
            }
            if (!sending) {
                delivery.invalidate()
                if (previewWanted) pixels?.releaseEncoder()
                if (link.sessionReady) adapter.stopSession()
            }
            if (previewWanted != previewing || previousSurface !== surface) {
                if (!previewWanted) {
                    renderer.releaseStaging()
                    if (drawn.jpeg != null) releasePixels()
                }
                previousSurface = surface
                previewing = previewWanted
                pendingPreview = previewWanted
                nextPreview = 0L
            }
            if (!sending && !previewWanted) {
                // Keep buffers across a short reconnect, never indefinitely in an idle service.
                if (
                    idleAt == Long.MAX_VALUE &&
                        (pixels != null || live != null || drawn.top != null)
                )
                    idleAt = now + 5000L
                lastMode = null
                nextFrame = 0L
                if (trim || now >= idleAt) releaseIdle()
                return idleAt
            }
            idleAt = Long.MAX_VALUE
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
            // A background canvas can contain overdraw outside its last dirty region.
            // Never expose it to a newly attached preview before rebuilding the full image.
            val restorePreview = previewWanted && drawn.jpeg == null && pixels?.complete != true
            val revision = videoManager.revision
            val interval = if (sending) 1000L / targetFps else 100L
            if (
                changed ||
                    reset ||
                    restorePreview ||
                    lastSafety != safety ||
                    videoRevision != revision
            ) {
                val begin = System.nanoTime()
                val direct =
                    if (currentMode == ClusterOutputMode.OEM_PIP) videoManager.directLayer()
                    else null
                val forceFull =
                    reset ||
                        restorePreview ||
                        lastSafety != safety ||
                        direct != null ||
                        drawn.jpeg != null ||
                        pixels == null
                if (scene != null) renderer.prepareLive(scene, state, damage, forceFull)
                else damage.reset(forceFull)
                val snapshot = if (videoRevision == revision) layers else videoManager.snapshot()
                damage.includeLayers(layers, snapshot)
                // A rounded text value or an off-screen node may have produced no pixels.
                // Still consume video revisions, e.g. removal of the last producer.
                if (damage.full || damage.count > 0 || layers != snapshot) {
                    if (damage.count == 0) damage.reset(true)
                    if (direct != null) {
                        if (!previewWanted) releasePixels() else pixels?.releaseEncoder()
                        drawn = direct
                    } else if (scene == null && !previewWanted && snapshot.isEmpty()) {
                        // No source in OEM PiP/HUD. Let the cluster display its own UI.
                        releasePixels()
                        drawn = ExternalVideoManager.DrawnLayers(0, null, null)
                    } else {
                        val buffer = ensurePixels()
                        if (lastMode != currentMode) buffer.releaseEncoder()
                        val scratch =
                            scene != null &&
                                sending &&
                                !previewWanted &&
                                !damage.full &&
                                buffer.encoder?.canUseScratch == true
                        // If an intermediate frame was never converted (e.g. waiting for
                        // START), neither cache is a valid source for another partial update.
                        if (!buffer.complete && !scratch) damage.reset(true)
                        buffer.encoder?.invalidate(damage)
                        if (!damage.full) stats.partial++
                        drawn =
                            if (scene == null) {
                                clearVideoBackground(buffer.canvas)
                                videoManager.compositeOnto(buffer.canvas, snapshot, damage)
                            } else {
                                val split = snapshot.topPassStart(safety)
                                val below = renderer.composeLive(
                                    buffer.canvas,
                                    scene,
                                    state,
                                    damage,
                                    safety,
                                    scratchOnly = scratch,
                                ) { target ->
                                    videoManager.compositeOnto(target, snapshot, damage, end = split)
                                }
                                // composeLive has now drawn the safety widgets and copied any
                                // staged patches. Blend each TOP layer exactly once to preserve alpha.
                                if (split == snapshot.size) below
                                else videoManager.compositeOnto(
                                    buffer.canvas, snapshot, damage, start = split, previous = below
                                )
                            }
                        buffer.complete = !scratch
                    }
                    layers = snapshot
                    stats.draw(System.nanoTime() - begin)
                    delivery.changed()
                    pendingPreview = previewWanted
                    nextFrame = now + interval
                }
                videoRevision = revision
                lastMode = currentMode
                lastSafety = safety
                generation = sample?.generation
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

        private fun clearVideoBackground(canvas: Canvas) {
            if (damage.full) return canvas.drawColor(Color.BLACK)
            val rects = damage.coordinates
            for (i in 0 until damage.count * 4 step 4) {
                canvas.save()
                canvas.clipRect(rects[i], rects[i + 1], rects[i + 2], rects[i + 3])
                canvas.drawColor(Color.BLACK)
                canvas.restore()
            }
        }

        private fun postPreview(surface: Surface): Boolean {
            val buffer = ensurePixels()
            if (drawn.jpeg != null) {
                buffer.canvas.drawColor(Color.BLACK)
                if (!videoManager.drawDirectPreview(buffer.canvas, drawn)) return false
                buffer.complete = true
            }
            if (!buffer.complete) return false
            synchronized(previewLock) {
                if (previewSurface !== surface || !surface.isValid) return false
                try {
                    val target = surface.lockCanvas(null)
                    try {
                        previewDst.set(0, 0, target.width, target.height)
                        target.drawBitmap(buffer.bitmap, null, previewDst, null)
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
            var action = delivery.action(session, quality, now)
            if (action == FrameSchedule.Action.FRAME && drawn.jpeg == null) {
                val buffer = checkNotNull(pixels)
                val encoder =
                    buffer.encoder ?: FrameEncoder(buffer.bitmap).also { buffer.encoder = it }
                val allowed = encoder.restartAvailable && adapter.mayEncodeRestart(sample)
                val probe = adapter.currentLink().restartSupport == RestartSupport.UNKNOWN
                if (!encoder.encode(window, quality, stats, allowed, probe)) {
                    // A conversion failure may leave only part of the RGBA surface valid.
                    lastMode = null
                    delivery.invalidate()
                    return now + 100
                }
                if (!sourceValid(window, active)) {
                    delivery.invalidate()
                    return now + 100
                }
                if (encoder.duplicate && delivery.reuse(session, quality)) {
                    stats.skipped++
                    action = delivery.action(session, quality, SystemClock.elapsedRealtime())
                }
            }
            val ok =
                when (action) {
                    FrameSchedule.Action.WAIT -> return delivery.pingAt
                    FrameSchedule.Action.PING ->
                        adapter.keepAlive(session, sample).also { if (it) stats.pings++ }
                    FrameSchedule.Action.FRAME -> sendFrame(window, sample, active, session)
                }
            if (!ok) {
                delivery.invalidate()
                return now + 100
            }
            delivery.delivered(session, quality, SystemClock.elapsedRealtime())
            return delivery.pingAt
        }

        private fun sendFrame(
            window: VideoWindow,
            sample: VehicleSample,
            active: ThemePackage?,
            session: Int,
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
            if (!sourceValid(window, active)) return false
            val encoder = checkNotNull(pixels?.encoder)
            val ok =
                adapter.sendVideoFrame(
                    session,
                    sample,
                    encoder.bytes,
                    wantAck = sentFrames++ % 90L == 0L,
                    length = encoder.length,
                    restart = encoder.restart,
                )
            if (ok) stats.sent(System.nanoTime() - start)
            return ok
        }
    }
}
