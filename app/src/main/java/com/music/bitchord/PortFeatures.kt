package com.music.bitchord

/**
 * Which BitChord features this Spotify build offers, switched in one place.
 *
 * Spotify tracks are decoded by librespot into BitChord's own player (see
 * `playback/librespot/`), so the features that work on that audio are on
 * again: the equaliser, crossfade and Automix, the playback settings, and
 * downloads (kept the way Square keeps them: Spotify's own encrypted file plus
 * a sidecar, see `download/SpotifyDownloads.kt`). What needs a YouTube Music
 * session or a YouTube stream stays off. Each flag hides its feature at the
 * entry point (a settings row, a menu row, a library link, a player surface)
 * and leaves every screen's layout and look as BitChord draws it. The code
 * behind a hidden feature stays, unreachable, so a flag can be turned back on.
 *
 * Plain vals rather than consts, so a guard reads as a guard and the compiler
 * does not flag it as a constant condition.
 */
object PortFeatures {
    /**
     * Song, album and playlist downloads, the Downloads folder and page. A
     * Spotify track is saved by the engine as the encrypted file Spotify's CDN
     * serves plus a sidecar, and played back through the same path as a
     * stream, offline too.
     */
    val downloads: Boolean = true

    /** BitChord's own equaliser (an ExoPlayer audio processor on the decoded PCM). */
    val equalizer: Boolean = true

    /**
     * Automix: transitions between tracks on BitChord's two players. Its
     * analysis reads the song cache, which Spotify audio never enters, so a
     * Spotify pair gets Automix's no-analysis blend.
     */
    val automix: Boolean = true

    /**
     * BitChord's Playback settings (output, bit-perfect USB, loudness,
     * crossfade, Automix, skip silence, spatial audio, the sleep timer's fade,
     * the equaliser) and Stop music on close. All of them act on the PCM
     * librespot decodes into BitChord's player.
     */
    val playbackSettings: Boolean = true

    /** Music videos in the player, the audio/video version switch, video-only content options. */
    val musicVideo: Boolean = false

    /**
     * The YouTube stream pipeline: stream quality, sources, Dolby Atmos, the
     * song cache, codec stats, the revert / upgrade quality switches and the
     * playback log. Spotify's stream is librespot's, at 320 kbps.
     */
    val audioPipeline: Boolean = false

    /**
     * Downloads kept up to date in the background (new songs in a downloaded
     * playlist, liked songs). The sync reads YouTube Music.
     */
    val downloadSync: Boolean = false

    /**
     * Exporting downloads to the shared Music folder as ordinary audio files.
     * A Spotify download stays encrypted in the app's own storage.
     */
    val musicFolderExport: Boolean = false

    /** Settings that only mean something for YouTube Music (moods row, Best Part). */
    val youtubeSettings: Boolean = false

    /** Listen Together, which syncs BitChord's own player between phones over its own service. */
    val listenTogether: Boolean = false

    /**
     * Music that isn't on Spotify: files on this device, WebDAV / SMB shares and
     * add-on search. BitChord's player could play them again now, but they are
     * not part of the Spotify port yet.
     */
    val localMusic: Boolean = false

    /**
     * BitChord's update check, pointed at BitChord Spot's own releases on
     * hoodnabeill/BitChord (see `AppUpdateChecker`), never upstream's, whose
     * APKs are the original app. Release builds only: a debug build is signed
     * with another key, so Android would refuse a release APK over it after
     * the download.
     */
    val updates: Boolean = !BuildConfig.DEBUG
}
