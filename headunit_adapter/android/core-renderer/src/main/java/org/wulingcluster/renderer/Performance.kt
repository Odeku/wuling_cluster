package org.wulingcluster.renderer

import android.os.Debug
import android.os.Process
import java.util.concurrent.atomic.AtomicInteger

/** One window of aggregate counters. No vehicle values or images are retained. */
data class RenderStats(
    val cpuPercent: Float = 0f,
    val vehicleHz: Float = 0f,
    val drawFps: Float = 0f,
    val sendFps: Float = 0f,
    val previewFps: Float = 0f,
    val gcCount: Int = 0,
    val drawMs: Float = 0f,
    val convertMs: Float = 0f,
    val encodeMs: Float = 0f,
    val writeMs: Float = 0f,
    val longestWriteMs: Float = 0f,
    val pingCount: Int = 0,
)

/** Mutated on the compositor thread except for the atomic telemetry counter. */
internal class Performance(private val inputs: AtomicInteger, now: Long) {
    private var start = now
    val deadline
        get() = start + 1000L

    private var cpu = Process.getElapsedCpuTime()
    private var gc = gcTotal()
    private var draws = 0
    private var encodes = 0
    private var writes = 0
    private var drawNs = 0L
    private var convertNs = 0L
    private var encodeNs = 0L
    private var writeNs = 0L
    private var maxWriteNs = 0L
    var previews = 0
    var pings = 0

    private fun gcTotal() = Debug.getRuntimeStat("art.gc.gc-count")?.toIntOrNull() ?: 0

    fun draw(nanos: Long) {
        draws++
        drawNs += nanos
    }

    fun encode(convert: Long, encode: Long) {
        encodes++
        convertNs += convert
        encodeNs += encode
    }

    fun sent(nanos: Long) {
        writes++
        writeNs += nanos
        maxWriteNs = maxOf(maxWriteNs, nanos)
    }

    fun sample(now: Long): RenderStats {
        val nextCpu = Process.getElapsedCpuTime()
        val nextGc = gcTotal()
        val perSecond = 1000f / (now - start).coerceAtLeast(1)
        val result =
            RenderStats(
                (nextCpu - cpu) * perSecond / 10f,
                inputs.getAndSet(0) * perSecond,
                draws * perSecond,
                writes * perSecond,
                previews * perSecond,
                (nextGc - gc).coerceAtLeast(0),
                drawNs / 1e6f / draws.coerceAtLeast(1),
                convertNs / 1e6f / encodes.coerceAtLeast(1),
                encodeNs / 1e6f / encodes.coerceAtLeast(1),
                writeNs / 1e6f / writes.coerceAtLeast(1),
                maxWriteNs / 1e6f,
                pings,
            )
        cpu = nextCpu
        gc = nextGc
        start = now
        draws = 0
        encodes = 0
        writes = 0
        previews = 0
        pings = 0
        drawNs = 0
        convertNs = 0
        encodeNs = 0
        writeNs = 0
        maxWriteNs = 0
        return result
    }
}
