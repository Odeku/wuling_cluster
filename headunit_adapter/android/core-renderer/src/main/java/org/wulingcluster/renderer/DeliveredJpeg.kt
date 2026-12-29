package org.wulingcluster.renderer

import org.wulingcluster.protocol.Xg10Protocol

/** Detached, exact JPEG payload and encoder quality from one successful full-theme write. */
class DeliveredJpegSnapshot internal constructor(
    val session: Int, val quality: Int, val bytes: ByteArray, val protectedBlocks: Int,
)

/** Worker-owned reference for full-screen JPEGs, including complete restart JPEGs. Record only after a successful write. */
internal class DeliveredJpeg {
    private var saved: ByteArray? = null
    private var savedLength = 0
    private var savedSession = 0
    private var savedQuality = 0
    var protectedBlocks = 0
        private set
    val lastQuality: Int get() = if (saved == null) 0 else savedQuality

    fun snapshot(session: Int): DeliveredJpegSnapshot? {
        val baseline = saved ?: return null
        if (session != savedSession) return null
        return DeliveredJpegSnapshot(savedSession, savedQuality, baseline.copyOf(savedLength), protectedBlocks)
    }

    fun matches(session: Int, quality: Int, bytes: ByteArray, length: Int): Boolean {
        val baseline = saved ?: return false
        if (session != savedSession || quality != savedQuality ||
            length != savedLength || length > bytes.size
        ) return false

        // No range-copy allocations or newer Android Arrays.equals overloads.
        for (i in 0 until length) if (baseline[i] != bytes[i]) return false
        return true
    }

    fun record(session: Int, quality: Int, bytes: ByteArray, length: Int, protectedBlocks: Int = 0) {
        if (length !in 1..Xg10Protocol.MAX_JPEG_BYTES || length > bytes.size) {
            clear()
            return
        }
        val buffer = saved ?: ByteArray(Xg10Protocol.MAX_JPEG_BYTES).also { saved = it }
        bytes.copyInto(buffer, endIndex = length)
        savedLength = length
        savedSession = session
        savedQuality = quality
        this.protectedBlocks = protectedBlocks
    }

    fun clear() {
        saved = null
        savedLength = 0
        protectedBlocks = 0
    }
}
