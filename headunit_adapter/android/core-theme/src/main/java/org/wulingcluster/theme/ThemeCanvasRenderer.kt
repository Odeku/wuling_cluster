package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import org.wulingcluster.sdk.StandardVehicleState
import java.io.File
import android.util.LruCache
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 声明式资产主题渲染器：
 * - 支持加载主题目录中的真实原厂 PNG 资产（黑/白双模式）与 TTF 字体
 * - 支持将渲染拆分为「底层仪表（topSafety=false）」与「安全置顶层（topSafety=true）」，以便外部视频夹层合成
 * - 内置车速/功率平滑插值，保证 30fps 丝滑无抖动
 */
class ThemeCanvasRenderer {

    // A renderer belongs to a single worker or editor. Never recycle bitmaps still in display lists.
    private val bitmapCache = object : LruCache<String,Bitmap>(
        (Runtime.getRuntime().maxMemory()/8).coerceIn(8L shl 20, 32L shl 20).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val fontCache = mutableMapOf<String, Typeface>()
    private val colors = mutableMapOf<String, Int>()
    private val textRuns = mutableMapOf<String, TextRun>()
    private class TextRun {
        val ink = Rect()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var text = ""
        var x = 0f
        var y = 0f
    }

    private var live: LiveScene? = null
    private var backdrop: Bitmap? = null
    private var livePaths: Map<String, File> = emptyMap()

    private var smoothSpeed = 0f
    private var smoothPower = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun preview(canvas: Canvas, theme: ThemePackage, state: StandardVehicleState, guides: Boolean = false, sampleVideo: Boolean = false) {
        smoothSpeed = state.speedKmh.toFloat()
        smoothPower = state.powerPct.toFloat()
        canvas.save()
        canvas.scale(canvas.width.toFloat() / theme.manifest.width, canvas.height.toFloat() / theme.manifest.height)
        render(canvas, theme, state, false, guides)
        if (sampleVideo) drawSlotSamples(canvas,theme,state)
        render(canvas, theme, state, true, guides)
        canvas.restore()
    }

    fun drawSlotSamples(c: Canvas, theme: ThemePackage, state: StandardVehicleState) {
        for (w in theme.scene.ordered) {
            if (w.type != WidgetType.VIDEO_SLOT || !theme.scene.shown(w, state)) continue
            val box = RectF(w.x.toFloat(),w.y.toFloat(),(w.x+w.width).toFloat(),(w.y+w.height).toFloat())
            fillPaint.color = 0xFF184457.toInt()
            c.drawRoundRect(box,w.cornerRadius,w.cornerRadius,fillPaint)
            textPaint.color = Color.WHITE
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 24f
            c.drawText("模拟视频  ·  ${w.slotName}",box.centerX(),box.centerY(),textPaint)
        }
    }

    fun clearCache() {
        bitmapCache.evictAll()
        textRuns.clear()
        colors.clear()
        fontCache.clear()
        livePaths = emptyMap()
        live = null
        backdrop = null
    }

    /** Called only by the compositor. A published theme is immutable until replaced. */
    fun prepareLive(frame: LiveScene, state: StandardVehicleState, damage: DirtyRects, forceFull: Boolean) {
        val theme = frame.theme
        if (live !== frame) {
            clearCache()
            live = frame
            if (theme.rootDirPath.isNotBlank()) {
                val root = File(theme.rootDirPath)
                // Resolve paths with the same containment check as the archive loader.
                // Decode only the assets actually used on this page and in this day/night mode.
                livePaths = theme.assets().associateWith { root.child(it) }
            }
            frame.baseDirty = true
        }
        smoothSpeed = frame.speed
        smoothPower = frame.power
        damage.reset(forceFull || frame.repaintAll || frame.baseDirty)
        if (frame.repaintAll) textRuns.clear()
        frame.dirtyWidgets { w ->
            if (w.type == WidgetType.TEXT && w.binding != "gear_strip") {
                // Legacy text is not clipped to the declared box. Cover both glyph runs,
                // including overhang, when e.g. 100 becomes 9.
                val run = textRuns.getOrPut(w.id) { TextRun() }
                damage.cover(run.ink)
                layoutText(run, theme, w, state)
                damage.cover(run.ink)
            } else if (w.type == WidgetType.ARC_GAUGE || w.type == WidgetType.PROGRESS_BAR) {
                damage.add(w.x-2,w.y-2,w.x+w.width+2,w.y+w.height+2)
            } else {
                // Compound widgets and conditional visibility may paint outside their bounds.
                damage.reset(true)
            }
        }
        if (damage.count == 0) damage.reset(true)
    }

    private fun DirtyRects.cover(bounds: Rect) {
        if (!bounds.isEmpty) add(bounds.left-3,bounds.top-3,bounds.right+3,bounds.bottom+3)
    }

    /** Only called on the full-theme path without external layers. */
    fun repaint(canvas: Canvas, frame: LiveScene, state: StandardVehicleState, damage: DirtyRects) {
        val a=damage.coordinates
        for(i in 0 until damage.count*4 step 4) {
            canvas.save()
            canvas.clipRect(a[i],a[i+1],a[i+2],a[i+3])
            val cached=backdrop
            if (frame.base.isEmpty() || cached == null) canvas.drawColor(Color.BLACK)
            else canvas.drawBitmap(cached,0f,0f,null)
            for (widgets in arrayOf(frame.normal, frame.safety)) {
                for (w in widgets) {
                    val bounds = textRuns[w.id]?.ink
                    if (bounds != null && !bounds.intersects(a[i]-3,a[i+1]-3,a[i+2]+3,a[i+3]+3)) continue
                    if (bounds==null && w.type in clippedTypes &&
                        (w.x+w.width+2<=a[i] || w.x-2>=a[i+2] || w.y+w.height+2<=a[i+1] || w.y-2>=a[i+3])) continue
                    drawItem(canvas,frame.theme,w,state,false)
                }
            }
            canvas.restore()
        }
    }

    private val clippedTypes = setOf(WidgetType.IMAGE,WidgetType.BACKGROUND,WidgetType.ARC_GAUGE,WidgetType.PROGRESS_BAR)

    fun renderLive(canvas: Canvas, frame: LiveScene, state: StandardVehicleState, safety: Boolean) {
        val theme = frame.theme
        if (!safety) {
            if (frame.base.isEmpty()) {
                frame.baseDirty = false
                canvas.drawColor(Color.BLACK)
            } else {
                val cached = backdrop ?: Bitmap.createBitmap(
                    canvas.width, canvas.height, Bitmap.Config.ARGB_8888
                ).also { backdrop = it }
                if (frame.baseDirty) {
                    val base = Canvas(cached)
                    base.drawColor(Color.BLACK)
                    for (w in frame.base) drawItem(base, theme, w, state, false)
                    frame.baseDirty = false
                }
                canvas.drawBitmap(cached, 0f, 0f, null)
            }
        }
        for (w in if (safety) frame.safety else frame.normal) drawItem(canvas, theme, w, state, false)
    }

    /**
     * 渲染主题图层。
     * @param safetyPassOnly false=渲染主题底图与普通组件；true=仅渲染 topSafety=true 安全置顶组件（叠加在外部视频之上）
     * @param showEditorSelection 若非空，高亮选中组件边框供可视化主题编辑器使用
     */
    fun render(
        canvas: Canvas,
        theme: ThemePackage,
        state: StandardVehicleState,
        safetyPassOnly: Boolean = false,
        showVideoSlotGuides: Boolean = false,
        selectedWidgetId: String? = null,
        frozen: Boolean = false,
    ) {
        if (frozen) {
            smoothSpeed = state.speedKmh.toFloat()
            smoothPower = state.powerPct.toFloat()
        } else if (!safetyPassOnly) {
            // 平滑插值（约 30fps 下 120ms 追平目标值）
            smoothSpeed += (state.speedKmh - smoothSpeed) * 0.28f
            smoothPower += (state.powerPct - smoothPower) * 0.28f
            if (kotlin.math.abs(state.speedKmh - smoothSpeed) < 0.25f) smoothSpeed = state.speedKmh.toFloat()
            if (kotlin.math.abs(state.powerPct - smoothPower) < 0.25f) smoothPower = state.powerPct.toFloat()
        }

        val scene = theme.scene
        for (w in scene.ordered) {
            if (w.topSafety != safetyPassOnly || !scene.shown(w, state)) continue
            drawItem(canvas, theme, w, state, showVideoSlotGuides)
            if (selectedWidgetId != null && w.id == selectedWidgetId) {
                strokePaint.color = Color.parseColor("#38BDF8")
                strokePaint.strokeWidth = 3f
                canvas.drawRect(
                    w.x.toFloat(),
                    w.y.toFloat(),
                    (w.x + w.width).toFloat(),
                    (w.y + w.height).toFloat(),
                    strokePaint,
                )
            }
        }
    }

    /** Editing aids stay out of render(), preview(), exports and the compositor. */
    fun renderEditor(canvas: Canvas, editor: EditorScene, showSlot: Boolean) {
        val theme = editor.scene.theme
        smoothSpeed = editor.state.speedKmh.toFloat()
        smoothPower = editor.state.powerPct.toFloat()
        for (pass in 0..1) {
            if (pass == 1 && showSlot) drawSlotSamples(canvas, theme, editor.state)
            for (item in editor.items) {
                if (item.widget.type != WidgetType.VIDEO_SLOT && item.widget.topSafety == (pass == 1)) {
                    drawItem(canvas, theme, item.widget, item.sample, guides = false)
                }
            }
        }
        for (slot in editor.slotGuides) {
            drawItem(canvas, theme, slot, editor.state, guides = true)
        }
    }

    private fun drawItem(
        canvas: Canvas,
        theme: ThemePackage,
        widget: ThemeWidget,
        state: StandardVehicleState,
        guides: Boolean,
    ) {
        if (widget.opacity < 100) canvas.saveLayerAlpha(null, widget.opacity * 255 / 100)
        drawWidget(canvas, theme, widget, state, guides)
        if (widget.opacity < 100) canvas.restore()
    }

    private fun drawWidget(
        canvas: Canvas,
        theme: ThemePackage,
        w: ThemeWidget,
        state: StandardVehicleState,
        showVideoSlotGuides: Boolean,
    ) {
        val dark = state.themeDark
        val dst = RectF(w.x.toFloat(), w.y.toFloat(), (w.x + w.width).toFloat(), (w.y + w.height).toFloat())

        val asset = if (dark) w.assetDark.ifBlank { w.assetLight } else w.assetLight.ifBlank { w.assetDark }
        when (w.type) {
            WidgetType.GROUP -> Unit
            WidgetType.BACKGROUND -> {
                val bmp = loadThemeBitmap(theme, asset)
                if (bmp != null) {
                    image(canvas, bmp, dst, w)
                } else {
                    val base = parseColorSafe(if (dark) w.colorDark else w.colorLight, if (dark) 0xFF080D15.toInt() else 0xFFEEF2F7.toInt())
                    val topC = adjustBrightness(base, if (dark) 1.15f else 1.03f)
                    val botC = adjustBrightness(base, if (dark) 0.88f else 0.95f)
                    fillPaint.shader = LinearGradient(0f, dst.top, 0f, dst.bottom, topC, botC, Shader.TileMode.CLAMP)
                    canvas.drawRect(dst, fillPaint)
                    fillPaint.shader = null
                }
            }

            WidgetType.IMAGE -> {
                if (w.lampKey.isNotEmpty() && !state.hasLamp(w.lampKey)) return
                val bmp = loadThemeBitmap(theme, asset)
                if (bmp != null) {
                    image(canvas, bmp, dst, w)
                }
            }

            WidgetType.TEXT -> {
                if (w.binding == "gear_strip") {
                    drawGearStrip(canvas, dst, state.gear, dark, parseColorSafe(w.accentColor, 0xFF2F7CF6.toInt()), w.fontSize)
                    return
                }
                val run = if (live == null) TextRun().also { layoutText(it,theme,w,state) }
                    else textRuns.getOrPut(w.id) { TextRun().also { layoutText(it,theme,w,state) } }
                if (run.text.isEmpty()) return
                textPaint.set(run.paint)
                canvas.save()
                if (w.overflow != "legacy") canvas.clipRect(dst)
                canvas.drawText(run.text,run.x,run.y,textPaint)
                canvas.restore()
            }

            WidgetType.ARC_GAUGE -> {
                val pad = w.stroke.coerceAtMost(min(dst.width(), dst.height()) / 3)
                val oval = RectF(dst).apply { inset(pad, pad) }
                strokePaint.strokeWidth = pad
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.color = if (dark) 0xFF1E293B.toInt() else 0xFFCBD5E1.toInt()
                canvas.drawArc(oval, w.arcStart, w.arcSweep, false, strokePaint)
                val raw = numeric(w, state) ?: return
                val pct = fraction(w, raw)
                val zero = fraction(w, 0f)
                strokePaint.color = when {
                    w.binding == "power_pct" && raw < -2 -> 0xFF18A979.toInt()
                    w.binding == "power_pct" && raw > 65 -> 0xFFE67E22.toInt()
                    else -> parseColorSafe(w.accentColor, 0xFF2F7CF6.toInt())
                }
                canvas.drawArc(oval, w.arcStart + zero * w.arcSweep, (pct - zero) * w.arcSweep, false, strokePaint)
            }

            WidgetType.PROGRESS_BAR -> {
                val pct = fraction(w, numeric(w, state) ?: return)
                val r = min(w.cornerRadius, dst.height() / 2f)
                fillPaint.color = if (dark) 0xFF1E293B.toInt() else 0xFFCBD5E1.toInt()
                canvas.drawRoundRect(dst, r, r, fillPaint)
                fillPaint.color = if (w.binding == "soc" && state.soc <= 20) 0xFFEF4444.toInt()
                else parseColorSafe(w.accentColor, 0xFF18A979.toInt())
                val bar = RectF(dst.left, dst.top, dst.left + dst.width() * pct, dst.bottom)
                canvas.drawRoundRect(bar, r, r, fillPaint)
            }

            WidgetType.LAMP -> {
                if (w.lampKey == "ALL_STRIP") {
                    drawLampStrip(canvas, dst, state, dark)
                    return
                }
                val active = state.hasLamp(w.lampKey)
                val blinkOn = if (w.blinkMs > 0) (((live?.frameTime ?: System.currentTimeMillis()) / w.blinkMs) % 2L == 0L) else true
                if (!active || !blinkOn) {
                    // 转向灯熄灭态留淡色轮廓
                    if (w.lampKey == "turn_left" || w.lampKey == "turn_right") {
                        textPaint.color = if (dark) 0xFF1F2A3A.toInt() else 0xFFCBD5E1.toInt()
                        textPaint.textSize = 24f
                        textPaint.textAlign = Paint.Align.CENTER
                        canvas.drawText(if (w.lampKey == "turn_left") "◀" else "▶", dst.centerX(), dst.centerY() + 8f, textPaint)
                    }
                    return
                }
                val bmp = loadThemeBitmap(theme, asset)
                if (bmp != null) {
                    image(canvas, bmp, dst, w)
                } else if (w.lampKey == "turn_left" || w.lampKey == "turn_right") {
                    textPaint.color = 0xFF18A979.toInt()
                    textPaint.textSize = 24f
                    textPaint.textAlign = Paint.Align.CENTER
                    canvas.drawText(if (w.lampKey == "turn_left") "◀" else "▶", dst.centerX(), dst.centerY() + 8f, textPaint)
                } else {
                    fillPaint.color = 0xFFEF4444.toInt()
                    canvas.drawRoundRect(dst, 6f, 6f, fillPaint)
                    textPaint.color = Color.WHITE
                    textPaint.textSize = 12f
                    textPaint.textAlign = Paint.Align.CENTER
                    canvas.drawText(w.label.take(4), dst.centerX(), dst.centerY() + 4f, textPaint)
                }
            }

            WidgetType.PAGE_CARD -> {
                drawCenterPageCard(canvas, dst, state, dark, w.cornerRadius)
            }

            WidgetType.VIDEO_SLOT -> {
                if (showVideoSlotGuides) {
                    strokePaint.color = 0xAA38BDF8.toInt()
                    strokePaint.strokeWidth = 2f
                    canvas.drawRoundRect(dst, w.cornerRadius, w.cornerRadius, strokePaint)
                    textPaint.color = 0xCC38BDF8.toInt()
                    textPaint.textSize = 14f
                    textPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText(
                        "VIDEO SLOT [${w.slotName}] (${w.x},${w.y}) ${w.width}x${w.height}",
                        dst.left + 10f,
                        dst.top + 22f,
                        textPaint,
                    )
                }
            }
        }
    }

    private fun layoutText(run: TextRun, theme: ThemePackage, w: ThemeWidget, state: StandardVehicleState) {
        val text = resolveBindingText(w, state)
        run.text = text
        run.ink.setEmpty()
        if (text.isEmpty()) return
        val p = run.paint
        p.color = if (w.binding == "powertrain_mode" || w.binding == "gear") {
            parseColorSafe(w.accentColor, 0xFF2F7CF6.toInt())
        } else {
            parseColorSafe(if (state.themeDark) w.colorDark else w.colorLight, if (state.themeDark) Color.WHITE else 0xFF080D11.toInt())
        }
        p.textSize = w.fontSize
        p.typeface = resolveTypeface(theme, w.fontPath, w.bold)
        p.textAlign = when (w.align.lowercase()) {
            "left" -> Paint.Align.LEFT
            "right" -> Paint.Align.RIGHT
            else -> Paint.Align.CENTER
        }
        if (w.overflow == "fit") {
            val factor = min(w.width / p.measureText(text).coerceAtLeast(1f), w.height / p.fontSpacing)
            p.textSize *= factor.coerceAtMost(1f)
        }
        val fm = p.fontMetrics
        run.x = when(p.textAlign) {
            Paint.Align.LEFT -> w.x.toFloat()
            Paint.Align.RIGHT -> (w.x+w.width).toFloat()
            else -> w.x+w.width/2f
        }
        run.y = w.y + w.height/2f - (fm.ascent+fm.descent)/2f
        if (w.overflow != "legacy") {
            run.ink.set(w.x,w.y,w.x+w.width,w.y+w.height)
        } else {
            val left = when (p.textAlign) {
                Paint.Align.LEFT -> run.x
                Paint.Align.RIGHT -> run.x-p.measureText(text)
                else -> run.x-p.measureText(text)/2f
            }
            p.getTextBounds(text,0,text.length,run.ink)
            run.ink.offset(left.roundToInt(),run.y.roundToInt())
        }
    }

    private fun image(c: Canvas, bmp: Bitmap, dst: RectF, w: ThemeWidget) {
        c.save()
        c.clipRect(dst)
        val rect = RectF(dst)
        if (w.imageFit != "stretch") {
            val sx = dst.width() / bmp.width
            val sy = dst.height() / bmp.height
            val scale = if (w.imageFit == "crop") max(sx, sy) else min(sx, sy)
            rect.inset((dst.width() - bmp.width * scale) / 2, (dst.height() - bmp.height * scale) / 2)
        }
        c.drawBitmap(bmp, null, rect, imgPaint)
        c.restore()
    }

    private fun drawGearStrip(canvas: Canvas, dst: RectF, gear: String, dark: Boolean, accent: Int, fontSize: Float) {
        val gears = arrayOf("P", "R", "N", "D")
        val step = dst.width() / gears.size
        textPaint.textAlign = Paint.Align.CENTER
        for (i in gears.indices) {
            val g = gears[i]
            val act = g.equals(gear, ignoreCase = true)
            textPaint.textSize = if (act) fontSize else fontSize * 0.78f
            textPaint.typeface = if (act) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textPaint.color = when {
                act && g == "R" -> 0xFFEF4444.toInt()
                act -> accent
                dark -> 0xFF64748B.toInt()
                else -> 0xFF94A3B8.toInt()
            }
            val cx = dst.left + step * (i + 0.5f)
            canvas.drawText(g, cx, dst.centerY() + textPaint.textSize * 0.35f, textPaint)
        }
    }

    private fun drawLampStrip(canvas: Canvas, dst: RectF, state: StandardVehicleState, dark: Boolean) {
        val show = state.activeLamps.filter { it != "turn_left" && it != "turn_right" }
        var x = dst.left
        textPaint.textSize = 12f
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textAlign = Paint.Align.CENTER
        for (key in show.take(12)) {
            if (x > 550f && x < 720f) x = 720f
            if (x + 56f > dst.right) break
            val label = shortLampLabel(key)
            val color = lampColor(key)
            fillPaint.color = color
            val r = RectF(x, dst.top, x + 54f, dst.bottom)
            canvas.drawRoundRect(r, 5f, 5f, fillPaint)
            textPaint.color = Color.WHITE
            canvas.drawText(label, r.centerX(), r.centerY() + 4f, textPaint)
            x += 60f
        }
    }

    private fun drawCenterPageCard(canvas: Canvas, dst: RectF, state: StandardVehicleState, dark: Boolean, radius: Float) {
        fillPaint.color = if (dark) 0xD0121B28.toInt() else 0xD8FFFFFF.toInt()
        canvas.drawRoundRect(dst, radius, radius, fillPaint)
        strokePaint.color = if (dark) 0x3338BDF8 else 0x220F172A
        strokePaint.strokeWidth = 1.5f
        canvas.drawRoundRect(dst, radius, radius, strokePaint)

        val fg = if (dark) 0xFFE8EDF4.toInt() else 0xFF0F172A.toInt()
        val sub = if (dark) 0xFF94A3B8.toInt() else 0xFF475569.toInt()
        val accent = 0xFF2F7CF6.toInt()
        val title = pageTitle(state.curPage)

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 16f
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.color = accent
        canvas.drawText("● 分页 ${state.curPage} · $title", dst.left + 22f, dst.top + 32f, textPaint)

        // 5 页指示点
        val pages = intArrayOf(0, 1, 2, 4, 5)
        for (i in pages.indices) {
            fillPaint.color = if (pages[i] == state.curPage) accent else (if (dark) 0xFF334155.toInt() else 0xFFCBD5E1.toInt())
            canvas.drawCircle(dst.right - 92f + i * 16f, dst.top + 26f, if (pages[i] == state.curPage) 5f else 3.5f, fillPaint)
        }

        val cx = dst.centerX()
        val cy = dst.centerY()
        textPaint.textAlign = Paint.Align.CENTER
        when (state.curPage) {
            0 -> {
                strokePaint.color = accent
                strokePaint.strokeWidth = 2f
                val car = RectF(cx - 56f, cy - 92f, cx + 56f, cy + 92f)
                canvas.drawRoundRect(car, 28f, 28f, strokePaint)
                textPaint.color = fg
                textPaint.textSize = 18f
                canvas.drawText(if (state.hasLamp("hv_ready")) "READY 可行驶" else "待机中", cx, cy + 6f, textPaint)
                textPaint.color = if (state.hasLamp("door_open")) 0xFFEF4444.toInt() else sub
                textPaint.textSize = 14f
                canvas.drawText(if (state.hasLamp("door_open")) "⚠ 检测到车门未关" else "全车门盖闭合正常", cx, dst.bottom - 26f, textPaint)
            }
            1 -> {
                textPaint.color = fg
                textPaint.textSize = 36f
                canvas.drawText("${state.evRangeKm} km", cx - dst.width() * 0.22f, cy - 6f, textPaint)
                canvas.drawText(if (state.powertrain == "PHEV") "${state.fuelRangeKm} km" else "--", cx + dst.width() * 0.22f, cy - 6f, textPaint)
                textPaint.color = sub
                textPaint.textSize = 15f
                canvas.drawText("纯电续航", cx - dst.width() * 0.22f, cy + 28f, textPaint)
                canvas.drawText("燃油续航", cx + dst.width() * 0.22f, cy + 28f, textPaint)
                canvas.drawText("小计 ${"%.1f".format(state.tripKm)} km · 实时 ${state.powerKw} kW", cx, dst.bottom - 30f, textPaint)
            }
            2 -> {
                val labels = arrayOf("左前 LF", "右前 RF", "左后 LR", "右后 RR")
                val dx = dst.width() * 0.24f
                val dy = dst.height() * 0.19f
                val pts = arrayOf(cx - dx to cy - dy, cx + dx to cy - dy, cx - dx to cy + dy, cx + dx to cy + dy)
                for (i in 0..3) {
                    val warn = state.tireAlert[i] > 0 || state.tireKpa[i] < 200
                    textPaint.color = if (warn) 0xFFEF4444.toInt() else fg
                    textPaint.textSize = 26f
                    canvas.drawText("${state.tireKpa[i]} kPa", pts[i].first, pts[i].second, textPaint)
                    textPaint.color = sub
                    textPaint.textSize = 14f
                    canvas.drawText("${labels[i]} · ${state.tireTempC[i]}°C", pts[i].first, pts[i].second + 24f, textPaint)
                }
            }
            4 -> {
                strokePaint.color = accent
                strokePaint.strokeWidth = 3f
                canvas.drawLine(cx - 110f, dst.bottom - 36f, cx - 42f, dst.top + 88f, strokePaint)
                canvas.drawLine(cx + 110f, dst.bottom - 36f, cx + 42f, dst.top + 88f, strokePaint)
                textPaint.color = fg
                textPaint.textSize = 20f
                canvas.drawText(if (state.adasPopupId > 0) "ADAS 提示 ID: ${state.adasPopupId}" else "驾驶辅助监控中", cx, cy + 6f, textPaint)
            }
            else -> {
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.color = fg
                textPaint.textSize = 16f
                val x0 = dst.left + 32f
                canvas.drawText("车型标识: ${state.modelId} (${state.powertrain})", x0, dst.top + 96f, textPaint)
                canvas.drawText("总里程  : ${state.odoKm} km (HEV ${state.hevOdoKm} km)", x0, dst.top + 136f, textPaint)
                canvas.drawText("故障位图: W1=0x${state.lampWord1.toString(16)}  W2=0x${state.lampWord2.toString(16)}", x0, dst.top + 176f, textPaint)
                canvas.drawText("软件版本: ${state.swVersion.ifBlank { "F510S" }}", x0, dst.top + 216f, textPaint)
            }
        }

        if (state.faultPopupId > 0) {
            fillPaint.color = 0xE6EF4444.toInt()
            val banner = RectF(dst.left + 60f, dst.bottom - 52f, dst.right - 60f, dst.bottom - 12f)
            canvas.drawRoundRect(banner, 8f, 8f, fillPaint)
            textPaint.color = Color.WHITE
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 16f
            canvas.drawText("⚠ 仪表告警弹窗 ID = ${state.faultPopupId}", banner.centerX(), banner.centerY() + 6f, textPaint)
        }
    }

    private fun fraction(w: ThemeWidget, value: Float): Float =
        ((value - w.min) / (w.max - w.min).coerceAtLeast(0.001f)).coerceIn(0f, 1f).let {
            if (w.reverse) 1f - it else it
        }

    private fun numeric(w: ThemeWidget, s: StandardVehicleState) = when (w.binding) {
        "speed_kmh" -> smoothSpeed
        "power_pct" -> smoothPower
        else -> Signals.number(w.binding, s)
    }

    private fun resolveBindingText(w: ThemeWidget, st: StandardVehicleState): String {
        val raw: Any = when (w.binding) {
            "" -> return w.format
            "speed_kmh" -> smoothSpeed.roundToInt()
            "power_pct" -> {
                val v = smoothPower.roundToInt()
                if (v > 0) "+$v" else "$v"
            }
            "power_kw" -> if (st.powerKw > 0) "+${st.powerKw}" else "${st.powerKw}"
            "soc" -> st.soc
            "soc_range" -> return "SOC ${st.soc}% · 纯电 ${st.evRangeKm} km"
            "ev_range" -> st.evRangeKm
            "fuel_bars" -> if (st.powertrain == "PHEV") st.fuelBars else "--"
            "fuel_range" -> if (st.powertrain == "PHEV") st.fuelRangeKm else "--"
            "gear" -> st.gear
            "gear_strip" -> st.gear
            "clock" -> st.clockText
            "odo_km" -> st.odoKm
            "odo_short" -> return "ODO ${st.odoKm} km"
            "trip_km" -> "%.1f".format(st.tripKm)
            "odo_trip" -> return "ODO ${st.odoKm} km   TRIP ${"%.1f".format(st.tripKm)} km"
            "powertrain_mode" -> {
                val dm = when (st.driveMode) {
                    "E" -> "ECO 经济"
                    "S" -> "SPORT 运动"
                    else -> "STANDARD 标准"
                }
                return "${st.powertrain}  ·  $dm"
            }
            "page_label" -> return "PAGE ${st.curPage} · ${pageTitle(st.curPage)}"
            "tire_kpa_0" -> st.tireKpa[0]
            "tire_kpa_1" -> st.tireKpa[1]
            "tire_kpa_2" -> st.tireKpa[2]
            "tire_kpa_3" -> st.tireKpa[3]
            "tire_temp_0" -> st.tireTempC[0]
            "tire_temp_1" -> st.tireTempC[1]
            "tire_temp_2" -> st.tireTempC[2]
            "tire_temp_3" -> st.tireTempC[3]
            else -> ""
        }
        val value = if (w.precision < 0) raw.toString() else numeric(w, st)?.let {
            String.format(java.util.Locale.ROOT, "%.${w.precision}f", it)
        } ?: raw.toString()
        return w.format.replace("%s", value).replace("%%", "%")
    }

    private fun loadThemeBitmap(theme: ThemePackage, relPath: String): Bitmap? {
        if (relPath.isBlank() || theme.rootDirPath.isBlank()) return null
        val indexed = livePaths[relPath]
        val full = indexed ?: File(theme.rootDirPath).child(relPath)
        val key = if (indexed != null) relPath else "${full.absolutePath}@${full.lastModified()}"
        return bitmapCache.get(key) ?: BitmapFactory.decodeFile(full.absolutePath)?.also {
            bitmapCache.put(key,it)
        }
    }

    private fun resolveTypeface(theme: ThemePackage, fontPath: String, bold: Boolean): Typeface {
        if (fontPath.isNotBlank() && theme.rootDirPath.isNotBlank()) {
            val indexed = livePaths[fontPath]
            val full = indexed ?: File(theme.rootDirPath).child(fontPath)
            if (indexed != null || full.isFile) {
                return fontCache.computeIfAbsent(full.absolutePath + ":" + bold) {
                    val face = runCatching { Typeface.createFromFile(full) }.getOrDefault(Typeface.DEFAULT)
                    if (bold && !face.isBold && face.weight < 600) Typeface.create(face, Typeface.BOLD) else face
                }
            }
        }
        return if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int =
        colors[hex] ?: runCatching { Color.parseColor(hex).also { colors[hex] = it } }.getOrDefault(fallback)

    private fun adjustBrightness(color: Int, factor: Float): Int {
        val r = min(255, max(0, (Color.red(color) * factor).roundToInt()))
        val g = min(255, max(0, (Color.green(color) * factor).roundToInt()))
        val b = min(255, max(0, (Color.blue(color) * factor).roundToInt()))
        return Color.rgb(r, g, b)
    }

    private fun pageTitle(p: Int): String = when (p) {
        0 -> "行车总览"
        1 -> "能耗续航"
        2 -> "胎压监测"
        4 -> "驾驶辅助"
        5 -> "车辆信息"
        else -> "分页 $p"
    }

    private fun shortLampLabel(key: String): String = when (key) {
        "hv_ready" -> "READY"
        "low_beam" -> "近光"
        "side_marker" -> "示廓"
        "front_fog" -> "前雾"
        "rear_fog" -> "后雾"
        "door_open" -> "车门"
        "hood_open" -> "机盖"
        "trunk_open" -> "尾门"
        "seat_belt" -> "主带"
        "seat_belt2" -> "副带"
        "airbag" -> "气囊"
        "epb_work" -> "P驻车"
        "epb_fault" -> "EPB"
        "avh_work" -> "AVH"
        "tire_pressure" -> "胎压"
        "abs_fault" -> "ABS"
        "brake_system" -> "制动"
        "power_recycle" -> "回收"
        "charging_status" -> "充电"
        "engine_fault" -> "发故障"
        else -> key.take(4).uppercase()
    }

    private fun lampColor(key: String): Int = when (key) {
        "hv_ready", "low_beam", "side_marker", "front_fog", "avh_work", "power_recycle", "charging_status" -> 0xFF18A979.toInt()
        "charging_line", "batt_heat" -> 0xFF2F7CF6.toInt()
        "soc_low", "rear_fog", "epb_fault", "avh_fault", "tire_pressure", "abs_fault", "power_limit", "engine_fault", "esc_work", "esc_off" -> 0xFFD97706.toInt()
        else -> 0xFFDC2626.toInt()
    }
}
