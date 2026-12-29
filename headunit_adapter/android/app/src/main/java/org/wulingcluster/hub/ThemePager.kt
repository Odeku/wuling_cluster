package org.wulingcluster.hub

import org.wulingcluster.protocol.ClusterLinkSnapshot
import org.wulingcluster.protocol.ClusterOutputMode
import org.wulingcluster.sdk.L31MusicDataSource
import org.wulingcluster.sdk.L31SubPanelMode
import org.wulingcluster.sdk.L31VisualPrefs
import org.wulingcluster.sdk.NavPanelSettings
import org.wulingcluster.sdk.StandardVehicleState
import org.wulingcluster.theme.L31AuroraWingLogic as Wing
import org.wulingcluster.theme.ThemePackage
import org.wulingcluster.theme.ThemePages

/** 所有全屏主题共用的翻页会话。Hub 在 vehicleLock 内调用，方向盘不写入持久偏好。 */
internal class ThemePager(initial: L31VisualPrefs) {
    private data class Turn(val page: Int, val direction: Int)

    var saved = initial
        private set
    var effective = initial
        private set

    private var pending: Turn? = null
    private var sessionReady = false
    private var pages: ThemePages? = null
    private var lastState: StandardVehicleState? = null
    private var panelAlerts = 0L

    fun bind(theme: ThemePackage, supportedPages: List<Int>): ThemePages {
        val next = ThemePages(theme, supportedPages)
        pages = next
        reset()
        return next
    }

    fun updatePreferences(prefs: L31VisualPrefs, selectPanel: Boolean) {
        saved = prefs
        val settingsChanged = prefs.navPanels != effective.navPanels
        val navChanged = settingsChanged && pages?.usesNavPanels == true
        if ((selectPanel || navChanged) && pages?.pageKeysControlPanel == true) pending = null
        val useSaved = selectPanel || (navChanged && effective.subPanelMode in prefs.navPanels.disabled)
        effective = prefs.copy(
            subPanelMode = if (useSaved) prefs.subPanelMode else effective.subPanelMode,
            manualPanelAlerts = if (selectPanel) panelAlerts else effective.manualPanelAlerts,
        )
    }

    fun reset() {
        pending = null
        lastState = null
        panelAlerts = 0L
        pages?.reset()
        effective = saved
    }

    fun onLink(link: ClusterLinkSnapshot, modelChanged: Boolean) {
        sessionReady = link.vehicleFresh && link.sessionReady && link.allowDisp &&
            link.animDone && link.port10010Connected && link.port10011Connected
        if (!sessionReady || modelChanged) reset()
    }

    // 协议层已过滤跳页和重连首帧。按键先到，等同一报文的车况再决定是否翻页。
    fun onPageKey(prevPage: Int, newPage: Int, direction: Int) {
        if (!sessionReady || prevPage == newPage || (direction != 1 && direction != -1)) {
            pending = null
            return
        }
        // 适配器将在 onFrame 前发布新样本，先锚定旧页以免首按短暂透出原车新页。
        pages?.observe(prevPage)
        pending = Turn(newPage, direction)
    }

    fun onFrame(
        state: StandardVehicleState,
        output: ClusterOutputMode,
        music: L31MusicDataSource,
    ) {
        val active = pages ?: return
        if (!sessionReady || output != ClusterOutputMode.FULL_THEME ||
            !state.allowDisp || state.dispMode != DISPLAY_FULL
        ) {
            reset()
            return
        }

        // 与协议层重建按键历史的条件一致，同一连接也可能变更动力或软件版本。
        val old = lastState
        if (old != null && (old.modelId != state.modelId || old.powertrainCode != state.powertrainCode ||
                old.swVersion != state.swVersion)) reset()
        lastState = state
        val turn = pending?.takeIf { it.page == state.curPage }
        pending = null

        if (!active.pageKeysControlPanel) {
            // 自定义分页优先。告警只接管副舱内容，不阻断用户翻到自己的胎压页。
            active.observe(state.curPage, turn?.direction)
            return
        }
        // 告警仅在首次出现、增加或升级时接管。解除只删除对应记录，不改变手动选页。
        val alerts = Wing.panelAlerts(state)
        val newAlert = (alerts and panelAlerts.inv()) != 0L
        panelAlerts = alerts
        val manual = if (newAlert) 0L else effective.manualPanelAlerts and alerts
        if (manual != effective.manualPanelAlerts) effective = effective.copy(manualPanelAlerts = manual)
        if (turn == null || newAlert) return

        val hasMedia = Wing.hasValidMedia(music.snapshotMusic())
        val preferred = effective.subPanelMode
        val next = if (alerts != 0L && manual == 0L) {
            // 首按就从屏幕上实际显示的告警页翻走，不从被遮住的原页面起算。
            val panels = if (active.usesNavPanels) effective.navPanels else WING_PANELS
            panels.nextFromAlert(hasMedia, turn.direction)
        } else if (active.usesNavPanels) {
            effective.navPanels.next(preferred, hasMedia, turn.direction)
        } else {
            // 流光翼境无歌时 AUTO/MUSIC 实际显示行程，且不使用导航副舱的排序和隐藏设置。
            val current = if (!hasMedia && preferred != L31SubPanelMode.TPMS) L31SubPanelMode.TRIP else preferred
            WING_PANELS.next(current, hasMedia, turn.direction)
        }
        if (next == null) return
        effective = effective.copy(subPanelMode = next, manualPanelAlerts = alerts)
    }

    private companion object {
        const val DISPLAY_FULL = 2
        val WING_PANELS = NavPanelSettings()
    }
}
