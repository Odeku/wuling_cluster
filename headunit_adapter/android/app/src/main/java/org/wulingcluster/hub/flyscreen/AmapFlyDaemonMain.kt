package org.wulingcluster.hub.flyscreen

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.MutableContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import org.wulingcluster.sdk.FlyFrameProfile
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStreamReader
import java.lang.reflect.Field
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * 专用高德 9.5 原生 1002 飞屏守护进程（运行于本机 app_process，最小权限）：
 * - 启动即降权至 uid/gid 2000，失败或最终 uid==0 立即 exitProcess(2)
 * - 32B hex 随机 token 仅经 stdin 首行注入，严禁命令行参数与日志输出
 * - 固定 1920x720@160dpi PUBLIC|PRESENTATION|OWN_CONTENT_ONLY（无 DESTROY_CONTENT_ON_REMOVAL）
 * - 砍掉 ATTACH/DETACH/RESIZE/任务栈搬迁，仅负责 12fps 限流裁缩推帧与安全回收
 */
@SuppressLint("PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "WrongConstant")
object AmapFlyDaemonMain {
    private const val VD_FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

    private const val SLOT_COUNT = 3
    private const val MIN_ALLOWED_INTERVAL_NS = 16_666_666L
    private const val MAX_ALLOWED_INTERVAL_NS = 1_000_000_000L

    private val shutdownStarted = AtomicBoolean(false)
    private val acceptingFrames = AtomicBoolean(true)
    private val running = AtomicBoolean(true)
    private val frameSeq = AtomicInteger(0)
    private val lastEmitNs = AtomicLong(0L)

    // 三缓冲按需懒扩容（最大 2,457,600 B），严格保证发送中与写入中的槽互不干扰
    private val frameLock = Object()
    private val slotBuffers = arrayOfNulls<ByteArray>(SLOT_COUNT)
    private val slotPayloadLen = IntArray(SLOT_COUNT)
    private val slotProfile = arrayOfNulls<FlyFrameProfile>(SLOT_COUNT)
    private val slotSeqs = IntArray(SLOT_COUNT)
    private val slotTimestamps = LongArray(SLOT_COUNT)
    private var latestSlot = -1
    private var sendingSlot = -1
    private var writingSlot = -1
    private var rowScratch = ByteArray(FlyScreenProtocol.CROP_W * 4)
    private val txHeaderBuf = ByteArray(FlyScreenProtocol.FRAME_HEADER_BYTES)

    @Volatile private var activeProfile: FlyFrameProfile = FlyFrameProfile.EMBED_496X288
    @Volatile private var currentGen = 1
    @Volatile private var minIntervalNs = FlyScreenProtocol.DEFAULT_MIN_INTERVAL_NS
    @Volatile private var expectedToken = ByteArray(0)
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var activeReader: ImageReader? = null
    @Volatile private var readerThread: HandlerThread? = null
    @Volatile private var readerHandler: Handler? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    @Volatile private var authClientServed = false

    @JvmStatic
    fun main(args: Array<String>) {
        // 第一优先级：强制降权至 shell(2000)，失败或仍为 root 立即退出
        dropToShellOrExit()

        val params = try {
            Params.parse(args)
        } catch (t: Throwable) {
            emitError("INIT", t.message ?: "bad_args")
            exitProcess(2)
        }
        currentGen = params.gen
        minIntervalNs = params.minIntervalNs
        activeProfile = params.profile

        val stdinReader = BufferedReader(InputStreamReader(System.`in`))
        val firstLine = try {
            stdinReader.readLine()
        } catch (_: Throwable) {
            null
        }
        val decodedToken = firstLine?.trim()?.let { FlyScreenProtocol.decodeHexToken(it) }
        if (decodedToken == null) {
            emitError("INIT", "invalid_stdin_token")
            exitProcess(3)
        }
        expectedToken = decodedToken

        Runtime.getRuntime().addShutdownHook(Thread({
            safeShutdown("shutdown_hook")
        }, "lf_fly_shutdown"))

        try {
            val shellContext = FlyShellWorkarounds.getShellPackageContextOrFallback()
            val dm = DisplayManager::class.java
                .getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }
                .newInstance(shellContext)

            val thread = HandlerThread("lf_fly_reader").apply { start() }
            readerThread = thread
            val handler = Handler(thread.looper)
            readerHandler = handler

            val reader = ImageReader.newInstance(
                FlyScreenProtocol.SRC_W,
                FlyScreenProtocol.SRC_H,
                PixelFormat.RGBA_8888,
                3,
            )
            reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
            activeReader = reader

            val vd = dm.createVirtualDisplay(
                FlyScreenProtocol.VD_NAME,
                FlyScreenProtocol.SRC_W,
                FlyScreenProtocol.SRC_H,
                params.dpi,
                reader.surface,
                VD_FLAGS,
            ) ?: throw IllegalStateException("createVirtualDisplay_null")
            virtualDisplay = vd

            val displayId = waitForDisplayId(vd)
            if (displayId <= 0) {
                throw IllegalStateException("display_id_invalid")
            }

            val port = startFrameServer()
            emitLine(
                "READY displayId=$displayId width=${FlyScreenProtocol.SRC_W} " +
                    "height=${FlyScreenProtocol.SRC_H} dpi=${params.dpi} port=$port " +
                    "gen=${params.gen} profile=${params.profile.wireToken}",
            )
            serveControlLoop(stdinReader)
            safeShutdown("stdin_eof_or_stop")
        } catch (t: Throwable) {
            emitError("DAEMON", "${t.javaClass.simpleName}:${t.message}")
            safeShutdown("fatal_error")
        }
    }

    private fun dropToShellOrExit() {
        val initialUid = try {
            Os.getuid()
        } catch (_: Throwable) {
            emitError("PRIV", "getuid_failed")
            exitProcess(2)
        }
        if (initialUid == 0) {
            try {
                @Suppress("DEPRECATION")
                Os.setgid(FlyScreenProtocol.SHELL_UID)
                @Suppress("DEPRECATION")
                Os.setuid(FlyScreenProtocol.SHELL_UID)
            } catch (t: Throwable) {
                emitError("PRIV", "drop_failed_${t.javaClass.simpleName}")
                exitProcess(2)
            }
        }
        val finalUid = try {
            Os.getuid()
        } catch (_: Throwable) {
            emitError("PRIV", "verify_uid_failed")
            exitProcess(2)
        }
        if (finalUid == 0) {
            emitError("PRIV", "still_root")
            exitProcess(2)
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val img = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            return
        } ?: return
        try {
            if (!acceptingFrames.get() || shutdownStarted.get()) return
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val prevNs = lastEmitNs.get()
            // 守护内提前限流：未到拍直接关闭，严禁先复制整帧
            if (prevNs > 0L && nowNs - prevNs < minIntervalNs) {
                return
            }
            val w = img.width
            val h = img.height
            if (w != FlyScreenProtocol.SRC_W || h != FlyScreenProtocol.SRC_H) return
            val plane = img.planes.firstOrNull() ?: return
            val buffer = plane.buffer ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride

            // 局部采样当前档位，确保本次裁缩与槽位元数据完全一致
            val profile = activeProfile
            val neededPayloadBytes = profile.payloadBytes
            val neededRowBytes = (profile.cropW - 1) * pixelStride + 4
            val neededThreeRowBytes = neededRowBytes * 3
            if (rowScratch.size < neededThreeRowBytes) {
                rowScratch = ByteArray(neededThreeRowBytes)
            }

            val writeSlot = acquireProducerSlot()
            if (writeSlot < 0) return
            var committed = false
            try {
                // 仅在必要时于锁外懒扩容至当前档位字节数，避免阻塞推帧线程
                var dst = synchronized(frameLock) { slotBuffers[writeSlot] }
                if (dst == null || dst.size < neededPayloadBytes) {
                    dst = ByteArray(neededPayloadBytes)
                }
                val ok = FlyScreenProtocol.cropAndDownscaleRgbaArea3to2(
                    buffer = buffer,
                    srcW = w,
                    srcH = h,
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    cropX = profile.cropX,
                    cropY = profile.cropY,
                    cropW = profile.cropW,
                    cropH = profile.cropH,
                    dst = dst,
                    dstW = profile.dstW,
                    dstH = profile.dstH,
                    rowScratch = rowScratch,
                )
                if (!ok) return

                lastEmitNs.set(nowNs)
                val seq = frameSeq.incrementAndGet()
                synchronized(frameLock) {
                    slotBuffers[writeSlot] = dst
                    slotPayloadLen[writeSlot] = neededPayloadBytes
                    slotProfile[writeSlot] = profile
                    slotSeqs[writeSlot] = seq
                    slotTimestamps[writeSlot] = nowNs
                    latestSlot = writeSlot
                    if (writingSlot == writeSlot) writingSlot = -1
                    committed = true
                    frameLock.notifyAll()
                }
            } finally {
                if (!committed) {
                    synchronized(frameLock) {
                        if (writingSlot == writeSlot) writingSlot = -1
                    }
                }
            }
        } catch (_: Throwable) {
            // 退出回收瞬间可能出现非法状态，安全忽略
        } finally {
            try {
                img.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun acquireProducerSlot(): Int {
        synchronized(frameLock) {
            for (i in 0 until SLOT_COUNT) {
                if (i != sendingSlot && i != latestSlot && i != writingSlot) {
                    writingSlot = i
                    return i
                }
            }
            return -1
        }
    }

    private fun startFrameServer(): Int {
        val srv = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        serverSocket = srv
        val boundPort = srv.localPort
        Thread({
            while (running.get() && !shutdownStarted.get()) {
                val sock = try {
                    srv.accept()
                } catch (_: Throwable) {
                    break
                }
                if (!verifyToken(sock)) {
                    runCatching { sock.close() }
                    continue
                }
                if (authClientServed) {
                    // 仅允许宿主单次控制连接，拒绝重复接入并关闭
                    runCatching { sock.close() }
                    continue
                }
                authClientServed = true
                sock.tcpNoDelay = true
                sock.soTimeout = 0
                activeClient = sock
                // 对已鉴权连接启动唯一命令读线程（逐字节限长读取 MODE 控制行）
                startClientCommandReader(sock)
                pushFramesLoop(sock)
                // 已鉴权客户端断开即视为控制断连，立即停采并释放 VD
                if (running.get() && !shutdownStarted.get()) {
                    safeShutdown("client_disconnected")
                }
                break
            }
        }, "lf_fly_tcp").apply { isDaemon = true }.start()
        return boundPort
    }

    private fun verifyToken(sock: Socket): Boolean {
        val buf = ByteArray(FlyScreenProtocol.AUTH_TOKEN_BYTES)
        return try {
            sock.soTimeout = 3000
            DataInputStream(sock.getInputStream()).readFully(buf)
            val matched = MessageDigest.isEqual(expectedToken, buf)
            if (matched) {
                // P0：鉴权成功后立即解除读取超时，防止空闲超过 3 秒误超时断连
                sock.soTimeout = 0
            }
            matched
        } catch (_: Throwable) {
            false
        } finally {
            buf.fill(0)
        }
    }

    private fun startClientCommandReader(sock: Socket) {
        Thread({
            val lineBuf = ByteArray(FlyScreenProtocol.MAX_CMD_LINE_BYTES)
            var len = 0
            var reason = "client_cmd_eof"
            try {
                val input = sock.getInputStream()
                while (running.get() && !shutdownStarted.get() && activeClient === sock && !sock.isClosed) {
                    val b = input.read()
                    if (b < 0) {
                        reason = "client_cmd_eof"
                        break
                    }
                    if (b == '\n'.code) {
                        if (len == 0) {
                            reason = "client_cmd_empty"
                            break
                        }
                        val line = String(lineBuf, 0, len, Charsets.US_ASCII)
                        len = 0
                        val nextProfile = FlyScreenProtocol.parseProfileCommand(line)
                        if (nextProfile == null) {
                            reason = "client_cmd_invalid"
                            break
                        }
                        // 重复 MODE 幂等，仅在档位变化时重置限流让新档首帧尽快发出
                        if (activeProfile != nextProfile) {
                            activeProfile = nextProfile
                            lastEmitNs.set(0L)
                            emitLine("MODE_ACK profile=${nextProfile.wireToken}")
                        }
                        continue
                    }
                    if (b !in 0x20..0x7E) {
                        reason = "client_cmd_illegal_byte"
                        break
                    }
                    // 单行总字节数（含 LF）严格 <= MAX_CMD_LINE_BYTES
                    if (len >= FlyScreenProtocol.MAX_CMD_LINE_BYTES - 1) {
                        reason = "client_cmd_too_long"
                        break
                    }
                    lineBuf[len++] = b.toByte()
                }
            } catch (_: Throwable) {
                reason = "client_cmd_io_error"
            } finally {
                runCatching { sock.close() }
                if (running.get() && !shutdownStarted.get()) {
                    safeShutdown(reason)
                }
            }
        }, "lf_fly_cmd").apply { isDaemon = true }.start()
    }

    private fun pushFramesLoop(sock: Socket) {
        try {
            val out = BufferedOutputStream(sock.outputStream, 128 * 1024)
            while (running.get() && !shutdownStarted.get()) {
                var slot = -1
                var seq = 0
                var capturedNs = 0L
                var payloadLen = 0
                var payload: ByteArray? = null
                synchronized(frameLock) {
                    while (latestSlot < 0 && running.get() && !shutdownStarted.get()) {
                        runCatching { frameLock.wait(200L) }
                    }
                    if (running.get() && !shutdownStarted.get() && latestSlot >= 0) {
                        val picked = latestSlot
                        val buf = slotBuffers[picked]
                        val len = slotPayloadLen[picked]
                        val prof = slotProfile[picked]
                        if (buf != null && prof != null && len == prof.payloadBytes && buf.size >= len) {
                            slot = picked
                            latestSlot = -1
                            sendingSlot = picked
                            seq = slotSeqs[picked]
                            capturedNs = slotTimestamps[picked]
                            payloadLen = len
                            payload = buf
                        } else {
                            latestSlot = -1
                        }
                    }
                }
                val framePayload = payload
                if (slot < 0 || framePayload == null) continue
                try {
                    if (!acceptingFrames.get()) continue
                    FlyScreenProtocol.writeFrameHeader(
                        out = txHeaderBuf,
                        gen = currentGen,
                        seq = seq,
                        payloadLen = payloadLen,
                        capturedElapsedNs = capturedNs,
                    )
                    out.write(txHeaderBuf)
                    out.write(framePayload, 0, payloadLen)
                    out.flush()
                } finally {
                    synchronized(frameLock) {
                        if (sendingSlot == slot) sendingSlot = -1
                    }
                }
            }
        } catch (_: Throwable) {
            // 宿主断连交由调用方触发 safeShutdown
        } finally {
            runCatching { sock.close() }
            if (activeClient === sock) activeClient = null
        }
    }

    private fun serveControlLoop(reader: BufferedReader) {
        while (running.get() && !shutdownStarted.get()) {
            val line = try {
                reader.readLine()
            } catch (_: Throwable) {
                break
            } ?: break
            val cmd = line.replace("\r", "").trim()
            if (cmd.isEmpty()) continue
            when (cmd) {
                "PING" -> emitLine("PONG")
                "STOP" -> {
                    emitLine("STOPPING")
                    break
                }
                else -> emitError(cmd.substringBefore(' '), "unsupported_cmd")
            }
        }
    }

    private fun safeShutdown(reason: String) {
        if (!shutdownStarted.compareAndSet(false, true)) return
        running.set(false)
        acceptingFrames.set(false)
        synchronized(frameLock) { frameLock.notifyAll() }

        runCatching { activeReader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { activeReader?.close() }
        activeReader = null
        runCatching { activeClient?.close() }
        activeClient = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { readerThread?.quitSafely() }
        expectedToken.fill(0)

        emitLine("EXIT reason=${FlyScreenProtocol.sanitizeToken(reason)}")
        if (reason != "shutdown_hook") {
            exitProcess(0)
        }
    }

    private fun waitForDisplayId(vd: VirtualDisplay): Int {
        repeat(40) {
            val id = vd.display?.displayId ?: 0
            if (id > 0) return id
            Thread.sleep(50L)
        }
        return 0
    }

    private fun emitLine(body: String) {
        try {
            synchronized(System.out) {
                System.out.println("${FlyScreenProtocol.LINE_PREFIX}$body")
                System.out.flush()
            }
        } catch (_: Throwable) {
        }
    }

    private fun emitError(cmd: String, reason: String) {
        emitLine("ERROR cmd=${FlyScreenProtocol.sanitizeToken(cmd)} reason=${FlyScreenProtocol.sanitizeToken(reason)}")
    }

    private data class Params(
        val gen: Int,
        val dpi: Int,
        val minIntervalNs: Long,
        val profile: FlyFrameProfile,
    ) {
        companion object {
            fun parse(args: Array<String>): Params {
                var gen = 1
                var dpi = FlyScreenProtocol.VD_DPI
                var intervalNs = FlyScreenProtocol.DEFAULT_MIN_INTERVAL_NS
                var profile = FlyFrameProfile.EMBED_496X288
                var i = 0
                while (i < args.size) {
                    val arg = args[i]
                    if (arg == "--profile") {
                        val value = args.getOrNull(i + 1)
                            ?: throw IllegalArgumentException("missing_profile")
                        profile = FlyFrameProfile.fromWireToken(value)
                            ?: throw IllegalArgumentException("bad_profile")
                        i += 2
                        continue
                    }
                    if (arg.startsWith("--profile=")) {
                        val value = arg.substring("--profile=".length)
                        profile = FlyFrameProfile.fromWireToken(value)
                            ?: throw IllegalArgumentException("bad_profile")
                        i++
                        continue
                    }
                    val eq = arg.indexOf('=')
                    if (eq <= 0) {
                        i++
                        continue
                    }
                    val key = arg.substring(0, eq)
                    val value = arg.substring(eq + 1)
                    when (key) {
                        "token" -> throw IllegalArgumentException("token_arg_forbidden")
                        "gen" -> {
                            gen = value.toIntOrNull()?.takeIf { it > 0 }
                                ?: throw IllegalArgumentException("bad_gen")
                        }
                        "dpi" -> {
                            dpi = value.toIntOrNull()?.takeIf { it in 80..640 }
                                ?: throw IllegalArgumentException("bad_dpi")
                        }
                        "minIntervalNs" -> {
                            intervalNs = value.toLongOrNull()
                                ?.takeIf { it in MIN_ALLOWED_INTERVAL_NS..MAX_ALLOWED_INTERVAL_NS }
                                ?: throw IllegalArgumentException("bad_interval")
                        }
                        else -> Unit
                    }
                    i++
                }
                return Params(gen, dpi, intervalNs, profile)
            }
        }
    }
}

@SuppressLint("PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi")
private object FlyShellWorkarounds {
    private var activityThreadClass: Class<*>? = null
    private var activityThread: Any? = null
    private var applied = false

    @Synchronized
    fun apply() {
        if (applied) return
        prepareMainLooper()
        if (!ensureActivityThreadReady()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            fillConfigurationController()
        }
        fillAppInfo()
        fillAppContext()
        applied = true
    }

    private fun prepareMainLooper() {
        if (Looper.myLooper() == null) {
            Looper.prepareMainLooper()
        }
    }

    private fun getSystemContext(): Context? {
        if (!ensureActivityThreadReady()) return null
        return runCatching {
            val m = activityThreadClass!!.getDeclaredMethod("getSystemContext")
            m.isAccessible = true
            m.invoke(activityThread) as? Context
        }.getOrNull()
    }

    private fun ensureActivityThreadReady(): Boolean {
        if (activityThreadClass != null && activityThread != null) return true
        prepareMainLooper()
        return runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            val ctor = cls.getDeclaredConstructor()
            ctor.isAccessible = true
            val instance = ctor.newInstance()

            val currentField = cls.getDeclaredField("sCurrentActivityThread")
            currentField.isAccessible = true
            currentField.set(null, instance)

            runCatching {
                val sysField = cls.getDeclaredField("mSystemThread")
                sysField.isAccessible = true
                sysField.setBoolean(instance, true)
            }
            activityThreadClass = cls
            activityThread = instance
            true
        }.getOrDefault(false)
    }

    private fun fillAppInfo() {
        runCatching {
            val appBindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val ctor = appBindDataClass.getDeclaredConstructor()
            ctor.isAccessible = true
            val bindData = ctor.newInstance()

            val info = ApplicationInfo().apply {
                packageName = FlyScreenProtocol.SHELL_PACKAGE_NAME
                uid = FlyScreenProtocol.SHELL_UID
            }
            appBindDataClass.getDeclaredField("appInfo").apply {
                isAccessible = true
                set(bindData, info)
            }
            activityThreadClass!!.getDeclaredField("mBoundApplication").apply {
                isAccessible = true
                set(activityThread, bindData)
            }
        }
    }

    private fun fillAppContext() {
        val sysCtx = getSystemContext() ?: return
        runCatching {
            val app = Instrumentation.newApplication(Application::class.java, sysCtx)
            activityThreadClass!!.getDeclaredField("mInitialApplication").apply {
                isAccessible = true
                set(activityThread, app)
            }
        }
    }

    private fun fillConfigurationController() {
        runCatching {
            val ccClass = Class.forName("android.app.ConfigurationController")
            val internalClass = Class.forName("android.app.ActivityThreadInternal")
            val ctor = ccClass.getDeclaredConstructor(internalClass)
            ctor.isAccessible = true
            val cc = ctor.newInstance(activityThread)
            activityThreadClass!!.getDeclaredField("mConfigurationController").apply {
                isAccessible = true
                set(activityThread, cc)
            }
        }
    }

    fun getShellPackageContextOrFallback(): Context {
        apply()
        val sysCtx = getSystemContext()
            ?: throw IllegalStateException("system_context_unavailable")
        val fake = FakeShellContext.get(sysCtx)
        return try {
            sysCtx.createPackageContext(FlyScreenProtocol.SHELL_PACKAGE_NAME, 0) ?: fake
        } catch (_: PackageManager.NameNotFoundException) {
            fake
        }
    }
}

private class FakeShellContext private constructor(base: Context) : MutableContextWrapper(base) {
    override fun getPackageName(): String = FlyScreenProtocol.SHELL_PACKAGE_NAME
    override fun getOpPackageName(): String = FlyScreenProtocol.SHELL_PACKAGE_NAME
    override fun getApplicationContext(): Context = this
    override fun createPackageContext(packageName: String?, flags: Int): Context = this

    @SuppressLint("NewApi")
    override fun getAttributionSource(): AttributionSource {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AttributionSource.Builder(FlyScreenProtocol.SHELL_UID)
                .setPackageName(FlyScreenProtocol.SHELL_PACKAGE_NAME)
                .build()
        } else {
            super.getAttributionSource()
        }
    }

    override fun getSystemService(name: String): Any? {
        val svc = super.getSystemService(name) ?: return null
        if (name == Context.ACTIVITY_SERVICE || name == Context.CLIPBOARD_SERVICE) {
            runCatching {
                val field: Field = svc.javaClass.getDeclaredField("mContext")
                field.isAccessible = true
                field.set(svc, this)
            }
        }
        return svc
    }

    companion object {
        @Volatile private var instance: FakeShellContext? = null
        fun get(base: Context): FakeShellContext {
            return instance ?: synchronized(this) {
                instance ?: FakeShellContext(base).also { instance = it }
            }
        }
    }
}
