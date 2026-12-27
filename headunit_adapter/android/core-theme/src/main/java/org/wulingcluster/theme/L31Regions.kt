package org.wulingcluster.theme

/** 官方导航与流光翼境共用的画布分区。仅编码阶段允许对齐、合并和扩大矩形。 */
object L31Regions {
    const val TOP = 1
    const val LEFT = 1 shl 1
    const val CENTER = 1 shl 2
    const val ENERGY = 1 shl 3
    const val ODO = 1 shl 4
    const val BAY = 1 shl 5
    const val ALL = TOP or LEFT or CENTER or ENERGY or ODO or BAY

    internal class Bounds(val bit: Int, val left: Int, val top: Int, val right: Int, val bottom: Int)

    private const val WIDTH = L31AuroraWingLogic.CANVAS_W
    private const val HEIGHT = L31AuroraWingLogic.CANVAS_H
    private const val BODY_Y = L31AuroraWingLogic.BODY_LOCKED_TOP_Y
    private val centerLeft = L31AuroraWingLogic.CENTER_LEFT.toInt()
    private val centerRight = L31AuroraWingLogic.CENTER_RIGHT.toInt()
    internal val topBar = Bounds(TOP, 0, 0, WIDTH, BODY_Y)
    internal val leftWing = Bounds(LEFT, 0, BODY_Y, centerLeft, HEIGHT)
    internal val center = Bounds(CENTER, centerLeft, BODY_Y, centerRight, L31AuroraWingLogic.CENTER_CONTENT_BOTTOM.toInt())
    internal val energy = Bounds(ENERGY, centerRight, BODY_Y, WIDTH, 230)
    internal val odometer = Bounds(ODO, centerLeft, L31AuroraWingLogic.ODO_CLIP_TOP.toInt(), centerRight, 450)
    internal val bay = Bounds(BAY, 936, 230, 1240, 450)
    private val areas = arrayOf(topBar, leftWing, center, energy, odometer, bay)

    /** 开始一帧。整帧还包含分区之间的静态背景、分隔线和检修页脚。 */
    fun addDamage(mask: Int, damage: DirtyRects) {
        damage.reset(mask == ALL)
        if (damage.full) return
        for (area in areas) {
            if (mask and area.bit != 0) damage.add(area.left, area.top, area.right, area.bottom)
        }
    }
}
