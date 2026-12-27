package org.wulingcluster.renderer

import org.wulingcluster.protocol.Xg10Protocol

/** Worker-owned reference for full-screen JPEGs, including complete restart JPEGs. Record only after a successful write. */
internal class DeliveredJpeg {
    private var saved: ByteArray? = null
    private var savedLength = 0
    private var savedSession = 0
    private var savedQuality = 0

    fun matches(session: Int, quality: Int, bytes: ByteArray, length: Int): Boolean {
        val baseline = saved ?: return false
        if (session != savedSession || quality != savedQuality ||
            length != savedLength || length > bytes.size
        ) return false

        // No range-copy allocations or newer Android Arrays.equals overloads.
        for (i in 0 until length) if (baseline[i] != bytes[i]) return false
        return true
    }

    fun record(session: Int, quality: Int, bytes: ByteArray, length: Int) {
        if (length !in 1..Xg10Protocol.MAX_JPEG_BYTES || length > bytes.size) {
            clear()
            return
        }
        val buffer = saved ?: ByteArray(Xg10Protocol.MAX_JPEG_BYTES).also { saved = it }
        bytes.copyInto(buffer, endIndex = length)
        savedLength = length
        savedSession = session
        savedQuality = quality
    }

    fun clear() {
        saved = null
        savedLength = 0
    }
}
