package org.wulingcluster.protocol

import org.wulingcluster.sdk.StandardVehicleState

/** Guarded by the adapter monitor. Valid frames arrive at least once per second. */
internal class VehicleFreshness {
    private var generation = 0L
    private var latest: VehicleSample? = null
    private var lastTick: Long? = null

    fun advances(tick: Long): Boolean {
        val previous = lastTick ?: return true
        // Uptime is a wrapping unsigned 32-bit counter. Replayed frames must not renew the lease.
        return ((tick - previous) and 0xffffffffL) in 1L..0x7fffffffL
    }

    fun reset(keepTick: Boolean = false) {
        generation++
        latest = null
        if (!keepTick) lastTick = null
    }

    fun publish(state: StandardVehicleState, now: Long) {
        if (!advances(state.uptimeMs)) return
        if (current(now) == null) generation++
        lastTick = state.uptimeMs
        latest = VehicleSample(state, generation, now)
    }

    fun current(now: Long): VehicleSample? = latest?.takeIf { accepts(it, now) }

    fun accepts(sample: VehicleSample, now: Long) =
        sample.generation == generation && now - sample.receivedAtMs in 0 until TIMEOUT_MS

    companion object {
        const val TIMEOUT_MS = 1800L
    }
}
