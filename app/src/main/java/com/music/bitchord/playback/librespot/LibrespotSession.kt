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
import com.music.bitchord.playback.soloist.SoloistEngine
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
     * account is not Premium, playback is not signed in, or Spotify is
     * refusing the keys songs need ([KeysRefused]). Extends the
     * resolver's "permanently unplayable" so the playback service gives up on
     * the track at once instead of retrying it.
     */
    open class AccountProblem(message: String) : StreamResolver.PermanentlyUnplayableException(message)

    /**
     * A song that could not start while Spotify refuses audio keys. An
     * [AccountProblem], so the playback service pauses on it, with the refusal
     * notice on the strip, instead of skipping through the whole queue: every
     * song after it would be refused the same way.
     */
    class KeysRefused(message: String) : AccountProblem(message)

    @Volatile
    private var started = false

    private const val KEY_PREFS = "librespot_keys"
    private const val KEY_ACCOUNT_REFUSED = "account_refused"

    /** Guards [refusals]. */
    private val keyLock = Any()

    /** Spotify refusing audio keys; see [onKeyRefused]. */
    private var refusals = KeyRefusals()

    @Volatile
    private var keyPrefs: android.content.SharedPreferences? = null

    /** For [messageFor]'s Soloist check; set by [remember]. */
    @Volatile
    private var keyContext: Context? = null

    private val _accountRefusal = MutableStateFlow(false)

    /**
     * True while Spotify refuses this account every song in players like this
     * one (librespot#1649), for observers such as a Settings row. Only filled
     * in once something has passed a context here; [accountRefused] reads it
     * with one.
     */
    val accountRefusal: StateFlow<Boolean> = _accountRefusal.asStateFlow()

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

    /**
     * Puts [message] on the notice strip. [urgent] skips the five-second
     * quiet that keeps a queue failing the same way to one notice: for a
     * notice whose advice replaces the one just said.
     */
    fun say(@StringRes message: Int, urgent: Boolean = false) {
        // Every track of a queue fails the same way; one notice is enough.
        val now = android.os.SystemClock.elapsedRealtime()
        if (!urgent && now - lastMessageAt < 5_000L) return
        lastMessageAt = now
        _messages.tryEmit(message)
    }

    // ---- Spotify refusing audio keys, after Square's onKeyRefused ----------

    /**
     * Whether Spotify refuses this account every song in players like this one
     * (librespot#1649), so that nothing BitChord Spot's own engine does will
     * play it. Kept across restarts; forgotten when a song streams, when a key
     * comes back, or when playback is signed out.
     *
     * Where this meets Soloist (Spotify's own player, phase S): when Soloist is
     * set up, [LibrespotDataSource] plays streamed songs through it whatever
     * this says, and while this is true it waits longer for Soloist to come up,
     * since the engine would only be refused. Downloads, episodes and a song
     * Soloist gives up on still go to the engine, which is how a song
     * streaming here can clear this. The refusal notice points to Soloist's
     * setup, or to Soloist itself once it is set up ([messageFor]).
     * Cheap; safe on any thread.
     */
    fun accountRefused(context: Context): Boolean {
        remember(context)
        return synchronized(keyLock) { refusals.accountRefused }
    }

    /** True while Spotify is refusing keys: from a refusal until a key comes back or a song plays. */
    val refusingKeys: Boolean
        get() = synchronized(keyLock) { refusals.refusing }

    /** Loads the kept account refusal the first time a context comes by. */
    private fun remember(context: Context) {
        if (keyContext == null) keyContext = context.applicationContext
        if (keyPrefs != null) return
        synchronized(keyLock) {
            if (keyPrefs != null) return
            val prefs = context.applicationContext.getSharedPreferences(KEY_PREFS, Context.MODE_PRIVATE)
            // Kept from an earlier run, unless this run already knows better.
            if (prefs.getBoolean(KEY_ACCOUNT_REFUSED, false) && !refusals.refusing) {
                refusals = KeyRefusals(accountRefused = true)
            }
            keyPrefs = prefs
            _accountRefusal.value = refusals.accountRefused
        }
    }

    /**
     * The engine's `key_refused` event: 0 over, 1 refused, 2 refused to this
     * account whatever is tried (see `Refusal` in the audio_key patch). From
     * the engine's event thread.
     *
     * Said in words, once for a run of refusals and once more if the run turns
     * out to be the account's: otherwise the song sits at the start with no
     * time on it, which looks like the app broken.
     */
    fun onKeyRefused(what: Long) {
        val notice = synchronized(keyLock) {
            val notice = refusals.onEvent(what)
            keepAccountRefused()
            notice
        }
        Log.i(TAG, "audio keys: ${if (what == 0L) "given again" else "refused ($what)"}")
        notice?.let { say(messageFor(it), urgent = it == KeyRefusals.Notice.ACCOUNT) }
    }

    /**
     * A Spotify song has started streaming: keys are being given. Not called
     * for a downloaded song, which the engine plays with the key it kept.
     */
    fun onSongStreamed() {
        synchronized(keyLock) {
            if (!refusals.refusing && !refusals.accountRefused) return
            refusals.onSongPlayed()
            keepAccountRefused()
        }
    }

    /** Playback was signed out: the next account is not known to be refused. */
    fun forgetAccountRefusal(context: Context) {
        remember(context)
        synchronized(keyLock) {
            refusals.forgetAccount()
            keepAccountRefused()
        }
    }

    /**
     * For a song that did not start: if Spotify is refusing keys, says why
     * (never "couldn't reach Spotify": the connection is fine) and returns the
     * exception to throw, which stops the queue on this song. Null otherwise.
     */
    fun refusalFor(trackUri: String): KeysRefused? {
        val notice = synchronized(keyLock) {
            if (!refusals.refusing) return null
            refusals.notice
        }
        say(messageFor(notice))
        return KeysRefused("Spotify is refusing the audio keys $trackUri needs")
    }

    @StringRes
    private fun messageFor(notice: KeyRefusals.Notice): Int = when (notice) {
        KeyRefusals.Notice.NOW -> R.string.spotify_keys_refused
        // Refused to the account: set Soloist up, or, when it is, this song
        // was one Soloist does not play (an episode, a download, one it gave up on).
        KeyRefusals.Notice.ACCOUNT ->
            if (keyContext?.let { runCatching { SoloistEngine.isSetUp(it) }.getOrDefault(false) } == true) {
                R.string.spotify_keys_refused_soloist
            } else {
                R.string.spotify_keys_refused_account
            }
    }

    /** Caller holds [keyLock]. Writes the account flag through, if it changed. */
    private fun keepAccountRefused() {
        val refused = refusals.accountRefused
        if (_accountRefusal.value == refused) return
        _accountRefusal.value = refused
        val editor = keyPrefs?.edit() ?: return
        if (refused) editor.putBoolean(KEY_ACCOUNT_REFUSED, true) else editor.remove(KEY_ACCOUNT_REFUSED)
        editor.apply()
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
        // Before the engine can report a refusal, which reads the kept one.
        remember(app)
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
