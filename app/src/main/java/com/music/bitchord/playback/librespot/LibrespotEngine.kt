/*
 * Engine start-up, after Square's PlaybackService.connectEngine
 * (github.com/Lelonio/Square, GPL-3.0). Started by [LibrespotSession] the
 * first time BitChord's player opens a Spotify track; the PCM goes to
 * [LibrespotPcm] and from there into BitChord's ExoPlayer.
 */
package com.music.bitchord.playback.librespot

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/** One event from the engine; see [NativeEvents.onEvent] for the types. */
data class LibrespotEvent(val type: String, val uri: String, val positionMs: Long)

/**
 * Owns the one librespot engine the process has: the audio output it writes
 * to, this phone's Connect id, and the events it reports.
 */
object LibrespotEngine {

    private const val PREFS = "librespot_engine"
    private const val KEY_DEVICE_ID = "device_id"

    /** Where the engine's PCM goes. One per process, like the engine. */
    val audioOutput = LibrespotPcm

    private val _events = MutableSharedFlow<LibrespotEvent>(extraBufferCapacity = 64)

    /** Everything the engine reports, from a native thread; collectors marshal themselves. */
    val events: SharedFlow<LibrespotEvent> = _events.asSharedFlow()

    private val listener = object : NativeEvents {
        override fun onEvent(type: String, uri: String, positionMs: Long) {
            LibrespotPcm.onEngineEvent(type, uri)
            // Spotify refusing the keys a song needs, or giving them again
            // (see the audio_key patch): 0 over, 1 refused, 2 the account's.
            if (type == "key_refused") LibrespotSession.onKeyRefused(positionMs)
            _events.tryEmit(LibrespotEvent(type, uri, positionMs))
        }
    }

    @Volatile
    private var prepared = false

    /**
     * Loads `libbitchordcore.so`, hands it the application context and the
     * audio output. Must run before [start]; safe to call again.
     */
    @Synchronized
    fun prepare(context: Context) {
        if (prepared) return
        NativeBridge.initContext(context)
        NativeBridge.setAudioOutput(audioOutput)
        prepared = true
    }

    /**
     * This phone's Connect id, kept across launches so the account sees one
     * device rather than a new one every time the engine starts.
     */
    fun deviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }

    /**
     * Authenticates the native session and builds the player. Blocks on the
     * access-point handshake: never call it from the main thread.
     *
     * @param clientId the Client ID [accessToken] was issued for; login5
     *   refuses a token minted for another one
     */
    fun start(
        context: Context,
        clientId: String,
        accessToken: String,
        language: String,
        bitrateKbps: Int = 320,
        crossfadeMs: Int = 0,
    ) {
        prepare(context)
        val app = context.applicationContext
        NativeBridge.start(
            clientId = clientId,
            deviceName = Build.MODEL ?: "BitChord Spot",
            deviceId = deviceId(app),
            accessToken = accessToken,
            // filesDir, not cacheDir: the credentials librespot keeps must
            // survive the system reclaiming cache space.
            credentialsDir = com.music.bitchord.auth.EngineCredentials.dir(app).absolutePath,
            cacheDir = app.cacheDir.absolutePath,
            language = language,
            bitrateKbps = bitrateKbps,
            crossfadeMs = crossfadeMs,
            listener = listener,
        )
    }

    fun shutdown() {
        runCatching { NativeBridge.shutdown() }
    }
}
