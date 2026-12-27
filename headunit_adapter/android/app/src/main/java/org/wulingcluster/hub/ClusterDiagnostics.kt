package org.wulingcluster.hub

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Only explicitly constructed performance and direction summaries enter this file.
 * Never enqueue a general protocol message, GPS coordinates, road names or frame contents. */
internal class ClusterDiagnostics(private val directory: File) {
    private val worker = ThreadPoolExecutor(
        0, 1, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        { task -> Thread(task, "ClusterDiagnostics").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun restore(consume: (List<String>) -> Unit) {
        worker.execute { runCatching { consume(recent()) } }
    }

    fun record(summary: String) {
        val time = System.currentTimeMillis()
        worker.execute { runCatching { append(stamp.format(Date(time)), summary) } }
    }

    private val log get() = File(directory, "cluster-diagnostics.log")
    private val old get() = File(directory, "cluster-diagnostics.previous")

    internal fun append(time: String, message: String) {
        val line = ("[" + time + "] " + message.take(320).replace('\n', ' ').replace('\r', ' ') + "\n")
            .toByteArray(Charsets.UTF_8)
        if (log.length() + line.size > MAX_BYTES) {
            if (old.exists() && !old.delete()) return
            if (!log.renameTo(old)) return
        }
        log.appendBytes(line)
    }

    internal fun recent() = listOf(old, log).filter { it.isFile && it.length() <= MAX_BYTES }
        .flatMap { it.readLines() }.takeLast(36)

    internal companion object { const val MAX_BYTES = 128 * 1024 }
}
