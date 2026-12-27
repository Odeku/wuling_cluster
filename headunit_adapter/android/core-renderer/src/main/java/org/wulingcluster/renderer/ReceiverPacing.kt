package org.wulingcluster.renderer

/** Compositor-owned. Only fresh, matched frame receipts are observations. The socket write
 * duration is not a proxy for when the receiver is ready for another frame. */
internal class ReceiverPacing {
    private var session: Int? = null
    private var tier = 0
    private var slow = 0
    private var fast = 0

    fun bind(id: Int?) {
        if (session == id) return
        session = id
        tier = 0
        slow = 0
        fast = 0
    }

    fun fps(request: Int): Int = minOf(request, fpsCaps[tier])
    fun quality(request: Int): Int = minOf(request, qualityCaps[tier])

    fun confirmed(id: Int, elapsedMs: Long) {
        if (session != id) return
        val requested = when {
            elapsedMs >= 200 -> 4
            elapsedMs >= 120 -> 3
            elapsedMs >= 70 -> 2
            elapsedMs >= 40 -> 1
            else -> 0
        }
        // A delayed single ACK must not cause a quality jump. Recover slowly and
        // require headroom at the lower threshold to avoid bouncing at a boundary.
        slow = if (requested > tier) slow + 1 else 0
        fast = if (tier > 0 && elapsedMs <= recoverMs[tier]) fast + 1 else 0
        if (slow >= 3) {
            tier++
            slow = 0
        } else if (fast >= 20) {
            tier--
            fast = 0
        }
    }

    private companion object {
        val fpsCaps = intArrayOf(30, 20, 15, 10, 6)
        val qualityCaps = intArrayOf(92, 84, 78, 73, 68)
        val recoverMs = longArrayOf(0, 32, 55, 95, 160)
    }
}
