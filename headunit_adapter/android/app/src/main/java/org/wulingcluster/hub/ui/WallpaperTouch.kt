package org.wulingcluster.hub.ui

import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.pointer.PointerEvent

private fun Offset.validPoint() = isSpecified && x.isFinite() && y.isFinite()

internal fun PointerEvent.onWallpaperTransform(apply: (Offset, Offset, Float) -> Unit) {
    if (changes.any { it.pressed && it.previousPressed &&
            (!it.position.validPoint() || !it.previousPosition.validPoint()) }) return
    // The last UP and a finger replacement have no shared pointer. Reading x/y on
    // their Offset.Unspecified centroid throws before a Float.isFinite check.
    val center = calculateCentroid(useCurrent = false)
    if (!center.validPoint()) return
    val pan = calculatePan()
    if (!pan.validPoint()) return
    val zoom = calculateZoom()
    if (!zoom.isFinite() || zoom <= 0f || (pan.getDistanceSquared() == 0f && zoom == 1f)) return
    apply(center, pan, zoom)
}
