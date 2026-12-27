package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot

/**
 * Music strip for navigation-wide layouts which have no media widgets of their own.
 *
 * It lives in the otherwise empty lower-right sidebar, outside the 840×420 video slot.
 * The card only appears while a track is playing or paused, so the normal driving page
 * is unchanged without music.
 */
internal object NavWideMusicCard {
    internal const val LEFT = 1073f
    internal const val TOP = 280f
    internal const val RIGHT = 1270f
    internal const val BOTTOM = 458f
    private const val PAD = 12f
    private const val COVER = 62f

    private val card = RectF()
    private val dest = RectF()
    private val source = Rect()
    private val clip = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val image = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val regular = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    private val bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    fun isVisible(music: L31MusicRenderState?): Boolean {
        val snap = music?.snapshot ?: return false
        return snap.hasTrack && (snap.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING ||
            snap.playbackState == L31MusicSnapshot.PLAYBACK_PAUSED)
    }

    fun draw(
        canvas: Canvas,
        music: L31MusicRenderState?,
        dark: Boolean,
        nowElapsedMs: Long,
    ): Boolean {
        val state = music ?: return false
        val snap = state.snapshot
        if (!isVisible(music)) return false

        val colTitle = if (dark) 0xFFF1F5F9.toInt() else 0xFF0F172A.toInt()
        val colSub = if (dark) 0xFF94A3B8.toInt() else 0xFF64748B.toInt()
        val colAccent = if (dark) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt()
        val colBorder = if (dark) 0xFF2A3A50.toInt() else 0xFFD5E0EE.toInt()
        val colBg = if (dark) 0xF20D1726.toInt() else 0xF7FFFFFF.toInt()

        card.set(LEFT, TOP, RIGHT, BOTTOM)
        fill.style = Paint.Style.FILL
        fill.color = colBg
        canvas.drawRoundRect(card, 14f, 14f, fill)
        stroke.color = colBorder
        stroke.strokeWidth = 1f
        canvas.drawRoundRect(card, 14f, 14f, stroke)

        val coverLeft = LEFT + PAD
        val coverTop = TOP + PAD
        val coverRight = coverLeft + COVER
        val coverBottom = coverTop + COVER
        drawCover(canvas, state, coverLeft, coverTop, coverRight, coverBottom, dark, colAccent, colSub)

        val playing = snap.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING
        val textLeft = coverRight + 8f
        val textWidth = RIGHT - PAD - textLeft
        drawFitted(canvas, snap.title.ifBlank { "未知歌曲" }, textLeft, coverTop + 23f,
            textWidth, 18f, colTitle, true, Paint.Align.LEFT)
        if (snap.artist.isNotBlank()) {
            drawFitted(canvas, snap.artist, textLeft, coverTop + 45f,
                textWidth, 13f, colSub, false, Paint.Align.LEFT)
        }

        val barTop = coverBottom + 8f
        val barLeft = LEFT + PAD
        val barRight = RIGHT - PAD
        fill.style = Paint.Style.FILL
        fill.color = withAlpha(colSub, 0.20f)
        canvas.drawRoundRect(RectF(barLeft, barTop, barRight, barTop + 3f), 1.5f, 1.5f, fill)
        if (snap.durationMs > 0L) {
            val pos = snap.estimatePositionMs(nowElapsedMs)
            val fraction = (pos.toFloat() / snap.durationMs.toFloat()).coerceIn(0f, 1f)
            if (fraction > 0f) {
                val end = barLeft + (barRight - barLeft) * fraction
                fill.color = if (playing) colAccent else withAlpha(colAccent, 0.65f)
                canvas.drawRoundRect(RectF(barLeft, barTop, end.coerceAtLeast(barLeft + 3f), barTop + 3f),
                    1.5f, 1.5f, fill)
            }
        }

        val lyricLeft = LEFT + PAD
        val lyricWidth = RIGHT - LEFT - PAD * 2f
        val lines = L31AuroraWingLogic.resolveLyricWindow(
            state.lyrics,
            snap.estimatePositionMs(nowElapsedMs),
        )
        val hasLyrics = lines.current.isNotBlank()
        if (hasLyrics) {
            if (lines.prev.isNotBlank()) {
                drawFitted(canvas, lines.prev, lyricLeft + lyricWidth / 2f, barTop + 24f,
                    lyricWidth, 13f, withAlpha(colSub, 0.72f), false, Paint.Align.CENTER)
            }
            drawFitted(canvas, lines.current, lyricLeft + lyricWidth / 2f, barTop + 51f,
                lyricWidth, 18f, if (playing) colAccent else colSub, true, Paint.Align.CENTER)
            if (lines.next.isNotBlank()) {
                drawFitted(canvas, lines.next, lyricLeft + lyricWidth / 2f, barTop + 76f,
                    lyricWidth, 14f, colSub, false, Paint.Align.CENTER)
            }
        } else {
            drawFitted(canvas, "暂无歌词", lyricLeft + lyricWidth / 2f, barTop + 43f,
                lyricWidth, 15f, colSub, false, Paint.Align.CENTER)
        }
        return true
    }

    private fun drawCover(
        canvas: Canvas,
        state: L31MusicRenderState,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        dark: Boolean,
        accent: Int,
        sub: Int,
    ) {
        dest.set(left, top, right, bottom)
        val bitmap = state.coverBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val saved = canvas.save()
        try {
            clip.rewind()
            clip.addRoundRect(dest, 10f, 10f, Path.Direction.CW)
            canvas.clipPath(clip)
            if (bitmap != null) {
                source.set(0, 0, bitmap.width, bitmap.height)
                image.isFilterBitmap = true
                canvas.drawBitmap(bitmap, source, dest, image)
            } else {
                fill.style = Paint.Style.FILL
                fill.color = withAlpha(accent, if (dark) 0.22f else 0.13f)
                canvas.drawRect(dest, fill)
                val cx = (left + right) / 2f
                val cy = (top + bottom) / 2f
                stroke.color = withAlpha(accent, 0.65f)
                stroke.strokeWidth = 2f
                for (radius in floatArrayOf(23f, 17f, 10f)) {
                    canvas.drawCircle(cx, cy, radius, stroke)
                }
                fill.color = accent
                fill.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, 4f, fill)
            }
        } finally {
            canvas.restoreToCount(saved)
        }
        stroke.color = withAlpha(if (dark) sub else accent, 0.24f)
        stroke.strokeWidth = 1f
        canvas.drawRoundRect(dest, 10f, 10f, stroke)
    }

    private fun drawFitted(
        canvas: Canvas,
        raw: String,
        x: Float,
        baseline: Float,
        maxWidth: Float,
        size: Float,
        color: Int,
        isBold: Boolean,
        align: Paint.Align,
    ) {
        text.typeface = if (isBold) bold else regular
        text.textSize = size
        text.color = color
        text.textAlign = align
        text.isFakeBoldText = false
        val fitted = ellipsize(raw.trim(), maxWidth)
        if (fitted.isNotEmpty()) canvas.drawText(fitted, x, baseline, text)
    }

    private fun ellipsize(raw: String, maxWidth: Float): String {
        if (raw.isEmpty() || text.measureText(raw) <= maxWidth) return raw
        val dots = text.measureText("…")
        val available = maxWidth - dots
        if (available <= 0f) return ""
        var count = text.breakText(raw, true, available, null)
        if (count > 0 && raw[count - 1].isHighSurrogate()) count--
        return if (count <= 0) "" else raw.substring(0, count).trimEnd() + "…"
    }

    private fun withAlpha(color: Int, fraction: Float): Int =
        Color.argb((Color.alpha(color) * fraction.coerceIn(0f, 1f)).toInt(), Color.red(color), Color.green(color), Color.blue(color))
}
