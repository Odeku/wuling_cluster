package org.wulingcluster.theme

import org.wulingcluster.sdk.ClusterNavSnapshot
import org.wulingcluster.sdk.NavChannelSource
import org.wulingcluster.sdk.NavManeuverVectorData
import org.wulingcluster.sdk.NavMode
import org.wulingcluster.sdk.NavTurnStatus

/** 渲染和脱敏诊断使用同一裁决逻辑，各自持有缓存，避免跨线程共享可变状态。 */
internal class NavDirectionResolver {
    private var lastVector: NavManeuverVectorData? = null
    private var normalized: NormalizedManeuverSet? = null
    private var lastIcon = -1
    private var lastLegacy = -1
    private var lastRound = -1
    private var decision: NavVisualGuidance? = null
    var revision = 0L
        private set

    fun clear() {
        lastVector = null
        normalized = null
        decision = null
    }

    /** 距离、位置、倒计时变化时复用已归一化的路口和裁决。 */
    fun resolve(snap: ClusterNavSnapshot, now: Long): NavVisualGuidance {
        val guide = snap.guide?.takeIf { it.expiresAtElapsedMs <= 0L || now < it.expiresAtElapsedMs }
        val vector = snap.maneuverVector?.takeIf {
            guide != null && guide.acceptsManeuverIcon(it.iconId) &&
                (it.routeEpoch == 0L || snap.routeEpoch == 0L || it.routeEpoch == snap.routeEpoch) &&
                (it.expiresAtElapsedMs <= 0L || now < it.expiresAtElapsedMs)
        }
        val changed = !F510sNavVisualGeometry.isSameManeuverCache(lastVector, vector)
        if (changed) normalized = F510sAmapNavVectorLogic.normalizeManeuverVector(vector)
        lastVector = vector
        val modern = guide?.newTurnIcon ?: -1
        val legacy = guide?.turnIcon ?: -1
        val round = guide?.roundAboutNum ?: 0
        val cached = decision
        if (!changed && cached != null && lastIcon == modern && lastLegacy == legacy && lastRound == round) {
            return cached
        }
        lastIcon = modern
        lastLegacy = legacy
        lastRound = round
        revision++
        return F510sNavVisualGeometry.resolveVisualGuidance(guide, normalized).also { decision = it }
    }
}

/** 只记录方向证据和裁决，禁写路名、坐标、目的地、原始报文。每条导航数据流独享一个实例。 */
class NavDirectionDiagnostics {
    private val resolver = NavDirectionResolver()
    private var lastRevision = -1L
    private var lastSource = NavChannelSource.NONE
    private var lastStatus = NavTurnStatus.MISSING
    private var lastPending: Int? = null
    private var lastRoute = -1L
    private var lastLine: String? = null

    fun onSnapshot(snapshot: ClusterNavSnapshot, nowElapsedMs: Long): String? {
        val guide = snapshot.guide
        if (snapshot.mode != NavMode.NAVIGATING || guide == null) {
            resolver.clear()
            lastLine = null
            return null
        }
        val visual = resolver.resolve(snapshot, nowElapsedMs)
        val status = snapshot.diagnostics.turnStatus
        val pending = snapshot.diagnostics.pendingVectorIcon
        if (resolver.revision == lastRevision && status == lastStatus && lastSource == guide.source &&
            lastPending == pending && lastRoute == snapshot.routeEpoch
        ) return null

        val geometry = F510sNavVisualGeometry
        val raw = snapshot.maneuverVector
        val reason = when {
            guide.expiresAtElapsedMs > 0L && nowElapsedMs >= guide.expiresAtElapsedMs -> "引导过期"
            !visual.trusted && geometry.guideGlyph(guide) != null -> "矢量冲突"
            !visual.trusted && guide.newTurnIcon <= 0 && guide.turnIcon <= 0 -> "无方向"
            !visual.trusted && geometry.knownGlyph(guide.newTurnIcon) == null &&
                geometry.knownGlyph(guide.turnIcon) == null -> "未知图标"
            !visual.trusted -> "图标冲突"
            guide.newTurnIcon > 0 && geometry.knownGlyph(guide.newTurnIcon) == null -> "旧版图标"
            visual.vector != null -> "矢量一致"
            pending != null || (raw != null && !guide.acceptsManeuverIcon(raw.iconId)) -> "矢量不匹配"
            raw != null -> "仅用图标"
            else -> "引导图标"
        }
        val line = "导航方向 ${guide.source}/$status icon=${guide.turnIcon} new=${guide.newTurnIcon} " +
            "vector=${raw?.iconId ?: "-"} pending=${pending ?: "-"} " +
            "glyph=${visual.glyph ?: "NEUTRAL"} $reason"
        val repeated = lastRoute == snapshot.routeEpoch && line == lastLine
        lastRevision = resolver.revision
        lastSource = guide.source
        lastStatus = status
        lastPending = pending
        lastRoute = snapshot.routeEpoch
        lastLine = line
        return if (repeated) null else line
    }
}
