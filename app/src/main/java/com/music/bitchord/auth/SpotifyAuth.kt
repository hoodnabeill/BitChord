package com.music.bitchord.auth

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.Http
import com.music.bitchord.data.DebugLog as Log
import com.spotify.sdk.android.auth.AuthorizationClient
import com.spotify.sdk.android.auth.AuthorizationRequest
import com.spotify.sdk.android.auth.AuthorizationResponse
import com.spotify.sdk.android.auth.PKCEInformationFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.Request
import java.io.IOException
import java.util.UUID

/**
 * Spotify sign-in through the official Auth library, using the authorization
 * code flow with PKCE: the app holds no client secret, it proves it started
 * the login by sending the code verifier when it trades the code for tokens.
 *
 * Tokens live only in an encrypted store ([EncryptedPrefs.openSecure], no
 * plaintext fallback). The access token is refreshed ahead of expiry, both on
 * a timer while the process lives and on demand in [accessToken].
 *
 * Client ID and redirect URI come from BuildConfig, which reads them from
 * local.properties (written by CI from GitHub secrets).
 */
object SpotifyAuth {

    private const val TAG = "SpotifyAuth"
    private const val PREFS = "spotify_auth_secure"
    private const val TOKEN_URL = "https://accounts.spotify.com/api/token"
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
    private const val KEY_PENDING_VERIFIER = "pending_verifier"
    private const val KEY_PENDING_STATE = "pending_state"

    val SCOPES = arrayOf(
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

    /** In memory too, for the rare device whose Keystore can't open the encrypted store. */
    @Volatile private var pendingVerifier: String? = null
    @Volatile private var pendingState: String? = null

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

    /** Whether this build was given a Client ID at all. */
    val isConfigured: Boolean get() = BuildConfig.SPOTIFY_CLIENT_ID.isNotBlank()

    /**
     * Opens the encrypted store, restores the saved session and starts the
     * refresh timer. Called once from the Application, off the first frame's path.
     */
    fun init(context: Context) {
        val app = context.applicationContext
        scope.launch {
            val store = EncryptedPrefs.openSecure(app, PREFS)
            if (store == null) {
                Log.w(TAG, "encrypted store unavailable; Spotify sign-in will not survive a restart")
            }
            prefs = store
            _session.value = store?.let(::readSession)
            if (_session.value != null && _session.value?.displayName == null) {
                runCatching { loadProfile() }
            }
            keepFresh()
        }
    }

    /**
     * The intent that starts Spotify's login, in the browser: Spotify's own
     * accounts page, which sends the browser back to the redirect URI when
     * done; [SpotifyRedirectActivity] catches that and calls
     * [completeRedirect]. The Spotify app's single sign-on (what the Auth
     * library's login activity tries first) is skipped on purpose: it answered
     * AUTHENTICATION_SERVICE_UNAVAILABLE / _UNKNOWN_ERROR for this app, and the
     * browser page shows Spotify's real error instead. A fresh PKCE pair and
     * state are made for every attempt; the request URI still comes from the
     * Auth library, so client ID, scopes and PKCE are built exactly as before.
     */
    fun loginIntent(activity: Activity): Intent {
        val pkce = PKCEInformationFactory.create()
        val state = UUID.randomUUID().toString()
        pendingVerifier = pkce.verifier
        pendingState = state
        prefs?.edit()
            ?.putString(KEY_PENDING_VERIFIER, pkce.verifier)
            ?.putString(KEY_PENDING_STATE, state)
            ?.apply()
        val request = AuthorizationRequest.Builder(
            BuildConfig.SPOTIFY_CLIENT_ID,
            AuthorizationResponse.Type.CODE,
            BuildConfig.SPOTIFY_REDIRECT_URI,
        )
            .setScopes(SCOPES)
            .setState(state)
            .setPkceInformation(pkce)
            .build()
        if (_status.value is Status.Failed) _status.value = Status.Idle
        return Intent(Intent.ACTION_VIEW, request.toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * The browser came back to the redirect URI ([uri] carries `code` and
     * `state`, or `error`): checks the state, trades the code for tokens with
     * the PKCE verifier saved by [loginIntent], then reads the profile.
     */
    fun completeRedirect(uri: Uri) {
        scope.launch {
            // A cold start through the redirect: let init() open the store
            // that holds the pending verifier first.
            withTimeoutOrNull(5_000) { while (prefs == null) delay(50) }
            val error = uri.getQueryParameter("error")
            val code = uri.getQueryParameter("code")
            val verifier = pendingVerifier ?: prefs?.getString(KEY_PENDING_VERIFIER, null)
            val expectedState = pendingState ?: prefs?.getString(KEY_PENDING_STATE, null)
            clearPending()
            when {
                // Pressed Cancel on Spotify's page: nothing to report.
                error == "access_denied" -> _status.value = Status.Idle
                error != null -> _status.value = Status.Failed("Spotify sign-in failed: $error")
                code.isNullOrBlank() || verifier == null ->
                    _status.value = Status.Failed("Spotify sign-in didn't return a code. Try again.")
                expectedState != null && uri.getQueryParameter("state") != expectedState ->
                    _status.value = Status.Failed("Spotify sign-in answered a different request. Try again.")
                else -> {
                    _status.value = Status.Working
                    try {
                        exchangeCode(code, verifier)
                        loadProfile()
                        _status.value = Status.Idle
                    } catch (e: Exception) {
                        Log.w(TAG, "code exchange failed", e)
                        _status.value = Status.Failed(e.message ?: "Couldn't finish signing in to Spotify.")
                    }
                }
            }
        }
    }

    /** Handles what the login activity returned: trades the code for tokens, then reads the profile. */
    suspend fun completeLogin(resultCode: Int, data: Intent?) {
        val response = AuthorizationClient.getResponse(resultCode, data)
        val verifier = pendingVerifier ?: prefs?.getString(KEY_PENDING_VERIFIER, null)
        val expectedState = pendingState ?: prefs?.getString(KEY_PENDING_STATE, null)
        clearPending()
        when (response.type) {
            AuthorizationResponse.Type.CODE -> {
                val code = response.code
                when {
                    code.isNullOrBlank() || verifier == null ->
                        _status.value = Status.Failed("Spotify sign-in didn't return a code. Try again.")
                    expectedState != null && response.state != expectedState ->
                        _status.value = Status.Failed("Spotify sign-in answered a different request. Try again.")
                    else -> try {
                        exchangeCode(code, verifier)
                        loadProfile()
                        _status.value = Status.Idle
                    } catch (e: Exception) {
                        Log.w(TAG, "code exchange failed", e)
                        _status.value = Status.Failed(e.message ?: "Couldn't finish signing in to Spotify.")
                    }
                }
            }
            AuthorizationResponse.Type.ERROR ->
                _status.value = Status.Failed("Spotify sign-in failed: ${response.error ?: "unknown error"}")
            // Backed out of the login, or it closed without an answer: nothing to report.
            else -> _status.value = Status.Idle
        }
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

    fun signOut() {
        _session.value = null
        _status.value = Status.Idle
        clearPending()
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
        if (refreshToken.isNullOrBlank()) {
            signOut()
            return@withLock true
        }
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", BuildConfig.SPOTIFY_CLIENT_ID)
            .build()
        try {
            val token = postToken(body)
            save(fromTokenResponse(token, previous = current))
            true
        } catch (e: TokenRejected) {
            Log.w(TAG, "refresh token rejected (${e.message}); signing out")
            signOut()
            _status.value = Status.Failed("Your Spotify session ended. Sign in again.")
            _sessionEnded.trySend(Unit)
            true
        } catch (e: Exception) {
            Log.w(TAG, "token refresh failed, will retry", e)
            false
        }
    }

    private suspend fun exchangeCode(code: String, verifier: String) {
        val body = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", BuildConfig.SPOTIFY_REDIRECT_URI)
            .add("client_id", BuildConfig.SPOTIFY_CLIENT_ID)
            .add("code_verifier", verifier)
            .build()
        save(fromTokenResponse(postToken(body), previous = null))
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

    private class TokenRejected(message: String) : IOException(message)

    private suspend fun postToken(body: FormBody): JsonObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(TOKEN_URL).post(body).build()
        Http.client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val parsed = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val (message, revoked) = SpotifyTokens.failure(response.code, parsed)
                // invalid_grant: the code or refresh token is no longer any good.
                if (revoked) throw TokenRejected(message)
                throw IOException("Spotify token request failed: $message")
            }
            parsed ?: throw IOException("Spotify token response was not JSON")
        }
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
            ?.apply()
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

    private fun clearPending() {
        pendingVerifier = null
        pendingState = null
        prefs?.edit()?.remove(KEY_PENDING_VERIFIER)?.remove(KEY_PENDING_STATE)?.apply()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
}
