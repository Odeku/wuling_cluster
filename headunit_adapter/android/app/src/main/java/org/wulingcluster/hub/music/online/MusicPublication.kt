package org.wulingcluster.hub.music.online

import org.wulingcluster.sdk.L31MusicSnapshot
import kotlin.math.abs

internal fun StandardMediaState.sameMetadata(other: StandardMediaState): Boolean =
    packageName == other.packageName && durationMs == other.durationMs && mediaId == other.mediaId &&
        title == other.title && artist == other.artist && album == other.album

/** Compare against the last *published* anchor so small errors cannot accumulate indefinitely. */
internal fun sameMediaPlayback(a: StandardMediaState?, b: StandardMediaState?): Boolean {
    if (a === b) return true
    if (a == null || b == null ||
        a.playbackState != b.playbackState || a.playbackSpeed != b.playbackSpeed ||
        !a.sameMetadata(b)
    ) return false
    if (a.playbackState != L31MusicSnapshot.PLAYBACK_PLAYING) return a.positionMs == b.positionMs
    if (a.capturedElapsedMs == b.capturedElapsedMs) return a.positionMs == b.positionMs
    val time = maxOf(a.capturedElapsedMs, b.capturedElapsedMs)
    fun projected(state: StandardMediaState): Long {
        val elapsed = time - state.capturedElapsedMs
        val position = state.positionMs + (elapsed * state.playbackSpeed.toDouble()).toLong()
        return if (state.durationMs > 0) minOf(state.durationMs, position) else position
    }
    return abs(projected(a) - projected(b)) <= 100L
}

internal fun shouldPublishMusic(
    previous: StandardMediaState?,
    next: StandardMediaState,
    snapshot: L31MusicSnapshot,
    lyricsRevision: Long,
    coverRevision: Long,
): Boolean = snapshot.lyricsRevision != lyricsRevision || snapshot.coverRevision != coverRevision ||
    !sameMediaPlayback(previous, next)

internal fun preferVendor(standard: StandardMediaState?, vendor: VendorMediaState?): Boolean {
    if (vendor?.isActive != true) return false
    if (standard == null || standard.playbackState != L31MusicSnapshot.PLAYBACK_PLAYING) return true
    val pkg = standard.packageName
    return pkg.startsWith("org.wulingcluster.vendor.") ||
        pkg == "com.sgmw.local.media" || pkg == "com.android.bluetooth"
}
