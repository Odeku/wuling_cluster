package org.wulingcluster.hub

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

// 启动依赖用户存储里的主题和偏好，只接收正常开机完成广播。
class ClusterBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !isEnabled(context)) return
        try {
            startClusterHubService(context)
            Log.i(TAG, "已在开机后请求启动仪表服务")
        } catch (e: IllegalStateException) {
            Log.w(TAG, "系统限制了开机启动仪表服务", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "系统拒绝开机启动仪表服务", e)
        }
    }

    companion object {
        private const val TAG = "ClusterBoot"

        // 由系统持久保存组件状态。关闭时不再由开机广播唤醒整个 Application。
        fun isEnabled(context: Context): Boolean {
            val state = context.packageManager.getComponentEnabledSetting(
                ComponentName(context, ClusterBootReceiver::class.java),
            )
            return state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
                state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, ClusterBootReceiver::class.java),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}

internal fun startClusterHubService(context: Context) {
    checkNotNull(context.startForegroundService(Intent(context, ClusterHubService::class.java))) {
        "未找到仪表服务"
    }
}
