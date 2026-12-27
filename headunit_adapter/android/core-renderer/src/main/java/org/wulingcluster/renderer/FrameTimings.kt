package org.wulingcluster.renderer

/** One series of timed work per window. WAIT and PING must not dilute slow frames. */
internal class FrameTimings {
    private val ms = LongArray(64)
    private val sorted = LongArray(ms.size)
    private var count = 0
    private var cursor = 0
    var peak: Long = 0
        private set

    fun record(ns: Long) {
        val elapsed = (ns.coerceAtLeast(0L) + 999_999L) / 1_000_000L
        peak = maxOf(peak, elapsed)
        ms[cursor] = elapsed
        cursor = (cursor + 1) % ms.size
        count = minOf(count + 1, ms.size)
    }

    fun p95(): Long {
        if (count == 0) return 0L
        ms.copyInto(sorted, endIndex = count)
        sorted.sort(0, count)
        return sorted[(95 * count - 1) / 100]
    }

    fun clear() {
        count = 0
        cursor = 0
        peak = 0
    }
}
