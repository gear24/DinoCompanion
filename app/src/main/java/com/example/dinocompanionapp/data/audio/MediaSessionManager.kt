package com.example.dinocompanionapp.data.audio

import kotlin.toString
import android.content.Context
import com.example.dinocompanionapp.data.audio.MediaState
import com.example.dinocompanionapp.services.MediaListenerService
import android.provider.Settings
import android.content.Intent
import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.util.Log
import android.media.session.MediaController
import android.os.SystemClock


// --- METADATA DE MÚSICA ---
// Obtiene la información multimedia activa del teléfono (título, artista, etc.).


class MediaSessionManager(
    private val context: Context
) {
    // --- COMUNICACIÓN CON VIEWMODEL ---
// Envía cambios de música al resto de la app.
    var onMediaChanged: ((MediaState) -> Unit)? = null

    // --- CALLBACK DE CAMBIOS MULTIMEDIA ---
// Escucha cambios de canción, play/pause, etc.

    private val controllerCallback =
        object : MediaController.Callback() {

            override fun onMetadataChanged(
                metadata: MediaMetadata?
            ) {
                updateMediaSession()
            }


            override fun onPlaybackStateChanged(state: PlaybackState?) {
                updateMediaSession()
                //onPlaybackChanged?.invoke(state?.state == PlaybackState.STATE_PLAYING)
            }
        }
    var onPlaybackChanged: ((Boolean)->Unit)? = null

    private var currentController: MediaController? = null
    private var lastMediaState: MediaState? = null

    // --- CALLBACKS ---

// --- CONTROL DEL SERVICIO ---

    fun start() {
        Log.d("DINO_AUDIO_DEBUG", "MediaSessionManager.start()")

        MediaListenerService.onSessionChanged = {
            Log.d("DINO_AUDIO_DEBUG", "onSessionChanged")
            updateMediaSession()
        }

        if (hasNotificationAccess()) {
            updateMediaSession()
        }
    }

    fun stop() {
        currentController?.unregisterCallback(controllerCallback)
        currentController = null

        MediaListenerService.onSessionChanged = null

        lastMediaState = null
    }

    // --- music control management
    private fun buildMediaState(session: MediaController): MediaState {
        val playback = session.playbackState
        val metadata = session.metadata

        // Bug B: BUFFERING también es "reproduciendo" (la app está preparando
        // audio tras un play/seek). Si no lo mapeamos así, el estado se queda
        // "paused" durante los primeros segundos.
        val isPlaying = when (playback?.state) {
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING -> true
            else -> false
        }

        val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        // Bug A': playback.position es un snapshot. Interpolamos con
        // lastPositionUpdateTime + playbackSpeed para obtener la posición
        // real en este instante. Clamp a [0, duration] por seguridad.
        val rawPosition = playback?.position ?: 0L
        val interpolatedPosition = if (isPlaying && playback != null && playback.playbackSpeed > 0f) {
            val elapsed = SystemClock.elapsedRealtime() - playback.lastPositionUpdateTime
            val interpolated = rawPosition + (elapsed * playback.playbackSpeed).toLong()
            interpolated
                .coerceAtLeast(0L)
                .let { if (duration > 0) it.coerceAtMost(duration) else it }
        } else {
            rawPosition
        }

        // pkg = identificador estable, app = display legible
        val pkg = session.packageName
        return MediaState(
            title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "",
            artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "",
            album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "",
            duration = duration,
            position = interpolatedPosition,
            isPlaying = isPlaying,
            packageName = pkg,                          // ← fix identificador
            appName = getAppNameFromPackage(pkg)        // ← display
        )
    }
    // Bug A: si hay varias sesiones activas (una pausada, otra reproduciendo),
    // priorizar la que está reproduciendo. Si ninguna reproduce, caer al
    // orden por defecto del sistema.
    private fun getBestSession(): MediaController? {
        if (!hasNotificationAccess()) return null   // ← nuevo
        return try {
            val component = ComponentName(context, MediaListenerService::class.java)
            val sessions = mediaSessionManager.getActiveSessions(component)
            sessions.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: sessions.firstOrNull()
        } catch (e: SecurityException) {
            Log.w("DINO_AUDIO", "Sin permiso de Notification Listener: ${e.message}")
            null
        }
    }

    /**
     * Lee el estado actual sin disparar onMediaChanged.
     * El heartbeat del ViewModel lo llama cada 2s para mantener
     * mediaState fresco aunque los callbacks de Android no disparen.
     * Retorna null si no hay sesión activa.
     */
    fun refreshMediaState(): MediaState? {
        return try {
            val session = getBestSession() ?: return null
            if (currentController != session) {
                currentController?.unregisterCallback(controllerCallback)
                currentController = session
                currentController?.registerCallback(controllerCallback)
            }
            val media = buildMediaState(session)
            lastMediaState = media
            media
        } catch (e: Exception) {
            Log.e("DINO_AUDIO", "refreshMediaState error: ${e.message}")
            null
        }
    }

    // --- PERMISOS ---
// Comprueba si la app tiene acceso a las sesiones multimedia.

    fun hasNotificationAccess(): Boolean {

        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false

        return enabledListeners.contains(context.packageName)
    }

    // --- PERMISOS ---
// Abre la pantalla donde el usuario concede acceso a las sesiones multimedia.

    fun requestNotificationAccess() {

        val intent = Intent(
            Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        context.startActivity(intent)
    }

    // --- SESIONES MULTIMEDIA ---
// Obtiene el administrador de sesiones multimedia de Android.

    private val mediaSessionManager by lazy {

        context.getSystemService(
            Context.MEDIA_SESSION_SERVICE
        ) as android.media.session.MediaSessionManager

    }

// --- SESIONES MULTIMEDIA ---
// Busca la sesión multimedia con mayor prioridad.

    private fun getAppNameFromPackage(packageName: String): String {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            packageName // Fallback si no encuentra la app
        }
    }
    fun updateMediaSession() {
        val session = getBestSession() ?: return

        if (currentController != session) {
            currentController?.unregisterCallback(controllerCallback)
            currentController = session
            currentController?.registerCallback(controllerCallback)
        }

        val media = buildMediaState(session)
        if (media != lastMediaState) {
            lastMediaState = media
            onMediaChanged?.invoke(media)
        }
    }
}



