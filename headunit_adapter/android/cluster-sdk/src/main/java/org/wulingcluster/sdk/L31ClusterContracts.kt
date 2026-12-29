package org.wulingcluster.sdk

import android.graphics.Bitmap

/** L3.1 主题、导航区域与音乐桥共享常量。 */
object L31Constants {
    const val THEME_ID = "preset_f510s_l31_aurora_wing"
    const val AMAP_NAV_VECTOR_THEME_ID = "preset_f510s_amap_nav_vector"

    const val MAP_VIEWPORT_X = 392
    const val MAP_VIEWPORT_Y = 112
    const val MAP_VIEWPORT_W = 496
    const val MAP_VIEWPORT_H = 288

    const val NAV_STAGE_LEFT = 380
    const val NAV_STAGE_TOP = 104
    const val NAV_STAGE_WIDTH = 520
    const val NAV_STAGE_HEIGHT = 314

    const val MUSIC_BRIDGE_ACTION = "com.zzh.launcher50s.action.BIND_NOW_PLAYING_BRIDGE"
    const val MUSIC_BRIDGE_PROTOCOL_VERSION = 1
}

/** 主题的顶栏、导航和视觉偏好。视频接入与主题无关。 */
data class ClusterThemeCapabilities(
    val usesL31SafetyTopBar: Boolean,
    val usesNavProtocol: Boolean,
    val supportsL31VisualPrefs: Boolean,
)

/** 按主题 ID 解析唯一权威运行时能力矩阵。 */
fun resolveThemeCapabilities(themeId: String?): ClusterThemeCapabilities = when (themeId) {
    L31Constants.THEME_ID -> ClusterThemeCapabilities(
        usesL31SafetyTopBar = true,
        usesNavProtocol = false,
        supportsL31VisualPrefs = true,
    )
    L31Constants.AMAP_NAV_VECTOR_THEME_ID -> ClusterThemeCapabilities(
        usesL31SafetyTopBar = true,
        usesNavProtocol = true,
        supportsL31VisualPrefs = true,
    )
    else -> ClusterThemeCapabilities(
        usesL31SafetyTopBar = false,
        usesNavProtocol = false,
        supportsL31VisualPrefs = false,
    )
}

enum class L31ColorTone { GOLD, BLUE }

enum class L31PaletteId { NIGHT_GOLD, NIGHT_BLUE, DAY_GOLD, DAY_BLUE }

/** AUTO 仅代表偏好，其余各项按注册顺序进入官方导航的翻页列表。 */
enum class L31SubPanelMode(val label: String, val alwaysAvailable: Boolean = true) {
    AUTO("自动", false),
    MUSIC("音乐", false),
    TRIP("行程"),
    TPMS("胎压");

    fun isAvailable(hasMedia: Boolean): Boolean = alwaysAvailable || (this == MUSIC && hasMedia)
}

private val registeredPanels = L31SubPanelMode.entries.filterNot { it == L31SubPanelMode.AUTO }

/** 布局页和副舱共用循环规则。方向由仪表协议识别，与主题页码和页数无关。 */
fun <T> List<T>.nextPage(current: T, direction: Int): T? {
    if (size < 2 || (direction != 1 && direction != -1)) return null
    val index = indexOf(current)
    return if (index < 0) null else this[(index + direction + size) % size]
}

data class NavPanelSettings(
    val order: List<L31SubPanelMode> = registeredPanels,
    val disabled: Set<L31SubPanelMode> = emptySet(),
) {
    /** 兼容旧偏好、损坏的排序以及升级后新注册的页面。至少保留一页不依赖外部数据。 */
    fun normalized(): NavPanelSettings {
        val pages = (order.filter { it in registeredPanels } + registeredPanels).distinct()
        val hidden = disabled.intersect(registeredPanels.toSet()).toMutableSet()
        if (pages.none { it.alwaysAvailable && it !in hidden }) hidden.remove(L31SubPanelMode.TPMS)
        return NavPanelSettings(pages, hidden)
    }

    /** 渲染与方向盘翻页共用同一套选页规则，无歌曲时沿用原有的胎压默认页。 */
    fun resolve(preferred: L31SubPanelMode, hasMedia: Boolean): L31SubPanelMode = when {
        preferred !in disabled && preferred.isAvailable(hasMedia) -> preferred
        hasMedia && L31SubPanelMode.MUSIC !in disabled -> L31SubPanelMode.MUSIC
        L31SubPanelMode.TPMS !in disabled -> L31SubPanelMode.TPMS
        else -> order.firstOrNull { it.alwaysAvailable && it !in disabled } ?: L31SubPanelMode.TPMS
    }

    fun next(preferred: L31SubPanelMode, hasMedia: Boolean, direction: Int): L31SubPanelMode? {
        val available = order.filter { it !in disabled && it.isAvailable(hasMedia) }
        return available.nextPage(resolve(preferred, hasMedia), direction)
    }

    /** 告警占用胎压位置，即使用户隐藏了胎压页，也从这个位置往上下找可用页。 */
    fun nextFromAlert(hasMedia: Boolean, direction: Int): L31SubPanelMode? {
        val origin = order.indexOf(L31SubPanelMode.TPMS)
        if (origin < 0 || (direction != 1 && direction != -1)) return null
        for (step in 1 until order.size) {
            val panel = order[(origin + direction * step + order.size) % order.size]
            if (panel !in disabled && panel.isAvailable(hasMedia)) return panel
        }
        return null
    }
}

data class L31VisualPrefs(
    val colorTone: L31ColorTone = L31ColorTone.GOLD,
    val followVehicleDayNight: Boolean = true,
    val manualDayMode: Boolean = false,
    val subPanelMode: L31SubPanelMode = L31SubPanelMode.AUTO,
    val inspectAll45Lamps: Boolean = false,
    val navPanels: NavPanelSettings = NavPanelSettings(),
    /** 本次投屏中已手动翻离详情的告警。只影响副舱，不持久化，不屏蔽告警本身。 */
    val manualPanelAlerts: Long = 0L,
)

data class L31LyricLine(
    val timeMs: Long,
    val text: String,
)

data class L31MusicSnapshot(
    val sourceEpoch: Long = 0L,
    val trackRevision: Long = 0L,
    val seq: Long = 0L,
    val sourcePkg: String = "",
    val title: String = "",
    val artist: String = "",
    val playbackState: Int = PLAYBACK_NONE,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val positionCapturedElapsedMs: Long = 0L,
    val coverRevision: Long = 0L,
    val lyricsRevision: Long = 0L,
    val hasTrack: Boolean = false,
    val bridgeAvailable: Boolean = false,
    val unavailableReason: String = "",
) {
    /** 仅播放中按采集时刻与受限倍速外推当前进度；有总时长时钳位到 0..durationMs。 */
    fun estimatePositionMs(nowElapsedMs: Long): Long {
        val basePos = positionMs.coerceAtLeast(0L)
        val estimated = if (playbackState == PLAYBACK_PLAYING) {
            val elapsedDeltaMs = (nowElapsedMs - positionCapturedElapsedMs).coerceAtLeast(0L)
            val safeSpeed = if (playbackSpeed.isFinite()) {
                playbackSpeed.coerceIn(0.25f, 3f)
            } else {
                1f
            }
            basePos + (elapsedDeltaMs.toDouble() * safeSpeed.toDouble()).toLong()
        } else {
            basePos
        }
        return if (durationMs > 0L) {
            estimated.coerceIn(0L, durationMs)
        } else {
            estimated.coerceAtLeast(0L)
        }
    }

    companion object {
        const val PLAYBACK_NONE = 0
        const val PLAYBACK_STOPPED = 1
        const val PLAYBACK_PAUSED = 2
        const val PLAYBACK_PLAYING = 3
    }
}

data class L31MusicRenderState(
    val snapshot: L31MusicSnapshot = L31MusicSnapshot(),
    val lyrics: List<L31LyricLine> = emptyList(),
    val coverBitmap: Bitmap? = null,
    val coverRevision: Long = 0L,
    val stateVersion: Long = 0L,
)

interface L31MusicDataSource {
    fun snapshotMusic(): L31MusicRenderState
    fun musicStateVersion(): Long
}

/** 桌面音乐桥接 Bundle 字段键。 */
object MusicBridgeKeys {
    const val KEY_PROTOCOL_VERSION = "protocol_version"
    const val KEY_SOURCE_EPOCH = "source_epoch"
    const val KEY_TRACK_REVISION = "track_revision"
    const val KEY_SEQ = "seq"
    const val KEY_SOURCE_PKG = "source_pkg"
    const val KEY_TITLE = "title"
    const val KEY_ARTIST = "artist"
    const val KEY_PLAYBACK_STATE = "playback_state"
    const val KEY_POSITION_MS = "position_ms"
    const val KEY_DURATION_MS = "duration_ms"
    const val KEY_PLAYBACK_SPEED = "playback_speed"
    const val KEY_POSITION_CAPTURED_ELAPSED_MS = "position_captured_elapsed_ms"
    const val KEY_COVER_REVISION = "cover_revision"
    const val KEY_LYRICS_REVISION = "lyrics_revision"
    const val KEY_HAS_TRACK = "has_track"
}
