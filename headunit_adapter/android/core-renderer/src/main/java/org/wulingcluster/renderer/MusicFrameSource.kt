package org.wulingcluster.renderer

import org.wulingcluster.sdk.L31MusicDataSource
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot

/** One frame sees one snapshot. Position-only bridge updates share the visible playback clock. */
internal class MusicFrameSource : L31MusicDataSource {
    private var value = L31MusicRenderState()
    private var acceptedAt = Long.MIN_VALUE

    override fun snapshotMusic() = value
    override fun musicStateVersion() = value.stateVersion

    fun reset() {
        value = L31MusicRenderState()
        acceptedAt = Long.MIN_VALUE
    }

    fun select(next: L31MusicRenderState, now: Long, interval: Long): L31MusicRenderState {
        if (value === next) return value
        val a = value.snapshot
        val b = next.snapshot
        if (acceptedAt != Long.MIN_VALUE && now >= acceptedAt && now - acceptedAt < interval &&
            a.hasTrack && b.hasTrack && a.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING &&
            a.playbackState == b.playbackState && a.playbackSpeed == b.playbackSpeed &&
            a.sourceEpoch == b.sourceEpoch && a.trackRevision == b.trackRevision && a.sourcePkg == b.sourcePkg &&
            a.title == b.title && a.artist == b.artist && a.durationMs == b.durationMs &&
            value.coverRevision == next.coverRevision && value.coverBitmap === next.coverBitmap &&
            a.lyricsRevision == b.lyricsRevision && value.lyrics == next.lyrics &&
            kotlin.math.abs(a.estimatePositionMs(now) - b.estimatePositionMs(now)) < 500L
        ) return value
        value = next
        acceptedAt = now
        return value
    }
}
