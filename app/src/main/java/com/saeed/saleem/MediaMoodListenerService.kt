package com.saeed.saleem

import android.content.ComponentName
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

class MediaMoodListenerService : NotificationListenerService() {
    private var sessionManager: MediaSessionManager? = null
    private val callbacks = ConcurrentHashMap<String, MediaController.Callback>()
    @Volatile private var lastTrack = ""
    @Volatile private var lastAnalysisAt = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        sessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        refreshSessions()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshSessions()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshSessions()
    }

    private fun refreshSessions() {
        try {
            val component = ComponentName(this, MediaMoodListenerService::class.java)
            val sessions = sessionManager?.getActiveSessions(component).orEmpty()
            val active = sessions.map { it.sessionToken.hashCode().toString() }.toSet()
            callbacks.keys.filter { it !in active }.forEach { callbacks.remove(it) }
            sessions.forEach { controller ->
                val id = controller.sessionToken.hashCode().toString()
                if (!callbacks.containsKey(id)) {
                    val callback = object : MediaController.Callback() {
                        override fun onMetadataChanged(metadata: MediaMetadata?) {
                            analyzeTrack(controller)
                        }
                        override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) {
                            if (state?.state == android.media.session.PlaybackState.STATE_PLAYING) {
                                analyzeTrack(controller)
                            } else {
                                publishMood("idle")
                            }
                        }
                    }
                    callbacks[id] = callback
                    controller.registerCallback(callback)
                }
                analyzeTrack(controller)
            }
            if (sessions.none { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }) {
                lastTrack = ""
                publishMood("idle")
            }
        } catch (_: SecurityException) {
            publishMood("idle")
        } catch (_: Exception) {
            publishMood("idle")
        }
    }

    private fun analyzeTrack(controller: MediaController) {
        val state = controller.playbackState?.state
        if (state != android.media.session.PlaybackState.STATE_PLAYING) return
        val metadata = controller.metadata ?: return
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty()
        if (title.isBlank()) return
        val track = "$title|$artist"
        if (track == lastTrack && SystemClock.elapsedRealtime() - lastAnalysisAt < 120000L) return
        lastTrack = track
        lastAnalysisAt = SystemClock.elapsedRealtime()
        if (!ApiKeyVault.hasKey(this)) {
            publishMood("idle")
            return
        }
        val prompt = "أنت محلل موسيقي. استنتج المزاج الأقرب للأغنية من بياناتها فقط، ولا تدّع أنك سمعت الصوت. العنوان: $title. الفنان: $artist. أجب بكلمة واحدة فقط: حزين أو مبهج أو هادئ أو محايد."
        GeminiClient.ask(this, prompt) { answer ->
            val value = answer.lowercase()
            val mood = when {
                value.contains("حزين") -> "sad"
                value.contains("مبهج") || value.contains("راقص") -> "dance"
                value.contains("هادئ") || value.contains("محايد") -> "idle"
                else -> "idle"
            }
            publishMood(mood)
        }
    }

    private fun publishMood(mood: String) {
        sendBroadcast(Intent(WakeWordService.ACTION_AVATAR_STATE)
            .setPackage(packageName)
            .putExtra(WakeWordService.EXTRA_STATE, mood))
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        try { requestRebind(ComponentName(this, MediaMoodListenerService::class.java)) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try {
            val sessions = sessionManager?.getActiveSessions(ComponentName(this, MediaMoodListenerService::class.java)).orEmpty()
            sessions.forEach { controller ->
                callbacks[controller.sessionToken.hashCode().toString()]?.let { controller.unregisterCallback(it) }
            }
        } catch (_: Exception) {}
        callbacks.clear()
        super.onDestroy()
    }
}