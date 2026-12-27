package org.wulingcluster.hub

import org.wulingcluster.protocol.ClusterLinkSnapshot
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.sdk.L31Constants
import org.wulingcluster.sdk.L31MusicDataSource
import org.wulingcluster.sdk.L31VisualPrefs
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.L31AuroraWingLogic as Wing

/** 由 Hub 的 vehicleLock 串行访问。方向盘只改变本次全屏导航的显示，不写入共享偏好。 */
internal class NavSubPanelPager(initial: L31VisualPrefs) {
    private data class Turn(val page: Int, val direction: Int)

    var saved = initial
        private set
    var effective = initial
        private set

    private var pending: Turn? = null
    private var sessionReady = false

    fun updatePreferences(prefs: L31VisualPrefs, selectPanel: Boolean) {
        saved = prefs
        val settingsChanged = prefs.navPanels != effective.navPanels
        if (selectPanel || settingsChanged) pending = null
        effective = if (selectPanel || (settingsChanged && effective.subPanelMode in prefs.navPanels.disabled)) {
            prefs
        } else {
            prefs.copy(subPanelMode = effective.subPanelMode)
        }
    }

    fun reset() {
        pending = null
        effective = saved
    }

    fun onLink(link: ClusterLinkSnapshot, modelChanged: Boolean) {
        sessionReady = link.vehicleFresh && link.sessionReady && link.allowDisp &&
            link.animDone && link.port10010Connected && link.port10011Connected
        if (!sessionReady || modelChanged) reset()
    }

    // 协议层已过滤跳页和重连首帧。按键先到，等同一报文的车况再决定是否翻页。
    fun onPageKey(page: Int, direction: Int) {
        if (sessionReady) pending = Turn(page, direction)
    }

    fun onFrame(
        state: StandardVehicleState,
        themeId: String?,
        output: ClusterOutputMode,
        music: L31MusicDataSource,
    ) {
        if (!sessionReady || themeId != L31Constants.AMAP_NAV_VECTOR_THEME_ID ||
            output != ClusterOutputMode.FULL_THEME || !state.allowDisp || state.dispMode != DISPLAY_FULL
        ) {
            reset()
            return
        }

        val turn = pending ?: return
        pending = null
        if (turn.page != state.curPage || Wing.hasAlert(state)) return
        val next = effective.navPanels.next(
            effective.subPanelMode, Wing.hasValidMedia(music.snapshotMusic()), turn.direction,
        ) ?: return
        effective = effective.copy(subPanelMode = next)
    }

    private companion object {
        const val DISPLAY_FULL = 2
    }
}
