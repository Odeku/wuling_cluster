package org.wulingcluster.protocol

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import org.wulingcluster.sdk.StandardVehicleState

/**
 * F510S（星光 S）双端口适配驱动：
 * - 车机作为 TCP Server 监听 0.0.0.0:10010（控制与视频）与 0.0.0.0:10011（车身遥测只读）
 * - 支持自动车型识别、5 秒读超时防半开、自动重连、持久化 SET_GATE 恢复与方向盘五分页键事件解析
 */
class F510sAdapter(
    private val port10010: Int = 10010,
    private val port10011: Int = 10011,
    private val listener: VehicleAdapterListener,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : VehicleAdapter {

    private val running = AtomicBoolean(false)
    private val seq10010 = AtomicInteger(1)
    private val connEpoch10010 = AtomicInteger(0)
    private val connEpoch10011 = AtomicInteger(0)
    private val ioExec = Executors.newCachedThreadPool()

    @Volatile private var srv10010: ServerSocket? = null
    @Volatile private var srv10011: ServerSocket? = null
    @Volatile private var sock10010: Socket? = null
    @Volatile private var sock10011: Socket? = null
    @Volatile private var out10010: BufferedOutputStream? = null
    private val writeLock10010 = Any()

    // 持久化记忆策略（断连不覆盖，下次上电 anim_done=1 自动恢复）
    @Volatile private var persistGateEnabled = true
    @Volatile private var restoreWithSplash = true
    @Volatile private var desiredGateOn = true
    @Volatile private var gateRestoreSentThisConn = false
    @Volatile private var gateSplashInFlight = false
    @Volatile private var seenFirstTelemThisConn = false

    // A START ack echoes the request seq on both the F510S firmware and simulator.
    private data class Pending(val seq: Int, val since: Long)

    private var startRequest: Pending? = null
    private var stopRequest: Pending? = null
    private var gateRequest: Int? = null
    private var window: VideoWindow? = null
    private var activeSession: Int? = null

    private val linkRef = AtomicReference(ClusterLinkSnapshot())
    private val telemetry = VehicleFreshness()

    // 胎温四轮轮询缓存 & 分页历史
    private val tireTempCache = intArrayOf(25, 25, 25, 25)
    @Volatile private var lastKnownPage = -1
    private val pageCycle = intArrayOf(0, 1, 2, 4, 5)

    // 发送帧率统计
    private var fpsWindowStart = System.currentTimeMillis()
    private var fpsWindowFrames = 0
    @Volatile private var totalSentFrames = 0L

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        listener.onProtocolLog("info", "F510sAdapter 启动监听: TCP $port10010 & TCP $port10011")
        ioExec.execute { acceptLoop10010() }
        ioExec.execute { acceptLoop10011() }
        ioExec.execute {
            while (running.get()) {
                Thread.sleep(100)
                checkTimeouts()
            }
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { srv10010?.close() }
        runCatching { srv10011?.close() }
        runCatching { sock10010?.close() }
        runCatching { sock10011?.close() }
        srv10010 = null
        srv10011 = null
        sock10010 = null
        out10010 = null
        synchronized(this) {
            resetControl()
            telemetry.reset()
            updateLink {
                it.copy(
                    port10010Connected = false,
                    port10011Connected = false,
                    vehicleFresh = false,
                    sessionReady = false,
                )
            }
        }
        listener.onProtocolLog("warn", "F510sAdapter 已停止")
    }

    override fun setPersistEnabled(enabled: Boolean, playSplashOnRestore: Boolean) {
        persistGateEnabled = enabled
        restoreWithSplash = playSplashOnRestore
    }

    @Synchronized
    override fun requestGate(enable: Boolean, playSplash: Boolean) {
        desiredGateOn = enable
        if (enable && currentSample() == null) {
            gateRestoreSentThisConn = false
            listener.onProtocolLog("warn", "等待有效车况后才能投屏")
            return
        }
        if (!enable) stopSession()
        gateSplashInFlight = true
        val seq = seq10010.getAndIncrement()
        gateRequest = seq
        if (
            !send10010(
                Xg10Protocol.MSG_SET_GATE,
                Xg10Protocol.packSetGate(enable, playSplash),
                seq = seq,
            )
        ) {
            gateRequest = null
            gateSplashInFlight = false
        }
    }

    @Synchronized
    private fun restoreGateIfNeeded() {
        val link = linkRef.get()
        if (
            link.port10010Connected &&
                link.animDone &&
                !link.allowDisp &&
                persistGateEnabled &&
                desiredGateOn &&
                !gateRestoreSentThisConn &&
                !gateSplashInFlight &&
                currentSample() != null
        ) {
            gateRestoreSentThisConn = true
            requestGate(true, restoreWithSplash)
        }
    }

    private fun resetControl() {
        startRequest = null
        stopRequest = null
        activeSession = null
        window = null
        gateRequest = null
        gateSplashInFlight = false
    }

    // Only the compositor requests sessions. The reader acknowledges them but never starts
    // another session from cached coordinates. STOP must be acknowledged before the next START.
    @Synchronized
    override fun prepareSession(window: VideoWindow, sample: VehicleSample): Int? {
        val link = linkRef.get()
        if (
            !link.port10010Connected ||
                !link.allowDisp ||
                !link.animDone ||
                gateSplashInFlight ||
                !telemetry.accepts(sample, elapsedMs()) ||
                stopRequest != null
        )
            return null
        if (
            window.x < 0 ||
                window.y < 0 ||
                window.width <= 0 ||
                window.height <= 0 ||
                window.x + window.width > link.deviceInfo.screenWidth ||
                window.y + window.height > link.deviceInfo.screenHeight
        ) {
            stopSession()
            return null
        }
        if (this.window == window) return activeSession
        if (startRequest != null || activeSession != null) {
            stopSession()
            return null
        }
        val seq = seq10010.getAndIncrement()
        this.window = window
        startRequest = Pending(seq, elapsedMs())
        val command =
            Xg10Protocol.packStartSession(
                window.x,
                window.y,
                window.mode.keepLayer1,
                0,
                window.hudThreshold,
            )
        if (!send10010(Xg10Protocol.MSG_START_SESSION, command, seq = seq)) resetControl()
        return null
    }

    @Synchronized
    override fun stopSession() {
        if (activeSession == null && startRequest == null) return
        activeSession = null
        startRequest = null
        window = null
        val seq = seq10010.getAndIncrement()
        stopRequest = Pending(seq, elapsedMs())
        if (!send10010(Xg10Protocol.MSG_STOP_SESSION, seq = seq)) stopRequest = null
        updateLink { it.copy(sessionReady = false, outputFps = 0f) }
    }

    @Synchronized
    override fun sendVideoFrame(
        session: Int,
        sample: VehicleSample,
        jpegBytes: ByteArray,
        wantAck: Boolean,
    ): Boolean {
        if (
            session != activeSession ||
                !telemetry.accepts(sample, elapsedMs()) ||
                jpegBytes.size !in 16..Xg10Protocol.MAX_JPEG_BYTES
        )
            return false
        val flags = if (wantAck) Xg10Protocol.FLAG_WANT_ACK else 0
        val ok = send10010(Xg10Protocol.MSG_VIDEO_MJPEG, jpegBytes, flags)
        if (ok) {
            totalSentFrames++
            fpsWindowFrames++
            val now = System.currentTimeMillis()
            val dt = now - fpsWindowStart
            if (dt >= 1000L) {
                val fps = fpsWindowFrames * 1000f / max(1L, dt)
                fpsWindowFrames = 0
                fpsWindowStart = now
                updateLink {
                    it.copy(
                        sentFrames = totalSentFrames,
                        lastFrameKb = jpegBytes.size / 1024f,
                        outputFps = fps,
                    )
                }
            }
        }
        return ok
    }

    override fun currentLink(): ClusterLinkSnapshot = linkRef.get()

    @Synchronized override fun currentSample(): VehicleSample? = telemetry.current(elapsedMs())

    @Synchronized
    private fun checkTimeouts() {
        val now = elapsedMs()
        if (linkRef.get().vehicleFresh && telemetry.current(now) == null) {
            invalidateVehicle("车况更新超时")
        }
        val pending = stopRequest ?: startRequest
        if (pending != null && now - pending.since > 2500) {
            runCatching { sock10010?.close() }
        }
    }

    @Synchronized
    private fun invalidateVehicle(reason: String, disconnect: Boolean = false) {
        val wasFresh = linkRef.get().vehicleFresh
        telemetry.reset(keepTick = !disconnect)
        stopSession()
        lastKnownPage = -1
        tireTempCache.fill(25)
        updateLink {
            it.copy(
                vehicleFresh = false,
                dispMode = 0,
                port10011Connected = it.port10011Connected && !disconnect,
                remote10011 = if (disconnect) "" else it.remote10011,
            )
        }
        if (wasFresh) listener.onProtocolLog("warn", "$reason，停止会话并恢复原车仪表")
    }

    @Synchronized
    private fun updateLink(block: (ClusterLinkSnapshot) -> ClusterLinkSnapshot) {
        val next = block(linkRef.get())
        linkRef.set(next)
        listener.onLinkChanged(next)
    }

    private fun send10010(
        msgType: Int,
        payload: ByteArray = ByteArray(0),
        flags: Int = 0,
        seq: Int = seq10010.getAndIncrement(),
    ): Boolean {
        val pkt = Xg10Protocol.packFrame(msgType, seq, payload, flags)
        synchronized(writeLock10010) {
            val out = out10010 ?: return false
            return try {
                out.write(pkt)
                out.flush()
                true
            } catch (e: Exception) {
                runCatching { sock10010?.close() }
                false
            }
        }
    }

    // ==================== TCP 10010 Accept & Session Loop ====================

    private fun acceptLoop10010() {
        while (running.get()) {
            try {
                val server =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", port10010))
                    }
                srv10010 = server
                while (running.get()) {
                    val sock = server.accept()
                    val epoch = connEpoch10010.incrementAndGet()
                    synchronized(writeLock10010) { runCatching { sock10010?.close() } }
                    ioExec.execute { handleClient10010(sock, epoch) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    listener.onProtocolLog("warn", "10010 Server 重建中: ${e.message}")
                    Thread.sleep(1000)
                }
            }
        }
    }

    private fun handleClient10010(sock: Socket, epoch: Int) {
        val remote = sock.remoteSocketAddress.toString()
        sock.tcpNoDelay = true
        sock.soTimeout = 5500 // 5 秒读超时，防止锁车异常掉电半开连接
        synchronized(this) {
            if (connEpoch10010.get() != epoch) {
                sock.close()
                return
            }
            sock10010 = sock
            out10010 = BufferedOutputStream(sock.getOutputStream(), 128 * 1024)
            resetControl()
            gateRestoreSentThisConn = false
            seenFirstTelemThisConn = false
            // After reconnect require a new packet; never display a previous connection's state.
            telemetry.reset(keepTick = true)
            updateLink {
                it.copy(
                    port10010Connected = true,
                    remote10010 = remote,
                    vehicleFresh = false,
                    animDone = false,
                    allowDisp = false,
                    sessionReady = false,
                )
            }
        }
        listener.onProtocolLog("ok", "10010 仪表已连入: $remote")

        try {
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 32 * 1024))
            while (running.get() && !sock.isClosed && connEpoch10010.get() == epoch) {
                val frame = Xg10Protocol.readFrame(input)
                synchronized(this) {
                    if (connEpoch10010.get() != epoch) return
                    when (frame.msgType) {
                        Xg10Protocol.MSG_HELLO_TELEMETRY ->
                            Xg10Protocol.parseTelemetry(frame.payload)?.let { t ->
                                val prev = linkRef.get()
                                if (
                                    seenFirstTelemThisConn &&
                                        !gateSplashInFlight &&
                                        t.animDone &&
                                        t.allowDisp != prev.allowDisp
                                ) {
                                    desiredGateOn = t.allowDisp
                                }
                                if (!t.allowDisp || !t.animDone) {
                                    startRequest = null
                                    activeSession = null
                                    window = null
                                }
                                seenFirstTelemThisConn = true
                                updateLink {
                                    it.copy(
                                        animDone = t.animDone,
                                        allowDisp = t.allowDisp,
                                        sessionReady = activeSession != null,
                                        clusterDecodedFrames = t.decodedFrames,
                                        clusterErrFrames = t.errFrames,
                                        deviceInfo =
                                            it.deviceInfo.copy(
                                                screenWidth = t.screenW,
                                                screenHeight = t.screenH,
                                                caps = t.caps,
                                            ),
                                    )
                                }
                                restoreGateIfNeeded()
                            }
                        Xg10Protocol.MSG_DEVICE_INFO -> {
                            // 可选扩展包：UTF-8 JSON
                            // {"modelId":"F510S","displayName":"...","swVersion":"..."}
                            runCatching {
                                val o = org.json.JSONObject(String(frame.payload, Charsets.UTF_8))
                                val dev =
                                    linkRef
                                        .get()
                                        .deviceInfo
                                        .copy(
                                            modelId = o.optString("modelId", "F510S"),
                                            displayName = o.optString("displayName", "五菱液晶仪表"),
                                            detectedBy = "MSG_DEVICE_INFO(0x03)",
                                            swVersion = o.optString("swVersion", ""),
                                        )
                                updateLink { it.copy(deviceInfo = dev) }
                                listener.onProtocolLog(
                                    "ok",
                                    "收到扩展机型声明 0x03: ${dev.modelId} (${dev.displayName})",
                                )
                            }
                        }

                        Xg10Protocol.MSG_ACK ->
                            Xg10Protocol.parseAck(frame.payload)?.let { ack ->
                                handleAck(frame.seq, ack.reqType, ack.errCode)
                            }
                        else -> Unit
                    }
                }
            }
        } catch (e: SocketTimeoutException) {
            listener.onProtocolLog("warn", "10010 读超时（仪表可能已下电），等待下次重连")
        } catch (_: Exception) {
            listener.onProtocolLog("warn", "10010 仪表已断开: $remote")
        } finally {
            runCatching { sock.close() }
            synchronized(this) {
                if (connEpoch10010.get() == epoch && sock10010 === sock) {
                    out10010 = null
                    sock10010 = null
                    resetControl()
                    updateLink {
                        it.copy(
                            port10010Connected = false,
                            remote10010 = "",
                            animDone = false,
                            allowDisp = false,
                            sessionReady = false,
                            outputFps = 0f,
                        )
                    }
                }
            }
        }
    }

    private fun handleAck(seq: Int, request: Int, error: Int) {
        val ok = error == Xg10Protocol.ERR_OK
        when (request) {
            Xg10Protocol.MSG_SET_GATE -> {
                if (gateRequest != seq) return
                gateRequest = null
                gateSplashInFlight = false
                if (ok) updateLink { it.copy(allowDisp = desiredGateOn) }
                else if (error == Xg10Protocol.ERR_BUSY) gateRestoreSentThisConn = false
            }
            Xg10Protocol.MSG_STOP_SESSION -> {
                if (stopRequest?.seq != seq) return
                stopRequest = null
                if (!ok) runCatching { sock10010?.close() }
            }
            Xg10Protocol.MSG_START_SESSION -> {
                if (startRequest?.seq != seq) return
                startRequest = null
                if (ok) {
                    activeSession = seq
                    if (currentSample() == null || !linkRef.get().allowDisp) stopSession()
                    else updateLink { it.copy(sessionReady = true) }
                } else window = null
            }
            Xg10Protocol.MSG_VIDEO_MJPEG -> {
                val start = activeSession ?: return
                if (seq - start <= 0) return
                if (error == Xg10Protocol.ERR_NO_SESSION || error == Xg10Protocol.ERR_DISALLOWED)
                    stopSession()
            }
        }
        if (!ok) listener.onProtocolLog("warn", "指令 $request 返回 err=$error")
    }

    // ==================== TCP 10011 Accept & Vehicle Telemetry Loop ====================

    private fun acceptLoop10011() {
        while (running.get()) {
            try {
                val server =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", port10011))
                    }
                srv10011 = server
                while (running.get()) {
                    val sock = server.accept()
                    val epoch = connEpoch10011.incrementAndGet()
                    runCatching { sock10011?.close() }
                    sock10011 = sock
                    ioExec.execute { handleClient10011(sock, epoch) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    listener.onProtocolLog("warn", "10011 Server 重建中: ${e.message}")
                    Thread.sleep(1000)
                }
            }
        }
    }

    private fun handleClient10011(sock: Socket, epoch: Int) {
        val remote = sock.remoteSocketAddress.toString()
        sock.soTimeout = 5500
        synchronized(this) {
            if (epoch != connEpoch10011.get()) {
                sock.close()
                return
            }
            invalidateVehicle("车况通道更换", disconnect = true)
            updateLink { it.copy(port10011Connected = true, remote10011 = remote) }
        }
        listener.onProtocolLog("ok", "10011 车身通道已连入: $remote")

        try {
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 16 * 1024))
            while (running.get() && !sock.isClosed && connEpoch10011.get() == epoch) {
                val frame = Xg10Protocol.readFrame(input)
                if (frame.msgType != Xg10Protocol.MSG_VEHICLE_STATE || frame.payload.size < 184)
                    continue
                val state =
                    synchronized(this) {
                        if (epoch != connEpoch10011.get()) return
                        decodeVehicleState184(frame.payload)
                    }
                if (state != null) listener.onVehicleState(state)
            }
        } catch (_: Exception) {
            listener.onProtocolLog("warn", "10011 车身通道已断开: $remote")
        } finally {
            runCatching { sock.close() }
            synchronized(this) {
                if (connEpoch10011.get() == epoch) invalidateVehicle("车况通道断开", disconnect = true)
            }
        }
    }

    private fun decodeVehicleState184(payload: ByteArray): StandardVehicleState? {
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val uptimeMs = bb.int.toLong() and 0xFFFFFFFFL
        bb.int // seqChanges
        val allowDisp = (bb.get().toInt() and 0xFF) != 0
        val curPage = bb.get().toInt() and 0xFF
        val dispMode = bb.get().toInt() and 0xFF
        bb.get() // flags
        val pkt10Len = bb.short.toInt() and 0xFFFF
        val pkt11Len = bb.short.toInt() and 0xFFFF
        if (pkt10Len != 112 || pkt11Len != 56 || payload.size != 16 + pkt10Len + pkt11Len)
            return null
        if (!telemetry.advances(uptimeMs)) return null

        val p10 = ByteBuffer.wrap(payload, 16, pkt10Len).slice().order(ByteOrder.LITTLE_ENDIAN)
        val p11 =
            ByteBuffer.wrap(payload, 16 + pkt10Len, pkt11Len).slice().order(ByteOrder.LITTLE_ENDIAN)

        val powertrain = if ((p10.get(0x01).toInt() and 0xFF) == 0) "EV" else "PHEV"
        val word1 = p10.getInt(0x08).toLong() and 0xFFFFFFFFL
        val word2 = p10.getInt(0x0C).toLong() and 0xFFFFFFFFL
        val odoKm = p10.getInt(0x14).toLong() and 0xFFFFFFFFL
        val tripKm = (p10.getInt(0x18).toLong() and 0xFFFFFFFFL) / 10.0
        val speedKmh = p10.getShort(0x1C).toInt() and 0xFFFF
        val pwrRaw = p10.getShort(0x20).toInt() and 0x7FFF
        val powerKw = pwrRaw - 1020
        val evRangeKm = p10.getShort(0x26).toInt() and 0xFFFF
        val soc = (p10.get(0x2A).toInt() and 0xFF).coerceIn(0, 100)
        val fuelRangeKm = p10.getShort(0x38).toInt() and 0xFFFF
        val fuelBars = p10.get(0x3A).toInt() and 0xFF
        val driveModeByte = p10.get(0x3B).toInt() and 0xFF
        val gearByte = p10.get(0x3C).toInt() and 0xFF
        val driveMode = if (driveModeByte in 32..126) driveModeByte.toChar().toString() else "N"
        val gear = if (gearByte in 32..126) gearByte.toChar().toString() else "P"
        val powerPct = (p10.get(0x3E).toInt() and 0xFF) - 100
        val faultPopupId = p10.get(0x44).toInt() and 0xFF
        val adasPopupId = p10.get(0x46).toInt() and 0xFF

        val tpmsAlertWord = p10.getShort(0x48).toInt() and 0xFFFF
        val tireAlert =
            intArrayOf(
                tpmsAlertWord and 0x7,
                (tpmsAlertWord ushr 3) and 0x7,
                (tpmsAlertWord ushr 8) and 0x7,
                (tpmsAlertWord ushr 11) and 0x7,
            )
        val tireKpa =
            IntArray(4) { i ->
                val raw = p10.get(0x4A + i).toInt() and 0xFF
                (raw * 137 + 50) / 100
            }
        val muxIdx = p10.get(0x4E).toInt() and 0x03
        val rawTemp = p10.get(0x4F).toInt() and 0xFF
        tireTempCache[muxIdx] = (rawTemp * 65 + 50) / 100 - 40
        val themeDark = ((p10.get(0x68).toInt() and 0x3F) == 1)

        val hour = p11.get(0x08).toInt() and 0xFF
        val minute = p11.get(0x09).toInt() and 0xFF
        val clockText = String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        val swBytes = ByteArray(19)
        for (i in swBytes.indices) {
            swBytes[i] = p11.get(0x18 + i)
        }
        val swVersion =
            swBytes.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII)
        val hevOdoKm = p11.getInt(0x2C).toLong() and 0xFFFFFFFFL

        // 自动机型识别（若未收到 0x03 扩展包，根据软件号特征 + 1280x480 识别 F510S）
        val curLink = linkRef.get()
        if (curLink.deviceInfo.detectedBy != "MSG_DEVICE_INFO(0x03)" && swVersion.isNotBlank()) {
            val detectedModel =
                when {
                    swVersion.contains("510S", ignoreCase = true) -> "F510S"
                    swVersion.contains("510C", ignoreCase = true) -> "F510C"
                    else -> "F510S"
                }
            if (
                curLink.deviceInfo.swVersion != swVersion ||
                    curLink.deviceInfo.modelId != detectedModel
            ) {
                val dev =
                    curLink.deviceInfo.copy(
                        modelId = detectedModel,
                        displayName =
                            if (detectedModel == "F510S") "五菱星光 S (F510S)"
                            else "五菱车型 ($detectedModel)",
                        detectedBy = "pkt11软件号+分辨率自动识别",
                        swVersion = swVersion,
                    )
                updateLink { it.copy(dispMode = dispMode, deviceInfo = dev) }
            } else if (curLink.dispMode != dispMode) {
                updateLink { it.copy(dispMode = dispMode) }
            }
        } else if (curLink.dispMode != dispMode) {
            updateLink { it.copy(dispMode = dispMode) }
        }

        // 方向盘分页键变化与方向检测
        if (lastKnownPage != -1 && curPage != lastKnownPage) {
            val dir = computePageDirection(lastKnownPage, curPage)
            listener.onPageKeyEvent(lastKnownPage, curPage, dir)
        }
        lastKnownPage = curPage

        val st =
            StandardVehicleState(
                modelId = linkRef.get().deviceInfo.modelId,
                screenWidth = linkRef.get().deviceInfo.screenWidth,
                screenHeight = linkRef.get().deviceInfo.screenHeight,
                uptimeMs = uptimeMs,
                powertrain = powertrain,
                themeDark = themeDark,
                gear = gear,
                driveMode = driveMode,
                speedKmh = speedKmh,
                powerKw = powerKw,
                powerPct = powerPct,
                soc = soc,
                evRangeKm = evRangeKm,
                fuelRangeKm = fuelRangeKm,
                fuelBars = fuelBars,
                odoKm = odoKm,
                tripKm = tripKm,
                hevOdoKm = hevOdoKm,
                curPage = curPage,
                allowDisp = allowDisp,
                dispMode = dispMode,
                animDone = linkRef.get().animDone,
                faultPopupId = faultPopupId,
                adasPopupId = adasPopupId,
                tireKpa = tireKpa,
                tireTempC = tireTempCache.copyOf(),
                tireAlert = tireAlert,
                lampWord1 = word1,
                lampWord2 = word2,
                activeLamps = Xg10Protocol.decodeActiveLamps(word1, word2),
                swVersion = swVersion,
                clockText = clockText,
            )
        telemetry.publish(st, elapsedMs())
        if (!linkRef.get().vehicleFresh) {
            updateLink { it.copy(vehicleFresh = true, dispMode = dispMode) }
            restoreGateIfNeeded()
        }
        return st
    }

    private fun computePageDirection(prev: Int, curr: Int): Int {
        val iPrev = pageCycle.indexOf(prev)
        val iCurr = pageCycle.indexOf(curr)
        if (iPrev < 0 || iCurr < 0) return 1
        return if ((iPrev + 1) % pageCycle.size == iCurr) 1 else -1
    }
}
