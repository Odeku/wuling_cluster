package org.wulingcluster.renderer

import org.wulingcluster.sdk.LayerSpec
import org.wulingcluster.sdk.VideoChannel
import org.wulingcluster.theme.DirtyRects

/** Visual frame numbers do not advance for duplicate TCP packets that just renew the lease. */
internal data class LayerStamp(
    val token: Any,
    val spec: LayerSpec,
    val frame: Long,
    val channel: VideoChannel = VideoChannel.NORMAL,
)

/** A separate last pass is needed only if ordinary layers must stay below the safety widgets. */
internal fun List<LayerStamp>.topPassStart(safety: Boolean): Int =
    if (safety) indexOfFirst { it.channel == VideoChannel.TOP }.let { if (it < 0) size else it } else size

/**
 * The snapshot is sorted by channel, then z. Rebuild the base and widgets first,
 * then blend each TOP layer exactly once, including when only the lamp bar changed.
 */
internal inline fun <T> List<LayerStamp>.composeVideoPasses(
    separateTop: Boolean,
    below: (end: Int) -> T,
    overlay: (T) -> Unit,
    top: (start: Int, previous: T) -> T,
): T {
    val split = topPassStart(separateTop)
    val result = below(split)
    overlay(result)
    return if (split < size) top(split, result) else result
}

internal fun DirtyRects.includeLayers(old: List<LayerStamp>, current: List<LayerStamp>) {
    if (full || old === current) return
    fun cover(s: LayerSpec) {
        val right = (s.x.toLong() + s.width).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val bottom = (s.y.toLong() + s.height).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        add(s.x, s.y, right, bottom)
    }
    // Restore the old footprint even when a producer exits, moves or becomes invisible.
    for (before in old) {
        val after = current.firstOrNull { it.token === before.token }
        if (after == null || after.spec != before.spec) cover(before.spec)
    }
    for (after in current) {
        val before = old.firstOrNull { it.token === after.token }
        if (before != after) cover(after.spec)
    }
}
