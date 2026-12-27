package org.wulingcluster.renderer

import org.wulingcluster.protocol.VehicleSample

/** Draw scheduling uses the last evaluated sample. Wire admission uses the latest live sample. */
internal object CriticalFrames {
    fun admission(now: Long, ordinaryAt: Long, earliest: Long, old: VehicleSample?, new: VehicleSample?): Long {
        if (old == null || new == null || old.generation != new.generation) return now
        return if (old.criticalKey != new.criticalKey) minOf(ordinaryAt, earliest) else ordinaryAt
    }

    fun current(captured: VehicleSample, latest: VehicleSample?): Boolean =
        latest != null && latest.generation == captured.generation && latest.criticalKey == captured.criticalKey
}
