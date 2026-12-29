package org.wulingcluster.hub

import android.content.Context
import org.wulingcluster.protocol.ClusterOutputMode

/** 投屏偏好与系统是否开机启动服务相互独立。不要把连接中断时的开关状态写成用户偏好。 */
internal class ProjectionPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("cluster_projection", Context.MODE_PRIVATE)

    val restoreProjection get() = prefs.getBoolean("restore_projection", true)
    val restoreSplash get() = prefs.getBoolean("restore_splash", true)

    fun setRestoration(enabled: Boolean, splash: Boolean) {
        prefs.edit().putBoolean("restore_projection", enabled).putBoolean("restore_splash", splash).apply()
    }

    val pagingAutoResume get() = prefs.getBoolean("paging_auto_resume", false)
    val pagingGestureResume get() = prefs.getBoolean("paging_gesture_resume", true)

    fun setPagingRecovery(autoResume: Boolean, gestureResume: Boolean) {
        prefs.edit()
            .putBoolean("paging_auto_resume", autoResume)
            .putBoolean("paging_gesture_resume", gestureResume)
            .apply()
    }

    var outputMode: ClusterOutputMode
        get() {
            val saved = prefs.getString("output_mode", null)
            return ClusterOutputMode.entries.firstOrNull { it.name == saved } ?: ClusterOutputMode.FULL_THEME
        }
        set(value) {
            prefs.edit().putString("output_mode", value.name).apply()
        }
}
