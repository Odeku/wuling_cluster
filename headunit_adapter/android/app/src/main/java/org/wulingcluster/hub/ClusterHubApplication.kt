package org.wulingcluster.hub

import android.app.Application

class ClusterHubApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ClusterHubRuntime.init(this)
    }
}
