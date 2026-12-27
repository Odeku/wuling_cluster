package org.wulingcluster.protocol

/** Published once, before send, and completed by the protocol reader. Acknowledgements and
 * local write completions may arrive in either order. The callback may only wake the worker. */
class VideoReceipt(private val wake: () -> Unit) {
    enum class State { WAITING, CONFIRMED, FAILED }
    @Volatile var state = State.WAITING
        private set
    var elapsedMs = 0L
        private set

    internal fun finish(accepted: Boolean, elapsed: Long) {
        if (state != State.WAITING) return
        elapsedMs = elapsed.coerceAtLeast(0L)
        state = if (accepted) State.CONFIRMED else State.FAILED
        wake()
    }
}

/** One MJPEG in flight per active full-screen session. Guarded by the adapter monitor.
 * No queue of pixels, no waits on the protocol reader or on a socket lock. */
internal class VideoAckGate {
    private class Pending(
        val key: Int, val connection: Int, val session: Int, val generation: Long,
        val started: Long, val receipt: VideoReceipt,
    )
    private var pending: Pending? = null
    private var lastBytes = 0
    private var timeouts = 0L
    private var rejects = 0L
    var paced = false
        private set
    val busy get() = pending != null

    fun reserve(connection: Int, session: Int, generation: Long, seq: Int, now: Long,
                length: Int, receipt: VideoReceipt): Boolean {
        if (pending != null || receipt.state != VideoReceipt.State.WAITING) return false
        pending = Pending(seq, connection, session, generation, now, receipt)
        paced = true
        lastBytes = length
        return true
    }

    fun acknowledge(connection: Int, session: Int, generation: Long, seq: Int, now: Long, ok: Boolean): Boolean {
        val frame = pending ?: return false
        if (connection != frame.connection || session != frame.session ||
            generation != frame.generation || seq != frame.key) return false
        pending = null
        if (!ok) rejects++
        frame.receipt.finish(ok, now - frame.started)
        return true
    }

    fun failed(seq: Int) {
        val frame = pending ?: return
        if (frame.key != seq) return
        pending = null
        frame.receipt.finish(false, 0)
    }

    fun expire(now: Long): Boolean {
        val frame = pending ?: return false
        if (now - frame.started < TIMEOUT_MS) return false
        timeouts++
        pending = null
        frame.receipt.finish(false, now - frame.started)
        return true
    }

    fun reset() {
        val previous = pending
        pending = null
        paced = false
        lastBytes = 0
        previous?.receipt?.finish(false, 0L)
    }

    fun describe(stats: ConfirmationStats, now: Long): ConfirmationStats =
        stats.copy(paced = paced, outstanding = if (busy) 1 else 0,
            waitingMs = pending?.let { (now - it.started).coerceAtLeast(0L) } ?: 0L,
            lastBytes = lastBytes, timeouts = timeouts, rejects = rejects)

    companion object {
        // Independent of the 1s write timer. Leave room for STOP before the 3s watchdog.
        const val TIMEOUT_MS = 2200L
    }
}
