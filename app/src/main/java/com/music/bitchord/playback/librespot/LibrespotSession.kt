/*
 * Engine start-up for BitChord Spot, after Square's PlaybackService
 * connectEngine (github.com/Lelonio/Square, GPL-3.0): the same credentials,
 * the same "already started" recovery and the same Premium check, run lazily
 * from the ExoPlayer loader thread the first time a Spotify track is opened.
 */
package com.music.bitchord.playback.librespot

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.annotation.StringRes
import com.music.bitchord.R
import com.music.bitchord.auth.EngineCredentials
import com.music.bitchord.auth.SpotifyStreamingAuth
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.SpotifyDownloads
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.AudioRouting
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.Locale

/**
 * Keeps the one librespot engine the process has ready to decode.
 *
 * The engine runs in direct mode (see `engine::set_direct`): BitChord's own
 * ExoPlayer owns the queue and the transport and asks for one track at a time
 * through [LibrespotDataSource]. Its Spotify Connect device is kept hidden:
 * a device other phones could start music on would decode into a player that
 * isn't listening.
 */
object LibrespotSession {

    private const val TAG = "LibrespotSession"

    /** What librespot's own code says when the account is not Premium (engine.rs). */
    private const val PREMIUM_REQUIRED = "premium account required"

    /** librespot's normalisation pregain, as Square sets it (engine.rs: five decibels). */
    private const val NORMALISATION_PREGAIN_DB = 5f

    /**
     * Why playback could not start, said once per problem on the strip above
     * the mini player. The app's own MainActivity collects it.
     */
    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val messages: SharedFlow<Int> = _messages.asSharedFlow()

    /**
     * A failure no retry can fix until the listener does something: the
     * account is not Premium, or playback is not signed in. Extends the
     * resolver's "permanently unplayable" so the playback service gives up on
     * the track at once instead of retrying it.
     */
    class AccountProblem(message: String) : StreamResolver.PermanentlyUnplayableException(message)

    @Volatile
    private var started = false

    /** Set when Spotify refused the account for not being Premium; cleared by the next sign-in. */
    @Volatile
    private var premiumRefused = false

    private var lastMessageAt = 0L

    /**
     * Whether the phone had no network at the last track start. Offline the
     * engine loads only downloaded songs, so a song that isn't on the phone is
     * a connection problem rather than Spotify refusing it.
     */
    @Volatile
    var offline = false
        private set

    fun say(@StringRes message: Int) {
        // Every track of a queue fails the same way; one notice is enough.
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastMessageAt < 5_000L) return
        lastMessageAt = now
        _messages.tryEmit(message)
    }

    /**
     * Starts the engine if it isn't running, reconnects it if its session
     * dropped. Blocks on the access-point handshake: never on the main thread.
     *
     * @throws AccountProblem when the account cannot play at all
     * @throws IOException when Spotify can't be reached right now
     */
    @Synchronized
    fun ensureReady(context: Context) {
        val app = context.applicationContext
        if (!SpotifyStreamingAuth.signedIn.value) {
            if (started) shutdown()
            if (premiumRefused) {
                say(R.string.spotify_premium_required)
                throw AccountProblem(PREMIUM_REQUIRED)
            }
            say(R.string.spotify_play_sign_in)
            throw AccountProblem("Spotify playback is not signed in")
        }
        // Signed in again since a refusal: this may be another account.
        premiumRefused = false
        val online = isOnline(app)
        if (started) {
            followNetwork(online)
            applyLoudness()
            val connected = runCatching { NativeBridge.isConnected }.getOrDefault(false)
            // With no network, downloads play from the phone through the
            // player that is there (see SpotifyDownloads); a reconnect could
            // only wait out a handshake that cannot happen.
            if (!connected && online) {
                Log.i(TAG, "engine session dropped; reconnecting")
                runCatching { NativeBridge.reconnect() }
                    .onFailure { failed(it) }
            }
            return
        }

        LibrespotEngine.prepare(app)
        // Before the engine starts: with no network it comes up on the
        // downloads alone, which it can only see once it knows where they are.
        SpotifyDownloads.prepare(app)
        // Before the engine builds its Connect device: the hidden flag is read
        // into the state it first publishes.
        NativeBridge.setConnectHidden(true)
        NativeBridge.setDirect(true)
        followNetwork(online)
        // Before the first player is built, which reads it.
        applyLoudness()

        // Empty is a real answer: the engine prefers the credential the access
        // point issued at the first login, and only a first login needs a token.
        // Offline, a refresh could only fail, so the kept credential goes alone.
        val haveCredential = EngineCredentials.exist(app)
        val token = if (!online && haveCredential) {
            ""
        } else {
            runBlocking { SpotifyStreamingAuth.accessToken() }.orEmpty()
        }
        if (token.isEmpty() && !haveCredential) {
            say(R.string.spotify_play_sign_in)
            throw AccountProblem("no playback token")
        }
        val begin = {
            LibrespotEngine.start(
                context = app,
                clientId = SpotifyStreamingAuth.CLIENT_ID,
                accessToken = token,
                language = Locale.getDefault().language.ifBlank { "en" },
                bitrateKbps = 320,
                crossfadeMs = 0,
            )
        }
        try {
            try {
                begin()
            } catch (already: IllegalStateException) {
                // Left running by a playback service that went away while the
                // process lived on.
                if (already.message?.contains("already started") != true) throw already
                Log.i(TAG, "engine left running by the last service: starting it again")
                runCatching { NativeBridge.shutdown() }
                begin()
            }
        } catch (e: Throwable) {
            failed(e)
        }
        // The PCM must be the song as decoded: no trailing-silence early end
        // and no fades of the engine's own. BitChord's player does the rest.
        runCatching { NativeBridge.setTrimSilence(false) }
        runCatching { NativeBridge.setSkipFade(0) }
        started = true
        Log.i(TAG, "engine started")
    }

    /**
     * Tells the engine whether the phone has a network. Without one a
     * handshake is given up at once and only downloaded songs are loaded, so a
     * song that isn't on the phone fails at once instead of after a wait.
     */
    private fun followNetwork(online: Boolean) {
        offline = !online
        runCatching { NativeBridge.setNetworkGone(!online) }
        runCatching { NativeBridge.setOfflineOnly(!online) }
    }

    /**
     * BitChord's Loudness normalisation rows, applied to librespot's own
     * normalisation (Spotify's ReplayGain-style track gain, which BitChord's
     * own loudness stage has no figure for). Read at every track start.
     */
    private fun applyLoudness() {
        val onSpeaker = AppSettings.loudnessOffOnSpeaker.value &&
            AudioOutputStatus.current.value.routeKind == AudioRouting.Kind.PHONE
        val on = AppSettings.loudnessNormalization.value && !onSpeaker
        runCatching { NativeBridge.setNormalisation(on, NORMALISATION_PREGAIN_DB) }
    }

    /** Whether any network is up. True when it can't be told, so a doubt never blocks streaming. */
    private fun isOnline(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val network = manager.activeNetwork ?: return@runCatching false
        manager.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    private fun failed(error: Throwable): Nothing {
        Log.w(TAG, "engine start failed: $error", error)
        if (error.message?.contains(PREMIUM_REQUIRED) == true) {
            premiumRefused = true
            // As Square does: the playback sign-in is dropped, so the Spotify
            // page offers it again for a Premium account, and the engine's
            // kept credential for this one goes with it.
            SpotifyStreamingAuth.signOut()
            say(R.string.spotify_premium_required)
            throw AccountProblem(PREMIUM_REQUIRED)
        }
        say(R.string.spotify_play_unreachable)
        throw IOException("Couldn't start Spotify playback: ${error.message}", error)
    }

    @Synchronized
    fun shutdown() {
        if (!started) return
        started = false
        LibrespotEngine.shutdown()
    }
}
