package org.wulingcluster.protocol

import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.StandardVehicleState

class DisplaySafetyTest {
    @Test
    fun heartbeatExpiryAndNewGeneration() {
        val clock = VehicleFreshness()
        val state = StandardVehicleState(uptimeMs = 900, speedKmh = 79)
        assertNull(clock.current(0))
        clock.publish(state, 0)
        val first = clock.current(1)!!
        clock.publish(state, 1500)
        clock.publish(state.copy(uptimeMs = 895), 1600)
        assertNotNull(clock.current(1799))
        assertNull(clock.current(1800))
        clock.publish(state.copy(uptimeMs = 2700, speedKmh = 0), 1801)
        assertEquals(0, clock.current(1801)!!.state.speedKmh)
        assertFalse(clock.accepts(first, 1801))
        val second = clock.current(1801)!!
        clock.reset()
        clock.publish(state, 1810)
        assertFalse(clock.accepts(second, 1811))
    }

    @Test
    fun wrapAndIdleHeartbeat() {
        val clock = VehicleFreshness()
        clock.publish(StandardVehicleState(uptimeMs = 0xfffffffeL), 0)
        clock.publish(StandardVehicleState(uptimeMs = 999), 1000)
        assertNotNull(clock.current(2000))
        clock.reset(keepTick = true)
        assertFalse(clock.advances(999))
        assertTrue(clock.advances(1000))
    }

    private fun connect(port: Int): Socket {
        repeat(100) {
            try {
                return Socket("127.0.0.1", port).apply { soTimeout = 2500 }
            } catch (_: java.net.ConnectException) {
                Thread.sleep(10)
            }
        }
        error("accept timeout")
    }

    private fun waitFor(test: () -> Boolean) {
        repeat(200) {
            if (test()) return
            Thread.sleep(10)
        }
        fail("expected transition did not occur")
    }

    private fun Socket.write(type: Int, seq: Int, bytes: ByteArray) {
        getOutputStream().write(Xg10Protocol.packFrame(type, seq, bytes))
    }

    private fun Socket.ack(request: Xg10Protocol.Frame) {
        val bytes = ByteArray(16)
        bytes[0] = request.msgType.toByte()
        write(Xg10Protocol.MSG_ACK, request.seq, bytes)
    }

    private fun Socket.vehicle(tick: Int) {
        val bb = ByteBuffer.allocate(184).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, tick)
        bb.put(8, 1)
        bb.putShort(12, 112)
        bb.putShort(14, 56)
        write(Xg10Protocol.MSG_VEHICLE_STATE, tick, bb.array())
    }

    @Test
    fun sameSocketReconfigureDropLateAckAndFallback() {
        val time = AtomicLong(1100)
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
                time::get,
            )
        val full = VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480)
        val pip = VideoWindow(ClusterOutputMode.OEM_PIP, 320, 48, 640, 384)
        adapter.start()
        try {
            connect(ports.first).use { video ->
                val input = DataInputStream(video.getInputStream())
                fun receive(type: Int) =
                    Xg10Protocol.readFrame(input).also { assertEquals(type, it.msgType) }
                val hello = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
                hello.putShort(0, 1280).putShort(2, 480).put(52, 1).put(53, 0x80.toByte())
                video.write(Xg10Protocol.MSG_HELLO_TELEMETRY, 1, hello.array())
                waitFor { adapter.currentLink().animDone }
                assertNull(adapter.currentSample())
                connect(ports.second).use { telemetry ->
                    telemetry.vehicle(100)
                    waitFor { adapter.currentSample() != null }
                    val sample = adapter.currentSample()!!
                    assertNull(adapter.prepareSession(full, sample))
                    val one = receive(Xg10Protocol.MSG_START_SESSION)
                    video.ack(one)
                    waitFor { adapter.currentLink().sessionReady }
                    assertEquals(one.seq, adapter.prepareSession(full, sample))
                    assertNull(adapter.prepareSession(pip, sample))
                    val stop = receive(Xg10Protocol.MSG_STOP_SESSION)
                    video.ack(one)
                    assertNull(adapter.prepareSession(pip, sample))
                    video.ack(stop)
                    waitFor {
                        adapter.prepareSession(pip, sample)
                        input.available() > 0
                    }
                    val two = receive(Xg10Protocol.MSG_START_SESSION)
                    video.ack(two)
                    waitFor { adapter.currentLink().sessionReady }
                    assertFalse(adapter.sendVideoFrame(one.seq, sample, ByteArray(256)))
                    assertFalse(adapter.keepAlive(one.seq, sample))
                    assertFalse(adapter.keepAlive(two.seq, sample))
                    val jpeg = ByteArray(256) { it.toByte() }
                    assertFalse(adapter.sendVideoFrame(two.seq, sample, jpeg, length = 300))
                    assertTrue(adapter.sendVideoFrame(two.seq, sample, jpeg, length = 217))
                    val first = receive(Xg10Protocol.MSG_VIDEO_MJPEG)
                    assertArrayEquals(jpeg.copyOf(217), first.payload)
                    assertEquals(Xg10Protocol.FLAG_WANT_ACK, first.flags)
                    assertFalse(adapter.keepAlive(two.seq, sample))
                    video.ack(first)
                    waitFor { adapter.keepAlive(two.seq, sample) }
                    val ping = receive(Xg10Protocol.MSG_PING)
                    assertEquals(0, ping.payload.size)
                    video.ack(ping)
                    time.addAndGet(1800)
                    assertFalse(adapter.keepAlive(two.seq, sample))
                    assertFalse(adapter.sendVideoFrame(two.seq, sample, ByteArray(256)))
                    video.ack(receive(Xg10Protocol.MSG_STOP_SESSION))
                    telemetry.vehicle(100)
                    assertNull(adapter.currentSample())
                    telemetry.vehicle(2100)
                    waitFor { adapter.currentSample() != null }
                    assertNull(adapter.prepareSession(full, sample))
                    waitFor {
                        adapter.prepareSession(full, adapter.currentSample()!!)
                        input.available() > 0
                    }
                    val three = receive(Xg10Protocol.MSG_START_SESSION)
                    video.ack(three)
                    waitFor { adapter.currentLink().sessionReady }
                }
                receive(Xg10Protocol.MSG_STOP_SESSION)
                assertNull(adapter.currentSample())
            }
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun blockedReceiverCannotHoldTelemetryMonitorOrKeepOldConnection() {
        val ports =
            ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        val adapter =
            F510sAdapter(
                ports.first,
                ports.second,
                object : VehicleAdapterListener {
                    override fun onLinkChanged(snapshot: ClusterLinkSnapshot) {}

                    override fun onVehicleState(state: StandardVehicleState) {}

                    override fun onPageKeyEvent(prevPage: Int, newPage: Int, direction: Int) {}

                    override fun onProtocolLog(level: String, message: String) {}
                },
            )
        adapter.start()
        try {
            connect(ports.first).use { video ->
                video.receiveBufferSize = 4096
                val input = DataInputStream(video.getInputStream())
                val hello = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
                hello.putShort(0, 1280).putShort(2, 480).put(52, 1).put(53, 0x80.toByte())
                video.write(Xg10Protocol.MSG_HELLO_TELEMETRY, 1, hello.array())
                waitFor { adapter.currentLink().animDone }
                connect(ports.second).use { telemetry ->
                    telemetry.vehicle(100)
                    waitFor { adapter.currentSample() != null }
                    val sample = adapter.currentSample()!!
                    adapter.prepareSession(
                        VideoWindow(ClusterOutputMode.FULL_THEME, 0, 0, 1280, 480),
                        sample,
                    )
                    val request = Xg10Protocol.readFrame(input)
                    video.ack(request)
                    waitFor { adapter.currentLink().sessionReady }
                    val bytes = ByteArray(Xg10Protocol.MAX_JPEG_BYTES)
                    val sender =
                        thread(isDaemon = true) {
                            while (adapter.sendVideoFrame(request.seq, sample, bytes)) {
                                /* fill TCP buffers */
                            }
                        }
                    Thread.sleep(150)
                    telemetry.vehicle(200)
                    waitFor { adapter.currentSample()?.state?.uptimeMs == 200L }
                    assertTrue(
                        "10011 must advance before a blocked 10010 writer times out",
                        sender.isAlive,
                    )
                    sender.join(2200)
                    assertFalse("write timeout must release the sender", sender.isAlive)
                    waitFor { !adapter.currentLink().port10010Connected }
                    assertFalse(adapter.keepAlive(request.seq, sample))
                }
            }
        } finally {
            adapter.stop()
        }
    }
}
