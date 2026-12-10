package com.music.bitchord

/**
 * The BitChord features this Spotify build cannot offer, switched off in one
 * place.
 *
 * Spotify tracks are decoded by librespot into BitChord's own player (see
 * `playback/librespot/`), so the audio features (equaliser, crossfade and
 * Automix, downloads) can come back by flipping their flag once each has been
 * checked against that stream. Nothing that needs a YouTube Music session or a
 * YouTube video stream can work. Each flag hides the feature at its entry
 * point (a settings row, a menu row, a library link, a player surface) and
 * leaves every screen's layout and look as BitChord draws it. The code behind
 * them stays, unreachable, so a flag can be turned back on.
 *
 * Plain vals rather than consts, so a guard reads as a guard and the compiler
 * does not flag it as a constant condition.
 */
object PortFeatures {
    /** Song, album and playlist downloads, the Downloads folder and page, background playlist sync. */
    val downloads: Boolean = false

    /** BitChord's own equaliser (an ExoPlayer audio processor). */
    val equalizer: Boolean = false

    /** Automix: analysed transitions between tracks, its models and its artwork hand-off. */
    val automix: Boolean = false

    /** Music videos in the player, the audio/video version switch, video-only content options. */
    val musicVideo: Boolean = false

    /**
     * BitChord's playback pipeline: stream quality, sources, Dolby Atmos, bit-perfect USB,
     * loudness, crossfade, skip silence, spatial audio, the song cache, codec stats.
     */
    val audioPipeline: Boolean = false

    /** Settings that only mean something for YouTube Music (moods row, Best Part). */
    val youtubeSettings: Boolean = false

    /** Listen Together, which syncs BitChord's own player between phones. */
    val listenTogether: Boolean = false

    /**
     * Music that isn't on Spotify: files on this device, WebDAV / SMB shares and
     * add-on search. BitChord's own player played them; the Spotify app can't.
     */
    val localMusic: Boolean = false

    /**
     * Upstream BitChord's update check. Its releases are the original app
     * (another package), so offering one here would install a second app
     * rather than update this one.
     */
    val upstreamUpdates: Boolean = false
}
