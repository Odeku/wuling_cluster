package org.wulingcluster.protocol

import java.io.DataInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.wulingcluster.sdk.StandardVehicleState

object Xg10Protocol {
    const val MAGIC = 0x30314758
    const val VERSION = 1
    const val HDR_SIZE = 20

    const val MSG_HELLO_TELEMETRY = 0x01
    const val MSG_VEHICLE_STATE = 0x02
    const val MSG_DEVICE_INFO = 0x03 // 可选未来多车型扩展消息（向后兼容 V1.15）
    const val MSG_START_SESSION = 0x10
    const val MSG_STOP_SESSION = 0x11
    const val MSG_PING = 0x12
    const val MSG_SET_GATE = 0x14
    const val MSG_CAPTURE_REQ = 0x15
    const val MSG_VIDEO_MJPEG = 0x21
    const val MSG_ACK = 0x81
    const val MSG_CAPTURE_DATA = 0x82

    const val FLAG_WANT_ACK = 0x0004
    const val SET_GATE_MAGIC = 0x00CCFFEE
    const val CAP_FB_CAPTURE = 0x80
    const val CAPTURE_CHUNK_ROWS = 4
    const val CAPTURE_TOTAL_CHUNKS = 120
    const val CAPTURE_FLAG_REFRESHED = 0x0001

    const val ERR_OK = 0
    const val ERR_UNSUPPORTED = 2
    const val ERR_BUSY = 3
    const val ERR_NO_SESSION = 4
    const val ERR_BAD_FRAME = 7
    const val ERR_DECODE_FAIL = 8
    const val ERR_VBUF_BUSY = 9
    const val ERR_DISALLOWED = 10

    const val MAX_JPEG_BYTES = 393_216

    // 制动系统故障红位（18/19/31）与黄位（30）掩码
    const val BRAKE_RED_MASK = (1L shl 18) or (1L shl 19) or (1L shl 31)
    const val BRAKE_YELLOW_MASK = 1L shl 30
    const val BRAKE_ANY_MASK = BRAKE_RED_MASK or BRAKE_YELLOW_MASK

    data class Frame(
        val msgType: Int,
        val flags: Int,
        val seq: Int,
        val payload: ByteArray,
    )

    data class Telemetry(
        val screenW: Int,
        val screenH: Int,
        val caps: Int,
        val freeHeap: Long,
        val minEverHeap: Long,
        val uptimeMs: Long,
        val reconnects: Long,
        val decodedFrames: Long,
        val animDone: Boolean,
        val videoState: Int,
        val curPage: Int,
        val allowDisp: Boolean,
        val errFrames: Int,
    )

    data class Ack(
        val reqType: Int,
        val errCode: Int,
        val freeHeap: Long,
        val uptimeMs: Long,
    )

    data class LampBit(val key: String, val label: String, val word: Int, val bit: Int, val critical: Boolean)

    val F510S_LAMP_TABLE: List<LampBit> = listOf(
        // Word 1: pkt10[+0x08]
        LampBit("side_marker", "示廓灯", 1, 1, false),
        LampBit("low_beam", "近光灯", 1, 2, false),
        LampBit("high_beam", "远光灯", 1, 3, false),
        LampBit("rear_fog", "后雾灯", 1, 4, false),
        LampBit("front_fog", "前雾灯", 1, 5, false),
        LampBit("turn_left", "左转向灯", 1, 6, false),
        LampBit("turn_right", "右转向灯", 1, 7, false),
        LampBit("door_open", "车门未关", 1, 8, true),
        LampBit("hood_open", "前机盖未关", 1, 9, true),
        LampBit("trunk_open", "尾门未关", 1, 10, true),
        LampBit("charging_line", "充电枪已连", 1, 11, false),
        LampBit("charging_status", "充电中", 1, 12, false),
        LampBit("soc_low", "低电量告警", 1, 13, false),
        LampBit("batt_12v_fault", "12V蓄电池故障", 1, 14, true),
        LampBit("batt_heat", "电池加热", 1, 15, false),
        LampBit("power_recycle", "能量回收", 1, 16, false),
        LampBit("epb_work", "电子手刹驻车", 1, 20, false),
        LampBit("epb_fault", "电子手刹故障", 1, 21, true),
        LampBit("avh_work", "自动驻车工作", 1, 22, false),
        LampBit("avh_fault", "自动驻车故障", 1, 23, true),
        LampBit("power_limit", "动力功率受限", 1, 24, true),
        LampBit("insulated_fault", "整车绝缘故障", 1, 25, true),
        LampBit("evp_fault", "电子真空泵故障", 1, 26, true),
        LampBit("eps_fault", "转向助力故障", 1, 27, true),
        LampBit("tire_pressure", "胎压异常总灯", 1, 28, true),
        LampBit("abs_fault", "ABS故障", 1, 29, true),
        LampBit("brake_system", "制动系统故障", 1, 30, true),
        // Word 2: pkt10[+0x0C]
        LampBit("thermal_runaway", "电池热失控", 2, 0, true),
        LampBit("motor_overheat", "电机过热", 2, 1, true),
        LampBit("vehicle_fault", "整车系统故障", 2, 2, true),
        LampBit("airbag", "安全气囊故障", 2, 3, true),
        LampBit("seat_belt", "主驾安全带", 2, 4, true),
        LampBit("seat_belt2", "副驾安全带", 2, 5, true),
        LampBit("antitheft", "防盗认证", 2, 6, false),
        LampBit("lam_off", "车道辅助关闭", 2, 8, false),
        LampBit("esc_work", "ESC介入", 2, 9, false),
        LampBit("esc_off", "ESC关闭", 2, 10, false),
        LampBit("hv_ready", "READY高压就绪", 2, 11, false),
        LampBit("engine_fault", "发动机故障", 2, 12, true),
        LampBit("eng_oil_prs", "机油压力异常", 2, 13, true),
        LampBit("water_overheat", "冷却液过热", 2, 14, true),
        LampBit("gpf_warn", "颗粒捕捉器", 2, 15, false),
        LampBit("trans_mlf", "变速器故障", 2, 16, true),
        LampBit("hdc", "陡坡缓降", 2, 22, false), // 实际按 hdcState in 1..3 判亮
        // 多态扩展灯（pkt10[+0x60] low 3 bits）
        LampBit("adas_collision", "前碰撞预警", 0, 0, true), // 实际按 adasCollisionState in 1..6 判亮
    )

    fun packFrame(msgType: Int, seq: Int, payload: ByteArray = ByteArray(0), flags: Int = 0): ByteArray {
        val out = ByteArray(HDR_SIZE + payload.size)
        writeHeader(ByteBuffer.wrap(out), msgType, seq, payload.size, flags)
        payload.copyInto(out, HDR_SIZE)
        return out
    }

    internal fun writeHeader(bb: ByteBuffer, msgType: Int, seq: Int, length: Int, flags: Int) {
        bb.clear()
        bb.order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(MAGIC)
        bb.put(VERSION.toByte())
        bb.put(msgType.toByte())
        bb.putShort(flags.toShort())
        bb.putInt(seq)
        bb.putInt(length)
        bb.putInt(0)
    }

    fun packSetGate(enable: Boolean, playSplash: Boolean): ByteArray {
        val bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(SET_GATE_MAGIC)
        bb.put(if (enable) 1 else 0)
        bb.put(if (playSplash) 1 else 0)
        bb.putShort(0)
        return bb.array()
    }

    fun packStartSession(
        x: Int = 0,
        y: Int = 0,
        keepLayer1: Int = 0,
        l1Alpha: Int = 0,
        l0Alpha: Int = 0,
    ): ByteArray {
        val bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(x.toShort())
        bb.putShort(y.toShort())
        bb.put(keepLayer1.toByte())
        bb.put(l1Alpha.toByte())
        bb.put(l0Alpha.toByte())
        bb.put(0)
        bb.putInt(0)
        return bb.array()
    }

    fun readFrame(input: DataInputStream): Frame {
        val hdr = ByteArray(HDR_SIZE)
        input.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        val ver = bb.get().toInt() and 0xFF
        val msgType = bb.get().toInt() and 0xFF
        val flags = bb.short.toInt() and 0xFFFF
        val seq = bb.int
        val payloadLen = bb.int
        if (magic != MAGIC || ver != VERSION) {
            throw EOFException("Invalid XG10 header magic=0x${magic.toString(16)} ver=$ver")
        }
        if (payloadLen < 0 || payloadLen > MAX_JPEG_BYTES + 4096) {
            throw EOFException("Payload too large: $payloadLen")
        }
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) {
            input.readFully(payload)
        }
        return Frame(msgType, flags, seq, payload)
    }

    fun parseTelemetry(payload: ByteArray): Telemetry? {
        if (payload.size < 56) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val w = bb.short.toInt() and 0xFFFF
        val h = bb.short.toInt() and 0xFFFF
        val caps = bb.int
        val freeHeap = bb.int.toLong() and 0xFFFFFFFFL
        val minHeap = bb.int.toLong() and 0xFFFFFFFFL
        bb.int // allocCount
        bb.int // freeCount
        val uptimeMs = bb.int.toLong() and 0xFFFFFFFFL
        bb.int; bb.int; bb.int; bb.int // vbuf0/1
        val reconnects = bb.int.toLong() and 0xFFFFFFFFL
        val decodedFrames = bb.int.toLong() and 0xFFFFFFFFL
        val animDone = (bb.get().toInt() and 0xFF) != 0
        val activeMode = bb.get().toInt() and 0xFF
        val errFrames = bb.short.toInt() and 0xFFFF
        return Telemetry(
            screenW = w,
            screenH = h,
            caps = caps,
            freeHeap = freeHeap,
            minEverHeap = minHeap,
            uptimeMs = uptimeMs,
            reconnects = reconnects,
            decodedFrames = decodedFrames,
            animDone = animDone,
            videoState = activeMode and 0x03,
            curPage = (activeMode ushr 3) and 0x0F,
            allowDisp = ((activeMode ushr 7) and 0x01) != 0,
            errFrames = errFrames,
        )
    }

    fun parseAck(payload: ByteArray): Ack? {
        if (payload.size < 16) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val reqType = bb.get().toInt() and 0xFF
        val errCode = bb.get().toInt() and 0xFF
        bb.short // reserved
        val freeHeap = bb.int.toLong() and 0xFFFFFFFFL
        bb.int // minHeap
        val uptimeMs = bb.int.toLong() and 0xFFFFFFFFL
        return Ack(reqType, errCode, freeHeap, uptimeMs)
    }

    fun decodeActiveLamps(
        word1: Long,
        word2: Long,
        adasCollisionState: Int = 0,
        hdcState: Int = ((word2 ushr 22) and 0x03L).toInt(),
    ): Set<String> {
        val out = LinkedHashSet<String>(8)
        for (l in F510S_LAMP_TABLE) {
            val active =
                when (l.key) {
                    "brake_system" -> (word1 and BRAKE_ANY_MASK) != 0L
                    "hdc" -> hdcState in 1..3
                    "adas_collision" -> adasCollisionState in 1..6
                    "high_beam" -> ((word1 ushr 3) and 1L) != 0L
                    else -> {
                        val w = if (l.word == 1) word1 else word2
                        (w and (1L shl l.bit)) != 0L
                    }
                }
            if (active) out.add(l.key)
        }
        return out
    }

    /** 仅 7 项极端红警触发零防抖退让；seat_belt/seat_belt2/epb_work/door_open 等日常提示留在顶栏高亮显示。 */
    fun isSevereRedAlert(state: StandardVehicleState): Boolean =
        state.brakeRedActive ||
            state.adasCollisionState == 6 ||
            state.hasLamp("thermal_runaway") ||
            state.hasLamp("vehicle_fault") ||
            state.hasLamp("insulated_fault") ||
            state.hasLamp("airbag") ||
            state.hasLamp("motor_overheat")
}
