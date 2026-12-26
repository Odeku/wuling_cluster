package org.wulingcluster.hub.flyscreen

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher

/**
 * 纯 Kotlin 零第三方依赖 ADB 协议帧编解码（严格校验 magic 与 checksum）。
 */
internal object LocalAdb5557Protocol {
    const val HEADER_LEN = 24
    const val MAX_PAYLOAD_BYTES = 256 * 1024

    const val AUTH_TYPE_TOKEN = 1
    const val AUTH_TYPE_SIGNATURE = 2
    const val AUTH_TYPE_RSA_PUBLIC = 3

    const val CMD_AUTH = 0x48545541 // "AUTH"
    const val CMD_CNXN = 0x4E584E43 // "CNXN"
    const val CMD_OPEN = 0x4E45504F // "OPEN"
    const val CMD_OKAY = 0x59414B4F // "OKAY"
    const val CMD_CLSE = 0x45534C43 // "CLSE"
    const val CMD_WRTE = 0x45545257 // "WRTE"

    const val CONNECT_VERSION = 0x01000000
    const val CONNECT_MAXDATA = 15 * 1024
    private val CONNECT_PAYLOAD = "host::\u0000".toByteArray(StandardCharsets.UTF_8)

    data class Message(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    fun computeChecksum(payload: ByteArray): Int {
        var sum = 0
        for (b in payload) {
            sum += (b.toInt() and 0xFF)
        }
        return sum
    }

    fun encode(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = payload.size
        val out = ByteArray(HEADER_LEN + len)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(command)
        bb.putInt(arg0)
        bb.putInt(arg1)
        bb.putInt(len)
        bb.putInt(if (len > 0) computeChecksum(payload) else 0)
        bb.putInt(command xor -1)
        if (len > 0) {
            System.arraycopy(payload, 0, out, HEADER_LEN, len)
        }
        return out
    }

    fun encodeConnect(maxData: Int = CONNECT_MAXDATA): ByteArray =
        encode(CMD_CNXN, CONNECT_VERSION, maxData, CONNECT_PAYLOAD)

    fun encodeAuth(authType: Int, data: ByteArray): ByteArray =
        encode(CMD_AUTH, authType, 0, data)

    fun encodeOpen(localId: Int, destination: String): ByteArray {
        val raw = destination.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(raw.size + 1)
        System.arraycopy(raw, 0, payload, 0, raw.size)
        return encode(CMD_OPEN, localId, 0, payload)
    }

    fun encodeOkay(localId: Int, remoteId: Int): ByteArray =
        encode(CMD_OKAY, localId, remoteId)

    fun encodeWrite(localId: Int, remoteId: Int, data: ByteArray): ByteArray =
        encode(CMD_WRTE, localId, remoteId, data)

    fun encodeClose(localId: Int, remoteId: Int): ByteArray =
        encode(CMD_CLSE, localId, remoteId)

    fun readMessage(input: InputStream): Message {
        val hdr = ByteArray(HEADER_LEN)
        readFully(input, hdr, 0, HEADER_LEN)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        val checksum = bb.int
        val magic = bb.int
        if (magic != (cmd xor -1)) {
            throw IOException("ADB magic mismatch")
        }
        if (len < 0 || len > MAX_PAYLOAD_BYTES) {
            throw IOException("ADB payload length out of range: $len")
        }
        val payload = if (len > 0) {
            ByteArray(len).also { readFully(input, it, 0, len) }
        } else {
            ByteArray(0)
        }
        val actualSum = computeChecksum(payload)
        if (actualSum != checksum) {
            throw IOException("ADB checksum mismatch")
        }
        return Message(cmd, arg0, arg1, payload)
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, length: Int) {
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(buf, offset + readTotal, length - readTotal)
            if (n < 0) {
                throw EOFException("Unexpected EOF after $readTotal/$length bytes")
            }
            readTotal += n
        }
    }
}

/**
 * 懒加载 RSA-2048 ADB 密钥对（零日志输出，私钥文件收紧至属主读写）。
 */
internal class LocalAdb5557KeyPair(
    private val privateKey: PrivateKey,
    val publicKeyBytes: ByteArray,
) {
    fun signToken(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        cipher.update(SIGNATURE_PADDING)
        return cipher.doFinal(token)
    }

    companion object {
        private const val PUB_FILE = "flyscreen_adb_key.pub"
        private const val PRIV_FILE = "flyscreen_adb_key.pem"
        private const val KEY_BITS = 2048
        private const val KEY_WORDS = (KEY_BITS / 8) / 4

        fun loadOrCreate(keyDir: File): LocalAdb5557KeyPair {
            if (!keyDir.exists()) keyDir.mkdirs()
            val pubFile = File(keyDir, PUB_FILE)
            val privFile = File(keyDir, PRIV_FILE)
            if (!pubFile.isFile || !privFile.isFile) {
                generate(pubFile, privFile)
            }
            return read(pubFile, privFile)
        }

        private fun read(pubFile: File, privFile: File): LocalAdb5557KeyPair {
            val pubRaw = pubFile.readBytes()
            val pubWithNul = ByteArray(pubRaw.size + 1)
            System.arraycopy(pubRaw, 0, pubWithNul, 0, pubRaw.size)
            val pem = privFile.readText(StandardCharsets.UTF_8)
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace(Regex("\\s+"), "")
            val pkcs8 = Base64.getDecoder().decode(pem)
            val priv = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            return LocalAdb5557KeyPair(priv, pubWithNul)
        }

        private fun generate(pubFile: File, privFile: File) {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(KEY_BITS)
            val kp = kpg.genKeyPair()
            val adbPub = convertRsaPublicKeyToAdbFormat(kp.public as RSAPublicKey)
            val b64 = Base64.getEncoder()
            pubFile.writeText("${b64.encodeToString(adbPub)} wulinghub@localhost", StandardCharsets.UTF_8)
            privFile.writeText(
                "-----BEGIN PRIVATE KEY-----\n${b64.encodeToString(kp.private.encoded)}\n-----END PRIVATE KEY-----",
                StandardCharsets.UTF_8,
            )
            privFile.setReadable(false, false)
            privFile.setReadable(true, true)
            privFile.setWritable(false, false)
            privFile.setWritable(true, true)
        }

        private fun convertRsaPublicKeyToAdbFormat(pubkey: RSAPublicKey): ByteArray {
            val r32 = BigInteger.ZERO.setBit(32)
            var n = pubkey.modulus
            val r = BigInteger.ZERO.setBit(KEY_WORDS * 32)
            var rr = r.modPow(BigInteger.valueOf(2), n)
            val n0inv = n.remainder(r32).modInverse(r32)

            val myN = IntArray(KEY_WORDS)
            val myRr = IntArray(KEY_WORDS)
            for (i in 0 until KEY_WORDS) {
                var res = rr.divideAndRemainder(r32)
                rr = res[0]
                myRr[i] = res[1].toInt()
                res = n.divideAndRemainder(r32)
                n = res[0]
                myN[i] = res[1].toInt()
            }
            val bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(KEY_WORDS)
            bb.putInt(n0inv.negate().toInt())
            for (i in myN) bb.putInt(i)
            for (i in myRr) bb.putInt(i)
            bb.putInt(pubkey.publicExponent.toInt())
            return bb.array()
        }

        // SHA-1 PKCS#1 v1.5 236 字节填充（对齐标准 ADB AUTH 签名格式）
        private val SIGNATURE_PADDING = byteArrayOf(
            0x00, 0x01, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x00, 0x30, 0x21, 0x30,
            0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )
    }
}

/**
 * 双向 ADB 流（关闭时发 CLSE 触发远端守护 stdin EOF 安全退出）。
 */
class Adb5557Stream internal constructor(
    private val localId: Int,
    private val transport: Adb5557Transport,
) : AutoCloseable {
    private val lock = Object()
    private val inQueue = ArrayDeque<ByteArray>()
    private val lineBuf = ByteArrayOutputStream(256)

    private var closedByError = false

    @Volatile internal var remoteId: Int = 0
    @Volatile private var opened = false
    @Volatile private var openFailed = false
    @Volatile private var canWrite = false
    @Volatile private var closed = false
    private val localCloseSent = AtomicBoolean(false)

    internal fun onOpenOkay(rid: Int) {
        synchronized(lock) {
            remoteId = rid
            opened = true
            canWrite = true
            lock.notifyAll()
        }
    }

    internal fun onWriteOkay() {
        synchronized(lock) {
            canWrite = true
            lock.notifyAll()
        }
    }

    internal fun onIncomingData(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            inQueue.addLast(bytes)
            lock.notifyAll()
        }
    }

    internal fun onRemoteClose(isError: Boolean = false) {
        synchronized(lock) {
            if (!opened) openFailed = true
            if (isError) closedByError = true
            closed = true
            canWrite = false
            lock.notifyAll()
        }
    }

    internal fun awaitOpen(timeoutMs: Long): Boolean {
        val deadline = nowMs() + timeoutMs
        synchronized(lock) {
            while (!opened && !openFailed && !closed) {
                val rem = deadline - nowMs()
                if (rem <= 0L) return false
                runCatching { lock.wait(rem) }
            }
            return opened && !openFailed
        }
    }

    fun isClosed(): Boolean = synchronized(lock) { closed }

    fun writeLine(line: String, timeoutMs: Long = 3_000L): Boolean {
        val data = "$line\n".toByteArray(StandardCharsets.UTF_8)
        return writeBytes(data, timeoutMs)
    }

    fun writeBytes(data: ByteArray, timeoutMs: Long = 3_000L): Boolean {
        val maxChunk = (transport.maxPayload - 128).coerceAtLeast(256)
        val deadline = nowMs() + timeoutMs
        var off = 0
        while (off < data.size) {
            val rid: Int
            synchronized(lock) {
                while (!canWrite && !closed) {
                    val rem = deadline - nowMs()
                    if (rem <= 0L) return false
                    runCatching { lock.wait(rem) }
                }
                if (closed || !opened) return false
                canWrite = false
                rid = remoteId
            }
            val len = minOf(maxChunk, data.size - off)
            val chunk = if (off == 0 && len == data.size) data else data.copyOfRange(off, off + len)
            if (!transport.sendRaw(LocalAdb5557Protocol.encodeWrite(localId, rid, chunk))) {
                return false
            }
            off += len
        }
        return true
    }

    fun readLine(timeoutMs: Long = 0L): String? {
        val deadline = if (timeoutMs > 0L) nowMs() + timeoutMs else Long.MAX_VALUE
        synchronized(lock) {
            while (true) {
                val existing = extractLineLocked()
                if (existing != null) return existing
                if (inQueue.isNotEmpty()) {
                    lineBuf.write(inQueue.removeFirst())
                    continue
                }
                if (closed) {
                    if (lineBuf.size() > 0 && !closedByError) {
                        val tail = decodeTrimmedCr(lineBuf.toByteArray())
                        lineBuf.reset()
                        return tail
                    }
                    if (closedByError) {
                        throw IOException("ADB stream closed abnormally")
                    }
                    return null
                }
                val rem = if (deadline == Long.MAX_VALUE) 0L else deadline - nowMs()
                if (deadline != Long.MAX_VALUE && rem <= 0L) {
                    throw SocketTimeoutException("ADB stream readLine timeout")
                }
                runCatching {
                    if (deadline == Long.MAX_VALUE) lock.wait() else lock.wait(rem)
                }
            }
        }
    }

    fun readAllUntilClose(timeoutMs: Long): String {
        val deadline = nowMs() + timeoutMs
        val total = ByteArrayOutputStream(1024)
        synchronized(lock) {
            if (lineBuf.size() > 0) {
                total.write(lineBuf.toByteArray())
                lineBuf.reset()
            }
            while (true) {
                while (inQueue.isNotEmpty()) {
                    total.write(inQueue.removeFirst())
                }
                if (closed) {
                    if (closedByError) {
                        throw IOException("ADB stream closed abnormally before EOF")
                    }
                    break
                }
                val rem = deadline - nowMs()
                if (rem <= 0L) {
                    throw SocketTimeoutException("ADB stream readAllUntilClose timeout after ${timeoutMs}ms")
                }
                runCatching { lock.wait(rem) }
            }
        }
        return total.toString(StandardCharsets.UTF_8.name()).replace("\r", "")
    }

    private fun extractLineLocked(): String? {
        if (lineBuf.size() == 0) return null
        val bytes = lineBuf.toByteArray()
        val nlIdx = bytes.indexOf('\n'.code.toByte())
        if (nlIdx < 0) return null
        val line = decodeTrimmedCr(bytes.copyOfRange(0, nlIdx))
        lineBuf.reset()
        if (nlIdx + 1 < bytes.size) {
            lineBuf.write(bytes, nlIdx + 1, bytes.size - nlIdx - 1)
        }
        return line
    }

    private fun decodeTrimmedCr(raw: ByteArray): String {
        val end = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
        return String(raw, 0, end, StandardCharsets.UTF_8)
    }

    override fun close() {
        val rid: Int
        synchronized(lock) {
            rid = remoteId
            closed = true
            canWrite = false
            lock.notifyAll()
        }
        transport.removeStream(localId)
        if (localCloseSent.compareAndSet(false, true) && rid != 0) {
            transport.sendRaw(LocalAdb5557Protocol.encodeClose(localId, rid))
        }
    }

    private fun nowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
}

internal class Adb5557Transport(
    private val keyDir: File,
    connectTimeoutMs: Int,
    handshakeTimeoutMs: Long,
) : AutoCloseable {
    private val socket = Socket()
    private val input: BufferedInputStream
    private val output: BufferedOutputStream
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, Adb5557Stream>()
    @Volatile var maxPayload: Int = LocalAdb5557Protocol.CONNECT_MAXDATA
        private set

    init {
        socket.tcpNoDelay = true
        socket.connect(
            InetSocketAddress(LocalAdb5557Client.ADB_HOST, LocalAdb5557Client.ADB_PORT),
            connectTimeoutMs,
        )
        socket.soTimeout = handshakeTimeoutMs.toInt().coerceAtLeast(1000)
        input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        try {
            performHandshake(handshakeTimeoutMs)
            socket.soTimeout = 0
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        Thread({ readerLoop() }, "lf_fly_adb_rx").apply {
            isDaemon = true
            start()
        }
    }

    private fun performHandshake(timeoutMs: Long) {
        sendRawOrThrow(LocalAdb5557Protocol.encodeConnect(LocalAdb5557Protocol.CONNECT_MAXDATA))
        val deadline = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) + timeoutMs
        var authStep = 0
        var keyPair: LocalAdb5557KeyPair? = null
        while (true) {
            val rem = deadline - TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            if (rem <= 0L) throw SocketTimeoutException("ADB handshake timeout on 127.0.0.1:5557")
            socket.soTimeout = rem.toInt().coerceAtLeast(200)
            val msg = LocalAdb5557Protocol.readMessage(input)
            when (msg.command) {
                LocalAdb5557Protocol.CMD_CNXN -> {
                    val peerMax = msg.arg1
                    maxPayload = if (peerMax in 256..LocalAdb5557Protocol.CONNECT_MAXDATA) {
                        peerMax
                    } else {
                        LocalAdb5557Protocol.CONNECT_MAXDATA
                    }
                    return
                }
                LocalAdb5557Protocol.CMD_AUTH -> {
                    if (msg.arg0 != LocalAdb5557Protocol.AUTH_TYPE_TOKEN) {
                        throw IOException("Unexpected ADB AUTH type: ${msg.arg0}")
                    }
                    val kp = keyPair ?: LocalAdb5557KeyPair.loadOrCreate(keyDir).also { keyPair = it }
                    when (authStep) {
                        0 -> {
                            sendRawOrThrow(
                                LocalAdb5557Protocol.encodeAuth(
                                    LocalAdb5557Protocol.AUTH_TYPE_SIGNATURE,
                                    kp.signToken(msg.payload),
                                ),
                            )
                            authStep = 1
                        }
                        1 -> {
                            sendRawOrThrow(
                                LocalAdb5557Protocol.encodeAuth(
                                    LocalAdb5557Protocol.AUTH_TYPE_RSA_PUBLIC,
                                    kp.publicKeyBytes,
                                ),
                            )
                            authStep = 2
                        }
                        else -> Unit
                    }
                }
                else -> throw IOException("Unexpected ADB handshake command")
            }
        }
    }

    fun isAlive(): Boolean = !closed.get() && !socket.isClosed && socket.isConnected

    fun openStream(destination: String, timeoutMs: Long): Adb5557Stream? {
        if (!isAlive()) return null
        val localId = nextLocalId.getAndIncrement()
        val stream = Adb5557Stream(localId, this)
        streams[localId] = stream
        if (!sendRaw(LocalAdb5557Protocol.encodeOpen(localId, destination))) {
            streams.remove(localId)
            return null
        }
        if (!stream.awaitOpen(timeoutMs)) {
            streams.remove(localId)
            return null
        }
        return stream
    }

    internal fun removeStream(localId: Int) {
        streams.remove(localId)
    }

    internal fun sendRaw(bytes: ByteArray): Boolean {
        if (closed.get()) return false
        return try {
            sendRawOrThrow(bytes)
            true
        } catch (_: Throwable) {
            close()
            false
        }
    }

    private fun sendRawOrThrow(bytes: ByteArray) {
        synchronized(writeLock) {
            output.write(bytes, 0, bytes.size)
            output.flush()
        }
    }

    private fun readerLoop() {
        try {
            while (!closed.get()) {
                val msg = LocalAdb5557Protocol.readMessage(input)
                val localId = msg.arg1
                val remoteId = msg.arg0
                val stream = streams[localId]
                when (msg.command) {
                    LocalAdb5557Protocol.CMD_OKAY -> {
                        if (stream != null) {
                            if (stream.remoteId == 0) stream.onOpenOkay(remoteId)
                            else stream.onWriteOkay()
                        }
                    }
                    LocalAdb5557Protocol.CMD_WRTE -> {
                        if (stream != null) {
                            stream.onIncomingData(msg.payload)
                            sendRaw(LocalAdb5557Protocol.encodeOkay(localId, remoteId))
                        } else {
                            sendRaw(LocalAdb5557Protocol.encodeClose(localId, remoteId))
                        }
                    }
                    LocalAdb5557Protocol.CMD_CLSE -> {
                        stream?.onRemoteClose(isError = false)
                        streams.remove(localId)
                    }
                    else -> Unit
                }
            }
        } catch (_: Throwable) {
            // 连接断开或流异常
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        for (s in streams.values) {
            s.onRemoteClose(isError = true)
        }
        streams.clear()
    }
}

/**
 * 本机专用 ADB 客户端：仅允许连接 127.0.0.1:5557，彻底禁止 5555 回退且不输出任何密钥日志。
 */
class LocalAdb5557Client(
    private val keyDir: File,
    private val connectTimeoutMs: Int = 1_500,
    private val handshakeTimeoutMs: Long = 5_000L,
) {
    private val connLock = Any()
    @Volatile private var transport: Adb5557Transport? = null

    fun activeEndpoint(): String = "$ADB_HOST:$ADB_PORT"

    fun execCommand(cmd: String, timeoutMs: Long = 5_000L): String {
        val stream = openWithFallback(cmd, timeoutMs)
            ?: throw IOException("ADB command open failed on $ADB_HOST:$ADB_PORT")
        stream.use {
            return it.readAllUntilClose(timeoutMs)
        }
    }

    /**
     * 启动守护进程专用流：强制使用无 PTY 回显的 exec: 管道，禁止回退 shell: 以免回显 stdin 注入的随机 token。
     */
    fun openExecOnlyStream(cmd: String, timeoutMs: Long = 6_000L): Adb5557Stream {
        val t = ensureConnected()
        t.openStream("exec:$cmd", timeoutMs)?.let { return it }
        if (!t.isAlive()) {
            val retry = reconnect()
            retry.openStream("exec:$cmd", timeoutMs)?.let { return it }
        }
        throw IOException("ADB exec stream open failed on $ADB_HOST:$ADB_PORT")
    }

    fun close() {
        synchronized(connLock) {
            runCatching { transport?.close() }
            transport = null
        }
    }

    private fun openWithFallback(cmd: String, timeoutMs: Long): Adb5557Stream? {
        val t = ensureConnected()
        val execTimeout = minOf(timeoutMs, 2_500L)
        t.openStream("exec:$cmd", execTimeout)?.let { return it }
        if (!t.isAlive()) {
            val retry = reconnect()
            retry.openStream("exec:$cmd", execTimeout)?.let { return it }
            return retry.openStream("shell:$cmd", timeoutMs)
        }
        return t.openStream("shell:$cmd", timeoutMs)
    }

    private fun ensureConnected(): Adb5557Transport {
        synchronized(connLock) {
            val cur = transport
            if (cur != null && cur.isAlive()) return cur
            return connectLocked()
        }
    }

    private fun reconnect(): Adb5557Transport {
        synchronized(connLock) {
            runCatching { transport?.close() }
            transport = null
            return connectLocked()
        }
    }

    private fun connectLocked(): Adb5557Transport {
        val created = Adb5557Transport(keyDir, connectTimeoutMs, handshakeTimeoutMs)
        transport = created
        return created
    }

    companion object {
        const val ADB_HOST = "127.0.0.1"
        const val ADB_PORT = 5557
    }
}
