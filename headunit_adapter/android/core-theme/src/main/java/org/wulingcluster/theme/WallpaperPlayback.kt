package org.wulingcluster.theme

import android.graphics.Bitmap
import java.io.File

internal data class WallpaperFrame(val pixels: Bitmap, val revision: Long)

/** Hold fractional milliseconds across polls; skip missed slots instead of catching up in bursts. */
internal class WallpaperCadence {
    private var nextTicks = 0L
    var fps = 0
        private set
    var due = 0L
        private set

    fun advance(now: Long, rate: Int, finished: Boolean) {
        val ticks = now * rate
        if (rate != fps || ticks - nextTicks >= 500L) nextTicks = ticks
        fps = rate
        nextTicks += 1000L
        due = if (finished) Long.MAX_VALUE else (nextTicks + rate - 1) / rate
    }
}

/**
 * One lease per visible movie. Closed leases detach immediately, the decoder releases
 * MediaCodec on its own worker. The deadline is independent of safety and vehicle updates.
 */
class WallpaperPlayback : AutoCloseable {
    private class Lease(val style: WallpaperStyle, val file: File, widget: ThemeWidget) {
        val player = WallpaperPlayer(WallpaperProjection(style, widget.width, widget.height))
        val cadence = WallpaperCadence()
    }

    private val players = mutableMapOf<String, Lease>()
    private var owner: LiveScene? = null
    var next = Long.MAX_VALUE
        private set

    var hasVideo = false
        private set

    fun update(scene: LiveScene?, now: Long, limit: Int, defer: Boolean = false, tier: Int = 0): Boolean {
        if (scene !== owner) close()
        hasVideo = false
        if (scene == null || scene.wallpapers.isEmpty()) return closeMovies()
        owner = scene
        if (limit <= 0) {
            hasVideo = scene.wallpapers.values.any { it.kind == "video" && it.opacity > 0 && it.asset.isNotEmpty() }
            return closeMovies()
        }
        next = Long.MAX_VALUE
        var changed = false
        val iterator = players.iterator()
        while (iterator.hasNext()) {
            val (id, lease) = iterator.next()
            if (scene.wallpapers[id] !== lease.style) {
                lease.player.close()
                iterator.remove()
                if (scene.videoFrames.remove(id) != null) {
                    scene.wallpaperChanged(id)
                    changed = true
                }
            }
        }
        for ((id, style) in scene.wallpapers) {
            if (style.kind != "video" || style.opacity == 0 || style.asset.isEmpty() ||
                scene.theme.rootDirPath.isEmpty()) continue
            hasVideo = true
            // Bound concurrent hardware decoders even if an imported theme stacks videos.
            if (id !in players && players.size >= 2) continue
            val lease = players.getOrPut(id) {
                Lease(style, File(scene.theme.rootDirPath).child(style.asset), scene.theme.scene.world.getValue(id))
            }
            val fps = minOf(style.fps, limit)
            val cadence = lease.cadence
            if (cadence.due <= now || fps != cadence.fps) {
                if (defer) {
                    // Sample the vehicle first. Do not start a full-screen redraw for a lamp edge.
                    next = minOf(next, now + 33)
                    continue
                }
                val old = scene.videoFrames[id]
                val p = lease.player
                val image = p.frame(lease.file, style.startMs, style.endMs, style.speed, style.loop, fps, tier)
                if (image !== old?.pixels || (image != null && old?.revision != p.revision)) {
                    if (image == null) scene.videoFrames.remove(id)
                    else scene.videoFrames[id] = WallpaperFrame(image, p.revision)
                    scene.wallpaperChanged(id)
                    changed = true
                }
                cadence.advance(now, fps, p.finished)
            }
            next = minOf(next, cadence.due)
        }
        return changed
    }

    private fun closeMovies(): Boolean {
        next = Long.MAX_VALUE
        if (players.isEmpty()) return false
        val scene = owner
        var changed = false
        for ((id, lease) in players) {
            lease.player.close()
            if (scene?.videoFrames?.remove(id) != null) {
                scene.wallpaperChanged(id)
                changed = true
            }
        }
        players.clear()
        return changed
    }

    override fun close() {
        closeMovies()
        hasVideo = false
        owner = null
    }
}
