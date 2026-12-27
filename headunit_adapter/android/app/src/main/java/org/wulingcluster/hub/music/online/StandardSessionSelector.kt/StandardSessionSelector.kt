package org.wulingcluster.hub.music.online

import android.media.session.PlaybackState

/** Plain metadata from an ordinary third-party MediaSession. No notification text is retained. */
data class StandardSessionCandidate(
    val packageName: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val mediaId: String,
    val playbackState: Int,
)

/**
 * Selects any readable Android media session: independent apps, the system local player and
 * Bluetooth. No vendor launcher package or bridge signature is required. Audible playback wins
 * over paused/buffering.
 */
object StandardSessionSelector {
    fun isEligibleState(state: Int): Boolean =
        state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_PAUSED ||
            state == PlaybackState.STATE_BUFFERING

    fun choose(candidates: List<StandardSessionCandidate>): StandardSessionCandidate? {
        return candidates.asSequence()
            .filter { it.title.isNotBlank() }
            .filter { isEligibleState(it.playbackState) }
            .sortedWith(
                compareBy<StandardSessionCandidate> {
                    when (it.playbackState) {
                        PlaybackState.STATE_PLAYING -> 0
                        PlaybackState.STATE_BUFFERING -> 1
                        else -> 2
                    }
                }.thenByDescending { it.durationMs > 0L }
            )
            .firstOrNull()
    }
}
