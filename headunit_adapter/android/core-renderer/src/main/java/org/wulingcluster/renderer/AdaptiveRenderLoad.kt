package org.wulingcluster.renderer

/** Compositor-thread cadence for optional work only. Never gate telemetry or safety changes. */
internal class AdaptiveRenderLoad {
    private var level = 0
    val tier: Int get() = level

    val roadMs: Long get() = interval(100, 125, 200)
    val musicMs: Long get() = interval(250, 500, 1000)
    val ambientMs: Long get() = interval(100, 250, 1000)
    val previewMs: Long get() = interval(100, 200, 500)
    val motionMs: Long get() = interval(33, 50, 100)

    private fun interval(normal: Long, reduced: Long, minimal: Long) = when (tier) {
        0 -> normal
        1 -> reduced
        else -> minimal
    }

    private var busyWindows = 0
    private var clearWindows = 0
    private var lastAcks = -1L
    private var lastFailures = -1L

    /** One observation per statistics window. A single stall never skips a tier. */
    fun observe(s: RenderStats): Int {
        val d = s.delivery
        // ACK percentiles span 128 samples. A static counter, including one after reconnect,
        // gives no evidence about this window. Socket failures can survive a reconnect.
        val slowAck = lastAcks >= 0 && d.ackSamples > lastAcks && d.ackP95Ms >= 150
        val failed = lastFailures >= 0 && d.sendFailures > lastFailures
        lastAcks = d.ackSamples
        lastFailures = d.sendFailures

        // At 30 fps allow some jitter around 33 ms. Give recovery more time and headroom.
        // Process CPU is expressed in units of one core. Reduce decorative polling only.
        val busy = s.cpuPercent >= 85f || s.frameP95Ms >= 40 || s.longestWriteMs >= 50f || s.previewPeakMs >= 24 ||
            s.gcCount >= 4 || s.retries >= 2 || s.encodeFailures > 0 || slowAck || failed
        val clear = !busy && s.cpuPercent <= 65f && s.frameP95Ms <= 28 && s.longestWriteMs <= 30f &&
            s.previewPeakMs <= 16 && s.gcCount <= 2

        busyWindows = if (busy && tier < 2) busyWindows + 1 else 0
        clearWindows = if (clear && tier > 0) clearWindows + 1 else 0
        if (busyWindows >= 3) {
            level++
            busyWindows = 0
        } else if (clearWindows >= 10) {
            level--
            clearWindows = 0
        }
        return tier
    }
}
