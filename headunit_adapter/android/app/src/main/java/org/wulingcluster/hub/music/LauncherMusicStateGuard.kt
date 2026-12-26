package org.wulingcluster.hub.music

import org.wulingcluster.sdk.L31LyricLine
import org.wulingcluster.sdk.L31MusicSnapshot

/** 音乐状态/歌词/封面统一三元主键，按字典序判新以防 A→B→A 串曲与桌面重启版本重置碰撞。 */
data class MusicContentKey(
    val sourceEpoch: Long,
    val trackRevision: Long,
    val contentRevision: Long,
) : Comparable<MusicContentKey> {

    fun isSameTrack(other: MusicContentKey): Boolean =
        sourceEpoch == other.sourceEpoch && trackRevision == other.trackRevision

    override fun compareTo(other: MusicContentKey): Int {
        val epochCmp = sourceEpoch.compareTo(other.sourceEpoch)
        if (epochCmp != 0) return epochCmp
        val trackCmp = trackRevision.compareTo(other.trackRevision)
        if (trackCmp != 0) return trackCmp
        return contentRevision.compareTo(other.contentRevision)
    }
}

/**
 * 纯状态守卫（无 Android 运行时依赖，供单测直接覆盖）：
 * 1. 快照按 `(sourceEpoch, trackRevision, seq)` 严格递增判新；
 * 2. 歌词按 `(sourceEpoch, trackRevision, lyricsRevision)` 严格匹配当前曲目并截断到 240 行 / 单行 ≤96 字；
 * 3. 封面按 `(sourceEpoch, trackRevision, coverRevision)` 匹配当前曲目后才允许提交；
 * 4. 切换 `sourceEpoch` / `trackRevision` 或断连时立即清空旧曲歌词与封面槽位。
 */
class LauncherMusicStateGuard {

    data class SnapshotDecision(
        val accepted: Boolean,
        val clearOldCover: Boolean,
        val coverKeyToFetch: MusicContentKey?,
        val stateVersion: Long,
    )

    data class LyricsDecision(
        val accepted: Boolean,
        val stateVersion: Long,
    )

    data class CoverCommitDecision(
        val accepted: Boolean,
        val evictPreviousCover: Boolean,
        val stateVersion: Long,
    )

    data class ResetDecision(
        val clearOldCover: Boolean,
        val stateVersion: Long,
    )

    var snapshot: L31MusicSnapshot = L31MusicSnapshot()
        private set

    var lyrics: List<L31LyricLine> = emptyList()
        private set

    var stateVersion: Long = 0L
        private set

    var appliedCoverKey: MusicContentKey? = null
        private set

    var appliedLyricsKey: MusicContentKey? = null
        private set

    private var hasActiveSnapshot: Boolean = false
    private var settledCoverKey: MusicContentKey? = null
    private var inFlightCoverKey: MusicContentKey? = null

    val appliedCoverRevision: Long
        get() = appliedCoverKey?.contentRevision ?: 0L

    fun applySnapshot(incoming: L31MusicSnapshot): SnapshotDecision {
        if (incoming.sourceEpoch < 0L ||
            incoming.trackRevision < 0L ||
            incoming.seq < 0L ||
            incoming.coverRevision < 0L ||
            incoming.lyricsRevision < 0L
        ) {
            return SnapshotDecision(
                accepted = false,
                clearOldCover = false,
                coverKeyToFetch = null,
                stateVersion = stateVersion,
            )
        }

        val incomingKey = MusicContentKey(incoming.sourceEpoch, incoming.trackRevision, incoming.seq)
        val previous = snapshot
        if (hasActiveSnapshot) {
            val previousKey = MusicContentKey(previous.sourceEpoch, previous.trackRevision, previous.seq)
            if (incomingKey <= previousKey) {
                return SnapshotDecision(
                    accepted = false,
                    clearOldCover = false,
                    coverKeyToFetch = null,
                    stateVersion = stateVersion,
                )
            }
        }

        val trackChanged = !hasActiveSnapshot ||
            incoming.sourceEpoch != previous.sourceEpoch ||
            incoming.trackRevision != previous.trackRevision

        val normalized = incoming.copy(
            sourcePkg = sanitizeText(incoming.sourcePkg, MAX_SOURCE_PKG_CHARS),
            title = sanitizeText(incoming.title, MAX_TITLE_CHARS),
            artist = sanitizeText(incoming.artist, MAX_ARTIST_CHARS),
            positionMs = incoming.positionMs.coerceAtLeast(0L),
            durationMs = incoming.durationMs.coerceAtLeast(0L),
            playbackSpeed = if (incoming.playbackSpeed.isFinite()) {
                incoming.playbackSpeed.coerceIn(0.25f, 3f)
            } else {
                1f
            },
            bridgeAvailable = true,
            unavailableReason = "",
        )

        var clearOldCover = false
        if (!normalized.hasTrack || trackChanged) {
            lyrics = emptyList()
            appliedLyricsKey = null
            if (appliedCoverKey != null) {
                clearOldCover = true
            }
            appliedCoverKey = null
            settledCoverKey = null
            inFlightCoverKey = null
        } else {
            if (normalized.lyricsRevision == 0L ||
                (appliedLyricsKey != null && appliedLyricsKey!!.contentRevision != normalized.lyricsRevision)
            ) {
                lyrics = emptyList()
                appliedLyricsKey = null
            }
            if (normalized.coverRevision == 0L ||
                (appliedCoverKey != null && appliedCoverKey!!.contentRevision != normalized.coverRevision)
            ) {
                if (appliedCoverKey != null) {
                    clearOldCover = true
                }
                appliedCoverKey = null
                settledCoverKey = null
                inFlightCoverKey = null
            }
        }

        snapshot = normalized
        hasActiveSnapshot = true
        stateVersion++

        val coverKeyToFetch = if (normalized.hasTrack && normalized.coverRevision > 0L) {
            val candidate = MusicContentKey(
                sourceEpoch = normalized.sourceEpoch,
                trackRevision = normalized.trackRevision,
                contentRevision = normalized.coverRevision,
            )
            if (candidate != appliedCoverKey &&
                candidate != settledCoverKey &&
                candidate != inFlightCoverKey
            ) {
                candidate
            } else {
                null
            }
        } else {
            null
        }

        return SnapshotDecision(
            accepted = true,
            clearOldCover = clearOldCover,
            coverKeyToFetch = coverKeyToFetch,
            stateVersion = stateVersion,
        )
    }

    fun applyLyrics(
        sourceEpoch: Long,
        trackRevision: Long,
        lyricsRevision: Long,
        lineTimesMs: LongArray?,
        lineTexts: Array<out String?>?,
    ): LyricsDecision {
        if (!hasActiveSnapshot || !snapshot.hasTrack || lyricsRevision <= 0L) {
            return LyricsDecision(accepted = false, stateVersion = stateVersion)
        }
        if (sourceEpoch != snapshot.sourceEpoch || trackRevision != snapshot.trackRevision) {
            return LyricsDecision(accepted = false, stateVersion = stateVersion)
        }
        if (snapshot.lyricsRevision > 0L && lyricsRevision < snapshot.lyricsRevision) {
            return LyricsDecision(accepted = false, stateVersion = stateVersion)
        }
        val incomingKey = MusicContentKey(sourceEpoch, trackRevision, lyricsRevision)
        val existing = appliedLyricsKey
        if (existing != null && existing.isSameTrack(incomingKey) && incomingKey.contentRevision <= existing.contentRevision) {
            return LyricsDecision(accepted = false, stateVersion = stateVersion)
        }

        lyrics = sanitizeLyrics(lineTimesMs, lineTexts)
        appliedLyricsKey = incomingKey
        stateVersion++
        return LyricsDecision(accepted = true, stateVersion = stateVersion)
    }

    fun isCoverStillWanted(key: MusicContentKey): Boolean {
        if (!hasActiveSnapshot || !snapshot.hasTrack || key.contentRevision <= 0L) return false
        return key.sourceEpoch == snapshot.sourceEpoch &&
            key.trackRevision == snapshot.trackRevision &&
            key.contentRevision == snapshot.coverRevision &&
            key != appliedCoverKey
    }

    fun markCoverFetchStarted(key: MusicContentKey): Boolean {
        if (!isCoverStillWanted(key) || key == settledCoverKey) return false
        inFlightCoverKey = key
        return true
    }

    fun commitCover(key: MusicContentKey): CoverCommitDecision {
        if (inFlightCoverKey == key) {
            inFlightCoverKey = null
        }
        if (!isCoverStillWanted(key)) {
            return CoverCommitDecision(
                accepted = false,
                evictPreviousCover = false,
                stateVersion = stateVersion,
            )
        }
        val evictPrevious = appliedCoverKey != null
        appliedCoverKey = key
        settledCoverKey = key
        stateVersion++
        return CoverCommitDecision(
            accepted = true,
            evictPreviousCover = evictPrevious,
            stateVersion = stateVersion,
        )
    }

    fun markCoverSettledEmpty(key: MusicContentKey) {
        if (inFlightCoverKey == key) {
            inFlightCoverKey = null
        }
        if (isCoverStillWanted(key)) {
            settledCoverKey = key
        }
    }

    fun markCoverFetchTransientFailure(key: MusicContentKey) {
        if (inFlightCoverKey == key) {
            inFlightCoverKey = null
        }
    }

    fun resetOnDisconnect(reason: String = "disconnected"): ResetDecision {
        val clearOldCover = appliedCoverKey != null
        hasActiveSnapshot = false
        snapshot = L31MusicSnapshot(
            bridgeAvailable = false,
            unavailableReason = reason,
        )
        lyrics = emptyList()
        appliedLyricsKey = null
        appliedCoverKey = null
        settledCoverKey = null
        inFlightCoverKey = null
        stateVersion++
        return ResetDecision(clearOldCover = clearOldCover, stateVersion = stateVersion)
    }

    companion object {
        const val MAX_LYRIC_LINES = 240
        const val MAX_LYRIC_LINE_CHARS = 96
        private const val MAX_SOURCE_PKG_CHARS = 128
        private const val MAX_TITLE_CHARS = 160
        private const val MAX_ARTIST_CHARS = 120

        fun sanitizeLyrics(
            lineTimesMs: LongArray?,
            lineTexts: Array<out String?>?,
        ): List<L31LyricLine> {
            if (lineTimesMs == null || lineTexts == null) return emptyList()
            val pairCount = minOf(lineTimesMs.size, lineTexts.size)
            if (pairCount <= 0) return emptyList()
            val result = ArrayList<L31LyricLine>(minOf(pairCount, MAX_LYRIC_LINES))
            for (i in 0 until pairCount) {
                if (result.size >= MAX_LYRIC_LINES) break
                val text = sanitizeText(lineTexts[i], MAX_LYRIC_LINE_CHARS)
                if (text.isEmpty()) continue
                result.add(L31LyricLine(timeMs = lineTimesMs[i].coerceAtLeast(0L), text = text))
            }
            if (result.size > 1) {
                result.sortBy { it.timeMs }
            }
            return result
        }

        private fun sanitizeText(raw: String?, maxChars: Int): String {
            if (raw.isNullOrEmpty() || maxChars <= 0) return ""
            val cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim()
            if (cleaned.length <= maxChars) return cleaned
            val end = if (Character.isHighSurrogate(cleaned[maxChars - 1])) maxChars - 1 else maxChars
            return cleaned.substring(0, end)
        }
    }
}
