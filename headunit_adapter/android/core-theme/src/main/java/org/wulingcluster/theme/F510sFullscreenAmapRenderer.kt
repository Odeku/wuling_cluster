package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import org.wulingcluster.sdk.L31ColorTone
import org.wulingcluster.sdk.L31VisualPrefs
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** 帧裁剪计算结果（纯整数像素矩形，供单测验证 1:1 直绘与 centerCrop）。 */
data class FullscreenCropRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isExactFullFrame: Boolean,
)

internal data class ScrimAlphas(
    val top: Int,
    val topEdge: Int,
    val expandedTop: Int,
    val expandedEdge: Int,
    val left: Int,
    val leftMid: Int,
    val leftFade: Int,
    val halo: Int,
    val rightMid: Int,
    val rightFade: Int,
    val bottom: Int,
    val bottomMid: Int,
)

internal fun computeScrimAlphas(topPct: Int, sidePct: Int): ScrimAlphas {
    val top = topPct.coerceIn(0, 100)
    val side = sidePct.coerceIn(0, 100)
    // 两个百分数均以整数参与运算，最后一次性四舍五入，避免 127.5 等半值向下漂移。
    fun alpha(pct: Int, factorPct: Int): Int =
        ((pct * 255 * factorPct + 5_000) / 10_000).coerceIn(0, 255)

    return ScrimAlphas(
        top = alpha(top, 100),
        topEdge = alpha(top, 76),
        expandedTop = alpha(top, 106),
        expandedEdge = alpha(top, 80),
        left = alpha(side, 100),
        leftMid = alpha(side, 78),
        leftFade = alpha(side, 38),
        halo = alpha(side, 62),
        rightMid = alpha(side, 80),
        rightFade = alpha(side, 40),
        bottom = alpha(side, 82),
        bottomMid = alpha(side, 50),
    )
}

/** 全屏地图暗幕使用画布像素坐标，仅在构造着色器时归一化。 */
object F510sFullscreenAmapLogic {
    const val CANVAS_W = 1280
    const val CANVAS_H = 480
    const val INSPECT_DIM = 0xB8060910.toInt()

    class Scrim(val stops: FloatArray, val colors: IntArray)

    // 只调制里程暗幕的透明度，不擦除底图；正中道路完全透出。
    val footerMask = Scrim(
        floatArrayOf(510f, 580f, 700f, 770f),
        intArrayOf(0xFF000000.toInt(), 0, 0, 0xFF000000.toInt()),
    )

    internal fun scrims(topPct: Int, sidePct: Int): Scrims = Scrims(computeScrimAlphas(topPct, sidePct))

    internal class Scrims(a: ScrimAlphas) {
        val left = Scrim(
            floatArrayOf(0f, 210f, 315f, 380f),
            intArrayOf(a.left shl 24, a.leftMid shl 24, a.leftFade shl 24, 0),
        )
        val wingHaloCenter = a.halo shl 24
        val right = Scrim(
            floatArrayOf(880f, 940f, 1010f, 1280f),
            intArrayOf(0, a.rightFade shl 24, a.rightMid shl 24, a.left shl 24),
        )
        val footer = Scrim(
            floatArrayOf(406f, 446f, 480f),
            intArrayOf(0, a.bottomMid shl 24, a.bottom shl 24),
        )
        val footerMask = F510sFullscreenAmapLogic.footerMask
        val normalTop = Scrim(
            floatArrayOf(0f, 52f, 82f),
            intArrayOf(a.top shl 24, a.topEdge shl 24, 0),
        )
        val expandedTop = Scrim(
            floatArrayOf(0f, 98f, 128f),
            intArrayOf(a.expandedTop shl 24, a.expandedEdge shl 24, 0),
        )
        val inspectTop = Scrim(
            floatArrayOf(0f, 102f, 130f),
            expandedTop.colors.copyOf(),
        )
    }

    /** 计算 1280×480 目标画布上的源帧裁切矩形（1280×480 精确直绘，否则等比 centerCrop）。 */
    fun computeMapCropRect(srcW: Int, srcH: Int): FullscreenCropRect {
        val safeW = max(1, srcW)
        val safeH = max(1, srcH)
        if (safeW == CANVAS_W && safeH == CANVAS_H) {
            return FullscreenCropRect(0, 0, safeW, safeH, isExactFullFrame = true)
        }
        val srcRatio = safeW.toFloat() / safeH.toFloat()
        val dstRatio = CANVAS_W.toFloat() / CANVAS_H.toFloat()
        return if (srcRatio == dstRatio) {
            FullscreenCropRect(0, 0, safeW, safeH, isExactFullFrame = false)
        } else if (srcRatio > dstRatio) {
            val cropW = (safeH * dstRatio).roundToInt().coerceIn(1, safeW)
            val left = (safeW - cropW) / 2
            FullscreenCropRect(left, 0, left + cropW, safeH, isExactFullFrame = false)
        } else {
            val cropH = (safeW / dstRatio).roundToInt().coerceIn(1, safeH)
            val top = (safeH - cropH) / 2
            FullscreenCropRect(0, top, safeW, top + cropH, isExactFullFrame = false)
        }
    }
}

/**
 * 车速与功率平滑插值状态机（纯 Kotlin，无 Android 运行时依赖）。
 * 关键不变量：未初始化或 reset() 后首帧（即使 frozen=false）直接贴合当前目标值，避免热切换主题时从 0/残留值爬升。
 */
internal class FullscreenMotionSmoother(
    private val factor: Float = 0.34f,
    private val snapEps: Float = 0.25f,
) {
    @Volatile var smoothSpeed: Float = 0f
        private set
    @Volatile var smoothPower: Float = 0f
        private set
    @Volatile private var lastTargetSpeed: Float = 0f
    @Volatile private var lastTargetPower: Float = 0f
    @Volatile private var initialized: Boolean = false

    @Synchronized
    fun update(targetSpeed: Float, targetPower: Float, frozen: Boolean) {
        val clampedSpeed = targetSpeed.coerceIn(0f, 180f)
        val clampedPower = targetPower.coerceIn(-100f, 100f)
        lastTargetSpeed = clampedSpeed
        lastTargetPower = clampedPower
        if (frozen || !initialized) {
            smoothSpeed = clampedSpeed
            smoothPower = clampedPower
            initialized = true
            return
        }
        smoothSpeed += (clampedSpeed - smoothSpeed) * factor
        smoothPower += (clampedPower - smoothPower) * factor
        if (abs(clampedSpeed - smoothSpeed) < snapEps) smoothSpeed = clampedSpeed
        if (abs(clampedPower - smoothPower) < snapEps) smoothPower = clampedPower
    }

    @Synchronized
    fun isActive(): Boolean =
        initialized && (smoothSpeed != lastTargetSpeed || smoothPower != lastTargetPower)

    @Synchronized
    fun reset() {
        initialized = false
        smoothSpeed = 0f
        smoothPower = 0f
        lastTargetSpeed = 0f
        lastTargetPower = 0f
    }
}

/** 仅绘制实时全幅地图和暗幕；前景、检修压暗及非实时回退由 L3.1 负责。 */
internal class F510sFullscreenAmapRenderer {
    private val logic = F510sFullscreenAmapLogic
    private val frame = Rect(0, 0, logic.CANVAS_W, logic.CANVAS_H)
    private val source = Rect()
    private val mapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gradientFill = Paint(Paint.DITHER_FLAG)

    private var sourceWidth = 0
    private var sourceHeight = 0
    private var shaderBundle: ShaderBundle? = null

    private inner class SideShaders(val specs: F510sFullscreenAmapLogic.Scrims) {
        val left = linear(specs.left, horizontal = true)
        val wingHalo = RadialGradient(
            L31AuroraWingLogic.WING_CX,
            L31AuroraWingLogic.WING_CY,
            L31AuroraWingLogic.WING_RADIUS,
            specs.wingHaloCenter,
            0,
            Shader.TileMode.CLAMP,
        )
        val right = linear(specs.right, horizontal = true)
        val footer = ComposeShader(
            linear(specs.footer),
            linear(specs.footerMask, horizontal = true),
            PorterDuff.Mode.DST_IN,
        )
    }

    private inner class TopShaders(val specs: F510sFullscreenAmapLogic.Scrims) {
        val normal = linear(specs.normalTop)
        val expanded = linear(specs.expandedTop)
        val inspect = linear(specs.inspectTop)
    }

    private inner class ShaderBundle(
        val isDay: Boolean,
        val tone: L31ColorTone,
        val topPct: Int,
        val sidePct: Int,
    ) {
        private val specs = logic.scrims(topPct, sidePct)
        val sides = if (sidePct > 0) SideShaders(specs) else null
        val top = if (topPct > 0) TopShaders(specs) else null
    }

    // 主体与顶栏在同一渲染锁下共享一份缓存，命中时不创建键对象或渐变数组。
    private fun shaders(isDay: Boolean, prefs: L31VisualPrefs): ShaderBundle {
        val tone = prefs.colorTone
        val topPct = prefs.fullscreenTopScrimAlphaPercent.coerceIn(0, 100)
        val sidePct = prefs.fullscreenSideScrimAlphaPercent.coerceIn(0, 100)
        val current = shaderBundle
        if (current != null && current.isDay == isDay && current.tone == tone &&
            current.topPct == topPct && current.sidePct == sidePct
        ) {
            return current
        }
        return ShaderBundle(isDay, tone, topPct, sidePct).also { shaderBundle = it }
    }

    fun drawBackdrop(canvas: Canvas, bitmap: Bitmap, isDay: Boolean, prefs: L31VisualPrefs) {
        // 显式目标矩形绕开位图与画布密度差导致的自动缩放。
        val w = bitmap.width
        val h = bitmap.height
        if (w == logic.CANVAS_W && h == logic.CANVAS_H) {
            canvas.drawBitmap(bitmap, null, frame, null)
        } else {
            if (w != sourceWidth || h != sourceHeight) {
                val crop = logic.computeMapCropRect(w, h)
                source.set(crop.left, crop.top, crop.right, crop.bottom)
                sourceWidth = w
                sourceHeight = h
            }
            canvas.drawBitmap(bitmap, source, frame, mapPaint)
        }

        val sides = shaders(isDay, prefs).sides ?: return
        val width = frame.right.toFloat()
        val height = frame.bottom.toFloat()
        drawScrim(canvas, sides.left, 0f, 0f, sides.specs.left.stops.last(), height)
        val haloRight = L31AuroraWingLogic.WING_CX + L31AuroraWingLogic.WING_RADIUS
        drawScrim(canvas, sides.wingHalo, 0f, 0f, haloRight, height)
        drawScrim(canvas, sides.right, sides.specs.right.stops.first(), 0f, width, height)
        drawScrim(canvas, sides.footer, 0f, sides.specs.footer.stops.first(), width, height)
    }

    fun drawTopScrim(canvas: Canvas, mode: L31TopBarMode, isDay: Boolean, prefs: L31VisualPrefs) {
        val top = shaders(isDay, prefs).top ?: return
        val width = frame.right.toFloat()
        when (mode) {
            L31TopBarMode.NORMAL_56 -> drawScrim(canvas, top.normal, 0f, 0f, width, top.specs.normalTop.stops.last())
            L31TopBarMode.EXPANDED_104 -> drawScrim(canvas, top.expanded, 0f, 0f, width, top.specs.expandedTop.stops.last())
            L31TopBarMode.INSPECT_45 -> drawScrim(canvas, top.inspect, 0f, 0f, width, top.specs.inspectTop.stops.last())
        }
    }

    private fun linear(spec: F510sFullscreenAmapLogic.Scrim, horizontal: Boolean = false): LinearGradient {
        val stops = spec.stops
        val start = stops.first()
        val end = stops.last()
        val positions = FloatArray(stops.size) { (stops[it] - start) / (end - start) }
        return if (horizontal) {
            LinearGradient(start, 0f, end, 0f, spec.colors, positions, Shader.TileMode.CLAMP)
        } else {
            LinearGradient(0f, start, 0f, end, spec.colors, positions, Shader.TileMode.CLAMP)
        }
    }

    private fun drawScrim(canvas: Canvas, shader: Shader, x0: Float, y0: Float, x1: Float, y1: Float) {
        gradientFill.alpha = 255
        gradientFill.shader = shader
        try {
            canvas.drawRect(x0, y0, x1, y1, gradientFill)
        } finally {
            gradientFill.shader = null
        }
    }
}
