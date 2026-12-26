package org.wulingcluster.hub.flyscreen

import org.wulingcluster.sdk.FlyFrameProfile
import org.wulingcluster.sdk.L31Constants
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 高德 9.5 原生 1002 飞屏守护与宿主之间的协议常量及纯函数工具。
 * 帧头严格为 24B 小端序：magic(4B) + gen(4B) + seq(4B) + payloadLen(4B) + capturedElapsedNs(8B)。
 */
object FlyScreenProtocol {
    const val LINE_PREFIX = "@@LF_FLY@@ "
    const val AMAP_PACKAGE = "com.autonavi.amapauto"

    const val KEY_TYPE_EXTSCREEN = 10116
    const val EXTSCREEN_ACTION = "AUTONAVI_STANDARD_BROADCAST_RECV"
    const val EXTSCREEN_OPERATE_START = 0
    const val EXTSCREEN_OPERATE_STOP = 1
    const val EXTSCREEN_WINDOW_INFO = 1002
    const val EXTSCREEN_MODE_INFO = 1
    const val EXTSCREEN_MODE_FALLBACK = 0

    const val AUTH_TOKEN_BYTES = 32
    const val AUTH_TOKEN_HEX_LEN = AUTH_TOKEN_BYTES * 2

    const val FRAME_MAGIC = L31Constants.FLY_FRAME_MAGIC_V2
    const val FRAME_HEADER_BYTES = L31Constants.FLY_FRAME_HEADER_BYTES
    const val FRAME_PAYLOAD_BYTES = L31Constants.MAP_RGBA_BYTES
    const val MAX_FRAME_PAYLOAD_BYTES = L31Constants.FULLSCREEN_MAP_RGBA_BYTES
    const val MAX_CMD_LINE_BYTES = 64

    const val SRC_W = L31Constants.MAP_SRC_W
    const val SRC_H = L31Constants.MAP_SRC_H
    const val CROP_X = L31Constants.MAP_CROP_X
    const val CROP_Y = L31Constants.MAP_CROP_Y
    const val CROP_W = L31Constants.MAP_CROP_W
    const val CROP_H = L31Constants.MAP_CROP_H
    const val DST_W = L31Constants.MAP_VIEWPORT_W
    const val DST_H = L31Constants.MAP_VIEWPORT_H
    const val VD_DPI = 160
    const val VD_NAME = "wuling_l31_fly_1002"
    const val VD_MOCK_OFFSET_KEY = "VIRTUAL_DISPLAY_MOCK_OFFSET"

    const val SHELL_UID = 2000
    const val SHELL_PACKAGE_NAME = "com.android.shell"

    const val DEFAULT_MIN_INTERVAL_NS = 83_333_333L // ~12fps
    const val AMAP_COLD_START_WAKE_DELAY_MS = 4_000L
    const val WAKE_STEP2_DELAY_MS = 2_000L
    const val WAKE_STEP3_DELAY_MS = 4_000L
    const val WAKE_ROUND_TIMEOUT_MS = 7_000L
    const val STALE_FRAME_TIMEOUT_MS = 5_000L
    const val LIVE_MIN_FRAMES = 2
    const val LIVE_CONFIRM_FRAMES = 3
    const val MAX_START_ATTEMPTS = 3
    val BACKOFF_DELAYS_MS = longArrayOf(3_000L, 10_000L)
    val STALE_WAKE_BACKOFF_MS = longArrayOf(3_000L, 10_000L)

    private const val HEX_DIGITS = "0123456789abcdef"
    private const val ALPHA_OPAQUE: Byte = 0xFF.toByte()

    init {
        require(CROP_W > 0 && CROP_H > 0 && DST_W > 0 && DST_H > 0) {
            "crop/dst size must be positive"
        }
        require(
            CROP_W * 2 == DST_W * 3 &&
                CROP_H * 2 == DST_H * 3 &&
                CROP_W % 3 == 0 &&
                CROP_H % 3 == 0,
        ) {
            "crop->dst must be exact 3:2: (${CROP_W}x$CROP_H) -> (${DST_W}x$DST_H)"
        }
        require(MAX_FRAME_PAYLOAD_BYTES == FlyFrameProfile.FULL_1280X480.payloadBytes) {
            "max payload mismatch"
        }
        for (profile in FlyFrameProfile.values()) {
            require(
                profile.cropW > 0 && profile.cropH > 0 && profile.dstW > 0 && profile.dstH > 0 &&
                    profile.cropW * 2 == profile.dstW * 3 &&
                    profile.cropH * 2 == profile.dstH * 3 &&
                    profile.cropW % 3 == 0 && profile.cropH % 3 == 0,
            ) {
                "profile ${profile.name} crop->dst must be exact 3:2"
            }
        }
    }

    /** 复用线程本地三行滑动缓冲，供调用方传入不足三行的 rowScratch 时回退使用。 */
    private val localThreeRowScratch = ThreadLocal<ByteArray>()

    data class FrameHeader(
        val gen: Int,
        val seq: Int,
        val payloadLen: Int,
        val capturedElapsedNs: Long,
    )

    fun encodeHexToken(token: ByteArray): String {
        require(token.size == AUTH_TOKEN_BYTES) { "token must be $AUTH_TOKEN_BYTES bytes" }
        val hex = CharArray(AUTH_TOKEN_HEX_LEN)
        for (i in token.indices) {
            val v = token[i].toInt() and 0xFF
            hex[i * 2] = HEX_DIGITS[v ushr 4]
            hex[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(hex)
    }

    fun decodeHexToken(hex: String): ByteArray? {
        if (hex.length != AUTH_TOKEN_HEX_LEN) return null
        val out = ByteArray(AUTH_TOKEN_BYTES)
        for (i in 0 until AUTH_TOKEN_BYTES) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun encodeFrameHeader(
        gen: Int,
        seq: Int,
        payloadLen: Int,
        capturedElapsedNs: Long,
    ): ByteArray {
        val out = ByteArray(FRAME_HEADER_BYTES)
        writeFrameHeader(out, gen, seq, payloadLen, capturedElapsedNs)
        return out
    }

    fun writeFrameHeader(
        out: ByteArray,
        gen: Int,
        seq: Int,
        payloadLen: Int,
        capturedElapsedNs: Long,
    ) {
        require(out.size >= FRAME_HEADER_BYTES) { "header buffer too small" }
        val bb = ByteBuffer.wrap(out, 0, FRAME_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(FRAME_MAGIC)
        bb.putInt(gen)
        bb.putInt(seq)
        bb.putInt(payloadLen)
        bb.putLong(capturedElapsedNs)
    }

    /** 仅校验协议结构合法性（不限制 gen），载荷长度按 FlyFrameProfile 白名单放行。 */
    fun parseFrameHeader(hdr: ByteArray): FrameHeader? {
        if (hdr.size != FRAME_HEADER_BYTES) return null
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        if (magic != FRAME_MAGIC) return null
        val gen = bb.int
        val seq = bb.int
        val payloadLen = bb.int
        val capturedElapsedNs = bb.long
        if (gen <= 0 || seq <= 0 ||
            FlyFrameProfile.fromPayloadBytes(payloadLen) == null ||
            capturedElapsedNs < 0L
        ) {
            return null
        }
        return FrameHeader(gen, seq, payloadLen, capturedElapsedNs)
    }

    /** 格式化热切档位控制命令（ASCII 单行以 LF 结尾）。 */
    fun formatProfileCommand(profile: FlyFrameProfile): String = "MODE ${profile.wireToken}\n"

    /** 严格解析热切档位命令：仅接受精确 ASCII "MODE EMBED" / "MODE FULL"，超长或非法字符返回 null。 */
    fun parseProfileCommand(line: String): FlyFrameProfile? {
        if (line.isEmpty() || line.length > MAX_CMD_LINE_BYTES) return null
        for (i in line.indices) {
            if (line[i].code !in 0x20..0x7E) return null
        }
        return when (line) {
            "MODE ${FlyFrameProfile.EMBED_496X288.wireToken}" -> FlyFrameProfile.EMBED_496X288
            "MODE ${FlyFrameProfile.FULL_1280X480.wireToken}" -> FlyFrameProfile.FULL_1280X480
            else -> null
        }
    }

    /** 严格校验协议结构与当前会话代际，旧代/错代直接返回 null。 */
    fun decodeFrameHeader(hdr: ByteArray, expectedGen: Int): FrameHeader? {
        if (expectedGen <= 0) return null
        val parsed = parseFrameHeader(hdr) ?: return null
        return if (parsed.gen == expectedGen) parsed else null
    }

    /**
     * 直接从 Image.Plane buffer 将 [588, 180, 744, 432] 按精确 3:2 面积平均（INTER_AREA）裁缩至
     * 复用 RGBA 缓冲（496x288 = 571,392 B），输出 Alpha 固定 0xFF 防止半透像素渗底。
     * 严禁先复制整帧 1920x720；仅按 3 行滑动窗口读取裁切列段，零每帧分配。
     * 若调用方传入的 rowScratch 不足三行，自动复用线程本地三行缓冲以保持签名兼容。
     */
    fun cropAndDownscaleRgba(
        buffer: ByteBuffer,
        srcW: Int,
        srcH: Int,
        rowStride: Int,
        pixelStride: Int,
        dst: ByteArray,
        rowScratch: ByteArray,
    ): Boolean = cropAndDownscaleRgbaArea3to2(
        buffer = buffer,
        srcW = srcW,
        srcH = srcH,
        rowStride = rowStride,
        pixelStride = pixelStride,
        cropX = CROP_X,
        cropY = CROP_Y,
        cropW = CROP_W,
        cropH = CROP_H,
        dst = dst,
        dstW = DST_W,
        dstH = DST_H,
        rowScratch = rowScratch,
    )

    /**
     * 可复用的精确 3:2 RGBA 面积平均（INTER_AREA）裁缩：每 3x3 源像素块映射为 2x2 目标像素。
     * 按每 3 行源图读取裁切列段 singleRowBytes = (cropW - 1) * pixelStride + 4 至三行滑动缓冲
     * （当 rowScratch 不足 3 * singleRowBytes 时回退至 ThreadLocal 复用缓冲），输出 Alpha 恒为 0xFF。
     *
     * 权重（分母 9，四舍五入 +4）：
     * - 水平：h0(r) = 2*p(r,0) + p(r,1)，h1(r) = p(r,1) + 2*p(r,2)
     * - 垂直：(2*by, 2*bx) = (2*h0(0) + h0(1) + 4) / 9，其余三点对称。
     */
    fun cropAndDownscaleRgbaArea3to2(
        buffer: ByteBuffer,
        srcW: Int,
        srcH: Int,
        rowStride: Int,
        pixelStride: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        dst: ByteArray,
        dstW: Int,
        dstH: Int,
        rowScratch: ByteArray,
    ): Boolean {
        if (srcW <= 0 || srcH <= 0 || cropX < 0 || cropY < 0 ||
            cropW <= 0 || cropH <= 0 || dstW <= 0 || dstH <= 0
        ) {
            return false
        }
        if (cropX.toLong() + cropW.toLong() > srcW.toLong() ||
            cropY.toLong() + cropH.toLong() > srcH.toLong()
        ) {
            return false
        }
        if (cropW.toLong() * 2L != dstW.toLong() * 3L ||
            cropH.toLong() * 2L != dstH.toLong() * 3L ||
            cropW % 3 != 0 || cropH % 3 != 0
        ) {
            return false
        }
        if (pixelStride < 4) return false
        val rowStrideL = rowStride.toLong()
        if (rowStrideL < srcW.toLong() * pixelStride.toLong()) return false
        val dstBytesL = dstW.toLong() * dstH.toLong() * 4L
        if (dstBytesL <= 0L || dst.size.toLong() < dstBytesL) return false

        val srcXStartBytesL = cropX.toLong() * pixelStride.toLong()
        val singleRowBytesL = (cropW - 1).toLong() * pixelStride.toLong() + 4L
        if (singleRowBytesL <= 0L || singleRowBytesL > Int.MAX_VALUE / 3) return false
        val singleRowBytes = singleRowBytesL.toInt()
        val threeRowBytes = singleRowBytes * 3

        val limitL = buffer.limit().toLong()
        val firstRowOff = cropY.toLong() * rowStrideL + srcXStartBytesL
        val lastRowOff = (cropY + cropH - 1).toLong() * rowStrideL + srcXStartBytesL
        if (firstRowOff < 0L || lastRowOff < 0L ||
            firstRowOff + singleRowBytesL > limitL ||
            lastRowOff + singleRowBytesL > limitL
        ) {
            return false
        }

        val rowsBuf: ByteArray
        if (rowScratch.size >= threeRowBytes) {
            rowsBuf = rowScratch
        } else {
            var cached = localThreeRowScratch.get()
            if (cached == null || cached.size < threeRowBytes) {
                cached = ByteArray(threeRowBytes)
                localThreeRowScratch.set(cached)
            }
            rowsBuf = cached
        }

        val blocksX = dstW ushr 1
        val blocksY = dstH ushr 1
        val row1Base = singleRowBytes
        val row2Base = singleRowBytes * 2
        val dstRowBytes = dstW shl 2
        var dstRow0Off = 0

        for (by in 0 until blocksY) {
            val sy0 = cropY + by * 3
            val off0 = sy0.toLong() * rowStrideL + srcXStartBytesL
            buffer.position(off0.toInt())
            buffer.get(rowsBuf, 0, singleRowBytes)
            buffer.position((off0 + rowStrideL).toInt())
            buffer.get(rowsBuf, row1Base, singleRowBytes)
            buffer.position((off0 + rowStrideL * 2L).toInt())
            buffer.get(rowsBuf, row2Base, singleRowBytes)

            val dstRow1Off = dstRow0Off + dstRowBytes
            writeArea3to2RowPair(
                rowsBuf = rowsBuf,
                row1Base = row1Base,
                row2Base = row2Base,
                blocksX = blocksX,
                pixelStride = pixelStride,
                dst = dst,
                dstRow0Off = dstRow0Off,
                dstRow1Off = dstRow1Off,
            )
            dstRow0Off = dstRow1Off + dstRowBytes
        }
        return true
    }

    private fun writeArea3to2RowPair(
        rowsBuf: ByteArray,
        row1Base: Int,
        row2Base: Int,
        blocksX: Int,
        pixelStride: Int,
        dst: ByteArray,
        dstRow0Off: Int,
        dstRow1Off: Int,
    ) {
        val step = pixelStride
        val step2 = pixelStride shl 1
        val blockStep = pixelStride * 3
        var srcOff = 0
        var d0 = dstRow0Off
        var d1 = dstRow1Off
        for (bx in 0 until blocksX) {
            val p00 = srcOff
            val p01 = srcOff + step
            val p02 = srcOff + step2
            val p10 = row1Base + srcOff
            val p11 = p10 + step
            val p12 = p10 + step2
            val p20 = row2Base + srcOff
            val p21 = p20 + step
            val p22 = p20 + step2

            // R
            val hr00 = ((rowsBuf[p00].toInt() and 0xFF) shl 1) + (rowsBuf[p01].toInt() and 0xFF)
            val hr10 = (rowsBuf[p01].toInt() and 0xFF) + ((rowsBuf[p02].toInt() and 0xFF) shl 1)
            val hr01 = ((rowsBuf[p10].toInt() and 0xFF) shl 1) + (rowsBuf[p11].toInt() and 0xFF)
            val hr11 = (rowsBuf[p11].toInt() and 0xFF) + ((rowsBuf[p12].toInt() and 0xFF) shl 1)
            val hr02 = ((rowsBuf[p20].toInt() and 0xFF) shl 1) + (rowsBuf[p21].toInt() and 0xFF)
            val hr12 = (rowsBuf[p21].toInt() and 0xFF) + ((rowsBuf[p22].toInt() and 0xFF) shl 1)
            dst[d0] = (((hr00 shl 1) + hr01 + 4) / 9).toByte()
            dst[d0 + 4] = (((hr10 shl 1) + hr11 + 4) / 9).toByte()
            dst[d1] = ((hr01 + (hr02 shl 1) + 4) / 9).toByte()
            dst[d1 + 4] = ((hr11 + (hr12 shl 1) + 4) / 9).toByte()

            // G
            val hg00 = ((rowsBuf[p00 + 1].toInt() and 0xFF) shl 1) + (rowsBuf[p01 + 1].toInt() and 0xFF)
            val hg10 = (rowsBuf[p01 + 1].toInt() and 0xFF) + ((rowsBuf[p02 + 1].toInt() and 0xFF) shl 1)
            val hg01 = ((rowsBuf[p10 + 1].toInt() and 0xFF) shl 1) + (rowsBuf[p11 + 1].toInt() and 0xFF)
            val hg11 = (rowsBuf[p11 + 1].toInt() and 0xFF) + ((rowsBuf[p12 + 1].toInt() and 0xFF) shl 1)
            val hg02 = ((rowsBuf[p20 + 1].toInt() and 0xFF) shl 1) + (rowsBuf[p21 + 1].toInt() and 0xFF)
            val hg12 = (rowsBuf[p21 + 1].toInt() and 0xFF) + ((rowsBuf[p22 + 1].toInt() and 0xFF) shl 1)
            dst[d0 + 1] = (((hg00 shl 1) + hg01 + 4) / 9).toByte()
            dst[d0 + 5] = (((hg10 shl 1) + hg11 + 4) / 9).toByte()
            dst[d1 + 1] = ((hg01 + (hg02 shl 1) + 4) / 9).toByte()
            dst[d1 + 5] = ((hg11 + (hg12 shl 1) + 4) / 9).toByte()

            // B
            val hb00 = ((rowsBuf[p00 + 2].toInt() and 0xFF) shl 1) + (rowsBuf[p01 + 2].toInt() and 0xFF)
            val hb10 = (rowsBuf[p01 + 2].toInt() and 0xFF) + ((rowsBuf[p02 + 2].toInt() and 0xFF) shl 1)
            val hb01 = ((rowsBuf[p10 + 2].toInt() and 0xFF) shl 1) + (rowsBuf[p11 + 2].toInt() and 0xFF)
            val hb11 = (rowsBuf[p11 + 2].toInt() and 0xFF) + ((rowsBuf[p12 + 2].toInt() and 0xFF) shl 1)
            val hb02 = ((rowsBuf[p20 + 2].toInt() and 0xFF) shl 1) + (rowsBuf[p21 + 2].toInt() and 0xFF)
            val hb12 = (rowsBuf[p21 + 2].toInt() and 0xFF) + ((rowsBuf[p22 + 2].toInt() and 0xFF) shl 1)
            dst[d0 + 2] = (((hb00 shl 1) + hb01 + 4) / 9).toByte()
            dst[d0 + 6] = (((hb10 shl 1) + hb11 + 4) / 9).toByte()
            dst[d1 + 2] = ((hb01 + (hb02 shl 1) + 4) / 9).toByte()
            dst[d1 + 6] = ((hb11 + (hb12 shl 1) + 4) / 9).toByte()

            dst[d0 + 3] = ALPHA_OPAQUE
            dst[d0 + 7] = ALPHA_OPAQUE
            dst[d1 + 3] = ALPHA_OPAQUE
            dst[d1 + 7] = ALPHA_OPAQUE

            srcOff += blockStep
            d0 += 8
            d1 += 8
        }
    }

    /**
     * 精确匹配高德主进程 com.autonavi.amapauto，排除 :push / :locationservice 等子进程与 grep 行。
     * 同时兼容 `ps -A -o NAME` 纯名称行与标准 `ps -A` 多列输出。
     */
    fun isAmapMainProcessRunning(psOutput: String): Boolean {
        if (psOutput.isBlank()) return false
        val lines = psOutput.lineSequence()
        for (rawLine in lines) {
            val line = rawLine.replace("\r", "").trim()
            if (line.isEmpty() || line == "NAME" || line == "CMD") continue
            if (line == AMAP_PACKAGE) return true
            if (line.startsWith(AMAP_PACKAGE)) continue
            if (line.contains("grep")) continue

            val tokens = line.split(Regex("\\s+"))
            if (tokens.size < 2) continue
            val first = tokens[0]
            if (first == "USER" || first == "UID" || first == "PID") continue
            if (first.contains('/') || first == "sh" || first == "echo" || first == "app_process") continue
            if (tokens.last() == AMAP_PACKAGE) {
                return true
            }
        }
        return false
    }

    fun parseKvLine(rawLine: String): Pair<String, Map<String, String>>? {
        if (!rawLine.startsWith(LINE_PREFIX)) return null
        val body = rawLine.substring(LINE_PREFIX.length).trim()
        if (body.isEmpty()) return null
        val parts = body.split(Regex("\\s+"))
        val verb = parts[0]
        val kv = LinkedHashMap<String, String>()
        for (i in 1 until parts.size) {
            val eq = parts[i].indexOf('=')
            if (eq > 0) {
                kv[parts[i].substring(0, eq)] = parts[i].substring(eq + 1)
            }
        }
        return verb to kv
    }

    fun sanitizeToken(raw: String?): String {
        if (raw.isNullOrBlank()) return "unknown"
        return raw.replace('\n', '_').replace('\r', '_').replace(' ', '_')
    }
}
