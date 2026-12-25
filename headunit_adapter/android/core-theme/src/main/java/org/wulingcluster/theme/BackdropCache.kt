package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

/** Only opaque, vehicle-independent pixels from the ordinary layer may enter this cache. */
internal object BackdropCache {
    private const val BUDGET = 8L * 1024 * 1024
    private const val LIMIT = 16
    private val writing = AtomicReference<Bitmap?>()

    fun load(file: File, width: Int, height: Int): Bitmap? =
        runCatching {
                val length = file.length()
                if (length !in 32L..BUDGET) return null
                val crc = CRC32()
                DataInputStream(file.inputStream().buffered()).use { input ->
                    var remaining = length - 8
                    val block = ByteArray(16384)
                    while (remaining > 0) {
                        val n = minOf(block.size.toLong(), remaining).toInt()
                        input.readFully(block, 0, n)
                        crc.update(block, 0, n)
                        remaining -= n
                    }
                    if (input.readLong() != crc.value) return null
                }
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, options)
                if (
                    options.outWidth != width ||
                        options.outHeight != height ||
                        options.outMimeType != "image/png"
                )
                    return null
                options.inJustDecodeBounds = false
                options.inMutable = true
                BitmapFactory.decodeFile(file.path, options)?.apply { setHasAlpha(false) }
            }
            .getOrNull()

    // Share the completed bitmap read-only. Never block projection on a write, queue
    // copies of previous pages or mutate/recycle the writer's source during a switch.
    fun inUse(bitmap: Bitmap) = writing.get() === bitmap

    fun save(file: File, source: Bitmap) {
        if (source.allocationByteCount > BUDGET || !writing.compareAndSet(null, source)) return
        try {
            Thread(
                    {
                        try {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                            persist(file, source)
                        } catch (_: Exception) {
                            // Cache eviction, full storage, or a failed PNG write is non-fatal.
                        } finally {
                            writing.set(null)
                        }
                    },
                    "ClusterBake",
                )
                .start()
        } catch (_: RuntimeException) {
            writing.set(null)
        }
    }

    private fun persist(file: File, source: Bitmap) {
        val dir = checkNotNull(file.parentFile)
        dir.mkdirs()
        val temp = File.createTempFile("pixels-", ".tmp", dir)
        try {
            val crc = CRC32()
            temp.outputStream().buffered().use { stream ->
                if (
                    !source.compress(
                        Bitmap.CompressFormat.PNG,
                        100,
                        CheckedOutputStream(stream, crc),
                    )
                )
                    return
                DataOutputStream(stream).writeLong(crc.value)
            }
            if (temp.length() > BUDGET) return
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temp.delete()
        }
        var total = 0L
        dir.listFiles()
            ?.filter { it.extension == "pixels" }
            ?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { i, entry ->
                total += entry.length()
                if (i >= LIMIT || total > BUDGET) entry.delete()
            }
    }
}
