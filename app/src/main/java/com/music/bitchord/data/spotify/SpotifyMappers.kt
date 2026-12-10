package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UserPlaylist

/**
 * Spotify Web API objects mapped into the models BitChord's screens already
 * draw, so no screen has to know where its music came from.
 *
 * Ids are Spotify URIs throughout: a track's [Song.videoId] is
 * `spotify:track:<id>` (what App Remote plays), albums, artists and playlists
 * are `spotify:album:<id>`, `spotify:artist:<id>` and `spotify:playlist:<id>`,
 * and Liked Songs is [SpotifyIds.LIKED_SONGS].
 *
 * Fields Spotify no longer returns to Development Mode apps (popularity,
 * followers, album label) are never filled in, which is what keeps the screens
 * that would show them hidden.
 */
internal object SpotifyIds {
    const val TRACK = "spotify:track:"
    const val ALBUM = "spotify:album:"
    const val ARTIST = "spotify:artist:"
    const val PLAYLIST = "spotify:playlist:"

    /** Liked Songs, addressed as a page. */
    const val LIKED_SONGS = "spotify:collection:tracks"

    /** Spotify's own Liked Songs cover. */
    const val LIKED_SONGS_ART = "https://misc.scdn.co/liked-songs/liked-songs-640.png"

    /** The bare Spotify id behind [browseId], whichever page prefix it carries; null if it isn't one of [prefix]. */
    fun idOf(browseId: String, prefix: String): String? =
        browseId.removePrefix("VL").takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeIf { it.isNotBlank() }

    /**
     * The open.spotify.com link for a track, album, artist or playlist URI, which
     * is what Share sends; null for anything else (Liked Songs has no public page).
     */
    fun webUrl(uri: String): String? {
        val kind = when {
            uri.startsWith(TRACK) -> "track"
            uri.startsWith(ALBUM) -> "album"
            uri.startsWith(ARTIST) -> "artist"
            uri.removePrefix("VL").startsWith(PLAYLIST) -> "playlist"
            else -> return null
        }
        val id = uri.removePrefix("VL").substringAfterLast(':').takeIf { it.isNotBlank() } ?: return null
        return "https://open.spotify.com/$kind/$id"
    }
}

internal fun List<SpImage>.bestUrl(): String? =
    filter { it.url.isNotBlank() }.maxByOrNull { it.width ?: 0 }?.url

/** "A", "A & B", "A, B & C" — the credit line BitChord's rows already use. */
internal fun List<SpArtistRef>.credit(): String {
    val names = map { it.name }.filter { it.isNotBlank() }
    return when (names.size) {
        0 -> ""
        1 -> names[0]
        else -> names.dropLast(1).joinToString(", ") + " & " + names.last()
    }
}

/** `m:ss`, or `h:mm:ss` past an hour — the form [Song.durationText] holds. */
internal fun durationText(ms: Long): String? {
    if (ms <= 0) return null
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun SpArtistRef.toRef() = ArtistRef(name = name, browseId = id?.let { SpotifyIds.ARTIST + it })

/** A playable track, or null for a local file, an episode or a removed track. */
internal fun SpTrack.toSong(albumFallback: SpAlbumRef? = null): Song? {
    val trackId = id ?: return null
    if (isLocal || (type != null && type != "track")) return null
    val album = album ?: albumFallback
    val refs = artists.map { it.toRef() }
    return Song(
        videoId = uri?.takeIf { it.startsWith(SpotifyIds.TRACK) } ?: (SpotifyIds.TRACK + trackId),
        title = name,
        artist = artists.credit(),
        thumbnailUrl = album?.images?.bestUrl() ?: albumFallback?.images?.bestUrl(),
        durationText = durationText(durationMs),
        artistId = refs.firstOrNull()?.browseId,
        artists = refs,
        albumId = album?.id?.let { SpotifyIds.ALBUM + it },
        albumName = album?.name?.takeIf { it.isNotBlank() },
        trackNumber = trackNumber,
        isExplicit = explicit,
    )
}

/** "Album", "Single", "EP" or "Compilation", as BitChord's cards name a release. */
internal fun SpAlbumRef.kind(): String = when (albumType?.lowercase()) {
    "single" -> if ((totalTracks ?: 0) in 4..6) "EP" else "Single"
    "compilation" -> "Compilation"
    else -> "Album"
}

internal fun SpAlbumRef.year(): String? = releaseDate?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) }

/** "Album • Artist • 2024", the header line of an album page and of a search hit. */
internal fun SpAlbumRef.headerLine(): String =
    listOfNotNull(kind(), artists.credit().takeIf { it.isNotBlank() }, year()).joinToString(" • ")

internal fun SpTrack.toShelfItem(): ShelfItem? {
    val song = toSong() ?: return null
    return ShelfItem(
        title = song.title,
        subtitle = song.artist,
        thumbnailUrl = song.thumbnailUrl,
        videoId = song.videoId,
        browseId = null,
    )
}

/**
 * An album card. On an artist's page the artist is already known, so the
 * line is the kind of release and its year ("Single • 2024"), which is what
 * the page's release cards read.
 */
internal fun SpAlbumRef.toShelfItem(onArtistPage: Boolean = false): ShelfItem? {
    val albumId = id ?: return null
    val subtitle = if (onArtistPage) listOfNotNull(kind(), year()).joinToString(" • ") else headerLine()
    return ShelfItem(
        title = name,
        subtitle = subtitle,
        thumbnailUrl = images.bestUrl(),
        videoId = null,
        browseId = SpotifyIds.ALBUM + albumId,
    )
}

internal fun SpPlaylist.subtitleLine(): String =
    listOfNotNull("Playlist", owner?.displayName?.takeIf { it.isNotBlank() }).joinToString(" • ")

internal fun SpPlaylist.toShelfItem(): ShelfItem? {
    val playlistId = id ?: return null
    return ShelfItem(
        title = name,
        subtitle = subtitleLine(),
        thumbnailUrl = images.bestUrl(),
        videoId = null,
        browseId = SpotifyIds.PLAYLIST + playlistId,
    )
}

internal fun SpPlaylist.toUserPlaylist(): UserPlaylist? {
    val playlistId = id ?: return null
    return UserPlaylist(
        playlistId = SpotifyIds.PLAYLIST + playlistId,
        title = name,
        subtitle = trackCount?.let { "$it songs" } ?: subtitleLine(),
        thumbnailUrl = images.bestUrl(),
    )
}

/** An artist card, opening the artist's page; drawn like the artist cards on YouTube's Home. */
internal fun SpArtist.toShelfItem(): ShelfItem? {
    val artistId = id ?: return null
    return ShelfItem(
        title = name,
        subtitle = "Artist",
        thumbnailUrl = images.bestUrl(),
        videoId = null,
        browseId = SpotifyIds.ARTIST + artistId,
    )
}

internal fun SpArtist.toBrowseItem(): BrowseItem? {
    val artistId = id ?: return null
    return BrowseItem(
        browseId = SpotifyIds.ARTIST + artistId,
        title = name,
        subtitle = "Artist",
        thumbnailUrl = images.bestUrl(),
        type = BrowseType.ARTIST,
    )
}

internal fun SpAlbumRef.toBrowseItem(): BrowseItem? {
    val albumId = id ?: return null
    return BrowseItem(
        browseId = SpotifyIds.ALBUM + albumId,
        title = name,
        subtitle = headerLine(),
        thumbnailUrl = images.bestUrl(),
        type = BrowseType.ALBUM,
    )
}

internal fun SpPlaylist.toBrowseItem(): BrowseItem? {
    val playlistId = id ?: return null
    return BrowseItem(
        browseId = SpotifyIds.PLAYLIST + playlistId,
        title = name,
        subtitle = subtitleLine(),
        thumbnailUrl = images.bestUrl(),
        type = BrowseType.PLAYLIST,
    )
}
