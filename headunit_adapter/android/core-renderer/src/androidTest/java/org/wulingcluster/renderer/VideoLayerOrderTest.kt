package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Binder
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.protocol.ClusterLinkSnapshot
import org.wulingcluster.protocol.VehicleAdapter
import org.wulingcluster.protocol.VehicleSample
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.sdk.VideoChannel
import org.wulingcluster.theme.BuiltInPresets

/** Exercise the actual Surface + Canvas path without connecting to an instrument cluster. */
class VideoLayerOrderTest {
    private class PendingLink : VehicleAdapter {
        val stops = AtomicInteger()
        val attempts = AtomicInteger()
        val state = StandardVehicleState(gear = "R", curPage = 2, faultPopupId = 7, allowDisp = true)

        override fun currentSample() = VehicleSample(state, 1L, SystemClock.elapsedRealtime())
        override fun currentLink() = ClusterLinkSnapshot(
            port10010Connected = true, port10011Connected = true,
            vehicleFresh = true, animDone = true, allowDisp = true,
        )

        override fun prepareSession(window: VideoWindow, sample: VehicleSample): Int? {
            // Stop at the pre-encode bitmap. No socket or JPEG encoder is needed.
            attempts.incrementAndGet()
            return null
        }

        override fun start() {}
        override fun stop() {}
        override fun setPersistEnabled(enabled: Boolean, playSplashOnRestore: Boolean) {}
        override fun requestGate(enable: Boolean, playSplash: Boolean) {}
        override fun stopSession() { stops.incrementAndGet() }
        override fun keepAlive(session: Int, sample: VehicleSample) = false
        override fun sendVideoFrame(
            session: Int, sample: VehicleSample, jpegBytes: ByteArray,
            wantAck: Boolean, length: Int, restart: Boolean,
        ) = false
    }

    @Test
    fun normalBelowBarAndTopLastOnEveryPreset() {
        val link = PendingLink()
        val video = ExternalVideoManager(1280, 480, {}, { _, _ -> })
        val engine = ClusterCompositorEngine(1280, 480, link, video, {})
        val normal = LayerSpec(
            "normal", x = 256, y = 0, width = 96, height = 200, zIndex = 999, cornerRadius = 0f,
        )
        val top = normal.copy(layerId = "top", zIndex = -999)

        fun submit(spec: LayerSpec, channel: VideoChannel, color: Int) {
            val surface = checkNotNull(video.openSurfaceLayer(spec, null, Binder(), channel, 12000))
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawColor(color)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        }

        fun awaitPixels(step: String, check: (Int, Int) -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 2500L
            val before = link.attempts.get()
            var last = "no frame"
            while (SystemClock.elapsedRealtime() < end) {
                engine.wake()
                Thread.sleep(30L)
                if (link.attempts.get() == before) continue
                val frame: Bitmap = engine.captureLatestRenderedBitmap() ?: continue
                try {
                    val bar = frame.getPixel(290, 28)
                    val body = frame.getPixel(290, 150)
                    if (check(bar, body)) return
                    last = "bar=$bar, body=$body"
                } finally {
                    frame.recycle()
                }
            }
            fail("$step ($last)")
        }

        try {
            engine.showSafetyOverlay = true
            engine.start()
            for (theme in BuiltInPresets.all()) {
                val id = theme.manifest.id
                engine.setTheme(theme)
                awaitPixels("$id initial") { _, body -> body != Color.RED && body != Color.BLUE }
                submit(normal, VideoChannel.NORMAL, Color.RED)
                var previousBar = 0
                awaitPixels("$id NORMAL") { bar, body ->
                    previousBar = bar
                    bar != Color.RED && body == Color.RED
                }
                submit(top, VideoChannel.TOP, Color.BLUE)
                awaitPixels("$id TOP") { bar, body -> bar == Color.BLUE && body == Color.BLUE }
                assertTrue(video.updateLayer(top.copy(alpha = .5f), theme))
                awaitPixels("$id blend once") { _, body ->
                    Color.red(body) in 127..129 && Color.blue(body) in 126..128
                }
                video.closeLayer("top")
                awaitPixels("$id remove TOP") { bar, body -> bar == previousBar && body == Color.RED }
                video.closeLayer("normal")
            }
            assertEquals(0, link.stops.get())
        } finally {
            engine.stop()
            video.release()
        }
    }
}
