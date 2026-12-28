package org.wulingcluster.renderer

import org.wulingcluster.protocol.VehicleSample
import org.wulingcluster.sdk.ClusterThemeCapabilities
import org.wulingcluster.theme.NavRoadMessages
import org.wulingcluster.theme.ThemePackage

internal val ClusterThemeCapabilities.usesRoadMessages: Boolean
    get() = usesL31SafetyTopBar && usesNavProtocol

/** Draw scheduling uses the last evaluated sample. Wire admission uses the latest live sample. */
internal object CriticalFrames {
    fun admission(
        now: Long, ordinaryAt: Long, earliest: Long, old: VehicleSample?, new: VehicleSample?,
        caps: ClusterThemeCapabilities? = null,
        theme: ThemePackage? = null,
    ): Long {
        if (old == null || new == null || old.generation != new.generation) return now
        return if (current(old, new, caps, theme)) ordinaryAt else minOf(ordinaryAt, earliest)
    }

    fun current(
        captured: VehicleSample, latest: VehicleSample?, caps: ClusterThemeCapabilities? = null,
        theme: ThemePackage? = null,
    ): Boolean {
        if (latest == null || latest.generation != captured.generation || latest.criticalKey != captured.criticalKey)
            return false
        // 车速不在协议关键状态内。只有跨过零速且实际切换驻车充电文字，才需抢先刷新并丢弃旧帧。
        if ((captured.state.speedKmh == 0) == (latest.state.speedKmh == 0)) return true
        if (caps?.usesRoadMessages != true && theme?.usesRoadMessageWidgets != true) return true
        return NavRoadMessages.chargingFallbackId(captured.state) == NavRoadMessages.chargingFallbackId(latest.state)
    }
}
