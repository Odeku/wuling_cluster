package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.LruCache
import java.io.File

/** No Android display-list bitmap is ever recycled or reused for another image here. */
internal class WallpaperLayers {
    private data class Key(val root: String, val modified: Long, val style: WallpaperStyle, val w: Int, val h: Int)
    private val cache = object : LruCache<Key, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    private var painter = WallpaperPainter()
    private val blit = Paint(Paint.FILTER_BITMAP_FLAG)
    private var preview: WallpaperStyle? = null
    private var frame: Bitmap? = null
    var navigating = false
    var cruising = false

    fun setPreview(style: WallpaperStyle?, pixels: Bitmap?) {
        preview = style
        frame = pixels
    }

    fun clear() {
        cache.evictAll()
        painter = WallpaperPainter()
        setPreview(null, null)
    }

    fun draw(
        canvas: Canvas, theme: ThemePackage, widget: ThemeWidget, style: WallpaperStyle, live: LiveScene?,
        load: (String) -> Bitmap?,
    ) {
        val saved = canvas.save()
        try {
            val w = widget.width
            val h = widget.height
            canvas.translate(widget.x.toFloat(), widget.y.toFloat())
            if (!canvas.clipRect(0, 0, w, h)) return
            val movie = if (live != null) live.videoFrames[widget.id]?.pixels
                else if (preview == style) frame else null
            if (style.kind == "video" && movie != null && !movie.isRecycled) {
                // The decoder has already cropped and filtered the frame. A speed or lamp
                // update reuses the same pixels, without rerunning the color/blur filters.
                if (live != null) canvas.drawBitmap(movie, null, Rect(0, 0, w, h), blit)
                else painter.draw(canvas, style, movie, w, h)
                return
            }
            val path = if (style.kind == "video") style.poster else style.asset
            val modified = if (live == null && path.isNotEmpty() && theme.rootDirPath.isNotEmpty())
                File(theme.rootDirPath).child(path).lastModified() else 0L
            val key = Key(theme.rootDirPath, modified, style, w, h)
            val layer = cache.get(key) ?: painter.render(style, if (path.isBlank()) null else load(path), w, h)
                .also { cache.put(key, it) }
            canvas.drawBitmap(layer, null, Rect(0, 0, w, h), blit)
        } finally {
            canvas.restoreToCount(saved)
        }
    }
}
