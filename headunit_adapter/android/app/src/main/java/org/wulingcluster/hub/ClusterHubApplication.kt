package org.wulingcluster.hub

import android.app.Application
import org.wulingcluster.theme.NavFullBleedVisual

class ClusterHubApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // 主题自绘视觉模块装配：布局用 visual key（如 nav.fullbleed）引用，基座 core-theme 不依赖实现。
        NavFullBleedVisual.register()
        ClusterHubRuntime.init(this)
    }
}
