package org.wulingcluster.hub.music.online

/** A single timed lyric line. All timestamps are absolute from the start of the track. */
data class TimedLyricLine(
    val timeMs: Long,
    val text: String,
)

/**
 * Parses ordinary and enhanced LRC without relying on Android classes so the rules can be
 * exercised by JVM tests. The display layer only needs timestamped text, not credit tags.
 */
object LyricsParser {
    private val timeTag = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val offsetTag = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("""\s+""")
    private val htmlTag = Regex("""<[^>]{1,32}>""")

    fun parse(raw: String, maxLines: Int = 240): List<TimedLyricLine> {
        if (raw.isBlank() || maxLines <= 0) return emptyList()
        val text = raw.replace("\uFEFF", "")
        val offsetMs = offsetTag.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val result = ArrayList<TimedLyricLine>()
        for (sourceLine in text.lineSequence()) {
            val line = sourceLine.trim()
            if (line.isEmpty()) continue
            val tags = timeTag.findAll(line).toList()
            if (tags.isEmpty()) continue
            val lyric = decodeEntities(
                line.substring(tags.last().range.last + 1)
                    .replace(htmlTag, "")
            ).replace(whitespace, " ").trim().take(MAX_LINE_CHARS)
            if (lyric.isEmpty()) continue
            for (tag in tags) {
                val minutes = tag.groupValues[1].toLongOrNull() ?: continue
                val seconds = tag.groupValues[2].toLongOrNull() ?: continue
                if (seconds !in 0..59) continue
                val fraction = tag.groupValues[3]
                val millis = when (fraction.length) {
                    0 -> 0L
                    1 -> (fraction.toLongOrNull() ?: 0L) * 100L
                    2 -> (fraction.toLongOrNull() ?: 0L) * 10L
                    else -> fraction.take(3).toLongOrNull() ?: 0L
                }
                val time = (minutes * 60_000L + seconds * 1_000L + millis - offsetMs).coerceAtLeast(0L)
                result += TimedLyricLine(time, lyric)
            }
        }
        return result.sortedBy { it.timeMs }.take(maxLines)
    }

    private fun decodeEntities(value: String): String {
        if ('&' !in value) return value
        return value
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
    }

    const val MAX_LINE_CHARS = 96
}
