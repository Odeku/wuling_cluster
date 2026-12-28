package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin

/** Same crop, grading and masks in the editor, compositor, and flattened exports. One owner thread. */
class WallpaperPainter {
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val mask = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blur = WallpaperBlur()
    private var last: WallpaperStyle? = null
    private var filter: ColorMatrixColorFilter? = null

    fun render(style: WallpaperStyle, source: Bitmap?, width: Int, height: Int): Bitmap {
        require(width > 0 && height > 0 && width.toLong() * height <= 2_097_152L) { "壁纸尺寸过大" }
        val pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        pixels.density = Bitmap.DENSITY_NONE
        draw(Canvas(pixels), style, source, width, height)
        return pixels
    }

    fun draw(canvas: Canvas, style: WallpaperStyle, source: Bitmap?, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || style.opacity == 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        val saved = if (style.opacity < 100)
            canvas.saveLayerAlpha(0f, 0f, w, h, byte(style.opacity)) else canvas.save()
        try {
            if (!canvas.clipRect(0f, 0f, w, h)) return
            if (last != style) {
                filter = grade(style)
                last = style
            }
            val hasImage = style.kind == "image" || style.kind == "video"
            if (hasImage && source != null && !source.isRecycled) {
                val g = WallpaperGeometry.calculate(style, source.width, source.height, width, height)
                if (style.blur > 0) {
                    blur.draw(canvas, width, height, style.blur) {
                        drawMedia(it, source, g)
                    }
                } else drawMedia(canvas, source, g)
            } else {
                // A missing or unreadable poster must not erase the rest of the theme.
                val start = Color.parseColor(style.color)
                mask.color = start
                mask.colorFilter = filter
                if (style.kind == "gradient") {
                    mask.color = Color.WHITE
                    mask.shader = LinearGradient(0f, 0f, 0f, h, start, Color.parseColor(style.endColor), Shader.TileMode.CLAMP)
                }
                canvas.drawRect(0f, 0f, w, h, mask)
                mask.colorFilter = null
                mask.shader = null
            }
            if (style.overlayOpacity > 0) {
                mask.color = Color.parseColor(style.overlay)
                mask.alpha = mask.alpha * style.overlayOpacity / 100
                canvas.drawRect(0f, 0f, w, h, mask)
            }
            if (style.dim > 0) {
                mask.color = Color.argb(byte(style.dim), 0, 0, 0)
                canvas.drawRect(0f, 0f, w, h, mask)
            }
            if (style.vignette > 0) shade(canvas, "edges", style.vignette, w, h, true)
            if (style.shadeAmount > 0 && style.shade != "none") shade(canvas, style.shade, style.shadeAmount, w, h, false)
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    private fun drawMedia(canvas: Canvas, bitmap: Bitmap, g: WallpaperGeometry) {
        val saved = canvas.save()
        canvas.translate(g.centerX, g.centerY)
        canvas.scale(g.scaleX, g.scaleY)
        canvas.rotate(checkNotNull(last).rotation.toFloat())
        canvas.translate(-bitmap.width / 2f, -bitmap.height / 2f)
        image.colorFilter = filter
        // An explicit destination rectangle avoids platform density scaling.
        canvas.drawBitmap(bitmap, null, Rect(0, 0, bitmap.width, bitmap.height), image)
        canvas.restoreToCount(saved)
    }

    private fun shade(c: Canvas, kind: String, amount: Int, w: Float, h: Float, vignette: Boolean) {
        val black = Color.argb(byte(amount), 0, 0, 0)
        val clear = Color.TRANSPARENT
        val clamp = Shader.TileMode.CLAMP
        mask.color = Color.WHITE
        mask.shader = when (kind) {
            "top" -> LinearGradient(0f, 0f, 0f, h, black, clear, clamp)
            "bottom" -> LinearGradient(0f, h, 0f, 0f, black, clear, clamp)
            "left" -> LinearGradient(0f, 0f, w, 0f, black, clear, clamp)
            "right" -> LinearGradient(w, 0f, 0f, 0f, black, clear, clamp)
            "center" -> LinearGradient(0f, 0f, w, 0f, intArrayOf(clear, black, clear), null, clamp)
            else -> if (vignette) RadialGradient(w/2, h/2, w * .64f,
                intArrayOf(clear, clear, black), floatArrayOf(0f, .44f, 1f), clamp).apply {
                setLocalMatrix(android.graphics.Matrix().apply { setScale(1f, h / w, w / 2, h / 2) })
            } else {
                val colors = intArrayOf(black, clear, clear, black)
                val stops = floatArrayOf(0f, .34f, .66f, 1f)
                mask.shader = LinearGradient(0f, 0f, 0f, h, colors, stops, clamp)
                c.drawRect(0f, 0f, w, h, mask)
                LinearGradient(0f, 0f, w, 0f, colors, stops, clamp)
            }
        }
        c.drawRect(0f, 0f, w, h, mask)
        mask.shader = null
    }

    private fun byte(percent: Int) = (percent * 255 + 50) / 100

    private fun grade(s: WallpaperStyle): ColorMatrixColorFilter? {
        if (s.saturation == 0 && s.hue % 360 == 0 && s.brightness == 0 &&
            s.contrast == 0 && s.temperature == 0) return null
        val m = ColorMatrix().apply { setSaturation(1f + s.saturation / 100f) }
        if (s.hue % 360 != 0) {
            val radians = Math.toRadians(s.hue.toDouble())
            val c = cos(radians).toFloat()
            val t = sin(radians).toFloat()
            // Luminance-preserving hue rotation. Neutral gray remains neutral.
            m.postConcat(ColorMatrix(floatArrayOf(
                .213f+.787f*c-.213f*t, .715f-.715f*c-.715f*t, .072f-.072f*c+.928f*t, 0f, 0f,
                .213f-.213f*c+.143f*t, .715f+.285f*c+.140f*t, .072f-.072f*c-.283f*t, 0f, 0f,
                .213f-.213f*c-.787f*t, .715f-.715f*c+.715f*t, .072f+.928f*c+.072f*t, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            )))
        }
        val k = 1f + s.contrast / 100f
        val offset = (1f - k) * 127.5f + s.brightness * 2.55f
        val warmth = s.temperature * .64f
        m.postConcat(ColorMatrix(floatArrayOf(
            k, 0f, 0f, 0f, offset + warmth,
            0f, k, 0f, 0f, offset,
            0f, 0f, k, 0f, offset - warmth,
            0f, 0f, 0f, 1f, 0f,
        )))
        return ColorMatrixColorFilter(m)
    }
}

/**
 * Separable binomial Gaussian approximation. Clamp both axes so a bright wallpaper does
 * not acquire black borders. Keep only two small reusable rasters for live video.
 */
private class WallpaperBlur {
    private var a: Bitmap? = null
    private var b: Bitmap? = null
    private val brush = Paint(Paint.FILTER_BITMAP_FLAG)
    private val weights = intArrayOf(1, 4, 6, 4, 1)

    fun draw(c: Canvas, width: Int, height: Int, radius: Int, content: (Canvas) -> Unit) {
        val down = maxOf(2, radius / 2)
        val w = maxOf(1, width / down)
        val h = maxOf(1, height / down)
        if (a?.width != w || a?.height != h) {
            a = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        val src = checkNotNull(a)
        val tmp = checkNotNull(b)
        src.eraseColor(Color.TRANSPARENT)
        val raster = Canvas(src)
        raster.scale(w.toFloat() / width, h.toFloat() / height)
        content(raster)
        val delta = radius.toFloat() / down
        pass(src, tmp, delta, 0f)
        pass(tmp, src, 0f, delta)
        c.drawBitmap(src, null, Rect(0, 0, width, height), brush)
    }

    private fun pass(src: Bitmap, dst: Bitmap, x: Float, y: Float) {
        dst.eraseColor(Color.TRANSPARENT)
        val target = Canvas(dst)
        val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        brush.shader = shader
        brush.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
        val matrix = android.graphics.Matrix()
        for (i in weights.indices) {
            matrix.setTranslate(x * (i - 2), y * (i - 2))
            shader.setLocalMatrix(matrix)
            brush.alpha = if (i == 2) 95 else weights[i] * 16
            target.drawPaint(brush)
        }
        brush.alpha = 255
        brush.xfermode = null
        brush.shader = null
    }
}

/** Called by the video decoder only, with a free handoff buffer, never with the displayed bitmap. */
internal class WallpaperProjection(
    val style: WallpaperStyle,
    val width: Int,
    val height: Int,
) {
    private val painter by lazy(LazyThreadSafetyMode.NONE) { WallpaperPainter() }

    operator fun invoke(source: Bitmap, spare: Bitmap?, tier: Int = 0): Bitmap {
        require(width > 0 && height > 0 && width.toLong() * height <= 2_097_152L) { "壁纸尺寸过大" }
        val w = videoRasterSize(width, tier)
        val h = videoRasterSize(height, tier)
        val pixels = if (spare == null || spare.width != w || spare.height != h) {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
        } else spare
        pixels.eraseColor(Color.TRANSPARENT)
        // Keep crop offsets, native-size positioning and masks in widget coordinates.
        val canvas = Canvas(pixels)
        canvas.scale(w.toFloat() / width, h.toFloat() / height)
        painter.draw(canvas, style, source, width, height)
        return pixels
    }
}
