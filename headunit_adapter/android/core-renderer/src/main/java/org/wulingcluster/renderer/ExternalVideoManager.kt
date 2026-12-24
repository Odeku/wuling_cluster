package org.wulingcluster.renderer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.protocol.VideoWindow
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.theme.ThemePackage

/**
 * 多路外部视频合成层管理器：
 * - 通道 1（Android 零拷贝首选）：AIDL openVideoLayer() 返回标准 Android Surface，底层由 ImageReader 接收最新帧
 * - 通道 2（跨语言通用）：TCP 10020 WCV1 推送 JPEG 帧并实时更新图层
 * - 支持按 zIndex 排序、slotName 自动对齐主题槽位、圆角裁切与透明度混合
 */
class ExternalVideoManager(
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val onLayersChanged: (List<LayerSpec>) -> Unit,
    private val onLog: (String, String) -> Unit,
) {
    @Volatile internal var onFrameAvailable: () -> Unit = {}
    private val version = AtomicLong()
    internal val revision: Long get() = version.get()

    private fun frameAvailable() {
        version.incrementAndGet()
        onFrameAvailable()
    }

    private val readerThread = HandlerThread("ClusterVideoIngress").apply { start() }
    private val readerHandler = Handler(readerThread.looper)

    private class ManagedLayer(
        @Volatile var spec: LayerSpec,
        val sourceType: String, // "AIDL_SURFACE" | "TCP_WCV1"
        var imageReader: ImageReader? = null,
        @Volatile var latestBitmap: Bitmap? = null,
        @Volatile var frameCount: Long = 0L,
        @Volatile var lastFrameMs: Long = SystemClock.elapsedRealtime(),
        val owner: IBinder? = null,
        val token: Any = Any(),
    ) {
        val lock = Any()
        var death: IBinder.DeathRecipient? = null
    }

    private val layers = ConcurrentHashMap<String, ManagedLayer>()
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipPath = Path()

    fun openSurfaceLayer(
        rawSpec: LayerSpec,
        activeTheme: ThemePackage?,
        owner: IBinder?,
    ): Surface? {
        val spec = resolveSlotSpec(rawSpec, activeTheme)
        closeLayer(spec.layerId)

        val w = spec.width.coerceIn(32, screenWidth)
        val h = spec.height.coerceIn(32, screenHeight)
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val layer =
            ManagedLayer(
                spec = spec.copy(width = w, height = h),
                sourceType = "AIDL_SURFACE",
                imageReader = reader,
                owner = owner,
            )

        reader.setOnImageAvailableListener(
            { r ->
                val img =
                    try {
                        r.acquireLatestImage()
                    } catch (_: IllegalStateException) {
                        null
                    } ?: return@setOnImageAvailableListener
                try {
                    val plane = img.planes[0]
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride
                    val rowPadding = rowStride - pixelStride * img.width
                    val bufW = img.width + rowPadding / pixelStride
                    synchronized(layer.lock) {
                        if (layers[spec.layerId] !== layer) return@synchronized
                        var bmp = layer.latestBitmap
                        if (bmp == null || bmp.width != bufW || bmp.height != img.height) {
                            bmp?.recycle()
                            bmp = Bitmap.createBitmap(bufW, img.height, Bitmap.Config.ARGB_8888)
                            layer.latestBitmap = bmp
                        }
                        plane.buffer.rewind()
                        bmp.copyPixelsFromBuffer(plane.buffer)
                        layer.frameCount++
                        layer.lastFrameMs = SystemClock.elapsedRealtime()
                    }
                    frameAvailable()
                } catch (_: Exception) {} finally {
                    img.close()
                }
            },
            readerHandler,
        )

        val surface = reader.surface
        layers.put(spec.layerId, layer)?.let(::releaseLayer)
        if (owner != null) {
            val death = IBinder.DeathRecipient { removeIfCurrent(layer) }
            layer.death = death
            try {
                owner.linkToDeath(death, 0)
            } catch (_: android.os.RemoteException) {
                removeIfCurrent(layer)
                return null
            }
        }
        onLog(
            "ok",
            "外部视频层已注册 (AIDL Surface): ${spec.layerId} (${spec.x},${spec.y}) ${w}x${h} Z=${spec.zIndex}",
        )
        notifyChanged()
        return surface
    }

    fun updateLayer(rawSpec: LayerSpec, activeTheme: ThemePackage?): Boolean {
        val layer = layers[rawSpec.layerId] ?: return false
        val resolved = resolveSlotSpec(rawSpec, activeTheme)
        layer.spec =
            resolved.copy(
                x = resolved.x.coerceIn(0, screenWidth - 32),
                y = resolved.y.coerceIn(0, screenHeight - 32),
                width = resolved.width.coerceIn(32, screenWidth),
                height = resolved.height.coerceIn(32, screenHeight),
                alpha = resolved.alpha.coerceIn(0f, 1f),
            )
        notifyChanged()
        return true
    }

    fun ingestTcpJpegFrame(rawSpec: LayerSpec, jpegBytes: ByteArray, activeTheme: ThemePackage?) {
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return
        val resolved = resolveSlotSpec(rawSpec, activeTheme)
        val existing = layers[resolved.layerId]
        if (existing == null) {
            val layer =
                ManagedLayer(
                    resolved,
                    "TCP_WCV1",
                    latestBitmap = bmp,
                    frameCount = 1,
                    lastFrameMs = SystemClock.elapsedRealtime(),
                )
            layers.put(resolved.layerId, layer)?.let(::releaseLayer)
            onLog(
                "ok",
                "外部视频层已连入 (TCP WCV1): ${resolved.layerId} (${resolved.x},${resolved.y}) ${resolved.width}x${resolved.height}",
            )
            notifyChanged()
        } else {
            val changed = existing.spec != resolved
            synchronized(existing.lock) {
                if (layers[resolved.layerId] !== existing) {
                    bmp.recycle()
                    return
                }
                existing.spec = resolved
                val old = existing.latestBitmap
                existing.latestBitmap = bmp
                old?.recycle()
                existing.frameCount++
                existing.lastFrameMs = SystemClock.elapsedRealtime()
            }
            if (changed) notifyChanged() else frameAvailable()
        }
    }

    /** Return an absolute wake-up time even when preview and projection are both idle. */
    fun expireStalledLayers(now: Long): Long {
        var next = Long.MAX_VALUE
        for (layer in layers.values) {
            val expiresAt = layer.lastFrameMs + 3000L
            if (now >= expiresAt) removeIfCurrent(layer) else next = minOf(next, expiresAt)
        }
        return next
    }

    fun closeLayer(layerId: String) {
        layers[layerId]?.let(::removeIfCurrent)
    }

    private fun removeIfCurrent(layer: ManagedLayer) {
        if (!layers.remove(layer.spec.layerId, layer)) return
        releaseLayer(layer)
        onLog("info", "外部视频层已释放：${layer.spec.layerId}")
        notifyChanged()
    }

    private fun releaseLayer(removed: ManagedLayer) {
        removed.death?.let { runCatching { removed.owner?.unlinkToDeath(it, 0) } }
        runCatching { removed.imageReader?.close() }
        synchronized(removed.lock) {
            runCatching { removed.latestBitmap?.recycle() }
            removed.latestBitmap = null
        }
    }

    fun listSpecs(): List<LayerSpec> = layers.values.map { it.spec }.sortedBy { it.zIndex }

    fun listLayersJson(): String {
        val arr = JSONArray()
        for (l in layers.values.sortedBy { it.spec.zIndex }) {
            arr.put(
                l.spec.toJson().apply {
                    put("sourceType", l.sourceType)
                    put("frames", l.frameCount)
                }
            )
        }
        return arr.toString()
    }

    data class DrawnLayers(val count: Int, val top: LayerSpec?, val token: Any?)

    fun stillActive(drawn: DrawnLayers): Boolean {
        val spec = drawn.top ?: return false
        val latest = layers[spec.layerId] ?: return false
        return latest.token === drawn.token && latest.spec == spec
    }

    fun pipWindow(spec: LayerSpec): VideoWindow {
        val x = (spec.x.coerceIn(0, screenWidth - 32) and -2)
        val y = (spec.y.coerceIn(0, screenHeight - 32) and -2)
        val w = spec.width.coerceIn(32, screenWidth - x) and -16
        val h = spec.height.coerceIn(32, screenHeight - y) and -16
        return VideoWindow(ClusterOutputMode.OEM_PIP, x, y, w, h)
    }

    fun compositeOnto(canvas: Canvas): DrawnLayers {
        val ordered = layers.values.sortedBy { it.spec.zIndex }
        var drawn = 0
        var top: LayerSpec? = null
        var token: Any? = null
        for (layer in ordered) {
            synchronized(layer.lock) {
                val bmp = layer.latestBitmap ?: return@synchronized
                if (bmp.isRecycled) return@synchronized
                val sp = layer.spec
                if (
                    !sp.visible ||
                        sp.alpha <= 0f ||
                        sp.x !in 0 until screenWidth ||
                        sp.y !in 0 until screenHeight ||
                        sp.width <= 0 ||
                        sp.height <= 0
                )
                    return@synchronized
                val dst =
                    RectF(
                        sp.x.toFloat(),
                        sp.y.toFloat(),
                        (sp.x + sp.width).coerceAtMost(screenWidth).toFloat(),
                        (sp.y + sp.height).coerceAtMost(screenHeight).toFloat(),
                    )
                val srcRect =
                    android.graphics.Rect(
                        0,
                        0,
                        sp.width.coerceAtMost(bmp.width),
                        sp.height.coerceAtMost(bmp.height),
                    )
                canvas.save()
                if (sp.cornerRadius > 0.5f) {
                    clipPath.reset()
                    clipPath.addRoundRect(dst, sp.cornerRadius, sp.cornerRadius, Path.Direction.CW)
                    canvas.clipPath(clipPath)
                }
                drawPaint.alpha = (sp.alpha * 255f).toInt().coerceIn(0, 255)
                canvas.drawBitmap(bmp, srcRect, dst, drawPaint)
                canvas.restore()
                drawn++
                top = sp
                token = layer.token
            }
        }
        return DrawnLayers(drawn, top, token)
    }

    fun updateSlots(theme: ThemePackage) {
        layers.values.forEach { layer ->
            val spec = layer.spec
            if (spec.slotName.isNotBlank()) {
                val slot = theme.findVideoSlot(spec.slotName)
                layer.spec =
                    if (slot == null) spec.copy(visible = false)
                    else resolveSlotSpec(spec.copy(cornerRadius = 0f), theme)
            }
        }
        notifyChanged()
    }

    fun release() {
        for (id in layers.keys.toList()) closeLayer(id)
        readerThread.quitSafely()
    }

    private fun resolveSlotSpec(spec: LayerSpec, activeTheme: ThemePackage?): LayerSpec {
        if (spec.slotName.isBlank() || activeTheme == null) return spec
        val slot = activeTheme.findVideoSlot(spec.slotName) ?: return spec
        return spec.copy(
            x = slot.x,
            y = slot.y,
            width = slot.width,
            height = slot.height,
            cornerRadius = if (spec.cornerRadius > 0f) spec.cornerRadius else slot.cornerRadius,
        )
    }

    private fun notifyChanged() {
        frameAvailable()
        onLayersChanged(listSpecs())
    }
}
