package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.time.LocalDate
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.InternalMapFrame
import org.wulingcluster.sdk.InternalMapFrameSource
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.L31MusicDataSource
import org.wulingcluster.sdk.L31MusicRenderState
import org.wulingcluster.sdk.L31MusicSnapshot
import org.wulingcluster.sdk.L31VisualPrefs
import org.wulingcluster.sdk.StandardVehicleState

/**
 * M5 共享壳体。原生模式只驻留一张整幅静态底图；全屏 LIVE 仅缓存透明表盘，
 * 地图与暗幕仍由全屏渲染器提供。顶栏末次合成与主体共用同一幅连续背景。
 */
class L31AuroraWingRenderer {
    private val renderLock = Any()
    private val dayNightDebouncer = L31DayNightDebouncer(debounceMs = 1500L)

    @Volatile private var paletteBundle: PaletteBundle? = null
    @Volatile private var coverCache: CoverCache? = null

    @Volatile private var lastMusicVersion: Long = Long.MIN_VALUE
    @Volatile private var lastMapGeneration: Int = Int.MIN_VALUE
    @Volatile private var lastMapSeq: Int = Int.MIN_VALUE
    @Volatile private var lastBlinkDeadlineMs: Long? = null

    private val motion = FullscreenMotionSmoother()
    private val fullscreenLayers by lazy { F510sFullscreenAmapRenderer() }
    private var navVectorRenderer: F510sAmapNavVectorRenderer? = null
    // 主体借帧期间确定，后续车速与安全顶栏沿用该帧决策，不再次借图或重查流状态。
    @Volatile private var fullscreenLive = false

    private var cachedEpochDay: Long = Long.MIN_VALUE
    private var cachedMonthDay = ""
    @Volatile private var lastFixedDateText: String? = null

    private val scratch = RenderScratch()
    // 续航、里程等低频读数只在数值变化时格式化，不随路面虚线逐帧创建字符串。
    private class Reading {
        private var last = Long.MIN_VALUE
        private var label = ""
        operator fun invoke(value: Long): String {
            if (value != last) {
                last = value
                label = value.toString()
            }
            return label
        }
    }

    private val evLabel = Reading()
    private val fuelLabel = Reading()
    private val combinedLabel = Reading()
    private val odoLabel = Reading()
    private val hevLabel = Reading()
    private var lastKw: Int? = null
    private var kwLabel = ""
    private var tripValue = Double.NaN
    private var tripLabel = ""
    @Volatile private var lastSpectrumTick = Long.MIN_VALUE

    internal fun isSmoothingActive(): Boolean = motion.isActive()

    internal fun resetMotionState() {
        synchronized(renderLock) {
            motion.reset()
            fullscreenLive = false
            navVectorRenderer?.resetMotionState()
        }
    }

    /** 供合成器判断 L3.1 是否需要持续按动态帧率刷新。 */
    fun isDynamicTickNeeded(
        nowElapsedMs: Long,
        musicSource: L31MusicDataSource?,
        mapSource: InternalMapFrameSource?,
    ): Boolean {
        if (dayNightDebouncer.hasPendingTransition()) return true
        val blinkDue = lastBlinkDeadlineMs?.let { nowElapsedMs >= it } == true
        if (blinkDue) return true
        if (isSmoothingActive()) return true

        if (musicSource != null) {
            val ver = musicSource.musicStateVersion()
            if (ver != lastMusicVersion) return true
            val snap = musicSource.snapshotMusic().snapshot
            if (snap.hasTrack &&
                snap.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING &&
                (snap.durationMs > 0L || nowElapsedMs / L31AuroraWingLogic.SPECTRUM_PERIOD_MS != lastSpectrumTick)
            ) {
                return true
            }
        }
        val streamLive = mapSource?.isStreamLive(nowElapsedMs) == true
        if (fullscreenLive && !streamLive) return true // 断流/超时也需及时刷新为原生舞台
        if (mapSource != null && streamLive) {
            if (mapSource.currentGeneration() != lastMapGeneration ||
                mapSource.currentFrameSeq() != lastMapSeq
            ) {
                return true
            }
        }
        return false
    }

    /** 释放全部预烘焙与封面缓存位图（切换主题或销毁时调用）。 */
    fun clearCache() {
        synchronized(renderLock) {
            paletteBundle?.recycle()
            paletteBundle = null
            coverCache?.recycle()
            coverCache = null
            navVectorRenderer?.clearCache()
            dayNightDebouncer.reset()
            resetMotionState()
            lastMusicVersion = Long.MIN_VALUE
            lastMapGeneration = Int.MIN_VALUE
            lastMapSeq = Int.MIN_VALUE
            lastBlinkDeadlineMs = null
            lastFixedDateText = null
            lastSpectrumTick = Long.MIN_VALUE
        }
    }

    /**
     * 渲染 L3.1 仪表主体（y >= 104 全部区域 + 静态背景底图）。
     * 顶栏 56/104/102px 由 drawTopBar 单独绘制以确保在所有视频/夹层之上。
     */
    fun renderBody(
        canvas: Canvas,
        state: StandardVehicleState,
        prefs: L31VisualPrefs,
        elapsedMs: Long,
        musicSource: L31MusicDataSource?,
        mapSource: InternalMapFrameSource?,
        frozen: Boolean = false,
        fullscreenAmap: Boolean = false,
        navSnapshot: ClusterNavSnapshot? = null,
        nowElapsedMs: Long = 0L,
        isNavVectorMode: Boolean = false,
        navRoadAdvance: Boolean = false,
        navRoadFrozenPhase: Float? = null,
        navRoadResetToken: Long = 0L,
        fixedDateText: String? = null,
        allowNavRoadSimSpeed: Boolean = false,
        allowNavRoadOfflineFallback: Boolean = false,
    ) {
        val musicState = musicSource?.snapshotMusic()
        lastMusicVersion = musicSource?.musicStateVersion() ?: Long.MIN_VALUE

        if (isNavVectorMode) {
            lastMapGeneration = Int.MIN_VALUE
            lastMapSeq = Int.MIN_VALUE
            val effectiveNowMs = if (nowElapsedMs > 0L) nowElapsedMs else elapsedMs
            renderBodyWithMapFrame(
                canvas = canvas,
                state = state,
                prefs = prefs,
                elapsedMs = elapsedMs,
                musicState = musicState,
                mapFrame = null,
                frozen = frozen,
                fullscreenAmap = false,
                navSnapshot = navSnapshot,
                nowElapsedMs = effectiveNowMs,
                isNavVectorMode = true,
                navRoadAdvance = navRoadAdvance,
                navRoadFrozenPhase = navRoadFrozenPhase,
                navRoadResetToken = navRoadResetToken,
                fixedDateText = fixedDateText,
                allowNavRoadSimSpeed = allowNavRoadSimSpeed,
                allowNavRoadOfflineFallback = allowNavRoadOfflineFallback,
            )
            return
        }

        if (mapSource == null || (fullscreenAmap && !mapSource.isStreamLive(elapsedMs))) {
            lastMapGeneration = Int.MIN_VALUE
            lastMapSeq = Int.MIN_VALUE
            renderBodyWithMapFrame(
                canvas = canvas,
                state = state,
                prefs = prefs,
                elapsedMs = elapsedMs,
                musicState = musicState,
                mapFrame = null,
                frozen = frozen,
                fullscreenAmap = fullscreenAmap,
                fixedDateText = fixedDateText,
            )
            return
        }

        // 通过读者安全借用回调访问帧位图，防止渲染期间被后台写线程覆写或回收
        mapSource.withLatestFrame(elapsedMs) { rawFrame ->
            lastMapGeneration = mapSource.currentGeneration()
            lastMapSeq = mapSource.currentFrameSeq()
            val usableFrame = rawFrame?.takeIf { isBitmapUsable(it.bitmap) }
            renderBodyWithMapFrame(
                canvas = canvas,
                state = state,
                prefs = prefs,
                elapsedMs = elapsedMs,
                musicState = musicState,
                mapFrame = usableFrame,
                frozen = frozen,
                fullscreenAmap = fullscreenAmap,
                fixedDateText = fixedDateText,
            )
        }
    }

    private fun renderBodyWithMapFrame(
        canvas: Canvas,
        state: StandardVehicleState,
        prefs: L31VisualPrefs,
        elapsedMs: Long,
        musicState: L31MusicRenderState?,
        mapFrame: InternalMapFrame?,
        frozen: Boolean,
        fullscreenAmap: Boolean,
        navSnapshot: ClusterNavSnapshot? = null,
        nowElapsedMs: Long = elapsedMs,
        isNavVectorMode: Boolean = false,
        navRoadAdvance: Boolean = false,
        navRoadFrozenPhase: Float? = null,
        navRoadResetToken: Long = 0L,
        fixedDateText: String? = null,
        allowNavRoadSimSpeed: Boolean = false,
        allowNavRoadOfflineFallback: Boolean = false,
    ) {
        val speedValid = state.speedKmh >= 0
        synchronized(renderLock) {
            lastFixedDateText = fixedDateText
            lastSpectrumTick = elapsedMs / L31AuroraWingLogic.SPECTRUM_PERIOD_MS
            motion.update(state.speedKmh.toFloat(), state.powerPct.toFloat(), frozen)
            fullscreenLive = L31AuroraWingLogic.useFullscreenMap(fullscreenAmap && !isNavVectorMode, mapFrame != null)
            val targetPalette = resolvePaletteLocked(prefs, state, elapsedMs)
            val modeKey = normalizeDriveMode(state.driveMode)
            val bundle = ensurePaletteBundleLocked(targetPalette, modeKey)
            val p = bundle.palette

            // 矢量导航模式占据中央舞台（等同存在中央主内容），保留音乐副舱与 S5 告警优先，但不依赖 mapFrame。
            val stageMode = L31AuroraWingLogic.resolveStageMode(
                state = state,
                prefs = prefs,
                hasMapFrame = mapFrame != null || isNavVectorMode,
                music = musicState,
            )
            // S6 控制检修顶栏，不能让检修态遮掉实际故障。
            val bayMode = if (stageMode == L31StageMode.S6 && L31AuroraWingLogic.hasAlert(state)) {
                L31RightBayMode.ALERT_S5
            } else {
                L31AuroraWingLogic.resolveRightBayMode(stageMode, prefs, musicState)
            }

            // 全屏先铺地图和暗幕，再叠局部透明底轨；失帧、嵌入与矢量导航模式使用原生不透明底图。
            if (fullscreenLive) {
                fullscreenLayers.drawBackdrop(canvas, checkNotNull(mapFrame).bitmap, p.isDay, prefs)
            } else {
                canvas.drawBitmap(bundle.staticBgBitmap, 0f, 0f, scratch.bmpPaint)
            }

            withLiveTextShadowLocked {
                // 下半区严格锁定 y >= 104
                canvas.save()
                try {
                    canvas.clipRect(
                        0f,
                        L31AuroraWingLogic.BODY_LOCKED_TOP_Y.toFloat(),
                        L31AuroraWingLogic.CANVAS_W.toFloat(),
                        L31AuroraWingLogic.CANVAS_H.toFloat(),
                    )
                    if (fullscreenLive) canvas.drawBitmap(bundle.staticBgBitmap, TRACK_LEFT, TRACK_TOP, scratch.bmpPaint)
                    drawLeftWingsLocked(canvas, state, bundle, speedValid)
                    drawEnergyAreaLocked(canvas, state, bundle)

                    canvas.clipped(380f, 104f, 900f, L31AuroraWingLogic.CENTER_CONTENT_BOTTOM) {
                        drawCenterStageLocked(
                            canvas = canvas,
                            state = state,
                            bundle = bundle,
                            stageMode = stageMode,
                            musicState = musicState,
                            mapFrame = mapFrame,
                            elapsedMs = elapsedMs,
                            modeKey = modeKey,
                            navSnapshot = navSnapshot,
                            nowElapsedMs = nowElapsedMs,
                            isNavVectorMode = isNavVectorMode,
                            navRoadAdvance = navRoadAdvance,
                            navRoadFrozenPhase = navRoadFrozenPhase,
                            navRoadResetToken = navRoadResetToken,
                            allowNavRoadSimSpeed = allowNavRoadSimSpeed,
                            allowNavRoadOfflineFallback = allowNavRoadOfflineFallback,
                        )
                    }
                    canvas.clipped(380f, L31AuroraWingLogic.ODO_CLIP_TOP, 900f, 450f) {
                        drawOdometerLocked(canvas, state, p.m5)
                    }
                    canvas.clipped(936f, 230f, 1240f, 450f) {
                        when (bayMode) {
                            L31RightBayMode.ALERT_S5 -> drawTires(canvas, state, p.m5, alert = true)
                            L31RightBayMode.MUSIC -> drawMusicBayLocked(canvas, musicState, elapsedMs, frozen, bundle)
                            L31RightBayMode.TPMS -> drawTires(canvas, state, p.m5, alert = false)
                            L31RightBayMode.TRIP -> drawTripBayLocked(canvas, state, bundle)
                        }
                    }
                } finally {
                    canvas.restore()
                }

                if (stageMode == L31StageMode.S6) {
                    // 退出主体裁剪后统一压暗全幅，检修提示及末层灯槽本身不受压暗影响。
                    if (fullscreenLive) {
                        scratch.fill.shader = null
                        scratch.fill.color = F510sFullscreenAmapLogic.INSPECT_DIM
                        canvas.drawRect(0f, 0f, 1280f, 480f, scratch.fill)
                    }
                    drawInspectFooterPillLocked(canvas, p.m5)
                }
            }
        }
    }

    private fun drawCenterStageLocked(
        canvas: Canvas,
        state: StandardVehicleState,
        bundle: PaletteBundle,
        stageMode: L31StageMode,
        musicState: L31MusicRenderState?,
        mapFrame: InternalMapFrame?,
        elapsedMs: Long,
        modeKey: String,
        navSnapshot: ClusterNavSnapshot?,
        nowElapsedMs: Long,
        isNavVectorMode: Boolean,
        navRoadAdvance: Boolean,
        navRoadFrozenPhase: Float?,
        navRoadResetToken: Long,
        allowNavRoadSimSpeed: Boolean = false,
        allowNavRoadOfflineFallback: Boolean = false,
    ) {
        val dispatch = resolveCenterDispatch(
            isNavVectorMode = isNavVectorMode,
            stageMode = stageMode,
            fullscreenLive = fullscreenLive,
            hasMapFrame = mapFrame != null,
        )
        when (dispatch) {
            CenterDispatch.NAV_VECTOR -> {
                val renderer = navVectorRenderer ?: F510sAmapNavVectorRenderer().also { navVectorRenderer = it }
                renderer.render(
                    canvas = canvas,
                    snapshot = navSnapshot,
                    palette = bundle.palette,
                    driveMode = modeKey,
                    nowElapsedMs = nowElapsedMs,
                    vehicleState = state,
                    navRoadAdvance = navRoadAdvance,
                    navRoadFrozenPhase = navRoadFrozenPhase,
                    navRoadResetToken = navRoadResetToken,
                    allowNavRoadSimSpeed = allowNavRoadSimSpeed,
                    allowNavRoadOfflineFallback = allowNavRoadOfflineFallback,
                )
            }
            CenterDispatch.FULLSCREEN_ROAD -> Unit
            CenterDispatch.LIVE_MAP_VIEWPORT -> {
                val frame = mapFrame ?: return
                drawMapStageLocked(canvas, bundle)
                drawLiveMapViewportLocked(canvas, frame, bundle.palette.mapBorder)
            }
            CenterDispatch.S2_MUSIC -> drawS2CenterLocked(canvas, musicState, elapsedMs, bundle.palette)
            CenterDispatch.S1_CAR -> drawS1CenterLocked(canvas, state, bundle)
        }
    }

    /** 仅重绘左翼中央车速读数（供外部未知视频覆盖场景的安全置顶 pass 兜底）。 */
    fun drawSpeedOverlay(
        canvas: Canvas,
        state: StandardVehicleState,
        prefs: L31VisualPrefs,
        elapsedMs: Long,
    ) {
        synchronized(renderLock) {
            val palette = resolvePaletteLocked(prefs, state, elapsedMs)
            val bundle = ensurePaletteBundleLocked(palette, normalizeDriveMode(state.driveMode))
            canvas.clipped(0f, 104f, 380f, 480f) {
                withLiveTextShadowLocked {
                    drawSpeedNumbersLocked(canvas, bundle, state.speedKmh >= 0, motion.smoothSpeed.roundToInt().coerceIn(0, 180))
                }
            }
        }
    }

    /**
     * 强制绘制 L3.1 56/104/102 三态 45 灯安全顶栏。
     * 三大红队 P0 不变量：
     * ① 104px 展开严格跟随第二排逻辑灯态（闪烁灭相绝不缩回 56px）；
     * ② normal(56px) 显式重绘 y=56..104 静态底图彻底擦除第二排旧图标残影；
     * ③ 关键灯图标缺失或绘制异常返回 SafetyRenderResult(ok = false, ...)。
     */
    fun drawTopBar(
        canvas: Canvas,
        state: StandardVehicleState,
        prefs: L31VisualPrefs,
        iconProvider: ClusterIconProvider?,
        elapsedMs: Long,
        drawOpaqueBackground: Boolean = true,
        fixedDateText: String? = null,
    ): SafetyRenderResult {
        val topBarMode = L31AuroraWingLogic.resolveTopBarMode(state, prefs)
        val missingIcons = ArrayList<String>(4)
        var renderEx: String? = null

        lastBlinkDeadlineMs = F510sSafetyOverlayRenderer.nextBlinkDeadlineMs(state, elapsedMs)

        synchronized(renderLock) {
            val targetPalette = resolvePaletteLocked(prefs, state, elapsedMs)
            val modeKey = normalizeDriveMode(state.driveMode)
            val bundle = ensurePaletteBundleLocked(targetPalette, modeKey)
            val p = bundle.palette
            val t = p.m5
            canvas.save()
            try {
                if (fullscreenLive) fullscreenLayers.drawTopScrim(canvas, topBarMode, p.isDay, prefs)
                canvas.clipRect(0f, 0f, 1280f, 104f)
                // 三态都从同一张 1280×480 底图取样。展开/检修也不允许在 104 上方铺平色。
                if (drawOpaqueBackground && !fullscreenLive) {
                    canvas.drawBitmap(bundle.staticBgBitmap, 0f, 0f, scratch.bmpPaint)
                }
                withLiveTextShadowLocked {
                    canvas.label(state.clockText.ifBlank { "--:--" }, 24f, 37f, 26f, t.ink, maxWidth = 92f)
                    drawGearStripLocked(canvas, state, bundle)
                    canvas.label(L31AuroraWingLogic.formatDriveMode(modeKey), 770f, 35f, 17f, t.ink, align = Paint.Align.CENTER)
                    if (topBarMode != L31TopBarMode.INSPECT_45) {
                        val date = fixedDateText ?: lastFixedDateText ?: run {
                            ensureDateStringsLocked()
                            cachedMonthDay
                        }
                        setTextStyle(scratch.text, 15f, t.sub, false, Paint.Align.RIGHT)
                        val dp = L31AuroraWingLogic.resolveDatePlacement(state, topBarMode, "", "", date) {
                            scratch.text.measureText(it)
                        }
                        if (dp.text.isNotEmpty()) {
                            scratch.text.textAlign = if (dp.align == "center") Paint.Align.CENTER else Paint.Align.RIGHT
                            canvas.drawText(dp.text, dp.x, 35f, scratch.text)
                        }
                    }
                    val ruleY = when (topBarMode) {
                        L31TopBarMode.NORMAL_56 -> 56f
                        L31TopBarMode.EXPANDED_104 -> 103f
                        L31TopBarMode.INSPECT_45 -> 101f
                    }
                    canvas.shade(12f, ruleY, 1256f, 1f, bundle.topRule)
                    // 45 盏安全灯槽位（复用共享 helper，与全屏高德主题保持同一套灯位与缺图检查）
                    drawSafetySlotsLocked(
                        canvas = canvas,
                        state = state,
                        topBarMode = topBarMode,
                        iconProvider = iconProvider,
                        elapsedMs = elapsedMs,
                        isDay = p.isDay,
                        missingIcons = missingIcons,
                    )
                }
            } catch (e: Exception) {
                renderEx = e.message ?: e.javaClass.simpleName
            } finally {
                canvas.restore()
            }
        }

        return L31AuroraWingLogic.evaluateSafetyOverlayIntegrity(
            state = state,
            topBarMode = topBarMode,
            providerAvailable = iconProvider != null,
            missingIconFiles = missingIcons,
            renderException = renderEx,
        )
    }

    private fun drawSafetySlotsLocked(
        canvas: Canvas,
        state: StandardVehicleState,
        topBarMode: L31TopBarMode,
        iconProvider: ClusterIconProvider?,
        elapsedMs: Long,
        isDay: Boolean,
        missingIcons: MutableList<String>,
    ) {
        for (slot in F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS) {
            val logicalActive = F510sSafetyOverlayRenderer.isSlotActive(slot.key, state)
            val shouldDrawSlot = when (topBarMode) {
                L31TopBarMode.INSPECT_45 -> true
                L31TopBarMode.EXPANDED_104 -> logicalActive
                L31TopBarMode.NORMAL_56 -> slot.row == 1 && logicalActive
            }
            if (!shouldDrawSlot) continue

            val halfPeriod = if (logicalActive) {
                F510sSafetyOverlayRenderer.blinkHalfPeriodMs(slot.key, state)
            } else {
                null
            }
            val blinkOn = if (halfPeriod != null) {
                F510sSafetyOverlayRenderer.isBlinkVisible(halfPeriod, elapsedMs)
            } else {
                true
            }
            val visibleActive = logicalActive && blinkOn

            val fileName = F510sSafetyOverlayRenderer.resolveIconFileName(slot, state)
            val accent = F510sSafetyOverlayRenderer.resolveSemanticColor(slot, state)
            val bmp = runCatching { iconProvider?.loadIcon(fileName) }.getOrNull()

            // 关键灯缺图检查：活跃灯（哪怕此刻处于闪烁灭相）或检修态全量槽位均必须具备合法图标
            if (!isBitmapUsable(bmp)) {
                missingIcons.add(fileName)
            }

            // 闪烁灭相不画点亮图标（检修态灭相回退冷灰蚀刻）
            if (logicalActive && !blinkOn && topBarMode != L31TopBarMode.INSPECT_45) {
                continue
            }

            drawSafetySlotLocked(
                canvas = canvas,
                slot = slot,
                bmp = bmp,
                active = visibleActive,
                accent = accent,
                showTopBar = topBarMode != L31TopBarMode.NORMAL_56,
                isDay = isDay,
            )
        }
    }

    private fun drawGearStripLocked(canvas: Canvas, state: StandardVehicleState, bundle: PaletteBundle) {
        val p = bundle.palette.m5
        val selected = GEARS.indexOfFirst { it.equals(state.gear, ignoreCase = true) }
        if (!state.gearValid || selected < 0) {
            canvas.label("?", 646f, 39f, 31f, p.red, true, Paint.Align.CENTER)
            return
        }
        for (i in GEARS.indices) {
            val x = 580f + i * 44f
            if (i == selected) {
                canvas.label(GEARS[i], x, 39f, 31f, p.ink, true, Paint.Align.CENTER)
                canvas.box(x - 10f, 46f, 20f, 2f, bundle.modeColor)
                canvas.glow(x, 47f, 20f, 4f, bundle.modeGlow, .13f)
            } else {
                canvas.label(GEARS[i], x, 36f, 18f, p.mute, align = Paint.Align.CENTER)
            }
        }
    }

    private fun drawSafetySlotLocked(
        canvas: Canvas,
        slot: SafetyIconSlot,
        bmp: Bitmap?,
        active: Boolean,
        accent: Int,
        showTopBar: Boolean,
        isDay: Boolean,
    ) {
        val x = slot.x.toFloat()
        val y = slot.y.toFloat()
        val w = slot.width.toFloat()
        val h = slot.height.toFloat()

        if (fullscreenLive && active) {
            // 两轴各外扩 6px：普通灯保持圆形，狭长的 READY 槽为椭圆。
            canvas.save()
            try {
                canvas.translate(x + w / 2f, y + h / 2f)
                canvas.scale(w / 2f + 6f, h / 2f + 6f)
                canvas.drawRect(-1f, -1f, 1f, 1f, scratch.liveLampHalo)
            } finally {
                canvas.restore()
            }
        }

        if (active && showTopBar) {
            scratch.fill.shader = null
            scratch.fill.color = accent
            canvas.drawRect(x + 2f, y - 4f, x + w - 2f, y - 2f, scratch.fill)
        }

        if (isBitmapUsable(bmp)) {
            val b = bmp!!
            val scale = min(w / b.width.toFloat(), h / b.height.toFloat())
            val dw = b.width * scale
            val dh = b.height * scale
            val dx = x + (w - dw) / 2f
            val dy = y + (h - dh) / 2f
            scratch.dstRectF.set(dx, dy, dx + dw, dy + dh)
            val paint = when {
                active && isDay && slot.key == "hv_ready" -> scratch.dayReadyImgPaint
                active -> scratch.bmpPaint
                isDay -> scratch.dimImgDayPaint
                else -> scratch.dimImgNightPaint
            }
            canvas.drawBitmap(b, null, scratch.dstRectF, paint)
        } else {
            // 视觉兜底徽章（调用方仍会收到 ok=false 并触发安全让位）
            val r = min(5f, h * 0.22f)
            scratch.rectF.set(x + 1f, y + 2f, x + w - 1f, y + h - 2f)
            scratch.fill.shader = null
            scratch.fill.color = if (active) {
                L31AuroraWingPalette.withAlpha(accent, if (isDay) 0.16f else 0.22f)
            } else {
                0x148A929E
            }
            canvas.drawRoundRect(scratch.rectF, r, r, scratch.fill)
            scratch.stroke.shader = null
            scratch.stroke.color = if (active) accent else 0x5E8A929E
            scratch.stroke.strokeWidth = if (active) 1.2f else 0.8f
            canvas.drawRoundRect(scratch.rectF, r, r, scratch.stroke)

            val fg = if (active) {
                when {
                    slot.key == "hv_ready" && isDay -> 0xFF0D9648.toInt()
                    accent == F510sSafetyOverlayRenderer.COLOR_M_RED -> if (isDay) 0xFFC81E1E.toInt() else 0xFFFF6B63.toInt()
                    else -> accent
                }
            } else {
                0x708A929E
            }
            val size = when {
                w >= 60f -> 11f
                slot.shortBadge.length >= 4 -> 8.5f
                else -> 10f
            }
            setTextStyle(scratch.text, size, fg, bold = true, align = Paint.Align.CENTER)
            val fm = scratch.metrics
            scratch.text.getFontMetrics(fm)
            canvas.drawText(slot.shortBadge, x + w / 2f, y + h / 2f - (fm.ascent + fm.descent) / 2f, scratch.text)
        }
    }

    private inline fun Canvas.clipped(left: Float, top: Float, right: Float, bottom: Float, draw: () -> Unit) {
        val saved = save()
        try {
            clipRect(left, top, right, bottom)
            draw()
        } finally {
            restoreToCount(saved)
        }
    }

    private fun Canvas.box(x: Float, y: Float, w: Float, h: Float, color: Int, r: Float = 0f) {
        if (w <= 0f || h <= 0f) return
        scratch.fill.color = color
        if (r == 0f) drawRect(x, y, x + w, y + h, scratch.fill)
        else drawRoundRect(x, y, x + w, y + h, r, r, scratch.fill)
    }

    private fun Canvas.edge(x: Float, y: Float, w: Float, h: Float, r: Float, color: Int, line: Float = 1f) {
        scratch.stroke.color = color
        scratch.stroke.strokeWidth = line
        drawRoundRect(x, y, x + w, y + h, r, r, scratch.stroke)
    }

    // 只变换画布，避免每帧改变渐变局部矩阵。负宽度从零点向左绘制回收轨。
    private fun Canvas.shade(a: Float, y: Float, b: Float, h: Float, shader: Shader, r: Float = 0f) {
        val width = b - a
        if (width == 0f) return
        val paint = scratch.gradient
        val saved = save()
        try {
            translate(a, y)
            scale(width, 1f)
            paint.shader = shader
            if (r == 0f) drawRect(0f, 0f, 1f, h, paint)
            else drawRoundRect(0f, 0f, 1f, h, r / abs(width), r, paint)
        } finally {
            paint.shader = null
            restoreToCount(saved)
        }
    }

    private fun Canvas.glow(x: Float, y: Float, rx: Float, ry: Float, shader: Shader, opacity: Float) {
        val saved = save()
        translate(x, y)
        scale(rx, ry)
        scratch.halo.shader = shader
        scratch.halo.alpha = (opacity * 255f).roundToInt()
        drawRect(-1f, -1f, 1f, 1f, scratch.halo)
        scratch.halo.shader = null
        restoreToCount(saved)
    }

    /** 数字只压缩宽度，不截断有效位；歌曲等自由文本使用 drawFittedText。 */
    private fun Canvas.label(
        value: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false,
        align: Paint.Align = Paint.Align.LEFT, maxWidth: Float = Float.POSITIVE_INFINITY,
    ): Float {
        val text = scratch.text
        setTextStyle(text, size, color, bold, align)
        val w = text.measureText(value)
        if (w > maxWidth) text.textScaleX = maxWidth / w
        drawText(value, x, y, text)
        text.textScaleX = 1f
        return min(w, maxWidth)
    }

    private fun Canvas.unitRight(
        value: String, y: Float, size: Float, p: M5Tokens, unitSize: Float = 14f, color: Int = p.sub, width: Float = 88f,
    ) {
        val unit = label("km", 1240f, y, unitSize, p.sub, align = Paint.Align.RIGHT)
        val available = width - unit - 4f
        setTextStyle(scratch.text, size, color, true, Paint.Align.RIGHT)
        val adjusted = if (scratch.text.measureText(value) > available) size - 3f else size
        label(value, 1236f - unit, y, adjusted, color, true, Paint.Align.RIGHT, available)
    }

    private fun Canvas.arc(r: Float, start: Float, sweep: Float, color: Int, line: Float) {
        scratch.stroke.color = color
        scratch.stroke.strokeWidth = line
        drawArc(196f - r, 278f - r, 196f + r, 278f + r, start, sweep, false, scratch.stroke)
    }

    private fun Canvas.spoke(dx: Float, dy: Float, a: Float, b: Float, color: Int, line: Float) {
        scratch.stroke.color = color
        scratch.stroke.strokeWidth = line
        drawLine(196f + a * dx, 278f + a * dy, 196f + b * dx, 278f + b * dy, scratch.stroke)
    }

    private fun drawLeftWingsLocked(canvas: Canvas, state: StandardVehicleState, bundle: PaletteBundle, speedValid: Boolean) {
        val p = bundle.palette.m5
        val v = motion.smoothSpeed.roundToInt().coerceIn(0, 180)
        val a = L31AuroraWingLogic.speedAngle(v)
        if (speedValid && v > 0) {
            val sweep = a - 128f
            canvas.arc(151f, 128f, sweep, alpha(p.ice, .75f), L31AuroraWingLogic.SPEED_ARC_WIDTH)
            canvas.arc(148f, 128f, sweep, bundle.modeTrail, 3f)
            val start = max(128f, a - 28f)
            val step = (a - start) / 28f
            for (i in 1 until 28) {
                val angle = start + step * i
                canvas.arc(134.5f, angle, step + .04f, bundle.outerTrail[i], 33f)
                canvas.arc(149f, angle, step + .04f, bundle.innerTrail[i], 11f)
                canvas.arc(151f, angle, step + .04f, bundle.edgeTrail[i], 2f)
            }
        }
        if (speedValid) {
            val dx = cos(a * DEG_TO_RAD).toFloat()
            val dy = sin(a * DEG_TO_RAD).toFloat()
            canvas.glow(196f + 146f * dx, 278f + 146f * dy, 26f, 26f, bundle.iceGlow, if (p.day) .10f else .26f)
            canvas.spoke(dx, dy, 126f, 157f, alpha(p.ice, .10f), 9f)
            canvas.spoke(dx, dy, 127f, 156f, alpha(p.ice, .28f), 5f)
            canvas.spoke(dx, dy, 128f, 155f, p.needle, 2.6f)
            canvas.spoke(dx, dy, 150f, 157f, p.tip, 1.5f)
        }
        drawSpeedNumbersLocked(canvas, bundle, speedValid, v)
        drawPowerRail(canvas, state, bundle)
    }

    private fun drawSpeedNumbersLocked(canvas: Canvas, bundle: PaletteBundle, speedValid: Boolean, v: Int) {
        val p = bundle.palette.m5
        val value = if (speedValid) SPEED_TEXT[v] else "—"
        val paint = scratch.speed
        paint.textSize = if (v >= 100) 108f else 118f
        val saved = canvas.save()
        try {
            canvas.translate(192f, 294f)
            canvas.skew(-.10f, 0f)
            canvas.scale(min(1f, 202f / paint.measureText(value)), 1f)
            paint.color = p.ink
            paint.style = Paint.Style.STROKE
            canvas.drawText(value, 0f, 0f, paint)
            paint.style = Paint.Style.FILL
            paint.shader = bundle.speedDigits
            canvas.drawText(value, 0f, 0f, paint)
        } finally {
            paint.shader = null
            canvas.restoreToCount(saved)
        }
        canvas.label("km/h", 196f, 327f, 19f, p.sub, align = Paint.Align.CENTER)
    }

    private fun drawPowerRail(canvas: Canvas, state: StandardVehicleState, bundle: PaletteBundle) {
        val p = bundle.palette.m5
        val kw = state.powerKw
        val target = state.powerPct.coerceIn(-100, 100)
        val conflict = L31AuroraWingLogic.isPowerDirectionMismatch(kw, target)
        val smooth = motion.smoothPower.roundToInt().coerceIn(-100, 100)
        // 切换回收/输出时，不把平滑过程残留的旧方向与新 kW 混排。
        val v = if (conflict || target == 0) 0 else if (smooth * target < 0) target else smooth
        val rail = when {
            v < 0 -> bundle.regen
            v >= 70 -> bundle.hot
            else -> bundle.drive
        }
        if (kw != lastKw) {
            kwLabel = L31AuroraWingLogic.formatPowerKw(kw)
            lastKw = kw
        }
        val value = if (conflict) "—" else kwLabel
        val color = if (conflict) p.mute else if (kw == 0) p.ice else rail.color
        setTextStyle(scratch.text, 29f, color, true, Paint.Align.LEFT)
        val w = scratch.text.measureText(value)
        setTextStyle(scratch.text, 17f, p.sub, false, Paint.Align.LEFT)
        val x = 196f - (w + scratch.text.measureText(" kW")) * .5f
        canvas.label(value, x, 382f, 29f, color, true)
        canvas.label(" kW", x + w, 382f, 17f, p.sub)
        if (v != 0) {
            canvas.label(POWER_TEXT[v + 100], 196f, 412f, 16f,
                if (v in 1..69) p.sub else rail.color, align = Paint.Align.CENTER)
        }
        val tint = if (p.day) .19f else .25f
        canvas.box(124f, 425f, 70f, 5f, p.slot, 2.5f)
        canvas.box(124f, 425f, 70f, 5f, alpha(p.ice, tint), 2.5f)
        canvas.box(198f, 425f, 70f, 5f, p.slot, 2.5f)
        canvas.box(198f, 425f, 70f, 5f, alpha(p.drive, tint), 2.5f)
        if (v != 0) {
            val a = if (v < 0) 194f else 198f
            val b = a + v * .7f
            canvas.glow(b, 427.5f, 8f, 6f, rail.glow, .25f)
            canvas.shade(a, 425f, b, 5f, rail.gradient, 2.5f)
        }
        canvas.box(195.5f, 423f, 1f, 9f, p.sub)
    }

    private fun drawEnergyAreaLocked(canvas: Canvas, state: StandardVehicleState, bundle: PaletteBundle) {
        val p = bundle.palette.m5
        val soc = state.soc.coerceIn(0, 100)
        val low = soc <= 20
        val rail = if (low) bundle.lowBattery else bundle.electric
        val c = rail.color
        val valueColor = if (low) c else p.ink
        val unitColor = if (low) c else p.sub
        val ev = state.evRangeKm.coerceAtLeast(0)
        if (!state.powertrain.equals("PHEV", ignoreCase = true)) {
            val w = canvas.label(SPEED_TEXT[soc], 936f, 156f, 48f, valueColor, true)
            canvas.label("%", 939f + w, 154f, 23f, unitColor)
            canvas.unitRight(evLabel(ev.toLong()), 154f, 32f, p, 18f, width = 160f)
            canvas.energyBar(936f, 170f, 304f, 7f, soc / 100f, rail, p)
            canvas.label("电量", 936f, 201f, 16f, p.sub)
            canvas.label("纯电续航", 1240f, 201f, 16f, p.sub, align = Paint.Align.RIGHT)
            return
        }
        canvas.edge(937f, 121f, 15f, 11f, 2f, c, 1.6f)
        canvas.box(952f, 124f, 2.5f, 5f, c, 1f)
        canvas.box(939.5f, 123.5f, soc / 10f, 6f, c, .8f)
        val w = canvas.label(SPEED_TEXT[soc], 966f, 137f, if (soc == 100) 25f else 28f, valueColor, true, maxWidth = 49f)
        canvas.label("%", 969f + w, 136f, 15f, unitColor)
        canvas.energyBar(1032f, 126f, 112f, 6f, soc / 100f, rail, p)
        canvas.unitRight(evLabel(ev.toLong()), 137f, 23f, p)

        val fuel = state.fuelRangeKm.coerceAtLeast(0)
        scratch.fuelStroke.color = p.fuel
        canvas.drawPath(scratch.pump, scratch.fuelStroke)
        canvas.box(938f, 162f, 9f, 7f, p.fuel)
        canvas.label("燃油", 966f, 169f, 17f, if (p.day) p.fuel else p.fTip)
        canvas.energyBar(1032f, 159f, 112f, 6f, state.fuelBars / 8f, bundle.fuel, p)
        canvas.unitRight(fuelLabel(fuel.toLong()), 170f, 23f, p)
        canvas.label("综合续航", 936f, 205f, 16f, p.sub)
        canvas.unitRight(combinedLabel(ev.toLong() + fuel), 205f, 24f, p, color = p.ink, width = 125f)
    }

    private fun Canvas.energyBar(x: Float, y: Float, w: Float, h: Float, fraction: Float, rail: Rail, p: M5Tokens) {
        box(x, y, w, h, p.empty, h / 2f)
        box(x + 1f, y + 1f, w - 2f, 1f, alpha(p.sub, .13f))
        val n = w * fraction.coerceIn(0f, 1f)
        if (n <= 0f) return
        val b = x + n
        val u = y + h / 2f
        glow(x + n * .59f, u, n * .62f, 8f, rail.glow, if (p.day) .06f else .15f)
        shade(x, y + 1f, b, h - 2f, rail.gradient, 2f)
        box(x, y + 1f, n, 1f, alpha(if (p.day) rail.color else Color.WHITE, .23f))
        glow(b - 2f, u, 9f, 7f, rail.tipGlow, if (p.day) .11f else .45f)
        val cap = min(4f, n)
        box(b - cap, y, cap, h, if (p.day) rail.tip else 0xFFE8F9F1.toInt(), 2f)
        if (!p.day) box(b - cap, y, cap, h, alpha(rail.tip, .53f), 2f)
    }

    private fun drawMapStageLocked(canvas: Canvas, bundle: PaletteBundle) {
        // 悬浮玻璃底托 (382,104,516,310) 直角 r=0
        scratch.fill.shader = bundle.mapStageFillShader
        canvas.drawRect(382f, 104f, 898f, 414f, scratch.fill)
        scratch.fill.shader = bundle.mapStageSideLShader
        canvas.drawRect(382f, 104f, 392f, 414f, scratch.fill)
        scratch.fill.shader = bundle.mapStageSideRShader
        canvas.drawRect(888f, 104f, 898f, 414f, scratch.fill)
        scratch.fill.shader = bundle.mapStageTopHiShader
        canvas.drawRect(382f, 104f, 898f, 105f, scratch.fill)
        scratch.fill.shader = bundle.mapStageReflectShader
        canvas.drawRect(368f, 400f, 912f, 426f, scratch.fill)
        scratch.fill.shader = null
    }

    private fun drawLiveMapViewportLocked(canvas: Canvas, frame: InternalMapFrame, borderColor: Int) {
        val x = L31Constants.MAP_VIEWPORT_X.toFloat()
        val y = L31Constants.MAP_VIEWPORT_Y.toFloat()
        val w = L31Constants.MAP_VIEWPORT_W.toFloat()
        val h = L31Constants.MAP_VIEWPORT_H.toFloat()
        val bmp = frame.bitmap
        if (!isBitmapUsable(bmp)) return

        canvas.save()
        canvas.clipRect(x, y, x + w, y + h)
        // centerCrop 等比填充，避免源帧尺寸偶发波动造成拉伸变形
        val srcRatio = bmp.width.toFloat() / bmp.height.toFloat()
        val dstRatio = w / h
        if (abs(srcRatio - dstRatio) < 0.01f) {
            scratch.srcRect.set(0, 0, bmp.width, bmp.height)
        } else if (srcRatio > dstRatio) {
            val cropW = (bmp.height * dstRatio).roundToInt().coerceIn(1, bmp.width)
            val left = (bmp.width - cropW) / 2
            scratch.srcRect.set(left, 0, left + cropW, bmp.height)
        } else {
            val cropH = (bmp.width / dstRatio).roundToInt().coerceIn(1, bmp.height)
            val top = (bmp.height - cropH) / 2
            scratch.srcRect.set(0, top, bmp.width, top + cropH)
        }
        scratch.dstRectF.set(x, y, x + w, y + h)
        canvas.drawBitmap(bmp, scratch.srcRect, scratch.dstRectF, scratch.bmpPaint)
        canvas.restore()

        // 视口直角 r=0 1px 描边
        scratch.stroke.shader = null
        scratch.stroke.color = borderColor
        scratch.stroke.strokeWidth = 1f
        canvas.drawRect(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f, scratch.stroke)
    }

    private fun drawS2CenterLocked(
        canvas: Canvas,
        music: L31MusicRenderState?,
        elapsedMs: Long,
        p: L31AuroraWingPalette,
    ) {
        val snap = music?.snapshot ?: L31MusicSnapshot()
        val paused = snap.playbackState == L31MusicSnapshot.PLAYBACK_PAUSED
        val title = snap.title.ifBlank { "未知曲目" }
        val artist = snap.artist.ifBlank { "未知歌手" }
        val frac = L31AuroraWingLogic.computeProgressFraction(snap, elapsedMs)
        val posMs = if (snap.hasTrack && snap.durationMs > 0L) snap.estimatePositionMs(elapsedMs) else null
        val lyricWin = L31AuroraWingLogic.resolveLyricWindow(music?.lyrics.orEmpty(), posMs ?: 0L)

        drawCoverLocked(canvas, music, 404f, 126f, 152, 10f, p)
        drawFittedText(
            canvas,
            title,
            576f,
            176f,
            300f,
            Paint.Align.LEFT,
            26f,
            if (paused) L31AuroraWingPalette.withAlpha(p.textPrimary, 0.76f) else p.textPrimary,
            bold = true,
        )
        drawFittedText(
            canvas,
            artist,
            576f,
            210f,
            300f,
            Paint.Align.LEFT,
            18f,
            if (paused) L31AuroraWingPalette.withAlpha(p.textMuted, 0.72f) else p.textMuted,
            bold = false,
        )
        drawProgressBarLocked(canvas, 576f, 241f, 300f, 3f, frac, posMs, snap.durationMs.takeIf { it > 0L }, 266f, paused, p)

        if (lyricWin.current.isEmpty()) {
            drawFittedText(canvas, "暂无歌词", 640f, 348f, 488f, Paint.Align.CENTER, 18f, p.textMuted, bold = false)
        } else {
            if (lyricWin.prev.isNotEmpty()) {
                drawFittedText(
                    canvas,
                    lyricWin.prev,
                    640f,
                    L31AuroraWingLogic.S2_LYRIC_BASELINES_Y[0],
                    488f,
                    Paint.Align.CENTER,
                    18f,
                    if (paused) L31AuroraWingPalette.withAlpha(p.lyricPrev, 0.55f) else p.lyricPrev,
                    bold = false,
                )
            }
            drawFittedText(
                canvas,
                lyricWin.current,
                640f,
                L31AuroraWingLogic.S2_LYRIC_BASELINES_Y[1],
                488f,
                Paint.Align.CENTER,
                25f,
                if (paused) L31AuroraWingPalette.withAlpha(p.lyricCurrent, 0.58f) else p.lyricCurrent,
                bold = true,
            )
            if (lyricWin.next.isNotEmpty()) {
                drawFittedText(
                    canvas,
                    lyricWin.next,
                    640f,
                    L31AuroraWingLogic.S2_LYRIC_BASELINES_Y[2],
                    488f,
                    Paint.Align.CENTER,
                    18f,
                    if (paused) L31AuroraWingPalette.withAlpha(p.lyricNext, 0.55f) else p.lyricNext,
                    bold = false,
                )
            }
        }
    }

    private fun drawProgressBarLocked(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        frac: Float?,
        posMs: Long?,
        durationMs: Long?,
        timeY: Float,
        paused: Boolean,
        p: L31AuroraWingPalette,
    ) {
        val r = h / 2f
        scratch.rectF.set(x, y, x + w, y + h)
        scratch.fill.shader = null
        scratch.fill.color = p.progTrack
        canvas.drawRoundRect(scratch.rectF, r, r, scratch.fill)

        if (frac != null) {
            val fw = w * frac.coerceIn(0f, 1f)
            if (fw > 0f) {
                scratch.fillRectF.set(x, y, x + fw, y + h)
                scratch.fill.color = if (paused) L31AuroraWingPalette.withAlpha(p.progActive, 0.50f) else p.progActive
                canvas.drawRoundRect(scratch.fillRectF, r, r, scratch.fill)
                if (!paused && fw >= 2f) {
                    scratch.fill.color = p.progTip
                    canvas.drawRect(x + fw - 1f, y - 1f, x + fw + 1f, y + h + 1f, scratch.fill)
                }
            }
            setTextStyle(
                scratch.text,
                15f,
                if (paused) L31AuroraWingPalette.withAlpha(p.timeCurrent, 0.55f) else p.timeCurrent,
                bold = false,
                align = Paint.Align.LEFT,
                tabular = true,
            )
            canvas.drawText(L31AuroraWingLogic.formatMmSs(posMs), x, timeY, scratch.text)
            setTextStyle(
                scratch.text,
                15f,
                if (paused) L31AuroraWingPalette.withAlpha(p.timeTotal, 0.55f) else p.timeTotal,
                bold = false,
                align = Paint.Align.RIGHT,
                tabular = true,
            )
            canvas.drawText(L31AuroraWingLogic.formatMmSs(durationMs), x + w, timeY, scratch.text)
            scratch.text.fontFeatureSettings = null
        }
    }

    private fun drawS1CenterLocked(
        canvas: Canvas,
        state: StandardVehicleState,
        bundle: PaletteBundle,
    ) {
        val p = bundle.palette

        // 底座椭圆光晕 (640, 373) rx=202 ry=17
        canvas.save()
        canvas.translate(640f, 373f)
        canvas.scale(202f, 17f)
        scratch.fill.shader = bundle.platformGlowShader
        canvas.drawRect(-1f, -1f, 1f, 1f, scratch.fill)
        scratch.fill.shader = null
        canvas.restore()

        val x = 578f
        val y = 138f
        val w = 124f
        val h = 226f
        val cx = x + w / 2f

        // 4 个车轮
        for (i in 0..3) {
            val left = if (i % 2 == 0) x + 4f else x + w - 13f
            val top = if (i < 2) y + 34f else y + 158f
            val al = L31AuroraWingLogic.isTireAbnormal(state, i)
            scratch.rectF.set(left, top, left + 9f, top + 34f)
            scratch.fill.shader = null
            scratch.fill.color = if (al) L31AuroraWingPalette.withAlpha(p.warning, 0.48f) else p.carWheel
            canvas.drawRoundRect(scratch.rectF, 3.5f, 3.5f, scratch.fill)
            scratch.stroke.shader = null
            scratch.stroke.color = if (al) p.warning else p.carWheelEdge
            scratch.stroke.strokeWidth = if (al) 1.5f else 1f
            canvas.drawRoundRect(scratch.rectF, 3.5f, 3.5f, scratch.stroke)
        }

        // 车身矢量轮廓
        scratch.miscPath.reset()
        scratch.miscPath.moveTo(cx, y + 2f)
        scratch.miscPath.cubicTo(x + w - 24f, y + 2f, x + w - 13f, y + 18f, x + w - 12f, y + 48f)
        scratch.miscPath.lineTo(x + w - 11f, y + 178f)
        scratch.miscPath.cubicTo(x + w - 11f, y + h - 16f, x + w - 24f, y + h - 2f, cx, y + h - 2f)
        scratch.miscPath.cubicTo(x + 24f, y + h - 2f, x + 11f, y + h - 16f, x + 11f, y + 178f)
        scratch.miscPath.lineTo(x + 12f, y + 48f)
        scratch.miscPath.cubicTo(x + 13f, y + 18f, x + 24f, y + 2f, cx, y + 2f)
        scratch.miscPath.close()
        scratch.fill.shader = bundle.carBodyShader
        canvas.drawPath(scratch.miscPath, scratch.fill)
        scratch.fill.shader = null
        scratch.stroke.shader = bundle.carRimShader
        scratch.stroke.strokeWidth = 1.4f
        canvas.drawPath(scratch.miscPath, scratch.stroke)
        scratch.stroke.shader = null

        // 前风挡
        scratch.miscPath.reset()
        scratch.miscPath.moveTo(x + 23f, y + 69f)
        scratch.miscPath.quadTo(cx, y + 54f, x + w - 23f, y + 69f)
        scratch.miscPath.lineTo(x + w - 26f, y + 95f)
        scratch.miscPath.quadTo(cx, y + 88f, x + 26f, y + 95f)
        scratch.miscPath.close()
        scratch.fill.color = p.carGlass
        canvas.drawPath(scratch.miscPath, scratch.fill)
        scratch.stroke.color = L31AuroraWingPalette.withAlpha(p.textSecondary, 0.16f)
        scratch.stroke.strokeWidth = 0.8f
        canvas.drawPath(scratch.miscPath, scratch.stroke)

        // 天幕
        scratch.rectF.set(x + 26f, y + 98f, x + w - 26f, y + 174f)
        scratch.fill.color = p.carRoof
        canvas.drawRoundRect(scratch.rectF, 8f, 8f, scratch.fill)
        scratch.stroke.color = L31AuroraWingPalette.withAlpha(p.textSecondary, 0.14f)
        canvas.drawRoundRect(scratch.rectF, 8f, 8f, scratch.stroke)

        // 后风挡
        scratch.miscPath.reset()
        scratch.miscPath.moveTo(x + 27f, y + 178f)
        scratch.miscPath.quadTo(cx, y + 183f, x + w - 27f, y + 178f)
        scratch.miscPath.lineTo(x + w - 25f, y + 199f)
        scratch.miscPath.quadTo(cx, y + 207f, x + 25f, y + 199f)
        scratch.miscPath.close()
        scratch.fill.color = p.carBot
        canvas.drawPath(scratch.miscPath, scratch.fill)
        scratch.stroke.color = L31AuroraWingPalette.withAlpha(p.textSecondary, 0.12f)
        canvas.drawPath(scratch.miscPath, scratch.stroke)

        // 四轮胎压与胎温引线读数
        for (i in 0..3) {
            val al = L31AuroraWingLogic.isTireAbnormal(state, i)
            val rightAlign = i % 2 == 0
            val edgeX = if (rightAlign) 548f else 732f
            val top = if (i < 2) 152f else 294f
            val lineX = if (rightAlign) 556f else 700f
            val lineY = if (i < 2) 189f else 313f
            scratch.stroke.color = if (al) L31AuroraWingPalette.withAlpha(p.warning, 0.72f) else p.divider
            scratch.stroke.strokeWidth = if (al) 1.2f else 1f
            canvas.drawLine(lineX, lineY, lineX + 24f, lineY, scratch.stroke)

            setTextStyle(
                scratch.text,
                14f,
                if (al) p.warning else p.textMuted,
                bold = al,
                align = if (rightAlign) Paint.Align.RIGHT else Paint.Align.LEFT,
            )
            canvas.drawText(if (al) "${WHEEL_NAMES[i]} 异常" else WHEEL_NAMES[i], edgeX, top + 18f, scratch.text)

            val kpa = state.tireKpa.getOrElse(i) { 0 }
            val kpaStr = if (kpa > 0) kpa.toString() else "—"
            val kpaColor = if (al) p.warning else p.textPrimary
            if (rightAlign) {
                drawRightValUnit(canvas, kpaStr, " kPa", edgeX, top + 47f, 26f, true, kpaColor, 14f, p.textMuted)
            } else {
                setTextStyle(scratch.text, 26f, kpaColor, bold = true, align = Paint.Align.LEFT, tabular = true)
                val vw = scratch.text.measureText(kpaStr)
                canvas.drawText(kpaStr, edgeX, top + 47f, scratch.text)
                setTextStyle(scratch.text, 14f, p.textMuted, bold = false, align = Paint.Align.LEFT)
                canvas.drawText(" kPa", edgeX + vw, top + 47f, scratch.text)
            }

            val temp = state.tireTempC.getOrElse(i) { 0 }
            setTextStyle(
                scratch.text,
                16f,
                if (al) L31AuroraWingPalette.withAlpha(p.warning, 0.85f) else p.textMuted,
                bold = false,
                align = if (rightAlign) Paint.Align.RIGHT else Paint.Align.LEFT,
                tabular = true,
            )
            canvas.drawText("${temp}°C", edgeX, top + 68f, scratch.text)
        }
        scratch.text.fontFeatureSettings = null
    }

    private fun tripText(state: StandardVehicleState): String {
        val value = state.tripKm.coerceAtLeast(0.0)
        if (tripValue != value) {
            tripValue = value
            tripLabel = String.format(Locale.ROOT, "%.1f", value)
        }
        return tripLabel
    }

    private fun drawOdometerLocked(canvas: Canvas, state: StandardVehicleState, p: M5Tokens) {
        val y = L31AuroraWingLogic.ODO_BASELINE_Y
        val label = canvas.label("总里程", 392f, y, 16f, p.sub)
        val x = 406f + label
        val odo = canvas.label(odoLabel(state.odoKm.coerceAtLeast(0L)), x, y, 19f, p.sub, true, maxWidth = 114f)
        canvas.label("km", x + odo + 5f, y, 14f, p.sub)
        val u = canvas.label("km", 888f, y, 14f, p.sub, align = Paint.Align.RIGHT)
        val trip = canvas.label(tripText(state), 883f - u, y, 19f, p.sub, true, Paint.Align.RIGHT, 115f)
        canvas.label("小计", 871f - u - trip, y, 16f, p.sub, align = Paint.Align.RIGHT)
    }

    private fun drawMusicBayLocked(
        canvas: Canvas, music: L31MusicRenderState?, elapsedMs: Long, frozen: Boolean, bundle: PaletteBundle,
    ) {
        val p = bundle.palette.m5
        val snap = music?.snapshot ?: return
        val playing = snap.playbackState == L31MusicSnapshot.PLAYBACK_PLAYING
        drawCoverLocked(canvas, music, L31AuroraWingLogic.BAY_COVER_X, L31AuroraWingLogic.BAY_COVER_Y,
            L31AuroraWingLogic.BAY_COVER_SIZE.toInt(), L31AuroraWingLogic.BAY_COVER_RADIUS, bundle.palette)
        drawFittedText(canvas, snap.title.ifBlank { "未知曲目" }, 1020f, 281f, 156f, Paint.Align.LEFT,
            21f, if (playing) p.ink else p.sub, true)
        drawFittedText(canvas, snap.artist.ifBlank { "未知歌手" }, 1020f, 309f, 220f, Paint.Align.LEFT, 16f, p.sub, false)
        val beat = if (frozen) 0L else lastSpectrumTick
        for (i in 0 until L31AuroraWingLogic.SPECTRUM_BARS) {
            val h = if (playing) {
                4f + (16 * abs(sin(.71 * i + beat * .55) * cos(.28 * i - beat * .46))).roundToInt()
            } else 3f
            canvas.box(1189f + 4f * i, 277f - h * .5f, 2f, h, alpha(p.bars, if (playing) 1f - .033f * i else .56f), 1f)
        }
        val position = snap.estimatePositionMs(elapsedMs)
        if (snap.durationMs > 0L) {
            canvas.box(1020f, 324f, 220f, 4f, p.empty, 2f)
            if (position > 0L) {
                val b = 1020f + 220f * (position.toFloat() / snap.durationMs).coerceIn(0f, 1f)
                canvas.shade(1020f, 324f, b, 4f, bundle.progress, 2f)
                canvas.glow(b, 326f, 7f, 4f, bundle.progressGlow, .24f)
            }
        }
        val lyrics = L31AuroraWingLogic.resolveLyricWindow(music.lyrics, position)
        val active = lyrics.current.isNotEmpty()
        val baselines = L31AuroraWingLogic.BAY_LYRIC_BASELINES_Y
        drawFittedText(canvas, lyrics.current.ifEmpty { "暂无歌词" }, 936f, baselines[0], 304f, Paint.Align.LEFT,
            if (active) 21f else 17f, if (playing) p.lyric else p.sub, active)
        drawFittedText(canvas, lyrics.next, 936f, baselines[1], 304f, Paint.Align.LEFT, 17f, p.sub, false)
    }

    private fun drawCoverLocked(
        canvas: Canvas, music: L31MusicRenderState?, x: Float, y: Float, size: Int, radius: Float, p: L31AuroraWingPalette,
    ) {
        val src = music?.coverBitmap?.takeIf { isBitmapUsable(it) }
        val thumb = size == L31AuroraWingLogic.BAY_COVER_SIZE.toInt()
        // M5 小封面直接按原图采样，非导航 S2 大封面仍走原来的分级防眩缓存。
        val image = if (thumb || src == null) src else getOrBuildProcessedCoverLocked(src, music.coverRevision, size, p.isDay)
        scratch.rectF.set(x, y, x + size, y + size)
        val saved = canvas.save()
        try {
            scratch.clipPath.rewind()
            scratch.clipPath.addRoundRect(scratch.rectF, radius, radius, Path.Direction.CW)
            canvas.clipPath(scratch.clipPath)
            if (image != null) {
                canvas.drawBitmap(image, null, scratch.rectF, scratch.bmpPaint)
            } else {
                val cx = x + size * .5f
                val cy = y + size * .5f
                val scale = size / 66f
                canvas.box(x, y, size.toFloat(), size.toFloat(), p.m5.slot)
                scratch.stroke.color = alpha(p.m5.sub, .4f)
                scratch.stroke.strokeWidth = .65f * scale
                for (r in 26 downTo 8 step 3) canvas.drawCircle(cx, cy, r * scale, scratch.stroke)
                scratch.fill.color = p.m5.turn
                canvas.drawCircle(cx, cy, 5f * scale, scratch.fill)
            }
        } finally {
            canvas.restoreToCount(saved)
        }
        canvas.edge(x - .5f, y - .5f, size + 1f, size + 1f, radius + .5f, alpha(p.m5.sub, .41f))
    }

    private fun getOrBuildProcessedCoverLocked(
        src: Bitmap,
        coverRevision: Long,
        size: Int,
        isDay: Boolean,
    ): Bitmap {
        val existing = coverCache
        // 桥接服务重启后版本号可能重复，必须同时校验源位图身份。
        if (existing != null && existing.sourceBitmap === src &&
            existing.revision == coverRevision && existing.isDay == isDay
        ) {
            existing.bySize[size]?.takeIf { isBitmapUsable(it) }?.let { return it }
        } else {
            existing?.recycle()
            coverCache = CoverCache(src, coverRevision, isDay)
        }
        val cache = coverCache!!
        val tier = computeCoverTier(src)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)

        val sat = if (isDay) tier.daySat else tier.nightSat
        val mask = if (isDay) tier.dayMask else tier.nightMask
        val cm = ColorMatrix().apply { setSaturation(sat) }
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        val dst = RectF(0f, 0f, size.toFloat(), size.toFloat())
        c.drawBitmap(src, null, dst, p)

        if (mask > 0.001f) {
            val mp = Paint().apply { color = L31AuroraWingPalette.withAlpha(0xFF000000.toInt(), mask) }
            c.drawRect(dst, mp)
        }
        if (!isDay) {
            val vg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    size / 2f,
                    size / 2f,
                    size * 0.72f,
                    intArrayOf(0x00000000, 0x00000000, 0x14000000),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            c.drawRect(dst, vg)
        }

        // 仅保留最新 2 个尺寸（152 与 64）防止内存膨胀
        if (cache.bySize.size >= 2) {
            val iter = cache.bySize.entries.iterator()
            if (iter.hasNext()) {
                val oldest = iter.next()
                if (!oldest.value.isRecycled) oldest.value.recycle()
                iter.remove()
            }
        }
        cache.bySize[size] = out
        return out
    }

    private fun computeCoverTier(src: Bitmap): L31CoverTier {
        val sample = Bitmap.createScaledBitmap(src, 32, 32, true)
        return try {
            val pixels = IntArray(32 * 32)
            sample.getPixels(pixels, 0, 32, 0, 0, 32, 32)
            var sumLuma = 0.0
            var hiCount = 0
            for (px in pixels) {
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = 0.299 * r + 0.587 * g + 0.114 * b
                sumLuma += luma
                if (luma >= 210.0) hiCount++
            }
            val avg = (sumLuma / pixels.size).toFloat()
            val ratio = hiCount.toFloat() / pixels.size.toFloat()
            L31AuroraWingLogic.classifyCoverTier(avg, ratio)
        } finally {
            if (sample !== src && !sample.isRecycled) sample.recycle()
        }
    }

    private fun drawTripBayLocked(canvas: Canvas, state: StandardVehicleState, bundle: PaletteBundle) {
        val p = bundle.palette.m5
        canvas.label("行程信息", 936f, 253f, 18f, p.ink, true)
        canvas.label("小计里程", 936f, 289f, 15f, p.sub)
        canvas.unitRight(tripText(state), 326f, 32f, p, 16f, p.ink, 304f)
        canvas.shade(936f, 343f, 1240f, 1f, bundle.tripRule)
        canvas.label("总里程", 936f, 373f, 15f, p.sub)
        canvas.unitRight(odoLabel(state.odoKm.coerceAtLeast(0L)), 399f, 24f, p, 15f, p.ink, 304f)
        if (state.powertrain.equals("PHEV", ignoreCase = true)) {
            canvas.label("混动累计里程", 936f, 434f, 14f, p.sub)
            canvas.unitRight(hevLabel(state.hevOdoKm.coerceAtLeast(0L)), 434f, 18f, p, 14f, p.fuel, 180f)
        }
    }

    private fun Canvas.warning(x: Float, y: Float, color: Int, day: Boolean) {
        scratch.miscPath.rewind()
        scratch.miscPath.moveTo(x, y - 10f)
        scratch.miscPath.lineTo(x + 10f, y + 8f)
        scratch.miscPath.lineTo(x - 10f, y + 8f)
        scratch.miscPath.close()
        scratch.fill.color = color
        drawPath(scratch.miscPath, scratch.fill)
        label("!", x, y + 5f, 12f, if (day) Color.WHITE else 0xFF17191C.toInt(), true, Paint.Align.CENTER)
    }

    private fun drawTires(canvas: Canvas, state: StandardVehicleState, p: M5Tokens, alert: Boolean) {
        if (alert) {
            val critical = L31AuroraWingLogic.isCritical(state)
            val color = if (critical) p.red else p.amber
            canvas.box(936f, 230f, 304f, 220f, alpha(color, .075f), 6f)
            canvas.box(936f, 230f, 304f, 2f, color)
            canvas.warning(948f, 249f, color, p.day)
            canvas.label(if (critical) "紧急整车故障" else "胎压异常", 970f, 256f, 22f, color, true)
            canvas.box(936f, 270f, 304f, 1f, alpha(color, .34f))
            canvas.label(if (critical) "请安全靠边停车 · kPa" else "请检查全部异常轮位 · kPa", 936f, 435f, 16f, color)
        } else {
            canvas.label("轮胎状态", 936f, 253f, 18f, p.ink, true)
            canvas.label("kPa", 1240f, 253f, 14f, p.sub, align = Paint.Align.RIGHT)
        }
        val pad = if (alert) 10f else 0f
        for (i in 0..3) {
            val x = if (i % 2 == 0) 936f else 1098f
            val y = if (alert) 284f + (i / 2) * 66f else 274f + (i / 2) * 88f
            val bad = L31AuroraWingLogic.isTireAbnormal(state, i)
            if (alert) {
                val fill = if (bad) alpha(p.amber, .14f) else alpha(p.mute, .06f)
                canvas.box(x + .5f, y + .5f, 141f, 57f, fill, 5f)
                if (bad) canvas.edge(x + .5f, y + .5f, 141f, 57f, 5f, alpha(p.amber, .65f))
            }
            canvas.label(WHEEL_NAMES[i], x + pad, y + (if (alert) 20f else 18f), 14f, if (bad) p.amber else p.sub)
            if (bad) canvas.warning(x + pad + 46f, y + 14f, p.amber, p.day)
            val kpa = state.tireKpa.getOrElse(i) { 0 }
            canvas.label(if (kpa > 0) kpa.toString() else "—", x + pad, y + (if (alert) 47f else 53f),
                if (alert) 22f else 28f, if (bad) p.amber else p.ink, true, maxWidth = 72f)
            val temp = state.tireTempC.getOrNull(i)?.toString() ?: "—"
            canvas.label("${temp}°C", x + 142f - pad, y + (if (alert) 46f else 52f),
                if (alert) 13f else 15f, p.sub, align = Paint.Align.RIGHT, maxWidth = if (alert) 48f else 68f)
        }
    }

    private fun drawInspectFooterPillLocked(canvas: Canvas, p: M5Tokens) {
        canvas.box(496f, 456f, 288f, 20f, p.body, 4f)
        canvas.edge(496f, 456f, 288f, 20f, 4f, p.hair)
        canvas.label("检修预览 · 45 槽全检 · 日期已隐藏", 640f, 470f, 12f, p.sub, align = Paint.Align.CENTER)
    }

    private fun drawRightValUnit(
        canvas: Canvas,
        value: String,
        unit: String,
        rightX: Float,
        baseY: Float,
        valSize: Float,
        valBold: Boolean,
        valColor: Int,
        unitSize: Float,
        unitColor: Int,
    ) {
        setTextStyle(scratch.text, unitSize, unitColor, bold = false, align = Paint.Align.RIGHT)
        val uw = scratch.text.measureText(unit)
        canvas.drawText(unit, rightX, baseY, scratch.text)
        setTextStyle(scratch.text, valSize, valColor, bold = valBold, align = Paint.Align.RIGHT, tabular = true)
        canvas.drawText(value, rightX - uw, baseY, scratch.text)
        scratch.text.fontFeatureSettings = null
    }

    private fun drawFittedText(
        canvas: Canvas,
        rawText: String,
        x: Float,
        y: Float,
        maxW: Float,
        align: Paint.Align,
        size: Float,
        color: Int,
        bold: Boolean,
    ) {
        setTextStyle(scratch.text, size, color, bold = bold, align = align)
        val fitted = fitEllipsis(rawText, scratch.text, maxW)
        if (fitted.isNotEmpty()) canvas.drawText(fitted, x, y, scratch.text)
    }

    private fun fitEllipsis(rawText: String, paint: Paint, maxW: Float): String {
        val clean = rawText.trim()
        if (clean.isEmpty() || paint.measureText(clean) <= maxW) return clean
        val available = maxW - paint.measureText("…")
        if (available <= 0f) return ""
        var count = paint.breakText(clean, true, available, null)
        if (count > 0 && clean[count - 1].isHighSurrogate()) count--
        return if (count == 0) "" else clean.substring(0, count).trimEnd() + "…"
    }

    // 仅文字画笔（普通文本 + 左翼大号车速）使用投影。每个绘制阶段设置一次，避免逐字串重建阴影；画布恢复不会重置画笔。
    private inline fun withLiveTextShadowLocked(draw: () -> Unit) {
        withLiveTextShadowPair(
            fullscreenLive = fullscreenLive,
            textTarget = scratch.text,
            speedTarget = scratch.speed,
            applyShadow = { paint, radius, dx, dy, color -> paint.setShadowLayer(radius, dx, dy, color) },
            clearShadow = { paint -> paint.clearShadowLayer() },
            draw = draw,
        )
    }

    private fun setTextStyle(
        paint: Paint,
        size: Float,
        color: Int,
        bold: Boolean,
        align: Paint.Align,
        tabular: Boolean = false,
    ) {
        paint.textSize = size
        paint.color = color
        paint.typeface = if (bold) scratch.boldTypeface else scratch.normalTypeface
        paint.textAlign = align
        paint.fontFeatureSettings = if (tabular) "tnum" else null
    }

    private fun ensureDateStringsLocked() {
        val today = LocalDate.now()
        val epochDay = today.toEpochDay()
        if (epochDay == cachedEpochDay) return
        cachedEpochDay = epochDay
        cachedMonthDay = String.format(Locale.ROOT, "%02d/%02d", today.monthValue, today.dayOfMonth)
    }

    private fun resolvePaletteLocked(
        prefs: L31VisualPrefs,
        state: StandardVehicleState,
        elapsedMs: Long,
    ): L31AuroraWingPalette {
        // LIVE 期间仍推进原生昼夜防抖，断流时立即恢复真实设置。
        val isDay = dayNightDebouncer.update(prefs, state.themeDark, elapsedMs)
        return L31AuroraWingPalette.resolve(prefs.colorTone, L31AuroraWingLogic.resolvePaletteDay(isDay, fullscreenLive))
    }

    /** 帧边界原子构建/替换单套色板缓存，确保仅驻留 1 套色板并回收旧位图。 */
    private fun ensurePaletteBundleLocked(palette: L31AuroraWingPalette, modeKey: String): PaletteBundle {
        val cur = paletteBundle
        if (cur != null && cur.paletteId == palette.id && cur.modeKey == modeKey && cur.tracksOnly == fullscreenLive) {
            return cur
        }
        val next = PaletteBundle(palette, modeKey, fullscreenLive)
        bakeBackground(next)
        paletteBundle = next
        cur?.recycle()
        return next
    }

    private fun normalizeDriveMode(raw: String): String = when (raw.uppercase(Locale.ROOT)) {
        "E" -> "E"
        "S" -> "S"
        else -> "N"
    }

    private fun isBitmapUsable(bmp: Bitmap?): Boolean =
        bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0

    private class CoverCache(
        val sourceBitmap: Bitmap, // 仅用于身份比较，回收时只释放 bySize 中的派生位图。
        val revision: Long,
        val isDay: Boolean,
        val bySize: LinkedHashMap<Int, Bitmap> = LinkedHashMap(2),
    ) {
        fun recycle() {
            for (b in bySize.values) {
                if (!b.isRecycled) b.recycle()
            }
            bySize.clear()
        }
    }

    private class RenderScratch {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        val metrics = Paint.FontMetrics()
        // 仅在渲染锁内首次点亮时创建；复用单位渐变，中心黑色约 45%，边缘完全透明。
        val liveLampHalo by lazy(LazyThreadSafetyMode.NONE) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    0f, 0f, 1f, 0x73000000, Color.TRANSPARENT, Shader.TileMode.CLAMP,
                )
            }
        }
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val dayReadyImgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(0xFF0D9648.toInt(), PorterDuff.Mode.SRC_IN)
        }
        val dimImgNightPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(0xFF8A929E.toInt(), PorterDuff.Mode.SRC_IN)
            alpha = 115
        }
        val dimImgDayPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(0xFF8A929E.toInt(), PorterDuff.Mode.SRC_IN)
            alpha = 92
        }
        val boldTypeface: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val normalTypeface: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)

        val rectF = RectF()
        val fillRectF = RectF()
        val dstRectF = RectF()
        val srcRect = Rect()

        val clipPath = Path()
        val miscPath = Path()
        val gradient = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        val halo = Paint(Paint.DITHER_FLAG)
        val speed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
            strokeWidth = 1.6f
            strokeJoin = Paint.Join.ROUND
        }
        val fuelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val pump = Path().apply {
            moveTo(936f, 170f)
            lineTo(949f, 170f)
            moveTo(938f, 169f)
            lineTo(938f, 154f)
            lineTo(947f, 154f)
            lineTo(947f, 169f)
            addRect(940f, 156f, 945f, 160f, Path.Direction.CW)
            moveTo(947f, 161f)
            quadTo(950f, 160f, 950f, 164f)
            lineTo(950f, 166f)
            quadTo(953f, 169f, 953f, 165f)
            lineTo(953f, 159f)
            lineTo(950f, 155f)
        }
    }

    private class Rail(val color: Int, val tip: Int, power: Boolean = false) {
        val glow = radial(color)
        val tipGlow = if (color == tip) glow else radial(tip)
        val gradient = if (power) {
            horizontal(intArrayOf(alpha(color, .68f), color, tip))
        } else {
            horizontal(intArrayOf(alpha(color, .52f), alpha(color, .93f), tip), floatArrayOf(0f, .65f, 1f))
        }
    }

    /** 仅在色板、驾驶模式或 LIVE 状态切换时构造，普通帧只消费位图和着色器。 */
    private class PaletteBundle(
        val palette: L31AuroraWingPalette,
        val modeKey: String,
        val tracksOnly: Boolean,
    ) {
        val paletteId = palette.id
        private val t = palette.m5
        val staticBgBitmap = if (tracksOnly) {
            Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)
        } else {
            Bitmap.createBitmap(1280, 480, Bitmap.Config.ARGB_8888)
        }.apply { density = Bitmap.DENSITY_NONE }

        val modeColor = t.mode(modeKey)
        val modeGlow = radial(modeColor)
        val modeTrail = alpha(modeColor, when (modeKey) {
            "E" -> .12f
            "S" -> .22f
            else -> .16f
        })
        val outerTrail = IntArray(28) { alpha(t.ice, (if (t.day) .07f else .13f) * it / 28f) }
        val innerTrail = IntArray(28) { alpha(t.ice, .095f * it / 28f) }
        val edgeTrail = IntArray(28) { alpha(t.needle, .65f * it / 28f) }
        val speedDigits = LinearGradient(0f, -88f, 0f, 4f,
            intArrayOf(if (t.day) t.ink else Color.WHITE, t.ink, if (t.day) 0xFF263D4C.toInt() else 0xFFDCE8F1.toInt()),
            null, Shader.TileMode.CLAMP)
        val regen = Rail(t.ice, if (t.day) t.ice else t.tip, power = true)
        val drive = Rail(t.drive, if (t.day) t.drive else 0xFFFFF1C9.toInt(), power = true)
        val hot = Rail(t.hot, if (t.day) t.hot else 0xFFFFF1C9.toInt(), power = true)
        val iceGlow = regen.glow
        val electric = Rail(t.electric, t.eTip)
        val lowBattery = Rail(t.amber, t.amber)
        val fuel = Rail(t.fuel, t.fTip)
        val progress = horizontal(intArrayOf(alpha(t.progress, .69f), t.progress))
        val progressGlow = radial(t.progress)
        val topRule = rule(t.div, .92f)
        val tripRule = rule(t.div, 1f)

        // 非矢量的原生 S1 与嵌入式地图继续使用独立的旧材质。
        private val p = palette
        private val m = p.modeAccent(modeKey)
        val mapStageFillShader = if (p.isDay) {
            LinearGradient(
                382f, 104f, 382f, 414f,
                intArrayOf(
                    0xADFFFFFF.toInt(),
                    0x73FFFFFF,
                    L31AuroraWingPalette.withAlpha(p.surfaceDeep, 0.36f),
                    L31AuroraWingPalette.withAlpha(p.textureDark, 0.16f),
                ),
                floatArrayOf(0f, 0.10f, 0.88f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            LinearGradient(
                382f, 104f, 382f, 414f,
                intArrayOf(
                    0x1FFFFFFF,
                    L31AuroraWingPalette.withAlpha(p.surfaceGlass, 0.45f),
                    L31AuroraWingPalette.withAlpha(p.surfaceDeep, 0.50f),
                    0x47010508,
                ),
                floatArrayOf(0f, 0.08f, 0.90f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val sidePeak = if (p.isDay) 0x47FFFFFF else 0x0FFFFFFF
        val mapStageSideLShader = LinearGradient(382f, 0f, 392f, 0f, 0x00000000, sidePeak, Shader.TileMode.CLAMP)
        val mapStageSideRShader = LinearGradient(888f, 0f, 898f, 0f, sidePeak, 0x00000000, Shader.TileMode.CLAMP)
        val mapStageTopHiShader = LinearGradient(
            382f, 104f, 898f, 104f,
            intArrayOf(0x00000000, if (p.isDay) 0xB8FFFFFF.toInt() else 0x29FFFFFF, 0x00000000),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        private val refBase = if (p.isDay) p.textureDark else 0xFF010508.toInt()
        val mapStageReflectShader = LinearGradient(
            0f, 400f, 0f, 426f,
            intArrayOf(
                L31AuroraWingPalette.withAlpha(refBase, if (p.isDay) 0.14f else 0.22f),
                L31AuroraWingPalette.withAlpha(refBase, if (p.isDay) 0.06f else 0.09f),
                0x00000000,
            ),
            floatArrayOf(0f, 0.31f, 1f),
            Shader.TileMode.CLAMP,
        )
        val platformGlowShader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(p.platformGlow0, p.platformGlow1, 0x00000000),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        val carBodyShader = LinearGradient(
            0f, 138f, 0f, 364f,
            intArrayOf(p.carTop, p.carMid, p.carBot),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        val carRimShader = LinearGradient(
            0f, 138f, 0f, 364f,
            intArrayOf(
                L31AuroraWingPalette.withAlpha(m.speedAccent, 0.48f),
                L31AuroraWingPalette.withAlpha(p.textMuted, 0.28f),
                L31AuroraWingPalette.withAlpha(p.coverBorder, 0.36f),
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP,
        )

        fun recycle() {
            if (!staticBgBitmap.isRecycled) staticBgBitmap.recycle()
        }
    }

    private fun bakeBackground(bundle: PaletteBundle) {
        val canvas = Canvas(bundle.staticBgBitmap)
        val p = bundle.palette.m5
        if (bundle.tracksOnly) {
            canvas.translate(-TRACK_LEFT, -TRACK_TOP)
        } else {
            // 环境光先覆盖整个 1280×480；顶端的柔和收光跨过 Y104，一直到 Y150。
            val paint = scratch.gradient
            paint.shader = LinearGradient(0f, 0f, 0f, 480f,
                intArrayOf(p.top, p.top, p.body, p.body, p.base), floatArrayOf(0f, .19f, .56f, .83f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, 1280f, 480f, paint)
            canvas.glow(116f, 286f, 172f, 150f, bundle.iceGlow, if (p.day) .04f else .079f)
            canvas.glow(194f, 298f, 181f, 160f, bundle.modeGlow, if (p.day) .012f else .027f)
            canvas.glow(640f, 221f, 454f, 167f, radial(p.peak), .97f)
            canvas.glow(640f, 232f, 316f, 95f, radial(if (p.day) 0xFFA8C1D7.toInt() else 0xFF6F8CB1.toInt()), if (p.day) .08f else .18f)
            canvas.glow(640f, 231f, 304f, 25f, radial(if (p.day) 0xFFB6C7D7.toInt() else 0xFFB6C9E6.toInt()), if (p.day) .14f else .09f)
            canvas.glow(1074f, 151f, 166f, 86f, bundle.electric.glow, if (p.day) .03f else .06f)
            canvas.glow(196f, 438f, 118f, 18f, bundle.iceGlow, if (p.day) .04f else .12f)
            paint.shader = LinearGradient(0f, 0f, 0f, 150f,
                intArrayOf(p.top, p.top, alpha(p.top, .84f), alpha(p.top, .46f), alpha(p.top, .10f), alpha(p.top, 0f)),
                floatArrayOf(0f, .28f, .46f, .65f, .84f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, 1280f, 150f, paint)
            paint.shader = null
        }
        canvas.clipRect(0f, 104f, 1280f, 480f)
        canvas.shade(92f, 447f, 300f, 1f, rule(p.ice, .52f))
        if (!bundle.tracksOnly) {
            canvas.shade(370f, 233f, 902f, 1f, rule(p.div, .32f))
            scratch.gradient.shader = LinearGradient(910f, 104f, 910f, 450f,
                intArrayOf(alpha(p.hair, 0f), alpha(p.hair, .52f), alpha(p.hair, 0f)), null, Shader.TileMode.CLAMP)
            canvas.drawRect(910f, 104f, 911f, 450f, scratch.gradient)
            scratch.gradient.shader = null
            canvas.shade(920f, 219f, 1256f, 1f, rule(p.div, .88f))
        }
        canvas.arc(151f, 128f, 168f, p.track, 1.25f)
        canvas.arc(153f, 128f, 168f, alpha(p.tick, .20f), .5f)
        canvas.arc(137f, 128f, 168f, alpha(p.tick, .39f), .75f)
        canvas.arc(132f, 128f, 168f, alpha(p.tick, .26f), .5f)
        canvas.arc(125f, 128f, 168f, alpha(p.tick, .11f), .8f)
        setTextStyle(scratch.text, 13f, p.sub, false, Paint.Align.CENTER)
        for (speed in 0..180 step 5) {
            val angle = L31AuroraWingLogic.speedAngle(speed) * DEG_TO_RAD
            val dx = cos(angle).toFloat()
            val dy = sin(angle).toFloat()
            when {
                speed in SPEED_MARK_VALUES -> {
                    canvas.spoke(dx, dy, 140f, 151f, p.sub, 1.8f)
                    val text = SPEED_TEXT[speed]
                    scratch.text.getTextBounds(text, 0, text.length, scratch.srcRect)
                    canvas.drawText(text, 196f + 165f * dx, 278f + 165f * dy - scratch.srcRect.exactCenterY(), scratch.text)
                }
                speed % 20 == 0 -> canvas.spoke(dx, dy, 144f, 151f, alpha(p.tick, .97f), 1.2f)
                else -> canvas.spoke(dx, dy, 147f, 151f, alpha(p.tick, .83f), .8f)
            }
        }
    }

    internal enum class CenterDispatch {
        NAV_VECTOR,
        FULLSCREEN_ROAD,
        LIVE_MAP_VIEWPORT,
        S2_MUSIC,
        S1_CAR,
    }

    internal companion object {
        const val LEFT_WING_TEX_HALF = 180f
        const val TRACK_LEFT = L31AuroraWingLogic.WING_CX - LEFT_WING_TEX_HALF
        const val TRACK_TOP = L31AuroraWingLogic.WING_CY - LEFT_WING_TEX_HALF
        val DEG_TO_RAD = PI / 180.0
        val SPEED_MARK_VALUES = intArrayOf(0, 40, 80, 120, 160, 180)
        private val SPEED_TEXT = Array(181) { it.toString() }
        private val POWER_TEXT = Array(201) { if (it < 100) "回收 ${100 - it}%" else "输出 ${it - 100}%" }
        private val WHEEL_NAMES = arrayOf("左前", "右前", "左后", "右后")
        private val GEARS = arrayOf("P", "R", "N", "D")

        private fun alpha(color: Int, opacity: Float) = L31AuroraWingPalette.withAlpha(color, opacity)

        private fun radial(color: Int) = RadialGradient(0f, 0f, 1f,
            intArrayOf(color, alpha(color, .48f), alpha(color, 0f)), floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)

        private fun horizontal(colors: IntArray, stops: FloatArray? = null) =
            LinearGradient(0f, 0f, 1f, 0f, colors, stops, Shader.TileMode.CLAMP)

        private fun rule(color: Int, opacity: Float) =
            horizontal(intArrayOf(alpha(color, 0f), alpha(color, opacity), alpha(color, 0f)))

        val ENERGY_TICKS = floatArrayOf(0.25f, 0.50f, 0.75f)

        internal const val LIVE_TEXT_SHADOW_RADIUS: Float = 2.75f
        internal const val LIVE_TEXT_SHADOW_DX: Float = 0f
        internal const val LIVE_TEXT_SHADOW_DY: Float = 1f
        internal const val LIVE_TEXT_SHADOW_COLOR: Int = 0xD9000000.toInt()

        /**
         * 全屏实时高德模式下的双画笔（普通文本 + 左翼大号车速）投影保护策略。
         * `inline` 展开零对象分配；`finally` 保证正常与异常路径均恢复双画笔无阴影状态。
         */
        internal inline fun <T> withLiveTextShadowPair(
            fullscreenLive: Boolean,
            textTarget: T,
            speedTarget: T,
            applyShadow: (target: T, radius: Float, dx: Float, dy: Float, color: Int) -> Unit,
            clearShadow: (target: T) -> Unit,
            draw: () -> Unit,
        ) {
            try {
                if (fullscreenLive) {
                    applyShadow(
                        textTarget,
                        LIVE_TEXT_SHADOW_RADIUS,
                        LIVE_TEXT_SHADOW_DX,
                        LIVE_TEXT_SHADOW_DY,
                        LIVE_TEXT_SHADOW_COLOR,
                    )
                    applyShadow(
                        speedTarget,
                        LIVE_TEXT_SHADOW_RADIUS,
                        LIVE_TEXT_SHADOW_DX,
                        LIVE_TEXT_SHADOW_DY,
                        LIVE_TEXT_SHADOW_COLOR,
                    )
                }
                draw()
            } finally {
                if (fullscreenLive) {
                    try {
                        clearShadow(textTarget)
                    } finally {
                        clearShadow(speedTarget)
                    }
                }
            }
        }

        /** 统一仲裁中央舞台分支，确保矢量导航模式及无帧场景绝不误入 mapFrame!! 路径。 */
        fun resolveCenterDispatch(
            isNavVectorMode: Boolean,
            stageMode: L31StageMode,
            fullscreenLive: Boolean,
            hasMapFrame: Boolean,
        ): CenterDispatch = when {
            isNavVectorMode -> CenterDispatch.NAV_VECTOR
            fullscreenLive -> CenterDispatch.FULLSCREEN_ROAD
            stageMode == L31StageMode.S3 || stageMode == L31StageMode.S4 || stageMode == L31StageMode.S5_NAV -> {
                if (hasMapFrame) CenterDispatch.LIVE_MAP_VIEWPORT else CenterDispatch.S1_CAR
            }
            stageMode == L31StageMode.S2 -> CenterDispatch.S2_MUSIC
            else -> CenterDispatch.S1_CAR
        }
    }
}
