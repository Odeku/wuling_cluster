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
    private var pending = false
    var pingAt = Long.MAX_VALUE
        private set

    fun changed() {
        pending = true
    }

    /** A byte-identical patch does not renew the receiver's watchdog. */
    fun reuse(session: Int, quality: Int): Boolean {
        if (!pending || session != sentSession || quality != sentQuality) return false
        pending = false
        return true
    }

    fun invalidate() {
        pending = false
        sentSession = null
        pingAt = Long.MAX_VALUE
    }

    fun action(session: Int, quality: Int, now: Long) =
        when {
            pending || sentSession != session || quality != sentQuality -> Action.FRAME
            now >= pingAt -> Action.PING
            else -> Action.WAIT
        }

    fun delivered(session: Int, quality: Int, now: Long) {
        pending = false
        sentSession = session
        sentQuality = quality
        pingAt = now + 1000L
    }
}
