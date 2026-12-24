package org.wulingcluster.hub

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import org.wulingcluster.hub.ui.BusinessClusterTheme
import org.wulingcluster.hub.ui.HubRootShell

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startClusterHubService()
        setContent {
            BusinessClusterTheme {
                HubRootShell()
            }
        }
    }

    private fun startClusterHubService() {
        val intent = Intent(this, ClusterHubService::class.java)
        startForegroundService(intent)
    }
}
