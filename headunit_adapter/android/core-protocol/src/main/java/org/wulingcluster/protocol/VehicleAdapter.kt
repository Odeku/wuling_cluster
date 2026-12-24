package org.wulingcluster.protocol

import org.wulingcluster.sdk.StandardVehicleState
import org.json.JSONObject

data class AdapterDeviceInfo(
    val modelId: String = "F510S",
    val displayName: String = "五菱星光 S (F510S)",
    val screenWidth: Int = 1280,
    val screenHeight: Int = 480,
    val caps: Int = 0x7F,
    val detectedBy: String = "auto",
    val swVersion: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("modelId", modelId)
        put("displayName", displayName)
        put("screenWidth", screenWidth)
        put("screenHeight", screenHeight)
        put("caps", "0x${caps.toString(16).uppercase()}")
        put("detectedBy", detectedBy)
        put("swVersion", swVersion)
    }
}

enum class ClusterOutputMode(val keepLayer1: Int, val label: String) {
    FULL_THEME(0, "全屏主题合成"),
    OEM_PIP(1, "原车+局部开窗"),
    OEM_HUD(2, "原车+暗底抠图HUD"),
}

data class ClusterLinkSnapshot(
    val port10010Connected: Boolean = false,
    val port10011Connected: Boolean = false,
    val remote10010: String = "",
    val remote10011: String = "",
    val animDone: Boolean = false,
    val allowDisp: Boolean = false,
    val sessionReady: Boolean = false,
    val dispMode: Int = 0,
    val sentFrames: Long = 0L,
    val clusterDecodedFrames: Long = 0L,
    val clusterErrFrames: Int = 0,
    val lastFrameKb: Float = 0f,
    val outputFps: Float = 0f,
    val deviceInfo: AdapterDeviceInfo = AdapterDeviceInfo(),
)

interface VehicleAdapterListener {
    fun onLinkChanged(snapshot: ClusterLinkSnapshot)
    fun onVehicleState(state: StandardVehicleState)
    fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int)
    fun onProtocolLog(level: String, message: String)
}

interface VehicleAdapter : ClusterDriver {
    fun currentState(): StandardVehicleState
}

interface ClusterDriver {
    fun start()
    fun stop()
    fun setPersistEnabled(enabled: Boolean, playSplashOnRestore: Boolean)
    fun requestGate(enable: Boolean, playSplash: Boolean)
    fun configureSession(x: Int, y: Int, mode: ClusterOutputMode, hudThreshold: Int = 24)
    fun stopSession()
    fun sendVideoFrame(jpegBytes: ByteArray, wantAck: Boolean = false): Boolean
    fun sendPing()
    fun currentLink(): ClusterLinkSnapshot
}
