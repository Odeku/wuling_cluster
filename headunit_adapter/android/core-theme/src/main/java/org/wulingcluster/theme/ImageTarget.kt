package org.wulingcluster.theme

/** Largest use across all pages, modes and widgets sharing a single image. */
internal class ImageTarget {
    private var width = 1
    private var height = 1

    fun include(w: Int, h: Int) {
        width = maxOf(width, w)
        height = maxOf(height, h)
    }

    // A 4x source must fit in the archive's decoded image budget to be worth probing.
    val needsBounds
        get() = width.toLong() * height * 16 <= 8_388_608L

    fun sample(sourceWidth: Int, sourceHeight: Int): Int {
        if (sourceWidth.toLong() * sourceHeight < 512L * 512) return 1
        var scale = 1
        // Keep at least twice the largest target on both axes, including crop mode.
        while (sourceWidth / scale >= width * 4 && sourceHeight / scale >= height * 4) scale *= 2
        return scale
    }
}
