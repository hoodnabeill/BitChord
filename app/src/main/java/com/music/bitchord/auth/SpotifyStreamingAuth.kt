/*
 * The playback sign-in, after Square's SpotifyOAuth.authorize / TokenStore
 * (github.com/Lelonio/Square, GPL-3.0).
 */
package com.music.bitchord.auth

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The sign-in librespot plays with: OAuth (PKCE, loopback redirect) as
 * librespot's own "keymaster" client, the only Client ID Spotify's access
 * point accepts for audio. Kept apart from the Web API session
 * ([SpotifyAuth]) on purpose: tokens only work for the client they were
 * issued to, and the Web API runs on the user's own Client ID.
 *
 * Tokens live only in an encrypted store ([EncryptedPrefs.openSecure]).
 * [accessToken] hands out a fresh one, refreshing under a lock (Spotify
 * rotates the refresh token, so two refreshes at once would retire each
 * other's). The playback engine is started with [CLIENT_ID] and that token;
 * after its first handshake it also keeps a credential of its own
 * ([EngineCredentials]), which [signOut] deletes with the tokens.
 */
object SpotifyStreamingAuth {

    private const val TAG = "SpotifyStreamingAuth"
    private const val PREFS = "spotify_stream_secure"

    /**
     * librespot's client id. The engine's session must carry this same id:
     * login5 issues the access point's token against it, and it has to match
     * the one the OAuth token was minted for.
     */
    const val CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"

    /** librespot's scopes; `streaming` is the one the access point checks. */
    val SCOPES = listOf(
        "app-remote-control",
        "playlist-modify",
        "playlist-modify-private",
        "playlist-modify-public",
        "playlist-read",
        "playlist-read-collaborative",
        "playlist-read-private",
        "streaming",
        "user-follow-modify",
        "user-follow-read",
        "user-library-modify",
        "user-library-read",
        "user-modify",
        "user-modify-playback-state",
        "user-modify-private",
        "user-personalized",
        "user-read-currently-playing",
        "user-read-email",
        "user-read-play-history",
        "user-read-playback-position",
        "user-read-playback-state",
        "user-read-private",
        "user-read-recently-played",
        "user-top-read",
    )

    private const val KEY_ACCESS = "access_token"
    private const val KEY_REFRESH = "refresh_token"
    private const val KEY_EXPIRES_AT = "expires_at"
    private const val KEY_ISSUED_AT = "issued_at"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()

    @Volatile private var app: Context? = null
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var session: SpotifyAuth.Session? = null
    private var signInJob: Job? = null

    private val _signedIn = MutableStateFlow(false)

    /** Whether the engine can authenticate: OAuth tokens, or a credential the engine kept. */
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    private val _status = MutableStateFlow<SpotifyAuth.Status>(SpotifyAuth.Status.Idle)
    val status: StateFlow<SpotifyAuth.Status> = _status.asStateFlow()

    /** Opens the encrypted store and restores the session. Called once from the Application. */
    fun init(context: Context) {
        val appContext = context.applicationContext
        app = appContext
        scope.launch {
            val store = EncryptedPrefs.openSecure(appContext, PREFS)
            if (store == null) Log.w(TAG, "encrypted store unavailable; the playback sign-in will not survive a restart")
            prefs = store
            session = store?.let(::read)
            publish()
        }
    }

    /**
     * Opens Spotify's sign-in page in the browser for librespot's client and
     * waits for it to come back over the loopback redirect. Progress and
     * failures go to [status].
     */
    fun signIn(context: Context) {
        if (signInJob?.isActive == true) return
        val appContext = context.applicationContext
        app = appContext
        _status.value = SpotifyAuth.Status.Working
        signInJob = scope.launch {
            try {
                val grant = SpotifyLoopback.authorize(
                    appContext,
                    clientId = CLIENT_ID,
                    scopes = SCOPES,
                    doneMessage = appContext.getString(R.string.spotify_browser_done),
                    returnLabel = appContext.getString(R.string.spotify_browser_return),
                    returnLink = SpotifyRedirectActivity.returnLink(appContext),
                )
                val token = SpotifyLoopback.exchange(grant)
                save(SpotifyTokens.session(token, previous = null, nowMs = System.currentTimeMillis()))
                _status.value = SpotifyAuth.Status.Idle
            } catch (e: SpotifyLoopback.Denied) {
                _status.value = SpotifyAuth.Status.Idle
            } catch (e: kotlinx.coroutines.CancellationException) {
                _status.value = SpotifyAuth.Status.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "playback sign-in failed", e)
                _status.value = SpotifyAuth.Status.Failed(e.message ?: "Couldn't sign in to Spotify.")
            }
        }
    }

    /**
     * A valid access token for [CLIENT_ID], refreshed first if it is close
     * to expiring. Null when there is none (signed out, or only the engine's
     * own credential is left).
     */
    suspend fun accessToken(): String? {
        val current = session ?: return null
        if (SpotifyTokens.isFresh(current, System.currentTimeMillis())) return current.accessToken
        return refreshMutex.withLock {
            val latest = session ?: return@withLock null
            if (latest.accessToken != current.accessToken) return@withLock latest.accessToken
            val refreshToken = latest.refreshToken ?: return@withLock null
            try {
                val token = SpotifyLoopback.refresh(refreshToken, CLIENT_ID)
                save(SpotifyTokens.session(token, previous = latest, nowMs = System.currentTimeMillis()))
                session?.accessToken
            } catch (e: SpotifyLoopback.TokenRejected) {
                // The OAuth session is gone; the engine's own credential, if
                // it has one, still logs in, so only the tokens are dropped.
                Log.w(TAG, "playback refresh token rejected (${e.message})")
                clearTokens()
                null
            } catch (e: Exception) {
                Log.w(TAG, "playback token refresh failed", e)
                null
            }
        }
    }

    /** Drops the tokens and the engine's own credential. */
    fun signOut() {
        SpotifyLoopback.cancel()
        signInJob?.cancel()
        clearTokens()
        app?.let(EngineCredentials::clear)
        // A refusal was this account's; the next one is not known to be refused.
        app?.let(com.music.bitchord.playback.librespot.LibrespotSession::forgetAccountRefusal)
        _status.value = SpotifyAuth.Status.Idle
        publish()
    }

    private fun clearTokens() {
        session = null
        prefs?.edit()?.clear()?.commit()
        publish()
    }

    private fun publish() {
        val context = app
        _signedIn.value = session != null || (context != null && EngineCredentials.exist(context))
    }

    /**
     * Written with commit(): Spotify retires a refresh token as it issues the
     * next, so once a refresh succeeds the copy on disk is the only way back in.
     */
    private fun save(value: SpotifyAuth.Session) {
        prefs?.edit()
            ?.putString(KEY_ACCESS, value.accessToken)
            ?.putString(KEY_REFRESH, value.refreshToken)
            ?.putLong(KEY_EXPIRES_AT, value.expiresAtMs)
            ?.putLong(KEY_ISSUED_AT, value.issuedAtMs)
            ?.commit()
        session = value
        publish()
    }

    private fun read(store: SharedPreferences): SpotifyAuth.Session? {
        val access = store.getString(KEY_ACCESS, null) ?: return null
        return SpotifyAuth.Session(
            accessToken = access,
            refreshToken = store.getString(KEY_REFRESH, null),
            expiresAtMs = store.getLong(KEY_EXPIRES_AT, 0L),
            scope = null,
            displayName = null,
            userId = null,
            issuedAtMs = store.getLong(KEY_ISSUED_AT, 0L),
        )
    }
}
