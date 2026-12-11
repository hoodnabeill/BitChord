/*
 * Spotify refusing the audio keys songs need, after Square's
 * LibrespotPlayer.onKeyRefused (github.com/Lelonio/Square, GPL-3.0). Square
 * says it with a toast; BitChord Spot says it on its own notice strip, through
 * [LibrespotSession].
 */
package com.music.bitchord.playback.librespot

/**
 * What the engine's `key_refused` events add up to, and what to tell the
 * listener about them. Pure Kotlin so it is unit tested; [LibrespotSession]
 * owns the one instance, keeps [accountRefused] across restarts and says the
 * notices.
 *
 * The engine reports a number (see `Refusal` in the audio_key patch,
 * `native/vendor/librespot-core/src/audio_key.rs`): [OVER] once a key comes
 * back after refusals, [REFUSED] at the first refusal of a run, [ACCOUNT] when
 * a run has gone on long enough, with no key ever given since the engine
 * started, that it is the account Spotify refuses (librespot#1649), which
 * waiting does not fix.
 *
 * Not thread safe: the caller locks.
 */
class KeyRefusals(accountRefused: Boolean = false) {

    /** Which notice to say. */
    enum class Notice {
        /** Spotify is refusing songs right now; try again in a minute. */
        NOW,

        /** Spotify refuses this account in players like this one; Soloist plays it. */
        ACCOUNT,
    }

    /** True from a refusal until a key comes back or a song plays. */
    var refusing = false
        private set

    /**
     * Spotify refuses this account every song. Kept across restarts by the
     * caller, so a fresh start does not tell the listener to wait a minute all
     * over again; forgotten when a key comes back, a song plays, or the
     * listener signs out.
     */
    var accountRefused = accountRefused
        private set

    /** The notice already said for this run of refusals, if any. */
    private var said: Notice? = null

    /** The notice that fits now, for a song that could not start while [refusing]. */
    val notice: Notice
        get() = if (accountRefused) Notice.ACCOUNT else Notice.NOW

    /**
     * One `key_refused` event. Returns the notice to say, or null when there is
     * nothing new to say: once for a run of refusals, and once more if the run
     * turns out to be the account's, since the advice is not the same.
     */
    fun onEvent(what: Long): Notice? = when (what) {
        OVER -> {
            clear()
            null
        }
        ACCOUNT -> {
            refusing = true
            accountRefused = true
            if (said == Notice.ACCOUNT) {
                null
            } else {
                said = Notice.ACCOUNT
                Notice.ACCOUNT
            }
        }
        REFUSED -> {
            refusing = true
            if (said != null) {
                null
            } else {
                notice.also { said = it }
            }
        }
        else -> null
    }

    /** A song started streaming: the account is given keys after all. */
    fun onSongPlayed() = clear()

    /** The listener signed out: the next account is not known to be refused. */
    fun forgetAccount() {
        accountRefused = false
    }

    private fun clear() {
        refusing = false
        accountRefused = false
        said = null
    }

    companion object {
        /** Keys are given again. */
        const val OVER = 0L

        /** Spotify refused a key a song needs. */
        const val REFUSED = 1L

        /** Spotify refuses this account every key. */
        const val ACCOUNT = 2L
    }
}
