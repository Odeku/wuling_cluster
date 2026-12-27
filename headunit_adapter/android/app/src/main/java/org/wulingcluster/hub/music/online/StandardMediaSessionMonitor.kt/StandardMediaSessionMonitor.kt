package org.wulingcluster.hub.music.online

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.wulingcluster.hub.ClusterHubRuntime
import org.wulingcluster.sdk.L31MusicSnapshot

/** The only standard MediaSession state the Hub uses: track metadata, position and speed. */
data class StandardMediaState(
    val packageName: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val mediaId: String,
    val playbackState: Int,
    val positionMs: Long,
    val playbackSpeed: Float,
    val capturedElapsedMs: Long,
)

/**
 * Reads active third-party sessions using the user-granted NotificationListenerService
 * component. Never reads notification titles/text, never sends commands to another app.
 */
class StandardMediaSessionMonitor(
    context: Context,
    private val onState: (StandardMediaState?) -> Unit,
    private val onAccessChanged: (Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val component = ComponentName(appContext, StandardMediaSessionListenerService::class.java)
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)
    private val sessionManager = appContext.getSystemService(MediaSessionManager::class.java)

    @Volatile private var started = false
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private var lastPublished: StandardMediaState? = null
    private var lastAccess: Boolean? = null

    private val poll = object : Runnable {
        override fun run() {
            if (!started) return
            val h = handler ?: return
            pollOnce()
            h.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        val thread = HandlerThread("ClusterStandardMedia").apply { start() }
        worker = thread
        handler = Handler(thread.looper).also { it.post(poll) }
    }

    fun refreshNow() {
        if (!started) return
        handler?.post { if (started) pollOnce() }
    }

    fun stop() {
        if (!started) return
        started = false
        handler?.removeCallbacksAndMessages(null)
        handler = null
        worker?.quitSafely()
        worker = null
        lastPublished = null
        lastAccess = null
        onState(null)
    }

    private fun hasAccess(): Boolean = runCatching {
        notificationManager.isNotificationListenerAccessGranted(component)
    }.getOrDefault(false)

    private fun pollOnce() {
        val access = hasAccess()
        if (access != lastAccess) {
            lastAccess = access
            onAccessChanged(access)
        }
        if (!access) {
            publish(null)
            return
        }
        val controllers = try {
            sessionManager.getActiveSessions(component)
        } catch (_: SecurityException) {
            lastAccess = false
            onAccessChanged(false)
            publish(null)
            return
        } catch (_: Exception) {
            return
        }
        val candidates = ArrayList<StandardSessionCandidate>(controllers.size)
        val byPackageAndId = HashMap<String, MediaController>()
        for (controller in controllers) {
            val state = controller.playbackState?.state ?: continue
            if (!StandardSessionSelector.isEligibleState(state)) continue
            val metadata = runCatching { controller.metadata }.getOrNull() ?: continue
            val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
                .ifEmpty { metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim().orEmpty() }
            if (title.isEmpty()) continue
            val packageName = controller.packageName.orEmpty()
            val mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
            val candidate = StandardSessionCandidate(
                packageName = packageName,
                title = title.take(160),
                artist = (metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty().trim().take(120),
                album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty().trim().take(120),
                durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L),
                mediaId = mediaId.take(256),
                playbackState = state,
            )
            candidates += candidate
            byPackageAndId[packageName + "\u0000" + mediaId + "\u0000" + title] = controller
        }
        val best = StandardSessionSelector.choose(candidates)
        if (best == null) {
            publish(null)
            return
        }
        val controller = byPackageAndId[best.packageName + "\u0000" + best.mediaId + "\u0000" + best.title]
        val playback = controller?.playbackState
        val now = SystemClock.elapsedRealtime()
        val position = playback?.position?.coerceAtLeast(0L) ?: 0L
        val rawSpeed = playback?.playbackSpeed ?: 1f
        val speed = if (rawSpeed.isFinite() && rawSpeed > 0f) rawSpeed.coerceIn(0.25f, 3f) else 1f
        val mapped = when (best.playbackState) {
            PlaybackState.STATE_PLAYING -> L31MusicSnapshot.PLAYBACK_PLAYING
            PlaybackState.STATE_PAUSED -> L31MusicSnapshot.PLAYBACK_PAUSED
            else -> L31MusicSnapshot.PLAYBACK_PLAYING
        }
        val next = StandardMediaState(
            packageName = best.packageName,
            title = best.title,
            artist = best.artist,
            album = best.album,
            durationMs = best.durationMs,
            mediaId = best.mediaId,
            playbackState = mapped,
            positionMs = position,
            playbackSpeed = speed,
            capturedElapsedMs = now,
        )
        publish(next)
    }

    private fun publish(next: StandardMediaState?) {
        val previous = lastPublished
        // BUFFERING may keep moving its position; always publish while a session is active.
        if (next == null && previous == null) return
        lastPublished = next
        onState(next)
    }

    companion object {
        private const val POLL_INTERVAL_MS = 500L
    }
}

/**
 * System-bound permission gateway. The service does not post notifications or inspect their
 * content; it only lets MediaSessionManager return ordinary third-party active sessions.
 */
class StandardMediaSessionListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        ClusterHubRuntime.onStandardMediaAccessChanged()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        ClusterHubRuntime.onStandardMediaAccessChanged()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        ClusterHubRuntime.onStandardMediaAccessChanged()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        ClusterHubRuntime.onStandardMediaAccessChanged()
    }
}
