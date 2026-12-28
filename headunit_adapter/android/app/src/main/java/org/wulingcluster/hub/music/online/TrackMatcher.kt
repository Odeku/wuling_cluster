package org.wulingcluster.hub.music.online

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** Metadata observed from a standard MediaSession (never includes lyrics fetched from an app). */
data class ObservedTrack(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val mediaId: String = "",
    val sourcePackage: String = "",
)

/** One search result from a lyrics provider. `hash`/`id` identify the provider's recording. */
data class TrackCandidate(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val id: String,
    val hash: String = "",
    val coverUrl: String = "",
)

/**
 * Conservative recording matcher. Title must agree after punctuation/case normalization and a
 * duration-aware recording must be within tolerance. Provider ids (for example KuGou's hash
 * exposed in a MediaSession MEDIA_ID) break ties between covers/live versions.
 */
object TrackMatcher {
    fun normalize(value: String): String {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
        val out = StringBuilder(folded.length)
        var i = 0
        while (i < folded.length) {
            val cp = folded.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) out.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun matchesId(mediaId: String, candidate: TrackCandidate): Boolean {
        val observed = mediaId.trim().lowercase(Locale.ROOT)
            .removePrefix("kg_").removePrefix("kugou_")
            .removePrefix("ne_").removePrefix("netease_")
        if (observed.isEmpty()) return false
        return (candidate.hash.isNotEmpty() && observed == candidate.hash.lowercase(Locale.ROOT)) ||
            (candidate.id.isNotEmpty() && observed == candidate.id.lowercase(Locale.ROOT))
    }

    private val BRACKETS = Regex("[\\(（\\[【].*?[\\)）\\]】]")
    private val WHITESPACE = Regex("\\s+")
    private val VARIANT_MARKERS = listOf(
        "live", "dj", "remix", "cover", "inst", "karaoke",
        "伴奏", "翻唱", "现场", "片段", "铃声", "纯音乐", "加速", "降速", "变调",
        "串烧", "混音", "舞曲", "电音", "改编", "女声版", "男声版", "钢琴版", "吉他版", "架子鼓",
    )

    fun baseTitle(value: String): String = BRACKETS.replace(value, " ").let { WHITESPACE.replace(it, " ").trim() }

    private fun hasVariantMarker(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        return VARIANT_MARKERS.any { marker ->
            if (marker.all { it.code < 128 }) {
                Regex("(?<![a-z0-9])" + Regex.escape(marker) + "(?![a-z0-9])").containsMatchIn(lower)
            } else {
                marker in lower
            }
        }
    }

    private fun titleMatches(observedTitle: String, candidateTitle: String, candidateArtist: String): Boolean {
        if (observedTitle == candidateTitle) return true
        // Some AVRCP stacks deliver "title - artist" as one TITLE field with no ARTIST key.
        if (candidateTitle.isNotEmpty() && candidateArtist.isNotEmpty()) {
            return observedTitle == candidateTitle + candidateArtist || observedTitle == candidateArtist + candidateTitle
        }
        return false
    }

    fun choose(
        track: ObservedTrack,
        candidates: List<TrackCandidate>,
        toleranceMs: Long = DEFAULT_TOLERANCE_MS,
        allowBaseTitle: Boolean = false,
    ): TrackCandidate? {
        val wantedTitle = normalize(track.title)
        if (wantedTitle.isEmpty()) return null
        val wantedArtist = normalize(track.artist)
        val relaxedAllowed = allowBaseTitle && !hasVariantMarker(track.title)
        val wantedBase = if (relaxedAllowed) normalize(baseTitle(track.title)) else ""
        val observedDuration = track.durationMs.coerceAtLeast(0L)
        val scored = ArrayList<Pair<TrackCandidate, Long>>()
        for (candidate in candidates) {
            val candidateTitle = normalize(candidate.title)
            val candidateArtist = normalize(candidate.artist)
            val titleOk = titleMatches(wantedTitle, candidateTitle, candidateArtist) ||
                (wantedBase.isNotEmpty() && candidateTitle != wantedTitle && !hasVariantMarker(candidate.title) &&
                    normalize(baseTitle(candidate.title)) == wantedBase)
            if (!titleOk) continue
            val candidateDuration = candidate.durationMs.coerceAtLeast(0L)
            val durationKnown = observedDuration > 0L && candidateDuration > 0L
            val delta = if (durationKnown) {
                abs(candidateDuration - observedDuration)
            } else {
                Long.MAX_VALUE / 4
            }
            // Bluetooth/AVRCP may omit duration; exact title + artist is still usable then.
            if (durationKnown && delta > toleranceMs) continue
            val artist = candidateArtist
            val artistKnown = wantedArtist.isNotEmpty() && artist.isNotEmpty()
            // When both sides identify the singer, do not fall back to a namesake/cover version.
            if (artistKnown && wantedArtist != artist && wantedArtist !in artist && artist !in wantedArtist) continue
            var score = 0L
            if (matchesId(track.mediaId, candidate)) score += 10_000_000_000L
            if (durationKnown) score += 1_000_000_000L - delta
            else if (observedDuration == 0L && candidateDuration > 0L) score += 500_000_000L
            if (artistKnown) {
                if (wantedArtist == artist) score += 50_000_000L
                else score += 25_000_000L
            } else if (wantedArtist.isEmpty()) {
                // Unknown artist: duration still decides, but prefer a recording carrying metadata.
                if (artist.isNotEmpty()) score += 100_000L
            }
            scored += candidate to score
        }
        return scored.maxWithOrNull(compareBy<Pair<TrackCandidate, Long>> { it.second }.thenBy { it.first.id })?.first
    }

    const val DEFAULT_TOLERANCE_MS = 5_000L
}
