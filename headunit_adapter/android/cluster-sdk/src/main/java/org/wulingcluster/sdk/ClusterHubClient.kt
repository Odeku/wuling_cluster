package org.wulingcluster.sdk

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.Surface

/**
 * 第三方 App 接入五菱仪表基座的轻量客户端封装：
 * 1. connectData() 订阅归一化实时车况、30+ 故障灯与方向盘分页键事件；
 * 2. connectVideo() 申请零拷贝 Android Surface 注入仪表视频合成层。
 */
class ClusterHubClient(private val context: Context) {

    interface DataListener {
        fun onConnected(service: IClusterDataService) {}
        fun onDisconnected() {}
        fun onVehicleState(state: StandardVehicleState) {}
        fun onPageKey(prevPage: Int, newPage: Int, direction: Int) {}
        fun onClusterLinkChanged(port10010: Boolean, port10011: Boolean, modelId: String) {}
    }

    interface VideoListener {
        fun onConnected(service: IClusterVideoService) {}
        fun onDisconnected() {}
    }

    private var dataService: IClusterDataService? = null
    private val owner = android.os.Binder()
    private var videoService: IClusterVideoService? = null
    private var dataListener: DataListener? = null
    private var videoListener: VideoListener? = null
    private var dataTopicMask: Int = ClusterTopics.ALL
    private var dataMaxHz: Int = 15

    private val aidlCallback = object : IClusterDataCallback.Stub() {
        override fun onVehicleStateJson(stateJson: String) {
            runCatching { StandardVehicleState.fromJson(stateJson) }
                .onSuccess { dataListener?.onVehicleState(it) }
        }

        override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {
            dataListener?.onPageKey(prevPage, newPage, direction)
        }

        override fun onConnectionChanged(port10010Connected: Boolean, port10011Connected: Boolean, modelId: String) {
            dataListener?.onClusterLinkChanged(port10010Connected, port10011Connected, modelId)
        }
    }

    private val dataConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IClusterDataService.Stub.asInterface(binder)
            dataService = svc
            runCatching {
                svc.subscribe(context.packageName, dataTopicMask, dataMaxHz, aidlCallback)
            }
            dataListener?.onConnected(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            dataService = null
            dataListener?.onDisconnected()
        }
    }

    private val videoConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IClusterVideoService.Stub.asInterface(binder)
            videoService = svc
            videoListener?.onConnected(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            videoService = null
            videoListener?.onDisconnected()
        }
    }

    fun connectData(
        topicMask: Int = ClusterTopics.ALL,
        maxHz: Int = 15,
        listener: DataListener,
    ): Boolean {
        dataListener = listener
        dataTopicMask = topicMask
        dataMaxHz = maxHz.coerceIn(1, 20)
        val intent = Intent(ClusterHubConstants.ACTION_DATA_SERVICE).apply {
            setPackage(ClusterHubConstants.HUB_PACKAGE)
        }
        return context.bindService(intent, dataConn, Context.BIND_AUTO_CREATE)
    }

    fun connectVideo(listener: VideoListener): Boolean {
        videoListener = listener
        val intent = Intent(ClusterHubConstants.ACTION_VIDEO_SERVICE).apply {
            setPackage(ClusterHubConstants.HUB_PACKAGE)
        }
        return context.bindService(intent, videoConn, Context.BIND_AUTO_CREATE)
    }

    // Keep the original JVM signature for callers compiled against the previous SDK.
    fun openVideoLayer(spec: LayerSpec): Surface? = openVideoLayer(spec, VideoChannel.NORMAL)

    /** TOP requires a channel-aware Hub. A rejected request is never retried as NORMAL. */
    fun openVideoLayer(spec: LayerSpec, channel: VideoChannel): Surface? {
        val service = videoService ?: return null
        val request = spec.copy(clientPackage = context.packageName)
        return runCatching {
            when (channel) {
                VideoChannel.TOP -> service.openVideoLayerInChannel(request, owner, channel.id)
                VideoChannel.NORMAL -> try {
                    service.openOwnedVideoLayer(request, owner)
                } catch (_: android.os.RemoteException) {
                    // Pre-V2 hubs only implement the original transaction.
                    service.openVideoLayer(request)
                }
            }
        }.getOrNull()
    }

    fun updateVideoLayer(spec: LayerSpec): Boolean =
        runCatching { videoService?.updateVideoLayer(spec.copy(clientPackage = context.packageName)) ?: false }.getOrDefault(false)

    fun closeVideoLayer(layerId: String) {
        runCatching { videoService?.closeVideoLayer(layerId) }
    }

    fun getLatestState(): StandardVehicleState? =
        runCatching { dataService?.latestStateJson?.let(StandardVehicleState::fromJson) }.getOrNull()

    fun disconnectAll() {
        runCatching { dataService?.unsubscribe(aidlCallback) }
        runCatching { context.unbindService(dataConn) }
        runCatching { context.unbindService(videoConn) }
        dataService = null
        videoService = null
    }
}
