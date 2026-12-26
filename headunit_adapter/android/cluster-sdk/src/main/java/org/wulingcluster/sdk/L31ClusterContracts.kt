package org.wulingcluster.sdk

import android.graphics.Bitmap

/** L3.1 仪表主题、私有地图帧槽与桌面音乐桥接共享常量。 */
object L31Constants {
    const val THEME_ID = "preset_f510s_l31_aurora_wing"
    const val FULLSCREEN_NAV_THEME_ID: String = "f510s_fullscreen_amap"
    const val AMAP_NAV_VECTOR_THEME_ID = "preset_f510s_amap_nav_vector"

    const val MAP_VIEWPORT_X = 392
    const val MAP_VIEWPORT_Y = 112
    const val MAP_VIEWPORT_W = 496
    const val MAP_VIEWPORT_H = 288

    const val NAV_STAGE_LEFT = 380
    const val NAV_STAGE_TOP = 104
    const val NAV_STAGE_WIDTH = 520
    const val NAV_STAGE_HEIGHT = 314

    const val FULLSCREEN_MAP_W: Int = 1280
    const val FULLSCREEN_MAP_H: Int = 480
    const val DEFAULT_FULLSCREEN_TOP_SCRIM_PERCENT = 68
    const val DEFAULT_FULLSCREEN_SIDE_SCRIM_PERCENT = 64

    const val MAP_SRC_W = 1920
    const val MAP_SRC_H = 720
    /** 高德 9.5 飞屏中心裁切窗口（1.5x 档）：1920×720 车标在 (960, 490)，[588, 180, 744, 432] -> 496x288（精确 3:2 面积平均抗锯齿，车标 (960, 490) 落于 (248, 206.7)）。 */
    const val MAP_CROP_X = 588
    const val MAP_CROP_Y = 180
    const val MAP_CROP_W = 744
    const val MAP_CROP_H = 432

    const val MAP_RGBA_BYTES = MAP_VIEWPORT_W * MAP_VIEWPORT_H * 4 // 571392
    const val FULLSCREEN_MAP_RGBA_BYTES: Int = FULLSCREEN_MAP_W * FULLSCREEN_MAP_H * 4 // 2457600

    const val FLY_FRAME_HEADER_BYTES = 24
    const val FLY_FRAME_MAGIC_V2 = 0x4D444332

    const val MUSIC_BRIDGE_ACTION = "com.zzh.launcher50s.action.BIND_NOW_PLAYING_BRIDGE"
    const val MUSIC_BRIDGE_PROTOCOL_VERSION = 1
}

/** 主题运行时能力矩阵，统一约束顶栏、飞屏、外部视频隔离、导航协议与 L3.1 视觉偏好开关。 */
data class ClusterThemeCapabilities(
    val usesL31SafetyTopBar: Boolean,
    val requiresFlyScreen: Boolean,
    val isolatesExternalVideoInFullTheme: Boolean,
    val usesNavProtocol: Boolean,
    val supportsL31VisualPrefs: Boolean,
)

/** 按主题 ID 解析唯一权威运行时能力矩阵。 */
fun resolveThemeCapabilities(themeId: String?): ClusterThemeCapabilities = when (themeId) {
    L31Constants.THEME_ID,
    L31Constants.FULLSCREEN_NAV_THEME_ID,
    -> ClusterThemeCapabilities(
        usesL31SafetyTopBar = true,
        requiresFlyScreen = true,
        isolatesExternalVideoInFullTheme = true,
        usesNavProtocol = false,
        supportsL31VisualPrefs = true,
    )
    L31Constants.AMAP_NAV_VECTOR_THEME_ID -> ClusterThemeCapabilities(
        usesL31SafetyTopBar = true,
        requiresFlyScreen = false,
        isolatesExternalVideoInFullTheme = true,
        usesNavProtocol = true,
        supportsL31VisualPrefs = true,
    )
    else -> ClusterThemeCapabilities(
        usesL31SafetyTopBar = false,
        requiresFlyScreen = false,
        isolatesExternalVideoInFullTheme = false,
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
    // 全屏导航背景暗幕不透明度（0..100），两侧与底部里程共用一档。
    val fullscreenTopScrimAlphaPercent: Int = L31Constants.DEFAULT_FULLSCREEN_TOP_SCRIM_PERCENT,
    val fullscreenSideScrimAlphaPercent: Int = L31Constants.DEFAULT_FULLSCREEN_SIDE_SCRIM_PERCENT,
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

data class InternalMapFrame(
    val generation: Int,
    val frameSeq: Int,
    val capturedElapsedNs: Long,
    val width: Int,
    val height: Int,
    val bitmap: Bitmap,
)

/** 高德飞屏帧档位白名单（两档源裁切窗口→目标缓冲均为精确 3:2 / 1.5x）。 */
enum class FlyFrameProfile(
    val wireToken: String,
    val cropX: Int,
    val cropY: Int,
    val cropW: Int,
    val cropH: Int,
    val dstW: Int,
    val dstH: Int,
) {
    EMBED_496X288(
        "EMBED",
        L31Constants.MAP_CROP_X,
        L31Constants.MAP_CROP_Y,
        L31Constants.MAP_CROP_W,
        L31Constants.MAP_CROP_H,
        L31Constants.MAP_VIEWPORT_W,
        L31Constants.MAP_VIEWPORT_H,
    ),
    FULL_1280X480(
        "FULL",
        0,
        0,
        L31Constants.MAP_SRC_W,
        L31Constants.MAP_SRC_H,
        L31Constants.FULLSCREEN_MAP_W,
        L31Constants.FULLSCREEN_MAP_H,
    );

    val payloadBytes: Int
        get() = dstW * dstH * 4

    companion object {
        fun fromPayloadBytes(bytes: Int): FlyFrameProfile? =
            values().firstOrNull { it.payloadBytes == bytes }

        fun fromWireToken(token: String?): FlyFrameProfile? =
            if (token.isNullOrEmpty()) null
            else values().firstOrNull { it.wireToken.equals(token, ignoreCase = true) }
    }
}

interface InternalMapFrameSource {
    val observedProfile: FlyFrameProfile?
        get() = null

    fun snapshotLatestFrame(nowElapsedMs: Long): InternalMapFrame?

    /** 读者占用安全借用入口；默认兼容旧实现，带槽位复用的数据源应覆写以保护帧缓冲生命周期。 */
    fun <T> withLatestFrame(nowMs: Long, block: (InternalMapFrame?) -> T): T = block(snapshotLatestFrame(nowMs))

    fun isStreamLive(nowElapsedMs: Long): Boolean
    fun currentGeneration(): Int
    fun currentFrameSeq(): Int
}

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
