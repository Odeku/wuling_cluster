package com.wuling.cluster.protocol

import android.util.Base64
import com.wuling.cluster.sdk.LayerSpec
import com.wuling.cluster.sdk.StandardVehicleState
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 零第三方依赖本地开放服务：
 * 1. TelemetryWsServer (默认 :10021)：RFC6455 WebSocket JSON 实时推送归一化车况、分页键与故障灯，兼支持 HTTP GET /state。
 * 2. VideoIngressServer (默认 :10020)：跨语言外部视频推流接口，协议帧 [u32 BE metaLen][UTF-8 JSON meta][JPEG bytes]。
 */
class TelemetryWsServer(
    private val port: Int = 10021,
    private val bindHost: String = "127.0.0.1",
    private val snapshotProvider: () -> StandardVehicleState,
    private val onLog: (String, String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val exec = Executors.newCachedThreadPool()
    private val clients = CopyOnWriteArrayList<WsPeer>()
    @Volatile private var server: ServerSocket? = null

    private class WsPeer(val socket: Socket, val out: OutputStream, val remote: String)

    fun clientCount(): Int = clients.size
    fun clientAddresses(): List<String> = clients.map { it.remote }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        exec.execute {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindHost, port))
                }
                server = srv
                onLog("ok", "开放数据 WebSocket 服务已启动: ws://$bindHost:$port/telemetry")
                while (running.get()) {
                    val sock = srv.accept()
                    exec.execute { handlePeer(sock) }
                }
            } catch (e: Exception) {
                if (running.get()) onLog("warn", "开放数据 WS 服务异常: ${e.message}")
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        for (c in clients) runCatching { c.socket.close() }
        clients.clear()
    }

    fun broadcastState(state: StandardVehicleState) {
        if (clients.isEmpty()) return
        val msg = JSONObject().apply {
            put("type", "vehicle_state")
            put("data", state.toJson())
        }.toString()
        broadcastText(msg)
    }

    fun broadcastPageKey(prevPage: Int, newPage: Int, direction: Int) {
        if (clients.isEmpty()) return
        val msg = JSONObject().apply {
            put("type", "page_key")
            put("prevPage", prevPage)
            put("newPage", newPage)
            put("direction", direction)
        }.toString()
        broadcastText(msg)
    }

    private fun broadcastText(text: String) {
        val frame = encodeWsText(text.toByteArray(Charsets.UTF_8))
        for (peer in clients) {
            try {
                synchronized(peer) {
                    peer.out.write(frame)
                    peer.out.flush()
                }
            } catch (_: Exception) {
                clients.remove(peer)
                runCatching { peer.socket.close() }
            }
        }
    }

    private fun handlePeer(sock: Socket) {
        val remote = sock.remoteSocketAddress.toString()
        try {
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val headerBytes = readHttpHeader(inp) ?: return
            val lines = String(headerBytes, Charsets.ISO_8859_1).split("\r\n")
            val reqLine = lines.firstOrNull().orEmpty()
            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
                }
            }

            if (headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                val key = headers["sec-websocket-key"] ?: return
                val accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)),
                    Base64.NO_WRAP,
                )
                val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                out.write(handshake.toByteArray(Charsets.US_ASCII))
                out.flush()

                val peer = WsPeer(sock, out, remote)
                clients.add(peer)
                // 建连首包推送最新快照
                val initJson = JSONObject().apply {
                    put("type", "vehicle_state")
                    put("data", snapshotProvider().toJson())
                }.toString()
                synchronized(peer) {
                    out.write(encodeWsText(initJson.toByteArray(Charsets.UTF_8)))
                    out.flush()
                }
                // 保持连接直到客户端关闭
                val buf = ByteArray(256)
                while (running.get() && inp.read(buf) >= 0) {
                    // 只读通道忽略写入
                }
                clients.remove(peer)
            } else if (reqLine.startsWith("GET ")) {
                val body = snapshotProvider().toJson().toString().toByteArray(Charsets.UTF_8)
                val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.US_ASCII))
                out.write(body)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun readHttpHeader(inp: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (baos.size() < 8192) {
            val b = inp.read()
            if (b < 0) return null
            baos.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> return baos.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun encodeWsText(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 10)
        out.write(0x81)
        val n = payload.size
        when {
            n < 126 -> out.write(n)
            n <= 0xFFFF -> {
                out.write(126)
                out.write((n ushr 8) and 0xFF)
                out.write(n and 0xFF)
            }
            else -> {
                out.write(127)
                for (shift in 56 downTo 0 step 8) {
                    out.write(((n.toLong() ushr shift) and 0xFF).toInt())
                }
            }
        }
        out.write(payload)
        return out.toByteArray()
    }
}

/**
 * 跨语言外部视频合成注入服务端（TCP :10020）：
 * 帧格式：[u32 BE magic=0x57435631 "WCV1"][u32 BE metaLen][u32 BE jpegLen][UTF-8 JSON meta][JPEG bytes]
 * JSON meta 示例: {"layerId":"ext_py","title":"Python流","x":320,"y":48,"width":640,"height":384,"zIndex":25,"alpha":1.0,"cornerRadius":12}
 */
class ExternalVideoTcpServer(
    private val port: Int = 10020,
    private val bindHost: String = "127.0.0.1",
    private val onFrame: (spec: LayerSpec, jpegBytes: ByteArray) -> Unit,
    private val onLayerClosed: (layerId: String) -> Unit,
    private val onLog: (String, String) -> Unit,
) {
    companion object {
        const val MAGIC_WCV1 = 0x57435631
    }

    private val running = AtomicBoolean(false)
    private val exec = Executors.newCachedThreadPool()
    @Volatile private var server: ServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        exec.execute {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindHost, port))
                }
                server = srv
                onLog("ok", "跨语言视频注入服务已启动: tcp://$bindHost:$port (WCV1)")
                while (running.get()) {
                    val sock = srv.accept()
                    exec.execute { handleClient(sock) }
                }
            } catch (e: Exception) {
                if (running.get()) onLog("warn", "跨语言视频注入服务异常: ${e.message}")
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
    }

    private fun handleClient(sock: Socket) {
        var lastLayerId: String? = null
        try {
            val dis = DataInputStream(BufferedInputStream(sock.getInputStream(), 128 * 1024))
            while (running.get() && !sock.isClosed) {
                val magic = dis.readInt()
                if (magic != MAGIC_WCV1) break
                val metaLen = dis.readInt()
                val jpegLen = dis.readInt()
                if (metaLen <= 0 || metaLen > 16384 || jpegLen < 0 || jpegLen > 512 * 1024) break
                val metaBytes = ByteArray(metaLen)
                dis.readFully(metaBytes)
                val jpegBytes = ByteArray(jpegLen)
                if (jpegLen > 0) dis.readFully(jpegBytes)

                val o = JSONObject(String(metaBytes, Charsets.UTF_8))
                val lid = o.optString("layerId", "tcp_${sock.port}")
                lastLayerId = lid
                if (jpegLen == 0) {
                    onLayerClosed(lid)
                } else {
                    val spec = LayerSpec(
                        layerId = lid,
                        clientPackage = "tcp://${sock.inetAddress.hostAddress}",
                        title = o.optString("title", lid),
                        x = o.optInt("x", 320),
                        y = o.optInt("y", 48),
                        width = o.optInt("width", 640),
                        height = o.optInt("height", 384),
                        zIndex = o.optInt("zIndex", 25),
                        alpha = o.optDouble("alpha", 1.0).toFloat().coerceIn(0f, 1f),
                        cornerRadius = o.optDouble("cornerRadius", 12.0).toFloat().coerceAtLeast(0f),
                        slotName = o.optString("slotName", ""),
                        visible = o.optBoolean("visible", true),
                    )
                    onFrame(spec, jpegBytes)
                }
            }
        } catch (_: Exception) {
        } finally {
            lastLayerId?.let { onLayerClosed(it) }
            runCatching { sock.close() }
        }
    }
}
