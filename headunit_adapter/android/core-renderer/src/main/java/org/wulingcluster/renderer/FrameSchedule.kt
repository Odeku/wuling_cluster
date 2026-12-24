package org.wulingcluster.renderer

/** Single-writer delivery state. A failed send or a changed session always needs a real frame. */
internal class FrameSchedule {
    enum class Action {
        FRAME,
        PING,
        WAIT,
    }

    private var sentSession: Int? = null
    private var sentQuality = -1
    var pingAt = Long.MAX_VALUE
        private set

    fun invalidate() {
        sentSession = null
        pingAt = Long.MAX_VALUE
    }

    fun action(session: Int, quality: Int, now: Long) =
        when {
            sentSession != session || quality != sentQuality -> Action.FRAME
            now >= pingAt -> Action.PING
            else -> Action.WAIT
        }

    fun delivered(session: Int, quality: Int, now: Long) {
        sentSession = session
        sentQuality = quality
        pingAt = now + 1000L
    }
}
