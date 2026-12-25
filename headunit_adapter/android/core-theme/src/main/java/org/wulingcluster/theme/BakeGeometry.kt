package org.wulingcluster.theme

import java.util.BitSet

/** Conservative pixel coverage shared by layer ordering, spatial lookup and damage. */
internal data class PaintArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun touches(other: PaintArea) =
        left - 3 <= other.right + 3 &&
            top - 3 <= other.bottom + 3 &&
            right + 3 >= other.left - 3 &&
            bottom + 3 >= other.top - 3

    fun contains(other: PaintArea) =
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    fun outside(width: Int, height: Int) =
        right <= 0 || left >= width || bottom <= 0 || top >= height
}

internal fun ThemeWidget.footprint(screenWidth: Int): PaintArea {
    var l = x
    var t = y
    var r = x + width
    var b = y + height
    fun include(x0: Int, y0: Int, x1: Int, y1: Int) {
        l = minOf(l, x0)
        t = minOf(t, y0)
        r = maxOf(r, x1)
        b = maxOf(b, y1)
    }
    val cx = x + width / 2
    val cy = y + height / 2
    when (type) {
        WidgetType.LAMP ->
            if (lampKey == "ALL_STRIP") {
                include(x - 24, cy - 18, x + width + 24, cy + 18)
            } else include(cx - 36, cy - 26, cx + 36, cy + 26)
        WidgetType.TEXT ->
            if (binding == "gear_strip") {
                val pad = fontSize.toInt() + 2
                include(x - pad, cy - pad, x + width + pad, cy + pad)
            }
        WidgetType.PAGE_CARD -> {
            val pad = maxOf(256, (width * .24f).toInt() + 176)
            include(cx - pad, cy - 100, cx + pad, cy + 100)
            include(x - 100, y, screenWidth, y + 230)
            include(cx - 256, y + height - 56, cx + 256, y + height)
        }
        else -> Unit
    }
    return PaintArea(l, t, r, b)
}

/**
 * Fixed 8 x 6 grid. At the 1000-node limit its bitmaps occupy at most 6 KiB. Candidate bits
 * preserve painter order even across overlapping damage rectangles.
 */
internal class PaintGrid(nodes: List<BakedNode>, private val width: Int, private val height: Int) {
    private val cells = Array(8 * 6) { BitSet(nodes.size) }

    init {
        nodes.forEachIndexed { i, node ->
            val a = node.area
            visit(a.left - 3, a.top - 3, a.right + 3, a.bottom + 3) { it.set(i) }
        }
    }

    private inline fun visit(l: Int, t: Int, r: Int, b: Int, action: (BitSet) -> Unit) {
        if (r <= 0 || b <= 0 || l >= width || t >= height) return
        val left = maxOf(l, 0) * 8 / width
        val right = (minOf(r, width) - 1) * 8 / width
        val bottom = (minOf(b, height) - 1) * 6 / height
        for (y in maxOf(t, 0) * 6 / height..bottom) for (x in left..right) action(cells[y * 8 + x])
    }

    fun query(damage: DirtyRects, out: BitSet) {
        out.clear()
        if (damage.full) {
            for (cell in cells) out.or(cell)
            return
        }
        val a = damage.coordinates
        for (i in 0 until damage.count * 4 step 4) visit(a[i], a[i + 1], a[i + 2], a[i + 3]) {
            out.or(it)
        }
    }
}
