package org.wulingcluster.renderer

import org.wulingcluster.sdk.ClusterNavSnapshot

/** Both versions come from the same reducer. A new deadline still needs a wake so
 * lights, directions and expiring alerts cannot be left on the screen. */
internal fun sameRoadDisplay(old: ClusterNavSnapshot, new: ClusterNavSnapshot): Boolean =
    old.roadVisibleVersion != null && old.roadVisibleVersion == new.roadVisibleVersion &&
        old.roadDeadlineElapsedMs != null && old.roadDeadlineElapsedMs == new.roadDeadlineElapsedMs &&
        old.sourceEpoch == new.sourceEpoch && old.routeEpoch == new.routeEpoch &&
        !old.isSimulation && !new.isSimulation && !old.isDemo && !new.isDemo && old.mode == new.mode
