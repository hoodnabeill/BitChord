package com.music.bitchord.playback.spotify

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.Player
import com.music.bitchord.R
import com.music.bitchord.auth.SpotifyAuth
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.spotify.SpotifyHttp
import com.music.bitchord.data.spotify.SpotifyIds
import com.music.bitchord.data.spotify.SpOffset
import com.music.bitchord.data.spotify.SpStartPlayback
import com.music.bitchord.data.spotify.bestUrl
import com.music.bitchord.data.spotify.durationText
import com.music.bitchord.data.spotify.toSong
import com.music.bitchord.playback.PlaybackController
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.playback.SleepTimer
import com.music.bitchord.ui.rememberIsForeground
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.protocol.client.CallResult
import com.spotify.protocol.types.PlayerState as RemotePlayerState
import com.spotify.protocol.types.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * [PlaybackController] over the Spotify app, through App Remote.
 *
 * The Spotify app plays the audio and owns the system side of it: its own
 * media session, notification, lock-screen and headset controls. BitChord's
 * screens drive it through this object exactly as they drive the Media3
 * controller, and read it back as the same [PlayerState] — the now-playing
 * screen, the mini player and the queue sheet don't know the difference.
 * BitChord's own playback service stays idle meanwhile, which is what keeps
 * a second media notification from appearing (see `PlaybackService.onUpdateNotification`).
 *
 * How a list is played, so Next and Previous follow it:
 * - An album, a playlist or Liked Songs played in page order plays as that
 *   Spotify context: `play(contextUri)` then `skipToIndex(contextUri, i)`.
 *   If the track that lands isn't the one tapped (a page can hide entries
 *   Spotify still counts), the Web API restarts the context at the tapped
 *   track's URI.
 * - Any other list (search, home shelves, an artist's songs, history) starts
 *   its track through App Remote and then becomes Spotify's own list through
 *   the Web API (`PUT /me/player/play` with its URIs), so it carries on even
 *   with BitChord in the background. If that call is refused, BitChord walks
 *   the list itself.
 *
 * App Remote reports only the current track. The queue sheet shows the list
 * that was played, or — for music started elsewhere, or while Spotify
 * shuffles — the current track followed by `GET /me/player/queue`.
 */
object SpotifyPlayback : PlaybackController {

    private const val TAG = "SpotifyPlayback"

    /** How long a play request waits for the Spotify app to connect. */
    private const val CONNECT_TIMEOUT_MS = 10_000L

    /** How long one App Remote command may take to be acknowledged. */
    private const val COMMAND_TIMEOUT_MS = 8_000L

    /** How long the tapped track is shown as loading before the player's own report wins. */
    private const val PENDING_TIMEOUT_MS = 6_000L

    /** How long to wait for the tapped track to land before correcting the start. */
    private const val LANDING_TIMEOUT_MS = 4_000L

    /** A jump in Spotify's reported position bigger than this was a seek, not drift. */
    private const val SEEK_THRESHOLD_MS = 1_500L

    /** Previous restarts the track past this point, as BitChord's own player does. */
    private const val RESTART_THRESHOLD_MS = 3_000L

    /** How many of a list's tracks around the tapped one are handed to Spotify. */
    private const val TRACKSET_BEFORE = 20
    private const val TRACKSET_SIZE = 100

    /** How many of Spotify's upcoming tracks the queue sheet shows. */
    private const val QUEUE_PREVIEW = 50

    /** How many tracks one Add to queue / Play next of a whole list hands Spotify. */
    private const val MAX_BULK_QUEUE = 100

    /** How long a fresh link is given to report the Spotify app's player. */
    private const val STATE_WAIT_MS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val position = PlaybackPosition()
    private val _state = MutableStateFlow(PlayerState(position = position))
    override val state: StateFlow<PlayerState> = _state.asStateFlow()

    private val _shuffling = MutableStateFlow(false)

    /** Whether the Spotify app is shuffling, for the player's Shuffle button. */
    val shuffling: StateFlow<Boolean> = _shuffling.asStateFlow()

    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 4)

    /** String resources to show the listener when a request can't go through. */
    val messages: SharedFlow<Int> = _messages.asSharedFlow()

    /** Whether music plays through Spotify in this session (signed in to Spotify). */
    val ownsPlayback: Boolean
        get() = SpotifyAuth.isConfigured && SpotifyAuth.session.value != null

    private enum class Mode {
        /** Nothing played from BitChord yet; whatever Spotify plays is mirrored. */
        NONE,
        /** An album or playlist playing as its Spotify context. */
        CONTEXT,
        /** A list handed to Spotify as a set of track URIs. */
        TRACKS,
        /** A list BitChord walks itself, one `play(trackUri)` at a time. */
        MANAGED,
    }

    private var mode = Mode.NONE
    private var contextUri: String? = null
    private var list: List<Song> = emptyList()
    private var listIndex = -1
    private var requestGeneration = 0

    /** The track a play request is waiting on, shown (as loading) until it lands. */
    private var pendingUri: String? = null
    private var pendingSinceMs = 0L

    private var remoteState: RemotePlayerState? = null
    private var lastTrackUri: String? = null

    /** Spotify's own upcoming tracks, for music BitChord didn't start or while shuffling. */
    private var spotifyQueue: List<Song> = emptyList()
    private var spotifyQueueFor: String? = null
    private var queueJob: Job? = null

    /** Artwork found through the Web API for tracks App Remote reported without one. */
    private val artwork = HashMap<String, String>()
    private val artworkRequested = HashSet<String>()

    // The playhead as last reported, carried forward between reports: App
    // Remote reports on changes (play, pause, seek, track), not as it plays.
    private var anchorPositionMs = 0L
    private var anchorNanos = 0L
    private var anchorPlaying = false
    private var anchorSpeed = 1f

    /**
     * Where the track on screen had got to, kept apart from the anchor: the
     * anchor follows every report, including Spotify coming back with nothing
     * loaded at 0, while this is what Play returns to (see [replayShown]).
     */
    private var keptPositionMs = 0L

    init {
        scope.launch { SpotifyRemote.playerState.collect { onRemoteState(it) } }
    }

    // ---- PlaybackController -------------------------------------------------

    /**
     * True while signed in to Spotify. Commands connect to the Spotify app
     * first when they need to, and say why when they can't.
     */
    override val isConnected: Boolean get() = ownsPlayback

    override val isPlaying: Boolean
        get() = remoteState?.let { !it.isPaused && it.track != null } == true

    override val durationMs: Long
        get() = remoteState?.track?.duration?.coerceAtLeast(0L) ?: 0L

    override val repeatMode: Int
        get() = remoteState?.playbackOptions?.repeatMode?.toMediaRepeat() ?: Player.REPEAT_MODE_OFF

    /**
     * Resumes the Spotify app. If it has nothing loaded any more (it was
     * killed, or swiped away and started again empty), the track still shown
     * is played again from where it stopped instead of the tap doing nothing.
     */
    override fun play() {
        scope.launch {
            val remote = connectedRemote() ?: return@launch
            val reported = remoteState
                ?: withTimeoutOrNull(STATE_WAIT_MS) { SpotifyRemote.playerState.first { it != null } }
            if (reported?.track == null && _state.value.song != null) {
                replayShown()
                return@launch
            }
            if (!remote.playerApi.resume().awaitOk("resume")) {
                if (SpotifyRemote.playerState.value?.track == null) replayShown()
                else _messages.tryEmit(R.string.spotify_play_failed)
            }
        }
    }

    /** Plays the track on screen again (in its list, when it has one) and returns to where it was. */
    private suspend fun replayShown() {
        val shown = _state.value.song ?: return
        if (!shown.videoId.startsWith(SpotifyIds.TRACK)) return
        // Read before playList, which starts the playhead again at 0.
        val at = keptPositionMs
        val index = list.indexOfFirst { it.videoId == shown.videoId }
        Log.d(TAG, "Spotify has nothing loaded; playing ${shown.videoId} again from ${at}ms")
        if (index >= 0) playList(list, index, contextUri) else playList(listOf(shown), 0, contextUri = null)
        if (at <= RESTART_THRESHOLD_MS) return
        val request = requestGeneration
        val landed = withTimeoutOrNull(LANDING_TIMEOUT_MS) {
            SpotifyRemote.playerState.first { it?.track?.uri == shown.videoId }
        }
        if (landed != null && request == requestGeneration) seekTo(at)
    }

    override fun pause() = command { it.playerApi.pause() }

    override fun skipToNext() {
        if (mode == Mode.MANAGED && listIndex + 1 in list.indices && isOnListTrack()) {
            playManaged(listIndex + 1)
            return
        }
        position.seeks++
        command { it.playerApi.skipNext() }
    }

    override fun skipToPrevious() {
        if (currentPositionMs() > RESTART_THRESHOLD_MS) {
            seekTo(0L)
            return
        }
        if (mode == Mode.MANAGED && listIndex - 1 in list.indices && isOnListTrack()) {
            playManaged(listIndex - 1)
            return
        }
        position.seeks++
        command { it.playerApi.skipPrevious() }
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        position.seeks++
        anchorPositionMs = target
        keptPositionMs = target
        anchorNanos = System.nanoTime()
        position.report(target, isPlaying = anchorPlaying)
        command { it.playerApi.seekTo(target) }
    }

    override suspend fun playQueue(songs: List<Song>, startIndex: Int) {
        playList(songs, startIndex, contextUri = null)
    }

    /** Spotify has no way to reorder what it is playing; the queue stays as it is. */
    override fun moveQueueItem(from: Int, to: Int) = Unit

    override fun toggleShuffle() {
        val next = !_shuffling.value
        _shuffling.value = next
        spotifyQueueFor = null
        command { it.playerApi.setShuffle(next) }
    }

    override fun setRepeatMode(mode: Int) {
        val repeat = when (mode) {
            Player.REPEAT_MODE_ONE -> 1
            Player.REPEAT_MODE_ALL -> 2
            else -> 0
        }
        command { it.playerApi.setRepeat(repeat) }
    }

    // ---- Playing lists ------------------------------------------------------

    /**
     * The Spotify context URI to play a page's songs in, for [playList]:
     * albums and playlists are their own URI, Liked Songs is the user's
     * collection. Null for anything else (artists, search, home shelves).
     * A page id carrying YouTube's `VL` playlist prefix is read without it, as
     * [SpotifyIds.idOf] reads it.
     */
    fun contextUriFor(browseId: String?): String? {
        val id = browseId?.removePrefix("VL") ?: return null
        return when {
            SpotifyIds.idOf(id, SpotifyIds.ALBUM) != null || SpotifyIds.idOf(id, SpotifyIds.PLAYLIST) != null -> id
            id == SpotifyIds.LIKED_SONGS ->
                SpotifyAuth.session.value?.userId?.let { "spotify:user:$it:collection" }
            else -> null
        }
    }

    /**
     * The shuffle the next [playList] starts with: on for a page's Shuffle
     * button, off for its Play button (a release played in its own order),
     * null to keep whatever the Spotify app is set to. Spotify's shuffle is
     * one setting for the whole player, so it is set before the list starts.
     */
    private var shuffleForNextPlay: Boolean? = null

    /** See [shuffleForNextPlay]; the Spotify side of `QueueShuffle.enableForNextQueue` / `disableForNextQueue`. */
    fun setShuffleForNextPlay(on: Boolean) {
        shuffleForNextPlay = on
        if (_shuffling.value != on) {
            _shuffling.value = on
            spotifyQueueFor = null
        }
    }

    /**
     * Plays [songs] from [startIndex]: in [contextUri] when given (an album or
     * playlist in its page order), otherwise as a list of its own.
     */
    suspend fun playList(songs: List<Song>, startIndex: Int, contextUri: String?) {
        val shuffle = shuffleForNextPlay
        shuffleForNextPlay = null
        val tapped = songs.getOrNull(startIndex)
        val inOrder = songs.filter { it.videoId.startsWith(SpotifyIds.TRACK) }
        if (inOrder.isEmpty()) return
        val tappedIndex = tapped?.let { inOrder.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        // A list of its own asked to shuffle leads with the tapped track and
        // follows it with the rest at random, as BitChord's own queue does, so
        // the order holds even where BitChord walks the list itself. A context
        // is shuffled by the Spotify app.
        val playable = if (shuffle == true && contextUri == null && inOrder.size > 1) {
            listOf(inOrder[tappedIndex]) + inOrder.filterIndexed { i, _ -> i != tappedIndex }.shuffled()
        } else {
            inOrder
        }
        val index = if (playable === inOrder) tappedIndex else 0
        val target = playable[index].videoId
        val request = ++requestGeneration

        // Shown at once, as loading, so the mini player answers the tap
        // before the Spotify app has.
        list = playable
        listIndex = index
        this.contextUri = contextUri
        pendingUri = target
        pendingSinceMs = System.currentTimeMillis()
        spotifyQueue = emptyList()
        spotifyQueueFor = null
        position.seeks++
        anchorPositionMs = 0L
        keptPositionMs = 0L
        anchorNanos = System.nanoTime()
        position.report(0L, isPlaying = false)
        publish()

        val remote = connectedRemote()
        if (remote == null || request != requestGeneration) {
            if (request == requestGeneration) clearPending()
            return
        }
        val player = remote.playerApi

        // Set before the list starts, so Spotify builds its order with it. An
        // idle Spotify app can refuse it; it is then sent again once playing.
        val shuffleUnapplied = shuffle != null && !player.setShuffle(shuffle).awaitOk("set shuffle")
        if (request != requestGeneration) return

        if (contextUri != null) {
            mode = Mode.CONTEXT
            if (player.play(contextUri).awaitOk("play context")) {
                if (shuffle != null && shuffleUnapplied) player.setShuffle(shuffle).awaitOk("set shuffle")
                if (index > 0) player.skipToIndex(contextUri, index).awaitOk("skip to index")
                if (request == requestGeneration) correctLanding(contextUri, target, request)
                return
            }
            if (request != requestGeneration) return
            // The context was refused (some can't be played as one); play the list instead.
        }

        mode = Mode.MANAGED
        this.contextUri = null
        if (!player.play(target).awaitOk("play track")) {
            if (request == requestGeneration) {
                clearPending()
                _messages.tryEmit(R.string.spotify_play_failed)
            }
            return
        }
        if (shuffle != null && shuffleUnapplied) player.setShuffle(shuffle).awaitOk("set shuffle")
        if (playable.size > 1 && request == requestGeneration) handOverList(playable, index, request)
    }

    /**
     * Plays the queue sheet's row [index]: a row of the list that was played
     * starts that list there again; a row of Spotify's own queue is reached by
     * skipping forward to it.
     */
    fun jumpTo(index: Int) {
        val shown = _state.value.queue
        if (index !in shown.indices) return
        val onList = shown === list || (shown.size == list.size && shown.firstOrNull() == list.firstOrNull())
        if (onList && !_shuffling.value) {
            scope.launch { playList(list, index, contextUri) }
            return
        }
        if (index == _state.value.queueIndex) {
            seekTo(0L)
            return
        }
        val skips = (index - _state.value.queueIndex).coerceIn(0, QUEUE_PREVIEW)
        if (skips == 0) return
        scope.launch {
            val player = connectedRemote()?.playerApi ?: return@launch
            position.seeks++
            repeat(skips) { if (!player.skipNext().awaitOk("skip")) return@launch }
        }
    }

    /**
     * Adds [song] to the Spotify app's queue, where it plays after the current
     * track. Spotify has one queue, so Add to queue and Play next both land here.
     * False if Spotify couldn't be reached or refused.
     */
    suspend fun enqueue(song: Song): Boolean {
        if (!song.videoId.startsWith(SpotifyIds.TRACK)) return false
        val player = connectedRemote()?.playerApi ?: return false
        val ok = player.queue(song.videoId).awaitOk("queue")
        if (ok) {
            spotifyQueueFor = null
            remoteState?.track?.uri?.let { if (_shuffling.value || mode == Mode.NONE) refreshSpotifyQueue(it) }
        } else {
            _messages.tryEmit(R.string.spotify_play_failed)
        }
        return ok
    }

    /**
     * Whether the Spotify app has a track loaded (playing or paused) to queue
     * behind. Connects first when needed, and gives the link a moment to
     * report its player. Null if Spotify can't be reached (and says why).
     */
    suspend fun hasTrackLoaded(): Boolean? {
        SpotifyRemote.remote?.let { if (SpotifyRemote.playerState.value?.track != null) return true }
        connectedRemote() ?: return null
        val reported = withTimeoutOrNull(STATE_WAIT_MS) { SpotifyRemote.playerState.first { it != null } }
        return reported?.track != null
    }

    /**
     * Adds a whole album, playlist or selection to the Spotify app's queue,
     * one track after another in their order, behind whatever is queued
     * already (Spotify has one queue, so Add to queue and Play next both land
     * there). At most [MAX_BULK_QUEUE] tracks. Returns how many were added;
     * says why when none could be.
     */
    suspend fun enqueueAll(songs: List<Song>): Int {
        val uris = songs.map { it.videoId }.filter { it.startsWith(SpotifyIds.TRACK) }.take(MAX_BULK_QUEUE)
        if (uris.isEmpty()) return 0
        val player = connectedRemote()?.playerApi ?: return 0
        var added = 0
        for (uri in uris) {
            if (!player.queue(uri).awaitOk("queue")) break
            added++
        }
        if (added == 0) {
            _messages.tryEmit(R.string.spotify_play_failed)
        } else {
            spotifyQueueFor = null
            remoteState?.track?.uri?.let { if (_shuffling.value || mode == Mode.NONE) refreshSpotifyQueue(it) }
        }
        return added
    }

    /** Whether Previous would restart the current track rather than go back one. */
    fun previousRestarts(): Boolean =
        currentPositionMs() > RESTART_THRESHOLD_MS || !_state.value.hasPrevious

    /**
     * Checks the tapped track is the one that started. A page can leave out
     * entries Spotify counts (local files, removed tracks), which shifts
     * [skipToIndex]; the Web API then starts the context at the track itself.
     */
    private suspend fun correctLanding(contextUri: String, target: String, request: Int) {
        val landed = withTimeoutOrNull(LANDING_TIMEOUT_MS) {
            SpotifyRemote.playerState.first { it?.track?.uri == target }
        }
        if (landed != null || request != requestGeneration) return
        val current = SpotifyRemote.playerState.value?.track ?: return
        if (current.uri == target || matchesTapped(current)) return
        Log.d(TAG, "context started on ${current.uri}, not $target; restarting it at the tapped track")
        val ok = startThroughWebApi(SpStartPlayback(contextUri = contextUri, offset = SpOffset(uri = target)))
        if (!ok && request == requestGeneration) {
            // Last resort: the tapped track on its own, the list walked from here.
            mode = Mode.MANAGED
            SpotifyRemote.remote?.playerApi?.play(target)?.awaitOk("play track")
        }
    }

    /**
     * Makes the list Spotify's own, so its order survives BitChord going to
     * the background. Picks up from where the just-started track has got to.
     */
    private suspend fun handOverList(songs: List<Song>, index: Int, request: Int) {
        val from = (index - TRACKSET_BEFORE).coerceAtLeast(0)
        val to = (from + TRACKSET_SIZE).coerceAtMost(songs.size)
        val uris = songs.subList(from, to).map { it.videoId }
        val landed = withTimeoutOrNull(LANDING_TIMEOUT_MS) {
            SpotifyRemote.playerState.first { it?.track?.uri == songs[index].videoId }
        }
        if (request != requestGeneration) return
        val at = if (landed != null) currentPositionMs() else 0L
        val ok = startThroughWebApi(
            SpStartPlayback(uris = uris, offset = SpOffset(position = index - from), positionMs = at),
        )
        if (request != requestGeneration) return
        if (ok) mode = Mode.TRACKS else Log.d(TAG, "list hand-over refused; BitChord walks the list")
    }

    private suspend fun startThroughWebApi(body: SpStartPlayback): Boolean = try {
        val response = SpotifyHttp.api.startPlayback(deviceId = null, body = body)
        if (!response.isSuccessful) Log.w(TAG, "Web API play answered ${response.code()}")
        response.isSuccessful
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Web API play failed", e)
        false
    }

    /** The next track of a list BitChord walks itself. */
    private fun playManaged(index: Int) {
        val song = list.getOrNull(index) ?: return
        listIndex = index
        pendingUri = song.videoId
        pendingSinceMs = System.currentTimeMillis()
        position.seeks++
        publish()
        command(onError = { clearPending(); _messages.tryEmit(R.string.spotify_play_failed) }) {
            it.playerApi.play(song.videoId)
        }
    }

    private fun clearPending() {
        pendingUri = null
        publish()
    }

    // ---- Player state -------------------------------------------------------

    private fun onRemoteState(state: RemotePlayerState?) {
        val now = System.nanoTime()
        if (state == null || state.track == null) {
            onNothingLoaded(state, now)
            return
        }
        remoteState = state
        val track = state.track
        val uri = track?.uri
        val trackChanged = uri != lastTrackUri
        val reported = state.playbackPosition.coerceAtLeast(0L)
        if (trackChanged || abs(extrapolatedPosition(now) - reported) > SEEK_THRESHOLD_MS) position.seeks++
        anchorPositionMs = reported
        anchorNanos = now
        anchorPlaying = !state.isPaused && track != null
        anchorSpeed = state.playbackSpeed.takeIf { it > 0f } ?: 1f

        val pending = pendingUri
        if (pending != null &&
            (uri == pending || System.currentTimeMillis() - pendingSinceMs > PENDING_TIMEOUT_MS)
        ) {
            pendingUri = null
        }

        // A list BitChord walks itself: when Spotify moves on from its track
        // to something else (its autoplay), play the list's next one instead.
        val previous = lastTrackUri
        lastTrackUri = uri
        // "Sleep after this song": Spotify moving on to another track is the
        // moment the one the timer was set on finished. (A fixed-time timer is
        // carried out by PlaybackService, which pauses Spotify too.)
        val sleeping = trackChanged && previous != null && uri != null && SleepTimer.afterTrack.value
        if (sleeping) {
            SleepTimer.cancel()
            pause()
        }
        if (!sleeping && trackChanged && mode == Mode.MANAGED && pendingUri == null && uri != null &&
            previous != null && previous == list.getOrNull(listIndex)?.videoId &&
            indexInList(track) < 0 && listIndex + 1 in list.indices
        ) {
            playManaged(listIndex + 1)
            return
        }

        if (track != null) {
            val i = indexInList(track)
            if (i >= 0 && pendingUri == null) listIndex = i
        }
        val shuffling = state.playbackOptions?.isShuffling == true
        if (shuffling != _shuffling.value) {
            _shuffling.value = shuffling
            spotifyQueueFor = null
        }
        if (track != null && uri != null && (shuffling || indexInList(track) < 0)) refreshSpotifyQueue(uri)
        if (track != null) ensureArtwork(track)
        keptPositionMs = if (pendingUri != null) 0L else reported
        position.report(if (pendingUri != null) 0L else reported, isPlaying = anchorPlaying)
        publish()
    }

    /**
     * The link dropped ([state] null), or Spotify reported a player with no
     * track (it was killed, or swiped away and started again, and the link
     * came back empty). The last track stays on screen, stopped where it got
     * to, so the mini player stays and Play brings it back from there (see
     * [play] and [replayShown]); Spotify's 0 is not taken as its playhead.
     */
    private fun onNothingLoaded(state: RemotePlayerState?, now: Long) {
        // Frozen where the playhead had got to, if a track was playing until now.
        if (remoteState?.track != null && pendingUri == null) keptPositionMs = extrapolatedPosition(now)
        remoteState = state
        if (state != null) lastTrackUri = null
        if (pendingUri != null && System.currentTimeMillis() - pendingSinceMs > PENDING_TIMEOUT_MS) pendingUri = null
        if (pendingUri == null) anchorPositionMs = keptPositionMs
        anchorNanos = now
        anchorPlaying = false
        if (state != null) {
            val shuffling = state.playbackOptions?.isShuffling == true
            if (shuffling != _shuffling.value) {
                _shuffling.value = shuffling
                spotifyQueueFor = null
            }
        }
        position.report(if (pendingUri != null) 0L else keptPositionMs, isPlaying = false)
        publish()
    }

    /** Re-reads the playhead between App Remote's reports; polled while playing on screen. */
    internal fun pollPosition() {
        if (remoteState == null || pendingUri != null) return
        position.report(extrapolatedPosition(System.nanoTime()), isPlaying = anchorPlaying)
    }

    private fun extrapolatedPosition(nowNanos: Long): Long {
        if (!anchorPlaying) return anchorPositionMs
        val elapsed = ((nowNanos - anchorNanos) / 1_000_000L * anchorSpeed).toLong()
        val duration = durationMs
        val at = anchorPositionMs + elapsed.coerceAtLeast(0L)
        return if (duration > 0) at.coerceAtMost(duration) else at
    }

    private fun currentPositionMs(): Long = extrapolatedPosition(System.nanoTime())

    private fun publish() {
        val state = remoteState
        val track = state?.track
        val pendingSong = pendingUri?.let { uri -> list.firstOrNull { it.videoId == uri } }
        // Disconnected, or reconnected with nothing loaded (the Spotify app
        // was killed or the link dropped): keep showing the last track,
        // stopped, so the mini player stays and Play can bring it back (see
        // [play] and [onNothingLoaded]).
        val kept = if (track == null) _state.value.song else null
        val song = pendingSong ?: track?.let(::songFor) ?: kept
        val onList = song != null && listIndex in list.indices &&
            list[listIndex].videoId == song.videoId
        val (queue, queueIndex) = when {
            song == null -> emptyList<Song>() to 0
            onList && !_shuffling.value -> list to listIndex
            else -> (listOf(song) + spotifyQueue.filterNot { it.videoId == song.videoId }) to 0
        }
        val restrictions = state?.playbackRestrictions
        val walking = mode == Mode.MANAGED && onList
        val duration = when {
            pendingSong != null -> pendingSong.durationMillis()
            kept != null && track == null -> _state.value.durationMs
            else -> track?.duration?.coerceAtLeast(0L) ?: 0L
        }
        _state.value = _state.value.copy(
            song = song,
            isPlaying = state != null && !state.isPaused && track != null,
            durationMs = duration,
            error = null,
            isLoading = pendingSong != null,
            repeatMode = state?.playbackOptions?.repeatMode?.toMediaRepeat() ?: Player.REPEAT_MODE_OFF,
            queue = queue,
            queueIndex = queueIndex,
            hasPrevious = restrictions?.canSkipPrev == true || (walking && listIndex > 0),
            hasNext = restrictions?.canSkipNext == true || (walking && listIndex + 1 < list.size),
            isQualityUpgraded = false,
        )
    }

    /** Where [track] sits in the list that was played, or -1. Relinked tracks match by title and length. */
    private fun indexInList(track: Track): Int {
        val uri = track.uri ?: return -1
        if (list.isEmpty()) return -1
        if (list.getOrNull(listIndex)?.videoId == uri) return listIndex
        val byUri = list.indexOfFirst { it.videoId == uri }
        if (byUri >= 0) return byUri
        return list.indexOfFirst { it.title == track.name && abs(it.durationMillis() - track.duration) < 2_000L }
    }

    private fun isOnListTrack(): Boolean {
        val track = remoteState?.track ?: return pendingUri != null
        return pendingUri != null || indexInList(track) == listIndex
    }

    private fun matchesTapped(track: Track): Boolean {
        val tapped = list.getOrNull(listIndex) ?: return false
        return tapped.title == track.name && abs(tapped.durationMillis() - track.duration) < 2_000L
    }

    /** The list's own [Song] for [track] when it has one (richer: ids, artwork); else one built from App Remote's. */
    private fun songFor(track: Track): Song {
        val uri = track.uri.orEmpty()
        list.firstOrNull { it.videoId == uri }?.let { return it }
        spotifyQueue.firstOrNull { it.videoId == uri }?.let { return it }
        val artists = track.artists.orEmpty().filterNotNull().filter { !it.name.isNullOrBlank() }
        val refs = artists.map { ArtistRef(name = it.name.orEmpty(), browseId = it.uri) }
        val names = refs.map { it.name }
        val credit = when (names.size) {
            0 -> track.artist?.name.orEmpty()
            1 -> names[0]
            else -> names.dropLast(1).joinToString(", ") + " & " + names.last()
        }
        val album = track.album
        return Song(
            videoId = uri,
            title = track.name.orEmpty(),
            artist = credit,
            thumbnailUrl = imageUrl(track.imageUri?.raw) ?: artwork[uri],
            durationText = durationText(track.duration),
            artistId = refs.firstOrNull()?.browseId ?: track.artist?.uri,
            artists = refs,
            albumId = album?.uri?.takeIf { it.startsWith(SpotifyIds.ALBUM) },
            albumName = album?.name?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * App Remote's image id as the CDN URL the Web API would have given:
     * `spotify:image:<id>` is served at `https://i.scdn.co/image/<id>`.
     */
    private fun imageUrl(raw: String?): String? = when {
        raw.isNullOrBlank() -> null
        raw.startsWith("spotify:image:") -> "https://i.scdn.co/image/" + raw.removePrefix("spotify:image:")
        raw.startsWith("https://") -> raw
        else -> null
    }

    /** Looks a track's cover up through the Web API when App Remote gave none we can load. */
    private fun ensureArtwork(track: Track) {
        val uri = track.uri ?: return
        if (!uri.startsWith(SpotifyIds.TRACK)) return
        if (imageUrl(track.imageUri?.raw) != null) return
        if (list.any { it.videoId == uri && it.thumbnailUrl != null }) return
        if (!artworkRequested.add(uri)) return
        scope.launch {
            val url = runCatching { SpotifyHttp.api.track(uri.removePrefix(SpotifyIds.TRACK)).album?.images?.bestUrl() }
                .getOrNull() ?: return@launch
            artwork[uri] = url
            publish()
        }
    }

    /** Spotify's upcoming tracks, read once per track for the queue sheet. */
    private fun refreshSpotifyQueue(forUri: String) {
        if (spotifyQueueFor == forUri) return
        spotifyQueueFor = forUri
        queueJob?.cancel()
        queueJob = scope.launch {
            val upcoming = runCatching { SpotifyHttp.api.playerQueue() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: return@launch
            spotifyQueue = upcoming.queue.mapNotNull { it?.toSong() }.take(QUEUE_PREVIEW)
            publish()
        }
    }

    // ---- Commands -----------------------------------------------------------

    /** Sends a command once the Spotify app is connected; says why if it can't be. */
    private fun command(
        onError: (() -> Unit)? = null,
        block: (SpotifyAppRemote) -> CallResult<*>,
    ) {
        scope.launch {
            val remote = connectedRemote() ?: run { onError?.let { pendingUri = null; publish() }; return@launch }
            try {
                block(remote).setErrorCallback { error ->
                    Log.w(TAG, "Spotify refused a command: ${error.message}")
                    onError?.invoke()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Spotify command failed", e)
                onError?.invoke()
            }
        }
    }

    private suspend fun connectedRemote(): SpotifyAppRemote? {
        val remote = SpotifyRemote.awaitConnected(CONNECT_TIMEOUT_MS)
        if (remote == null) _messages.tryEmit(SpotifyRemote.messageFor(SpotifyRemote.connection.value))
        return remote
    }

    /** Waits for App Remote to acknowledge a command; false if it refused or didn't answer. */
    private suspend fun <T> CallResult<T>.awaitOk(what: String): Boolean =
        withTimeoutOrNull(COMMAND_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                setResultCallback { if (cont.isActive) cont.resume(true) }
                setErrorCallback { error ->
                    Log.w(TAG, "$what refused: ${error.message}")
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false

    /** App Remote's repeat (0 off, 1 one, 2 all) as Media3's `Player.REPEAT_MODE_*`. */
    private fun Int.toMediaRepeat(): Int = when (this) {
        1 -> Player.REPEAT_MODE_ONE
        2 -> Player.REPEAT_MODE_ALL
        else -> Player.REPEAT_MODE_OFF
    }
}

/**
 * [SpotifyPlayback] for this composition: connects to the Spotify app when
 * the app starts and each time it returns to the foreground while signed in
 * to Spotify ([active]), lets go on sign-out, and moves the playhead between
 * App Remote's reports while playing on screen.
 */
@Composable
fun rememberSpotifyPlayback(active: Boolean): SpotifyPlayback {
    val context = LocalContext.current
    val foreground = rememberIsForeground()
    LaunchedEffect(active, foreground) {
        if (!active) SpotifyRemote.stop() else if (foreground) SpotifyRemote.start(context)
    }
    val isPlaying = SpotifyPlayback.state.collectAsState().value.isPlaying
    LaunchedEffect(active, isPlaying, foreground) {
        while (active && foreground && SpotifyPlayback.state.value.isPlaying) {
            SpotifyPlayback.pollPosition()
            delay(500)
        }
    }
    return SpotifyPlayback
}
