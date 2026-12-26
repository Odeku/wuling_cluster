package org.wulingcluster.sdk

/** The channel is selected at open time, independently of the layer's mutable zIndex. */
enum class VideoChannel(val id: Int) {
    NORMAL(IClusterVideoService.CHANNEL_NORMAL),
    TOP(IClusterVideoService.CHANNEL_TOP);

    companion object {
        fun fromId(id: Int): VideoChannel? = entries.firstOrNull { it.id == id }
    }
}
