package org.wulingcluster.renderer

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.wulingcluster.protocol.Xg10Protocol

/**
 * One compositor producer, one serial sender. The slot being written remains reserved
 * until the compositor takes its result, so an unobserved failure cannot start another send.
 */
internal class LatestFrameWriter<T : Any>(
    private val send: (T, ByteArray, Int) -> Result,
    private val wake: () -> Unit,
) {
    enum class Result { SENT, STALE, FAILED }

    class Completion<T : Any>(
        val ticket: T,
        val result: Result,
        val bytes: ByteArray,
        val length: Int,
        val nanos: Long,
        val finishedNs: Long,
    )

    private class Frame<T : Any>(val ticket: T, val bytes: ByteArray, val length: Int)

    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val buffers = arrayOfNulls<ByteArray>(2)
    private var nextSlot = 0
    private var started = false
    private var closed = false
    private var writing = false
    private var pending: Frame<T>? = null
    private var completed: Completion<T>? = null

    val busy: Boolean
        get() = lock.withLock { writing || pending != null || completed != null }

    /** Copy the encoder's borrowed range. True means an older unsent ticket was replaced. */
    fun offer(ticket: T, bytes: ByteArray, length: Int): Boolean = lock.withLock {
        if (closed) return false
        require(length in 1..minOf(bytes.size, Xg10Protocol.MAX_JPEG_BYTES))
        val replaced = pending != null
        val buffer = buffers[nextSlot] ?: ByteArray(Xg10Protocol.MAX_JPEG_BYTES).also {
            buffers[nextSlot] = it
        }
        bytes.copyInto(buffer, endIndex = length)
        pending = Frame(ticket, buffer, length)
        if (!started) {
            started = true
            Thread(::runWriter, "ClusterFrameWriter").apply {
                isDaemon = true
                start()
            }
        }
        ready.signal()
        replaced
    }

    fun cancelPending(): Boolean = lock.withLock {
        val removed = pending != null
        pending = null
        removed
    }

    /** The returned payload is valid until the next offer, even if a new write starts now. */
    fun poll(): Completion<T>? = pollWhenSent { true }

    /** Leave a successful write and its borrowed bytes reserved until the receiver responds.
     * The predicate can only inspect local flags. Failures must always be drained. */
    fun pollWhenSent(readyToRelease: (T) -> Boolean): Completion<T>? = lock.withLock {
        val done = completed ?: return null
        if (done.result == Result.SENT && !readyToRelease(done.ticket)) return null
        if (done.result == Result.FAILED) pending = null
        completed = null
        ready.signal()
        done
    }

    /** Never interrupt a packet in progress or wait for socket I/O. */
    fun close() = lock.withLock {
        closed = true
        pending = null
        completed = null
        buffers.fill(null)
        ready.signal()
    }

    private fun take(): Frame<T>? = lock.withLock {
        while (!closed && (pending == null || completed != null)) ready.awaitUninterruptibly()
        if (closed) return null
        val frame = checkNotNull(pending)
        pending = null
        nextSlot = 1 - nextSlot
        writing = true
        frame
    }

    private fun runWriter() {
        while (true) {
            val frame = take() ?: return
            val start = System.nanoTime()
            val result = try {
                send(frame.ticket, frame.bytes, frame.length)
            } catch (_: Exception) {
                Result.FAILED
            }
            val finish = System.nanoTime()
            lock.withLock {
                writing = false
                if (closed) return
                completed = Completion(frame.ticket, result, frame.bytes, frame.length, finish - start, finish)
            }
            wake()
        }
    }
}
