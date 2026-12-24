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
import android.view.Surface
import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.theme.ThemePackage
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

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
    private val readerThread = HandlerThread("ClusterVideoIngress").apply { start() }
    private val readerHandler = Handler(readerThread.looper)

    private class ManagedLayer(
        @Volatile var spec: LayerSpec,
        val sourceType: String, // "AIDL_SURFACE" | "TCP_WCV1"
        var imageReader: ImageReader? = null,
        @Volatile var latestBitmap: Bitmap? = null,
        @Volatile var frameCount: Long = 0L,
        @Volatile var lastFrameMs: Long = 0L,
    ) {
        val lock = Any()
    }

    private val layers = ConcurrentHashMap<String, ManagedLayer>()
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipPath = Path()

    fun openSurfaceLayer(rawSpec: LayerSpec, activeTheme: ThemePackage?): Surface {
        val spec = resolveSlotSpec(rawSpec, activeTheme)
        closeLayer(spec.layerId)

        val w = spec.width.coerceIn(32, screenWidth)
        val h = spec.height.coerceIn(32, screenHeight)
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val layer = ManagedLayer(
            spec = spec.copy(width = w, height = h),
            sourceType = "AIDL_SURFACE",
            imageReader = reader,
        )

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val rowPadding = rowStride - pixelStride * img.width
                val bufW = img.width + rowPadding / pixelStride
                synchronized(layer.lock) {
                    var bmp = layer.latestBitmap
                    if (bmp == null || bmp.width != bufW || bmp.height != img.height) {
                        bmp?.recycle()
                        bmp = Bitmap.createBitmap(bufW, img.height, Bitmap.Config.ARGB_8888)
                        layer.latestBitmap = bmp
                    }
                    plane.buffer.rewind()
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    layer.frameCount++
                    layer.lastFrameMs = System.currentTimeMillis()
                }
            } catch (_: Exception) {
            } finally {
                img.close()
            }
        }, readerHandler)

        layers[spec.layerId] = layer
        onLog("ok", "外部视频层已注册 (AIDL Surface): ${spec.layerId} (${spec.x},${spec.y}) ${w}x${h} Z=${spec.zIndex}")
        notifyChanged()
        return reader.surface
    }

    fun updateLayer(rawSpec: LayerSpec, activeTheme: ThemePackage?): Boolean {
        val layer = layers[rawSpec.layerId] ?: return false
        val resolved = resolveSlotSpec(rawSpec, activeTheme)
        layer.spec = resolved.copy(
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
            val layer = ManagedLayer(resolved, "TCP_WCV1", latestBitmap = bmp, frameCount = 1, lastFrameMs = System.currentTimeMillis())
            layers[resolved.layerId] = layer
            onLog("ok", "外部视频层已连入 (TCP WCV1): ${resolved.layerId} (${resolved.x},${resolved.y}) ${resolved.width}x${resolved.height}")
            notifyChanged()
        } else {
            existing.spec = resolved
            synchronized(existing.lock) {
                val old = existing.latestBitmap
                existing.latestBitmap = bmp
                old?.recycle()
                existing.frameCount++
                existing.lastFrameMs = System.currentTimeMillis()
            }
        }
    }

    fun closeLayer(layerId: String) {
        val removed = layers.remove(layerId) ?: return
        runCatching { removed.imageReader?.close() }
        synchronized(removed.lock) {
            runCatching { removed.latestBitmap?.recycle() }
            removed.latestBitmap = null
        }
        onLog("info", "外部视频层已释放: $layerId")
        notifyChanged()
    }

    fun listSpecs(): List<LayerSpec> = layers.values.map { it.spec }.sortedBy { it.zIndex }

    fun listLayersJson(): String {
        val arr = JSONArray()
        for (l in layers.values.sortedBy { it.spec.zIndex }) {
            arr.put(l.spec.toJson().apply {
                put("sourceType", l.sourceType)
                put("frames", l.frameCount)
            })
        }
        return arr.toString()
    }

    fun firstActiveLayer(): LayerSpec? =
        layers.values.filter { it.spec.visible && it.latestBitmap != null }
            .maxByOrNull { it.spec.zIndex }?.spec

    /** 将所有可见外部视频层按 zIndex 合成到目标 Canvas 上（支持圆角与透明度） */
    fun compositeOnto(canvas: Canvas): Int {
        val ordered = layers.values.filter { it.spec.visible }.sortedBy { it.spec.zIndex }
        var drawn = 0
        for (layer in ordered) {
            synchronized(layer.lock) {
                val bmp = layer.latestBitmap ?: return@synchronized
                if (bmp.isRecycled) return@synchronized
                val sp = layer.spec
                val dst = RectF(
                    sp.x.toFloat(),
                    sp.y.toFloat(),
                    (sp.x + sp.width).coerceAtMost(screenWidth).toFloat(),
                    (sp.y + sp.height).coerceAtMost(screenHeight).toFloat(),
                )
                val srcRect = android.graphics.Rect(0, 0, sp.width.coerceAtMost(bmp.width), sp.height.coerceAtMost(bmp.height))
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
            }
        }
        return drawn
    }

    fun updateSlots(theme: ThemePackage) {
        layers.values.forEach { layer ->
            val spec = layer.spec
            if (spec.slotName.isNotBlank()) {
                val slot = theme.findVideoSlot(spec.slotName)
                layer.spec = if (slot == null) spec.copy(visible = false)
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
        onLayersChanged(listSpecs())
    }
}
