package com.music.bitchord.auth

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.BuildConfig
import com.music.bitchord.R
import com.music.bitchord.data.Http
import com.music.bitchord.data.DebugLog as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import java.io.IOException

/**
 * The Web API sign-in, with the Spotify Client ID the user registered
 * themselves (the guided setup on [com.music.bitchord.ui.screens.SpotifyAccountScreen]).
 * Every developer app is capped at five users by Spotify, so each user brings
 * their own; it is kept on the device ([clientId]) and is the only Client ID
 * the Web API is called with. A dev build may prefill the setup with the one
 * baked into it ([prefillClientId]); nothing else reads that.
 *
 * Authorization code flow with PKCE (no client secret anywhere), coming back
 * over the loopback redirect `http://127.0.0.1:5588/login` ([SpotifyLoopback]),
 * which is what the user registers in their dashboard.
 *
 * Playback signs in separately, as librespot's client ([SpotifyStreamingAuth]);
 * [signOut] ends both.
 *
 * Tokens live only in an encrypted store ([EncryptedPrefs.openSecure], no
 * plaintext fallback). The access token is refreshed ahead of expiry, both on
 * a timer while the process lives and on demand in [accessToken].
 */
object SpotifyAuth {

    private const val TAG = "SpotifyAuth"
    private const val PREFS = "spotify_auth_secure"
    /** Plain prefs: a Client ID is public (PKCE), and the setup needs it before the encrypted store opens. */
    private const val SETUP_PREFS = "spotify_setup"
    private const val KEY_CLIENT_ID = "client_id"
    private const val ME_URL = "https://api.spotify.com/v1/me"

    /** How long to wait before trying a failed refresh again (network trouble, not a revoked grant). */
    private const val RETRY_MS = 60_000L

    private const val KEY_ACCESS = "access_token"
    private const val KEY_REFRESH = "refresh_token"
    private const val KEY_EXPIRES_AT = "expires_at"
    private const val KEY_ISSUED_AT = "issued_at"
    private const val KEY_SCOPE = "scope"
    private const val KEY_DISPLAY_NAME = "display_name"
    private const val KEY_USER_ID = "user_id"

    /** Where the user's developer app is registered. */
    const val DASHBOARD_URL = "https://developer.spotify.com/dashboard"

    /** What the user registers as the Redirect URI in their developer app. */
    const val REDIRECT_URI = SpotifyLoopback.REDIRECT_URI

    val SCOPES = listOf(
        "user-library-read",
        "user-library-modify",
        "playlist-read-private",
        "playlist-modify-private",
        "user-top-read",
        "user-read-recently-played",
        "user-read-playback-state",
        "user-modify-playback-state",
        "app-remote-control",
    )

    data class Session(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAtMs: Long,
        val scope: String?,
        val displayName: String?,
        val userId: String?,
        /** When the access token was issued; 0 for a session saved before this was recorded. */
        val issuedAtMs: Long = 0L,
    )

    sealed interface Status {
        data object Idle : Status
        data object Working : Status
        data class Failed(val message: String) : Status
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var setupPrefs: SharedPreferences? = null
    @Volatile private var app: Context? = null
    private var connectJob: Job? = null

    private val _clientId = MutableStateFlow("")

    /** The Client ID the user registered; blank until the setup is done. */
    val clientId: StateFlow<String> = _clientId.asStateFlow()

    /**
     * What the setup's Client ID field starts with: the saved one, or in a
     * dev build the one baked in from local.properties (blank otherwise).
     */
    val prefillClientId: String
        get() = _clientId.value.ifBlank { BuildConfig.SPOTIFY_CLIENT_ID_PREFILL.trim() }

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /**
     * Held until someone collects it: a revocation found during a cold start,
     * before the activity's screen collects [sessionEnded], is still shown.
     */
    private val _sessionEnded = Channel<Unit>(Channel.CONFLATED)

    /**
     * Emits when Spotify revoked the session on its own (the refresh token
     * stopped working), as opposed to the user signing out, so the app can
     * say why it is suddenly signed out. Each event is delivered once.
     */
    val sessionEnded: Flow<Unit> = _sessionEnded.receiveAsFlow()

    /** Whether the user has given the app their Client ID. */
    val isConfigured: Boolean get() = _clientId.value.isNotBlank()

    /**
     * Reads the saved Client ID, opens the encrypted store, restores the
     * saved session and starts the refresh timer. Called once from the
     * Application, off the first frame's path.
     */
    fun init(context: Context) {
        val appContext = context.applicationContext
        app = appContext
        val setup = appContext.getSharedPreferences(SETUP_PREFS, Context.MODE_PRIVATE)
        setupPrefs = setup
        _clientId.value = setup.getString(KEY_CLIENT_ID, null).orEmpty()
        scope.launch {
            val store = EncryptedPrefs.openSecure(appContext, PREFS)
            if (store == null) {
                Log.w(TAG, "encrypted store unavailable; Spotify sign-in will not survive a restart")
            }
            prefs = store
            val saved = store?.let(::readSession)
            // A session from before the per-user setup was minted for the
            // Client ID baked into that build: keep refreshing it with that one.
            val baked = BuildConfig.SPOTIFY_CLIENT_ID_PREFILL.trim()
            if (saved != null && _clientId.value.isBlank() && baked.isNotEmpty()) {
                storeClientId(baked)
            }
            _session.value = saved?.takeIf { _clientId.value.isNotBlank() }
            if (_session.value != null && _session.value?.displayName == null) {
                runCatching { loadProfile() }
            }
            keepFresh()
        }
    }

    /**
     * Saves [value] as the user's Client ID and signs in to the Web API with
     * it: the browser opens Spotify's consent page and comes back over the
     * loopback redirect. A different Client ID drops tokens issued for the
     * old one, which only that app could refresh.
     */
    fun connect(context: Context, value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return
        if (connectJob?.isActive == true) return
        val appContext = context.applicationContext
        app = appContext
        if (trimmed != _clientId.value) {
            endWebSession()
            storeClientId(trimmed)
        }
        _status.value = Status.Working
        connectJob = scope.launch {
            try {
                val grant = SpotifyLoopback.authorize(
                    appContext,
                    clientId = trimmed,
                    scopes = SCOPES,
                    doneMessage = appContext.getString(R.string.spotify_browser_done),
                    returnLabel = appContext.getString(R.string.spotify_browser_return),
                    returnLink = SpotifyRedirectActivity.returnLink(appContext),
                )
                save(fromTokenResponse(SpotifyLoopback.exchange(grant), previous = null))
                loadProfile()
                _status.value = Status.Idle
            } catch (e: SpotifyLoopback.Denied) {
                _status.value = Status.Idle
            } catch (e: kotlinx.coroutines.CancellationException) {
                _status.value = Status.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Web API sign-in failed", e)
                _status.value = Status.Failed(e.message ?: "Couldn't finish signing in to Spotify.")
            }
        }
    }

    /** Forgets the Client ID (and the Web API session that needs it), so the setup starts over. */
    fun forgetClientId() {
        endWebSession()
        storeClientId("")
    }

    private fun storeClientId(value: String) {
        setupPrefs?.edit()?.putString(KEY_CLIENT_ID, value.ifEmpty { null })?.commit()
        _clientId.value = value
    }

    /** A valid access token, refreshed first if it is close to expiring. Null when signed out. */
    suspend fun accessToken(): String? {
        val current = _session.value ?: return null
        if (SpotifyTokens.isFresh(current, System.currentTimeMillis())) return current.accessToken
        refresh(current)
        return _session.value?.accessToken
    }

    /**
     * The Web API answered 401 to [rejected]: refreshes it (unless another
     * caller already has) and returns the token to retry with, or null when
     * signed out or the refresh failed.
     */
    suspend fun refreshAfterRejection(rejected: String): String? {
        val current = _session.value ?: return null
        if (current.accessToken == rejected) refresh(current)
        return _session.value?.accessToken?.takeIf { it != rejected }
    }

    /**
     * Signs out of Spotify entirely: the Web API session and the playback
     * one ([SpotifyStreamingAuth], with the engine's own credential). The
     * Client ID stays, so signing back in is one tap.
     */
    fun signOut() {
        SpotifyLoopback.cancel()
        connectJob?.cancel()
        endWebSession()
        _status.value = Status.Idle
        SpotifyStreamingAuth.signOut()
    }

    /** Drops the Web API tokens only. */
    private fun endWebSession() {
        _session.value = null
        prefs?.edit()?.clear()?.apply()
    }

    /** Refreshes ahead of every expiry for as long as a session exists. */
    private suspend fun keepFresh() {
        _session.collectLatest { current ->
            if (current == null || current.refreshToken.isNullOrBlank()) return@collectLatest
            val wait = SpotifyTokens.refreshDelayMs(current, System.currentTimeMillis())
            if (wait > 0) delay(wait)
            while (true) {
                // A successful refresh replaces the session, which restarts this block.
                if (!refresh(current)) delay(RETRY_MS) else break
            }
        }
    }

    /**
     * Swaps [stale]'s refresh token for a new access token. Returns true when
     * there is nothing more to retry: refreshed, already refreshed by someone
     * else, or signed out because the grant was revoked.
     */
    private suspend fun refresh(stale: Session): Boolean = refreshMutex.withLock {
        val current = _session.value ?: return@withLock true
        // Another caller refreshed while this one waited for the lock.
        if (current.accessToken != stale.accessToken) return@withLock true
        val refreshToken = current.refreshToken
        if (refreshToken.isNullOrBlank() || _clientId.value.isBlank()) {
            endWebSession()
            return@withLock true
        }
        try {
            val token = SpotifyLoopback.refresh(refreshToken, _clientId.value)
            save(fromTokenResponse(token, previous = current))
            true
        } catch (e: SpotifyLoopback.TokenRejected) {
            Log.w(TAG, "refresh token rejected (${e.message}); signing out of the Web API")
            endWebSession()
            _status.value = Status.Failed("Your Spotify session ended. Sign in again.")
            _sessionEnded.trySend(Unit)
            true
        } catch (e: Exception) {
            Log.w(TAG, "token refresh failed, will retry", e)
            false
        }
    }

    /** Reads `GET /v1/me` for the name the account page shows. */
    private suspend fun loadProfile() {
        val token = accessToken() ?: return
        val me = withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(ME_URL)
                .header("Authorization", "Bearer $token")
                .build()
            Http.client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IOException("Spotify profile: HTTP ${response.code}")
                json.parseToJsonElement(text).jsonObject
            }
        }
        val id = me.string("id")
        val name = me.string("display_name")?.takeIf { it.isNotBlank() } ?: id
        _session.value?.let { save(it.copy(displayName = name, userId = id)) }
    }

    private fun fromTokenResponse(token: JsonObject, previous: Session?): Session =
        SpotifyTokens.session(token, previous, System.currentTimeMillis())

    private fun save(session: Session) {
        prefs?.edit()
            ?.putString(KEY_ACCESS, session.accessToken)
            ?.putString(KEY_REFRESH, session.refreshToken)
            ?.putLong(KEY_EXPIRES_AT, session.expiresAtMs)
            ?.putLong(KEY_ISSUED_AT, session.issuedAtMs)
            ?.putString(KEY_SCOPE, session.scope)
            ?.putString(KEY_DISPLAY_NAME, session.displayName)
            ?.putString(KEY_USER_ID, session.userId)
            // commit(), not apply(): Spotify may retire the old refresh token
            // as it issues this one, so the copy on disk must land.
            ?.commit()
        _session.value = session
    }

    private fun readSession(store: SharedPreferences): Session? {
        val access = store.getString(KEY_ACCESS, null) ?: return null
        return Session(
            accessToken = access,
            refreshToken = store.getString(KEY_REFRESH, null),
            expiresAtMs = store.getLong(KEY_EXPIRES_AT, 0L),
            scope = store.getString(KEY_SCOPE, null),
            displayName = store.getString(KEY_DISPLAY_NAME, null),
            userId = store.getString(KEY_USER_ID, null),
            issuedAtMs = store.getLong(KEY_ISSUED_AT, 0L),
        )
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
}
