package org.wulingcluster.renderer

/** Compositor-owned. Only fresh, matched frame receipts are observations. The socket write
 * duration is not a proxy for when the receiver is ready for another frame. */
internal class ReceiverPacing {
    private var session: Int? = null
    private var tier = 0
    private var slow = 0
    private var fast = 0
    private var detailReady = false
    private var recovery = 0

    fun bind(id: Int?) {
        if (session == id) return
        session = id
        tier = 0
        slow = 0
        fast = 0
        detailReady = false
        recovery = 0
    }

    fun fps(request: Int): Int = minOf(request, fpsCaps[tier])
    fun quality(request: Int): Int = minOf(request, qualityCaps[tier])

    // A small cluster UI and a full-screen video have very different byte costs.
    // Fast small receipts allow more chroma precision even at the 20 fps tier.
    // Keep the manual ceiling, the existing frame rate caps and slow-link limits.
    fun targetQuality(request: Int, lightweight: Boolean): Int {
        val auto = request == ClusterCompositorEngine.AUTO_JPEG_QUALITY
        if (lightweight && detailReady && tier <= 1)
            return if (auto) JpegBudgetController.MAX_QUALITY else request
        return quality(if (auto) BASE_QUALITY else request)
    }

    fun confirmed(id: Int, elapsedMs: Long, bytes: Int = 0, quality: Int = 0) {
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
        // Allow the first fast receipt to refine even a parked, static screen.
        // On overload require fresh, smaller frames before attempting it again.
        // The two byte thresholds account for the larger JPEG at quality 95.
        if (elapsedMs >= 100 || (detailReady && elapsedMs >= 70) || tier >= 2 || bytes > MAX_DETAIL_BYTES) {
            detailReady = false
            recovery = RECOVERY_FRAMES
        } else if (quality < BASE_QUALITY || (quality == BASE_QUALITY && bytes > MAX_BASE_BYTES)) {
            // A low manual setting isn't evidence of a slow receiver. Probe at
            // the regular quality again when the driver goes back to auto.
            detailReady = false
            if (recovery > 0) recovery = RECOVERY_FRAMES
        } else if (!detailReady && elapsedMs < 70 && bytes in 1..MAX_BASE_BYTES &&
            (recovery == 0 || elapsedMs <= recoverMs[2])) {
            if (recovery > 0) recovery--
            detailReady = recovery == 0
        } else if (recovery > 0) {
            recovery = RECOVERY_FRAMES
        }
    }

    private companion object {
        const val BASE_QUALITY = 78
        const val MAX_BASE_BYTES = 64 * 1024
        const val MAX_DETAIL_BYTES = 160 * 1024
        const val RECOVERY_FRAMES = 20
        val fpsCaps = intArrayOf(30, 20, 15, 10, 6)
        val qualityCaps = intArrayOf(JpegBudgetController.MAX_QUALITY, 84, 78, 73, 68)
        val recoverMs = longArrayOf(0, 32, 55, 95, 160)
    }
}
