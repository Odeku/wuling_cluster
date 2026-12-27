package org.wulingcluster.hub.music.online

import org.wulingcluster.sdk.L31MusicSnapshot

/** Snapshot supplied by the head unit's own read-only media-centre service. */
data class VendorMediaState(
    val title: String,
    val artist: String,
    val album: String,
    val mediaId: String,
    val coverUrl: String,
    val durationMs: Long,
    val playbackState: Int,
    val positionMs: Long,
    val playbackSpeed: Float,
    val positionCapturedElapsedMs: Long,
    val source: String,
    val lyricLine: String,
    val revision: Long,
) {
    val isActive: Boolean
        get() = title.isNotBlank() && (playbackState == L31MusicSnapshot.PLAYBACK_PLAYING || playbackState == L31MusicSnapshot.PLAYBACK_PAUSED)
}
 
