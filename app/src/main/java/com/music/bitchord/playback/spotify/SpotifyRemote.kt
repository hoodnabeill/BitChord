package com.music.bitchord.playback.spotify

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import java.lang.ref.WeakReference
import androidx.annotation.StringRes
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.android.appremote.api.error.AuthenticationFailedException
import com.spotify.android.appremote.api.error.CouldNotFindSpotifyApp
import com.spotify.android.appremote.api.error.NotLoggedInException
import com.spotify.android.appremote.api.error.OfflineModeException
import com.spotify.android.appremote.api.error.UnsupportedFeatureVersionException
import com.spotify.android.appremote.api.error.UserNotAuthorizedException
import com.spotify.protocol.client.Subscription
import com.spotify.protocol.types.PlayerState as RemotePlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The connection to the Spotify app through the App Remote SDK.
 *
 * The Spotify app plays the audio; this only holds the IPC link to it and
 * mirrors its player state into [playerState]. The link is opened when the
 * app starts ([start]), opened again whenever it drops (Spotify killed,
 * updated, logged out) with a growing back-off while BitChord is on screen,
 * and closed on sign-out ([stop]). In the background a dropped link is left
 * down: reconnecting would start the Spotify app again behind the listener's
 * back (after they swiped it away, say). The next command, or BitChord coming
 * back to the foreground, connects again. A missing Spotify app is a state of its own, [Connection.NotInstalled],
 * so the UI can say so instead of retrying forever.
 *
 * Everything here runs on the main thread, where App Remote delivers its
 * callbacks.
 */
object SpotifyRemote {

    private const val TAG = "SpotifyRemote"

    /** First retry after a drop; doubled per failure up to [MAX_RETRY_MS]. */
    private const val FIRST_RETRY_MS = 2_000L
    private const val MAX_RETRY_MS = 60_000L

    /** Why the last attempt failed, for the message shown to the listener. */
    enum class Reason { NOT_LOGGED_IN, NOT_AUTHORIZED, OUTDATED, OFFLINE, OTHER }

    sealed interface Connection {
        data object Idle : Connection
        data object Connecting : Connection
        data object Connected : Connection
        /** The Spotify app isn't on this phone; nothing to retry until it is. */
        data object NotInstalled : Connection
        data class Failed(val reason: Reason, val detail: String?) : Connection
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _connection = MutableStateFlow<Connection>(Connection.Idle)
    val connection: StateFlow<Connection> = _connection.asStateFlow()

    private val _playerState = MutableStateFlow<RemotePlayerState?>(null)

    /** The Spotify app's player, as App Remote last reported it; null while disconnected. */
    val playerState: StateFlow<RemotePlayerState?> = _playerState.asStateFlow()

    /** The live link, or null while there is none. */
    @Volatile
    var remote: SpotifyAppRemote? = null
        private set

    private var appContext: Context? = null

    /**
     * The activity that last called [start], kept weakly: Spotify's "allow"
     * screen can only be opened from an activity, and a play request (which
     * has no activity of its own) uses this one while it is still alive.
     */
    private var lastActivity: WeakReference<Activity>? = null
    private var wanted = false
    private var generation = 0
    private var failures = 0
    private var retryJob: Job? = null
    private var subscription: Subscription<RemotePlayerState>? = null

    /**
     * Keeps a connection open from now on: connects at once unless a link is
     * already up or on its way. Called on app start and every time the app
     * comes back to the foreground, which is also when a missing Spotify app
     * is looked for again.
     *
     * An [Activity] lets Spotify show its one-time "allow BitChord to control
     * playback" screen if it needs to; reconnects in the background don't.
     */
    fun start(context: Context) = onMain {
        appContext = context.applicationContext
        wanted = true
        val state = _connection.value
        if (state == Connection.Connecting) return@onMain
        if (remote?.isConnected == true) return@onMain
        retryJob?.cancel()
        if (remote != null) dropLink()
        // Compose's LocalContext is usually a wrapper (locale, theme) around
        // the activity, not the activity itself: unwrap it, or Spotify's
        // one-time "allow" screen is never offered and every connect is refused.
        val activity = context.findActivity()
        if (activity != null) lastActivity = WeakReference(activity)
        connect(activity ?: context, interactive = activity != null)
    }

    /** Closes the link and stops reconnecting, on sign-out. */
    fun stop() = onMain {
        wanted = false
        generation++
        retryJob?.cancel()
        retryJob = null
        dropLink()
        failures = 0
        _connection.value = Connection.Idle
    }

    /**
     * The live link, connecting first if there is none; null when Spotify is
     * missing, refused, or didn't answer within [timeoutMs].
     */
    suspend fun awaitConnected(timeoutMs: Long): SpotifyAppRemote? = withContext(Dispatchers.Main.immediate) {
        remote?.takeIf { it.isConnected }?.let { return@withContext it }
        val activity = lastActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        val context = activity ?: appContext ?: return@withContext null
        if (_connection.value != Connection.Connecting) {
            retryJob?.cancel()
            wanted = true
            // A tap on a song while the app is on screen may show Spotify's
            // "allow" screen; it is skipped when Spotify already allowed it.
            connect(context, interactive = activity != null && appOnScreen())
        }
        withTimeoutOrNull(timeoutMs) {
            _connection.first { it != Connection.Connecting && it != Connection.Idle }
        }
        remote?.takeIf { it.isConnected }
    }

    private fun connect(context: Context, interactive: Boolean) {
        // The user's own Client ID from the setup (SpotifyAuth). App Remote
        // is the interim player until playback moves onto librespot.
        val clientId = com.music.bitchord.auth.SpotifyAuth.clientId.value
        if (clientId.isBlank()) {
            _connection.value = Connection.Failed(Reason.OTHER, "no Spotify Client ID set up")
            return
        }
        if (!SpotifyAppRemote.isSpotifyInstalled(context)) {
            Log.w(TAG, "Spotify app is not installed")
            dropLink()
            _connection.value = Connection.NotInstalled
            return
        }
        val attempt = ++generation
        _connection.value = Connection.Connecting
        val params = ConnectionParams.Builder(clientId)
            .setRedirectUri(com.music.bitchord.auth.SpotifyAuth.REDIRECT_URI)
            .showAuthView(interactive)
            .build()
        val listener = object : Connector.ConnectionListener {
            override fun onConnected(appRemote: SpotifyAppRemote) {
                if (attempt != generation || !wanted) {
                    SpotifyAppRemote.disconnect(appRemote)
                    return
                }
                Log.d(TAG, "connected to Spotify")
                remote = appRemote
                failures = 0
                _connection.value = Connection.Connected
                subscribe(appRemote)
            }

            // Called for a failed attempt and, later, for a link that drops.
            override fun onFailure(error: Throwable) {
                if (attempt != generation) return
                onLost(error)
            }
        }
        try {
            SpotifyAppRemote.connect(context, params, listener)
        } catch (e: Exception) {
            onLost(e)
        }
    }

    private fun subscribe(appRemote: SpotifyAppRemote) {
        subscription?.cancel()
        val sub = appRemote.playerApi.subscribeToPlayerState()
        sub.setEventCallback { state -> if (remote === appRemote) _playerState.value = state }
        sub.setErrorCallback { error -> if (remote === appRemote) onLost(error) }
        subscription = sub
    }

    private fun onLost(error: Throwable) {
        Log.w(TAG, "Spotify link failed or dropped: ${error.javaClass.simpleName}: ${error.message}")
        dropLink()
        _connection.value = when (error) {
            is CouldNotFindSpotifyApp -> Connection.NotInstalled
            is NotLoggedInException -> Connection.Failed(Reason.NOT_LOGGED_IN, error.message)
            is UserNotAuthorizedException, is AuthenticationFailedException ->
                Connection.Failed(Reason.NOT_AUTHORIZED, error.message)
            is UnsupportedFeatureVersionException -> Connection.Failed(Reason.OUTDATED, error.message)
            is OfflineModeException -> Connection.Failed(Reason.OFFLINE, error.message)
            else -> Connection.Failed(Reason.OTHER, error.message)
        }
        if (_connection.value != Connection.NotInstalled) scheduleRetry()
    }

    private fun scheduleRetry() {
        if (!wanted) return
        val wait = (FIRST_RETRY_MS shl failures.coerceAtMost(5)).coerceAtMost(MAX_RETRY_MS)
        failures++
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(wait)
            val context = appContext ?: return@launch
            // Left for [start] to pick up when the app comes back.
            if (!appOnScreen()) return@launch
            if (wanted && remote == null && _connection.value != Connection.Connecting) {
                connect(context, interactive = false)
            }
        }
    }

    /** Whether any BitChord activity is started; true if the process lifecycle can't be read. */
    private fun appOnScreen(): Boolean = runCatching {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(true)

    private fun dropLink() {
        subscription?.cancel()
        subscription = null
        remote?.let { runCatching { SpotifyAppRemote.disconnect(it) } }
        remote = null
        _playerState.value = null
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private fun onMain(block: () -> Unit) {
        scope.launch { block() }
    }

    /** What to tell the listener about [connection] when a play request can't go through. */
    @StringRes
    fun messageFor(connection: Connection): Int = when (connection) {
        Connection.NotInstalled -> R.string.spotify_app_missing
        is Connection.Failed -> when (connection.reason) {
            Reason.NOT_LOGGED_IN -> R.string.spotify_app_logged_out
            Reason.NOT_AUTHORIZED -> R.string.spotify_app_not_authorized
            Reason.OUTDATED -> R.string.spotify_app_outdated
            Reason.OFFLINE -> R.string.spotify_app_offline
            Reason.OTHER -> R.string.spotify_app_unreachable
        }
        else -> R.string.spotify_app_unreachable
    }
}
