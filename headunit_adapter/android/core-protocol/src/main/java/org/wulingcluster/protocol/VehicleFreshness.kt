package org.wulingcluster.protocol

import org.wulingcluster.sdk.StandardVehicleState

/** Guarded by its monitor (and outer adapter monitor when called inside F510sAdapter). Valid frames arrive at least once per second. */
internal class VehicleFreshness {
    private var generation = 0L
    private var safetyEpoch = 0L
    private var snapshotSeq = 0L
    private var latest: VehicleSample? = null
    private var lastTick: Long? = null

    @Synchronized
    fun advances(tick: Long): Boolean {
        val previous = lastTick ?: return true
        // Uptime is a wrapping unsigned 32-bit counter. Replayed frames must not renew the lease.
        return ((tick - previous) and 0xffffffffL) in 1L..0x7fffffffL
    }

    @Synchronized
    fun currentSafetyEpoch(): Long = safetyEpoch

    @Synchronized
    fun bumpSafetyEpoch(): Long {
        safetyEpoch++
        return safetyEpoch
    }

    @Synchronized
    fun currentSnapshotSeq(): Long = snapshotSeq

    @Synchronized
    fun reset(keepTick: Boolean = false) {
        generation++
        safetyEpoch++
        latest = null
        if (!keepTick) lastTick = null
    }

    enum class PublishResult {
        IGNORED,
        PUBLISHED,
        EXPIRED_THEN_PUBLISHED,
    }

    @Synchronized
    fun publishChecked(state: StandardVehicleState, now: Long): PublishResult {
        if (!advances(state.uptimeMs)) return PublishResult.IGNORED
        val prev = latest
        val expiredBeforePublish = prev != null && (now - prev.receivedAtMs !in 0 until TIMEOUT_MS)
        if (current(now) == null) generation++
        if (expiredBeforePublish) {
            // 跨超时窗口到达的新快照必须先撤销旧 safetyEpoch，杜绝早于监督线程到达时绕过退让
            safetyEpoch++
        }
        lastTick = state.uptimeMs
        snapshotSeq++
        latest = VehicleSample(state, generation, now, safetyEpoch)
        return if (expiredBeforePublish) {
            PublishResult.EXPIRED_THEN_PUBLISHED
        } else {
            PublishResult.PUBLISHED
        }
    }

    @Synchronized
    fun publish(state: StandardVehicleState, now: Long): Boolean =
        publishChecked(state, now) != PublishResult.IGNORED

    @Synchronized fun current(now: Long): VehicleSample? = latest?.takeIf { accepts(it, now) }

    @Synchronized
    fun accepts(sample: VehicleSample, now: Long) =
        sample.generation == generation && now - sample.receivedAtMs in 0 until TIMEOUT_MS

    @Synchronized
    fun isSafeSample(sample: VehicleSample?, expectedSafetyEpoch: Long, nowMs: Long): Boolean =
        sample != null &&
            sample.safetyEpoch == expectedSafetyEpoch &&
            expectedSafetyEpoch == safetyEpoch &&
            accepts(sample, nowMs)

    companion object {
        const val TIMEOUT_MS = 1800L
    }
}
