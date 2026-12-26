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

enum class L31SubPanelMode { AUTO, MUSIC, TRIP, TPMS }

data class L31VisualPrefs(
    val colorTone: L31ColorTone = L31ColorTone.GOLD,
    val followVehicleDayNight: Boolean = true,
    val manualDayMode: Boolean = false,
    val subPanelMode: L31SubPanelMode = L31SubPanelMode.AUTO,
    val inspectAll45Lamps: Boolean = false,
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
