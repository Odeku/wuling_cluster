package org.wulingcluster.demo.staticcard

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.wulingcluster.sdk.ClusterHubClient
import org.wulingcluster.sdk.IClusterVideoService
import org.wulingcluster.sdk.LayerSpec
import java.util.concurrent.atomic.AtomicReference

/*
 * 低频静态音乐 / 导航卡的第三方接入示例。
 *
 * 这里只演示两件事：如何把应用自己拥有的文字/状态用 Canvas 画到外部 Surface，
 * 以及如何用远小于 3 秒的心跳让静态图层保持存活。所有歌曲、歌手、距离和路名
 * 都是本地占位字符串，不代表任何真实数据源。绘制布局只读取 Surface 实际尺寸，
 * 因此同一份内容可以跟随主题的宽屏、标准或迷你槽位重新排版。
 */
class StaticCardActivity : Activity() {

    private data class CardSnapshot(
        val playing: Boolean,
        val title: String,
        val artist: String,
        val distance: String,
        val instruction: String,
        val road: String,
    )

    private data class FrameInfo(
        val widthPx: Int,
        val heightPx: Int,
        val mode: StaticCardMode,
    )

    private lateinit var hub: ClusterHubClient
    private lateinit var statusView: TextView
    private lateinit var nextButton: Button
    private lateinit var clearButton: Button
    private lateinit var restoreButton: Button

    private val content = AtomicReference<CardSnapshot?>(null)

    @Volatile
    private var connected = false

    @Volatile
    private var running = false

    private var worker: Thread? = null
    private var demoIndex = 0

    private val videoListener = object : ClusterHubClient.VideoListener {
        override fun onConnected(service: IClusterVideoService) {
            connected = true
            startWorkerIfNeeded()
        }

        override fun onDisconnected() {
            connected = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hub = ClusterHubClient(this)
        buildUi()
        showSnapshot(demoIndex)
        running = true
        if (hub.connectVideo(videoListener)) {
            statusView.text = "正在连接仪表基座…"
        } else {
            running = false
            statusView.text = "无法发起绑定。请确认已安装并启动基座 org.wulingcluster.hub。"
        }
    }

    override fun onDestroy() {
        running = false
        connected = false
        worker?.interrupt()
        worker?.let { thread ->
            runCatching { thread.join(WORKER_JOIN_TIMEOUT_MS) }
        }
        worker = null
        hub.disconnectAll()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Demo controls: the data is local and intentionally fake.
    // ---------------------------------------------------------------------

    private fun showNextSnapshot() {
        demoIndex = (demoIndex + 1) % SNAPSHOTS.size
        content.set(SNAPSHOTS[demoIndex])
        updateButtons()
    }

    private fun showSnapshot(index: Int) {
        demoIndex = index
        content.set(SNAPSHOTS[index])
        updateButtons()
    }

    private fun updateButtons() {
        val visible = content.get() != null
        clearButton.isEnabled = visible
        restoreButton.isEnabled = !visible
    }

    // ---------------------------------------------------------------------
    // Renderer lifecycle
    // ---------------------------------------------------------------------

    private fun startWorkerIfNeeded() {
        if (worker?.isAlive == true) return
        running = true
        worker = Thread({ renderLoop() }, "static-card-renderer").also {
            it.isDaemon = true
            it.start()
        }
    }

    /*
     * 所有 Surface 操作都在本线程内串行发生。没有新内容时也会按 HEARTBEAT_MS
     * 重画并提交，因为基座按“最近一次收到新帧的时间”回收超过 3 秒的图层。
     */
    private fun renderLoop() {
        var surface: Surface? = null
        var nextOpenAttemptAt = 0L
        var lastStatus = ""

        fun report(text: String) {
            if (text == lastStatus) return
            lastStatus = text
            runOnUiThread {
                if (!isDestroyed) statusView.text = text
            }
        }

        try {
            while (running) {
                val snapshot = content.get()
                if (snapshot == null) {
                    if (surface != null) {
                        runCatching { hub.closeVideoLayer(LAYER_ID) }
                        surface = null
                    }
                    nextOpenAttemptAt = 0L
                    report("卡片已清空：图层已关闭，不再发送帧。点“恢复显示”重新申请。")
                    Thread.sleep(IDLE_MS)
                    continue
                }

                if (!connected) {
                    if (surface != null) {
                        runCatching { hub.closeVideoLayer(LAYER_ID) }
                        surface = null
                    }
                    nextOpenAttemptAt = 0L
                    report("等待基座服务连接…")
                    Thread.sleep(IDLE_MS)
                    continue
                }

                var current = surface
                if (current == null || !current.isValid) {
                    if (current != null) {
                        runCatching { hub.closeVideoLayer(LAYER_ID) }
                    }
                    surface = null
                    val now = SystemClock.elapsedRealtime()
                    if (now < nextOpenAttemptAt) {
                        Thread.sleep(IDLE_MS)
                        continue
                    }
                    val opened = hub.openVideoLayer(LAYER_SPEC)
                    if (opened == null) {
                        nextOpenAttemptAt = now + RETRY_MS
                        report("等待基座接受图层（请检查服务连接与接入白名单）…")
                        Thread.sleep(IDLE_MS)
                        continue
                    }
                    surface = opened
                    current = opened
                    nextOpenAttemptAt = 0L
                }

                val active = current
                try {
                    val frame = drawFrame(active, snapshot)
                    report(
                        "已连接基座 · ${frame.widthPx}×${frame.heightPx} · " +
                            "${frame.mode.label} · 每 $HEARTBEAT_MS ms 续帧一次，内容变化下一拍生效。",
                    )
                    Thread.sleep(HEARTBEAT_MS)
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (_: Exception) {
                    // Draw/post 失败通常意味着图层已超时回收或 Surface 已失效。
                    // 锁画布、绘制或提交失败：关闭旧层并退避重开。
                    runCatching { hub.closeVideoLayer(LAYER_ID) }
                    surface = null
                    nextOpenAttemptAt = SystemClock.elapsedRealtime() + RETRY_MS
                    report("刷新失败，正在重新申请图层…")
                    Thread.sleep(RETRY_MS)
                }
            }
        } catch (_: InterruptedException) {
            // onDestroy() 正常停止。
        } catch (error: Exception) {
            report("示例绘制线程已停止：${error.javaClass.simpleName}")
        } finally {
            runCatching { hub.closeVideoLayer(LAYER_ID) }
            runCatching { surface?.release() }
        }
    }

    // ---------------------------------------------------------------------
    // Canvas: draws only local placeholder content. Layout comes from the real
    // Surface size; the frame is re-submitted every 750 ms.
    // ---------------------------------------------------------------------

    private fun drawFrame(surface: Surface, snapshot: CardSnapshot): FrameInfo {
        val canvas = surface.lockCanvas(null) ?: throw IllegalStateException("Surface 已失效")
        try {
            return drawCard(canvas, snapshot)
        } finally {
            // 无论绘制成功还是抛异常都要把画布交还，避免 Surface 卡在已锁状态。
            surface.unlockCanvasAndPost(canvas)
        }
    }

    private fun drawCard(canvas: Canvas, snapshot: CardSnapshot): FrameInfo {
        val widthPx = canvas.width
        val heightPx = canvas.height
        val layout = StaticCardLayout.fromSurface(widthPx, heightPx)
        if (widthPx <= 0 || heightPx <= 0) {
            return FrameInfo(widthPx, heightPx, layout.mode)
        }
        val width = widthPx.toFloat()
        val height = heightPx.toFloat()
        // 渐变直接覆盖真实画布，不把任何名义尺寸当成已分配缓冲的大小。
        backgroundPaint.shader = LinearGradient(
            0f, 0f, width, height,
            Color.rgb(18, 40, 56), Color.rgb(10, 22, 34),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width, height, backgroundPaint)
        val accent = if (snapshot.playing) ACCENT_PLAYING else ACCENT_PAUSED
        when (layout.mode) {
            StaticCardMode.WIDE -> drawWide(canvas, snapshot, layout, accent)
            StaticCardMode.STANDARD -> drawStacked(canvas, snapshot, layout, accent)
            StaticCardMode.COMPACT -> drawCompact(canvas, snapshot, layout, accent)
        }
        return FrameInfo(widthPx, heightPx, layout.mode)
    }

    /* 宽屏：左音乐、右导航，两块独立面板各自垂直居中。 */
    private fun drawWide(
        canvas: Canvas,
        snapshot: CardSnapshot,
        layout: StaticCardLayout,
        accent: Int,
    ) {
        val unit = layout.unit
        val music = layout.music
        val navigation = layout.navigation
        drawPane(canvas, music, unit)
        drawPane(canvas, navigation, unit)

        // 音乐区：状态、歌名、歌手/专辑与一条短强调线。
        val musicX = music.left + 22f * unit
        val musicMax = music.width - 44f * unit
        val blockTop = music.top + (music.height - 132f * unit) / 2f
        val labelPaint = textPaint(15f * unit, accent, true)
        canvas.drawText(
            if (snapshot.playing) "音乐 · 正在播放" else "音乐 · 已暂停",
            musicX, blockTop + 16f * unit, labelPaint,
        )
        val titlePaint = textPaint(27f * unit, Color.rgb(244, 249, 252), true)
        canvas.drawText(
            ellipsize(snapshot.title, titlePaint, musicMax),
            musicX, blockTop + 68f * unit, titlePaint,
        )
        val artistPaint = textPaint(18f * unit, Color.rgb(153, 178, 195), false)
        canvas.drawText(
            ellipsize(snapshot.artist, artistPaint, musicMax),
            musicX, blockTop + 100f * unit, artistPaint,
        )
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        canvas.drawRoundRect(
            RectF(
                musicX, blockTop + 122f * unit,
                musicX + 48f * unit, blockTop + 125f * unit,
            ),
            1.5f * unit, 1.5f * unit, accentPaint,
        )

        // 导航区：左侧转向徽章，右侧动作提示、距离与道路名。
        val badgeWidth = 124f * unit
        val badgeHeight = 112f * unit
        val badgeLeft = navigation.left + 24f * unit
        val badgeTop = navigation.top + (navigation.height - badgeHeight) / 2f
        val badge = RectF(
            badgeLeft, badgeTop,
            badgeLeft + badgeWidth, badgeTop + badgeHeight,
        )
        canvas.drawRoundRect(badge, 22f * unit, 22f * unit, badgePaint)
        val instructionPaint = textPaint(32f * unit, Color.rgb(240, 249, 252), true)
        val instruction = ellipsize(
            snapshot.instruction, instructionPaint, badgeWidth - 16f * unit,
        )
        drawCentered(canvas, instruction, badge.centerX(), badge.centerY(), instructionPaint)

        val textX = badge.right + 24f * unit
        val textMax = navigation.right - 22f * unit - textX
        val navLabelPaint = textPaint(15f * unit, Color.rgb(255, 209, 102), true)
        canvas.drawText("导航 · 下一个动作", textX, badgeTop + 16f * unit, navLabelPaint)
        val distancePaint = textPaint(40f * unit, Color.rgb(255, 209, 102), true)
        val distance = ellipsize(snapshot.distance, distancePaint, textMax)
        canvas.drawText(distance, textX, badgeTop + 68f * unit, distancePaint)
        val roadPaint = textPaint(24f * unit, Color.rgb(213, 229, 240), false)
        canvas.drawText(
            ellipsize(snapshot.road, roadPaint, textMax),
            textX, badgeTop + 102f * unit, roadPaint,
        )
    }

    /* 标准：上方音乐、下方导航，导航沿用徽章在左、文字在右的阅读顺序。 */
    private fun drawStacked(
        canvas: Canvas,
        snapshot: CardSnapshot,
        layout: StaticCardLayout,
        accent: Int,
    ) {
        val unit = layout.unit
        val music = layout.music
        val navigation = layout.navigation
        drawPane(canvas, music, unit)
        drawPane(canvas, navigation, unit)

        val musicX = music.left + 24f * unit
        val musicMax = music.width - 48f * unit
        val labelPaint = textPaint(15f * unit, accent, true)
        canvas.drawText(
            if (snapshot.playing) "音乐 · 正在播放" else "音乐 · 已暂停",
            musicX, music.top + 31f * unit, labelPaint,
        )
        val titlePaint = textPaint(31f * unit, Color.rgb(244, 249, 252), true)
        canvas.drawText(
            ellipsize(snapshot.title, titlePaint, musicMax),
            musicX, music.top + 76f * unit, titlePaint,
        )
        val artistPaint = textPaint(19f * unit, Color.rgb(153, 178, 195), false)
        canvas.drawText(
            ellipsize(snapshot.artist, artistPaint, musicMax),
            musicX, music.top + 108f * unit, artistPaint,
        )
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        canvas.drawRoundRect(
            RectF(
                musicX, music.top + 122f * unit,
                musicX + 46f * unit, music.top + 125f * unit,
            ),
            1.5f * unit, 1.5f * unit, accentPaint,
        )

        val badgeWidth = 120f * unit
        val badgeHeight = 104f * unit
        val badgeLeft = navigation.left + 24f * unit
        val badgeTop = navigation.top + (navigation.height - badgeHeight) / 2f
        val badge = RectF(
            badgeLeft, badgeTop,
            badgeLeft + badgeWidth, badgeTop + badgeHeight,
        )
        canvas.drawRoundRect(badge, 20f * unit, 20f * unit, badgePaint)
        val instructionPaint = textPaint(32f * unit, Color.rgb(240, 249, 252), true)
        val instruction = ellipsize(
            snapshot.instruction, instructionPaint, badgeWidth - 16f * unit,
        )
        drawCentered(canvas, instruction, badge.centerX(), badge.centerY(), instructionPaint)

        val textX = badge.right + 24f * unit
        val textMax = navigation.right - 22f * unit - textX
        val navLabelPaint = textPaint(15f * unit, Color.rgb(255, 209, 102), true)
        canvas.drawText("导航 · 下一个动作", textX, badgeTop + 18f * unit, navLabelPaint)
        val distancePaint = textPaint(38f * unit, Color.rgb(255, 209, 102), true)
        val distance = ellipsize(snapshot.distance, distancePaint, textMax)
        canvas.drawText(distance, textX, badgeTop + 64f * unit, distancePaint)
        val roadPaint = textPaint(24f * unit, Color.rgb(213, 229, 240), false)
        canvas.drawText(
            ellipsize(snapshot.road, roadPaint, textMax),
            textX, badgeTop + 98f * unit, roadPaint,
        )
    }

    /* 迷你：保留完整的信息层级，但把转向、距离、路名压进同一行。 */
    private fun drawCompact(
        canvas: Canvas,
        snapshot: CardSnapshot,
        layout: StaticCardLayout,
        accent: Int,
    ) {
        val unit = layout.unit
        val music = layout.music
        val navigation = layout.navigation

        val barLeft = music.left + 6f * unit
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        canvas.drawRoundRect(
            RectF(
                barLeft, music.top + 8f * unit,
                barLeft + 4f * unit, music.top + 76f * unit,
            ),
            2f * unit, 2f * unit, accentPaint,
        )
        val textX = music.left + 22f * unit
        val musicMax = music.right - 14f * unit - textX
        val labelPaint = textPaint(15f * unit, accent, true)
        canvas.drawText(
            if (snapshot.playing) "音乐 · 正在播放" else "音乐 · 已暂停",
            textX, music.top + 25f * unit, labelPaint,
        )
        val titlePaint = textPaint(25f * unit, Color.rgb(244, 249, 252), true)
        canvas.drawText(
            ellipsize(snapshot.title, titlePaint, musicMax),
            textX, music.top + 59f * unit, titlePaint,
        )
        val artistPaint = textPaint(16f * unit, Color.rgb(153, 178, 195), false)
        canvas.drawText(
            ellipsize(snapshot.artist, artistPaint, musicMax),
            textX, music.top + 84f * unit, artistPaint,
        )

        val dividerY = music.bottom + 4f * unit
        canvas.drawRect(
            textX, dividerY,
            music.right - 14f * unit, dividerY + unit.coerceAtLeast(1f),
            dividerPaint,
        )

        val rowCenterY = (navigation.top + navigation.bottom) / 2f
        val badgeWidth = 90f * unit
        val badgeHeight = 44f * unit
        val badgeLeft = navigation.left + 6f * unit
        val badgeTop = rowCenterY - badgeHeight / 2f
        val badge = RectF(
            badgeLeft, badgeTop,
            badgeLeft + badgeWidth, badgeTop + badgeHeight,
        )
        canvas.drawRoundRect(badge, 12f * unit, 12f * unit, badgePaint)
        val instructionPaint = textPaint(21f * unit, Color.rgb(240, 249, 252), true)
        val instruction = ellipsize(
            snapshot.instruction, instructionPaint, badgeWidth - 12f * unit,
        )
        drawCentered(canvas, instruction, badge.centerX(), badge.centerY(), instructionPaint)

        val rightEdge = navigation.right - 14f * unit
        val distanceX = badge.right + 12f * unit
        val available = (rightEdge - distanceX).coerceAtLeast(0f)
        val distancePaint = textPaint(27f * unit, Color.rgb(255, 209, 102), true)
        // 给距离设一个上限，长文本不会把路名挤到只剩一个省略号。
        val distance = ellipsize(snapshot.distance, distancePaint, available * 0.46f)
        canvas.drawText(distance, distanceX, rowCenterY + 9f * unit, distancePaint)

        val roadX = distanceX + distancePaint.measureText(distance) + 12f * unit
        val roadMax = rightEdge - roadX
        if (roadMax > 0f) {
            val roadPaint = textPaint(19f * unit, Color.rgb(213, 229, 240), false)
            canvas.drawText(
                ellipsize(snapshot.road, roadPaint, roadMax),
                roadX, rowCenterY + 7f * unit, roadPaint,
            )
        }
    }

    private fun drawPane(canvas: Canvas, area: StaticCardArea, unit: Float) {
        val radius = 18f * unit
        paneOutlinePaint.strokeWidth = unit.coerceAtLeast(1f)
        val rect = RectF(area.left, area.top, area.right, area.bottom)
        canvas.drawRoundRect(rect, radius, radius, panePaint)
        canvas.drawRoundRect(rect, radius, radius, paneOutlinePaint)
    }

    private fun drawCentered(
        canvas: Canvas,
        text: String,
        centerX: Float,
        centerY: Float,
        paint: Paint,
    ) {
        val baseline = centerY - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
        canvas.drawText(text, centerX - paint.measureText(text) / 2f, baseline, paint)
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val suffix = "…"
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + paint.measureText(suffix) > maxWidth) {
            end--
        }
        return if (end == 0) "" else text.substring(0, end) + suffix
    }

    private fun textPaint(size: Float, color: Int, bold: Boolean): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = size
            this.color = color
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }

    // ---------------------------------------------------------------------
    // Minimal, dependency-free demo UI (no Compose / AppCompat required).
    // ---------------------------------------------------------------------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setPadding(dp(36), dp(26), dp(36), dp(22))
            setBackgroundColor(Color.rgb(7, 15, 23))
        }

        root.addView(TextView(this).apply {
            text = "静态音乐 / 导航卡 · 外部图层示例"
            textSize = 25f
            setTextColor(Color.rgb(242, 248, 252))
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "卡片由本应用自行提供内容并绘制为像素；基座只负责合成，不读取你的音乐或导航数据。"
            textSize = 15f
            setTextColor(Color.rgb(160, 184, 201))
            setPadding(0, dp(8), 0, 0)
        })

        statusView = TextView(this).apply {
            text = "正在初始化…"
            textSize = 16f
            setTextColor(Color.rgb(110, 215, 255))
            setPadding(0, dp(22), 0, dp(18))
        }
        root.addView(statusView)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nextButton = demoButton("下一条示例").also {
            it.setOnClickListener { showNextSnapshot() }
            row.addView(it, buttonParams())
        }
        clearButton = demoButton("清空卡片").also {
            it.setOnClickListener {
                content.set(null)
                updateButtons()
            }
            row.addView(it, buttonParams())
        }
        restoreButton = demoButton("恢复显示").also {
            it.setOnClickListener { showSnapshot(demoIndex) }
            row.addView(it, buttonParams())
        }
        root.addView(row)

        root.addView(TextView(this).apply {
            text = "示例每 $HEARTBEAT_MS ms 重绘并提交一次（内容不变也续帧）。基座超过 3 秒没有收到新帧会释放图层。"
            textSize = 14f
            setTextColor(Color.rgb(135, 158, 176))
            setPadding(0, dp(18), 0, 0)
        })

        setContentView(root)
    }

    private fun demoButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.rgb(240, 248, 252))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(Color.rgb(26, 58, 78))
            setStroke(dp(1), Color.rgb(47, 106, 132))
        }
        setPadding(dp(18), dp(8), dp(18), dp(8))
        minWidth = 0
        minimumWidth = 0
    }

    private fun buttonParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(48),
        ).apply { marginEnd = dp(12) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val LAYER_ID = "org.wulingcluster.demo.staticcard.music_nav"
        const val HEARTBEAT_MS = 750L
        const val RETRY_MS = 1000L
        const val IDLE_MS = 100L
        const val WORKER_JOIN_TIMEOUT_MS = 1500L

        // "center" 命中主题槽位时，基座会用该槽的位置、尺寸和圆角。
        // 下面的矩形只是没有可用槽位时的后备值，不是固定的设计稿尺寸。
        val LAYER_SPEC = LayerSpec(
            layerId = LAYER_ID,
            title = "静态音乐导航卡",
            x = 320,
            y = 48,
            width = 640,
            height = 384,
            zIndex = 20,
            alpha = 0.97f,
            cornerRadius = 0f,
            slotName = "center",
        )

        val ACCENT_PLAYING = Color.rgb(55, 214, 192)
        val ACCENT_PAUSED = Color.rgb(242, 184, 75)

        val SNAPSHOTS = listOf(
            CardSnapshot(
                playing = true,
                title = "歌曲名称（示例）",
                artist = "示例歌手 · 示例专辑",
                distance = "300 米",
                instruction = "右转",
                road = "进入 示例路名",
            ),
            CardSnapshot(
                playing = false,
                title = "另一首歌曲（示例）",
                artist = "示例歌手 · 示例专辑",
                distance = "500 米",
                instruction = "左转",
                road = "进入 示例路名",
            ),
            CardSnapshot(
                playing = true,
                title = "第三首歌曲（示例）",
                artist = "示例歌手 · 示例专辑",
                distance = "1.2 公里",
                instruction = "直行",
                road = "沿 示例大道 继续",
            ),
        )

        val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val dividerPaint = Paint().apply { color = Color.rgb(35, 64, 83) }
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 91, 108)
        }
        val panePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 39, 56)
        }
        val paneOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.rgb(35, 72, 94)
        }
    }
}
