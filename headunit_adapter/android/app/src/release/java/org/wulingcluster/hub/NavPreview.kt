package org.wulingcluster.hub

import androidx.compose.runtime.Composable

/** Production variants use only the live frame. */
internal object NavPreview {
    fun stop() = Unit
    fun resume() = Unit
    fun capture(fileName: String = "amap_nav_vector_1280x480.png") =
        ClusterHubRuntime.dumpLatestFramePng(fileName)

    @Composable fun Controls() = Unit
    @Composable fun Content(live: @Composable () -> Unit) = live()
}
