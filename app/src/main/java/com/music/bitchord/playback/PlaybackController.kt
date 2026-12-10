package com.music.bitchord.playback

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * The transport the screens drive: play, pause, skip, seek, the queue,
 * shuffle and repeat, and what is playing as a [StateFlow].
 *
 * This is the seam between the UI and whatever actually plays the music.
 * [MediaControllerPlayback] is the only implementation: it drives
 * [PlaybackService] through a Media3 `MediaController`. Spotify tracks play
 * through it like any other, decoded by librespot inside the service (see
 * `playback/librespot/`).
 *
 * Every command is a no-op while nothing is connected.
 */
interface PlaybackController {

    /** What is playing, kept current while connected. */
    val state: StateFlow<PlayerState>

    /** Whether there is a player to send commands to. */
    val isConnected: Boolean

    // Read live from the player, for decisions made at the moment of a tap
    // rather than from the last [state] snapshot (which can trail a track change).

    /** Whether the player is playing right now. */
    val isPlaying: Boolean

    /** The current track's duration in milliseconds right now, or 0 when unknown. */
    val durationMs: Long

    /** The repeat mode right now, as a `Player.REPEAT_MODE_*` value. */
    val repeatMode: Int

    fun play()

    fun pause()

    /** Moves to the next track in the queue. */
    fun skipToNext()

    /** Restarts the track or moves to the previous one, the way a player's back button does. */
    fun skipToPrevious()

    /** Seeks within the current track. */
    fun seekTo(positionMs: Long)

    /** Replaces the queue with [songs] and starts playing at [startIndex]. */
    suspend fun playQueue(songs: List<Song>, startIndex: Int)

    /** Moves a queue entry from one position to another. */
    fun moveQueueItem(from: Int, to: Int)

    /** Turns shuffle on or off. */
    fun toggleShuffle()

    /** Sets the repeat mode, as a `Player.REPEAT_MODE_*` value. */
    fun setRepeatMode(mode: Int)
}
