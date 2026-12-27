package org.wulingcluster.theme

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import org.wulingcluster.sdk.L31LyricLine
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot

/** 逐句时间轴。只在歌词变化时整理顺序，每帧从播放位置定位，跳播、倍速和暂停都沿用播放器时钟。 */
internal class NavBayLyrics {
    private var source: List<L31LyricLine>? = null
    private var lines: List<L31LyricLine> = emptyList()
    private var snapshot: L31MusicSnapshot? = null
    private var previousFrame = 0L
    private var singleElapsed = 0L
    private var single = false
    private var active = -1
    private var position = 0L

    val prev get() = lines.getOrNull(active - 1)?.text.orEmpty()
    val current get() = lines.getOrNull(active)?.text.orEmpty()
    val next get() = lines.getOrNull(active + 1)?.text.orEmpty()
    @Volatile var isScrolling = false
        private set

    fun reset() {
        source = null
        lines = emptyList()
        snapshot = null
        active = -1
        singleElapsed = 0L
        single = false
        isScrolling = false
    }

    fun select(music: L31MusicRenderState, elapsedMs: Long) {
        val old = snapshot
        val snap = music.snapshot
        val newTrack = old == null || old.sourceEpoch != snap.sourceEpoch || old.trackRevision != snap.trackRevision ||
            old.sourcePkg != snap.sourcePkg || old.title != snap.title || old.artist != snap.artist
        val now = elapsedMs.coerceAtLeast(0L)
        if (newTrack || source != music.lyrics || old?.lyricsRevision != snap.lyricsRevision) {
            val previousSingle = if (single) current else ""
            lines = normalize(music.lyrics)
            single = lines.size == 1 && lines[0].timeMs == 0L
            // 厂商单句回退的时间固定为 0，不能把整首进度当成本句进度。
            if (newTrack || !single || previousSingle != lines[0].text) {
                singleElapsed = 0L
                previousFrame = now
            }
        }
        source = music.lyrics
        if (single && old?.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING) {
            val delta = (now - previousFrame).coerceIn(0L, MAX_SPAN)
            singleElapsed = (singleElapsed + delta).coerceAtMost(MAX_SPAN)
        }
        previousFrame = now
        snapshot = snap
        isScrolling = false
        position = snap.estimatePositionMs(now)
        if (lines.isEmpty()) {
            active = -1
            return
        }
        var lo = 0
        var hi = lines.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= position) lo = mid + 1 else hi = mid
        }
        // 前奏期间先显示首句，等到时间戳后再滚动。
        active = maxOf(0, lo - 1)
    }

    /** 返回向左平移的像素数。无下一时间戳时以约 48 px/s 匀速移动并限制最长滚动时间。 */
    fun offsetPx(overflow: Float, frozen: Boolean): Float {
        isScrolling = false
        val snap = snapshot ?: return 0f
        if (active < 0 || !overflow.isFinite() || overflow <= 0f) return 0f
        val start = lines[active].timeMs
        val elapsed = if (single) singleElapsed else position - start
        if (elapsed < 0L) return 0f
        val following = lines.getOrNull(active + 1)
        val span = if (following != null) {
            (following.timeMs - start).coerceAtMost(MAX_SPAN)
        } else {
            (overflow * (1000f / 48f) + 900f).toLong().coerceIn(1800L, MAX_SPAN)
        }
        // 下一时间戳可能落在歌曲结束之后，播放器时钟到达上限时不能再等待后续进度。
        val duration = if (single || snap.durationMs <= 0L) span else minOf(span, snap.durationMs - start)
        if (duration <= 0L) return 0f
        val hold = minOf(duration / 6L, 450L)
        val end = duration - hold
        if (elapsed >= end) return overflow
        isScrolling = !frozen && snap.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING
        if (elapsed <= hold) return 0f
        return overflow * ((elapsed - hold).toFloat() / (end - hold))
    }

    private fun normalize(raw: List<L31LyricLine>): List<L31LyricLine> {
        if (raw.isEmpty()) return emptyList()
        val result = ArrayList<L31LyricLine>(raw.size)
        for (item in raw) {
            val text = item.text.trim()
            if (text.isNotEmpty()) result.add(L31LyricLine(item.timeMs.coerceAtLeast(0L), text))
        }
        result.sortBy { it.timeMs }
        // 同一时间的最后一条与现有歌词选择规则一致，邻句必须有不同的时间戳。
        var count = 0
        for (i in result.indices) {
            val item = result[i]
            if (count > 0 && result[count - 1].timeMs == item.timeMs) count--
            result[count++] = item
        }
        if (count < result.size) result.subList(count, result.size).clear()
        return result
    }

    private companion object {
        const val MAX_SPAN = 12_000L
    }
}

/** 官方导航副舱的歌词只占进度条下方，静止的前后句省略，当前句用独立裁剪区横移。 */
internal class NavBayLyricCanvas {
    private val lyrics = NavBayLyrics()
    val isScrolling: Boolean get() = lyrics.isScrolling
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private var previous = ""
    private var current = ""
    private var next = ""
    private var previousLabel = ""
    private var nextLabel = ""
    private var overflow = 0f
    private var edgeColor = 0
    private var edgeMask = 0
    private var edgeFade: Shader? = null

    fun reset() {
        lyrics.reset()
        previous = ""
        current = ""
        next = ""
        previousLabel = ""
        nextLabel = ""
        overflow = 0f
        edgeFade = null
        edgeMask = 0
    }

    // 只淡出仍有内容在窗口外的一端。画笔着色不需要创建离屏图层。
    private fun fade(color: Int, offset: Float): Shader? {
        if (overflow <= 0f) return null
        val mask = (if (offset > 0f) 1 else 0) or (if (offset < overflow) 2 else 0)
        if (mask != edgeMask || color != edgeColor) {
            val clear = color and 0x00ffffff
            val start = if (mask and 1 != 0) clear else color
            val end = if (mask and 2 != 0) clear else color
            edgeFade = LinearGradient(LEFT, 0f, LEFT + WIDTH, 0f, intArrayOf(start, color, color, end),
                floatArrayOf(0f, 16f / WIDTH, 1f - 16f / WIDTH, 1f), Shader.TileMode.CLAMP)
            edgeColor = color
            edgeMask = mask
        }
        return edgeFade
    }

    fun draw(canvas: Canvas, music: L31MusicRenderState, elapsedMs: Long, frozen: Boolean, p: M5Tokens) {
        lyrics.select(music, elapsedMs)
        paint.typeface = Typeface.DEFAULT
        paint.color = p.sub
        paint.textSize = 17f
        if (lyrics.current.isEmpty()) {
            canvas.drawText("暂无歌词", LEFT, 395f, paint)
            return
        }
        if (previous != lyrics.prev) {
            previous = lyrics.prev
            previousLabel = fit(previous)
        }
        if (previousLabel.isNotEmpty()) canvas.drawText(previousLabel, LEFT, 358f, paint)
        paint.textSize = 18f
        if (next != lyrics.next) {
            next = lyrics.next
            nextLabel = fit(next)
        }
        if (nextLabel.isNotEmpty()) canvas.drawText(nextLabel, LEFT, 429f, paint)

        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 24f
        if (music.snapshot.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING) paint.color = p.lyric
        if (current != lyrics.current) {
            current = lyrics.current
            overflow = (paint.measureText(current) - WIDTH).coerceAtLeast(0f)
        }
        val offset = lyrics.offsetPx(overflow, frozen)
        val save = canvas.save()
        try {
            canvas.clipRect(LEFT, 365f, LEFT + WIDTH, 405f)
            paint.shader = fade(paint.color, offset)
            canvas.drawText(current, LEFT - offset, 395f, paint)
        } finally {
            paint.shader = null
            canvas.restoreToCount(save)
        }
    }

    private fun fit(text: String): String {
        if (text.isEmpty() || paint.measureText(text) <= WIDTH) return text
        var n = paint.breakText(text, true, WIDTH - paint.measureText("…"), null)
        if (n > 0 && text[n - 1].isHighSurrogate()) n--
        return text.substring(0, n).trimEnd() + "…"
    }

    private companion object {
        const val LEFT = L31AuroraWingLogic.SUB_BAY_X
        const val WIDTH = L31AuroraWingLogic.SUB_BAY_W
    }
}
