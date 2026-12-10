package com.music.bitchord.data.catalog

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UserPlaylist

/** One page of search results and the token for the next page, if any. */
typealias SearchPage = YtMusicRepository.SearchPage

/** One page of an album's or playlist's tracks and the token for the next page, if any. */
typealias SongPage = YtMusicRepository.SongPage

/**
 * The catalogue the screens browse: home, search, library, albums,
 * playlists and artists, returned as the models the UI already draws.
 *
 * This is the seam between the UI and whichever service holds the music.
 * [YtMusicRepository] is the only implementation today; a Spotify Web API
 * implementation is meant to slot in here without the screens changing.
 *
 * Every call returns a [Result] so the UI can show a real error. Ids are the
 * opaque browse ids the screens already pass around ([Song.videoId] for a
 * track, a browse id for an album, playlist or artist); only the
 * implementation knows what they look like.
 */
interface MusicSource {

    // ---- Home ----

    /** The first page of the Home feed and its continuation, if any. */
    suspend fun home(): Result<HomeFeed>

    /** The Home feed page that [HomeFeed.continuation] points at. */
    suspend fun moreHome(token: String): Result<HomeFeed>

    /** The "recently played" shelf shown at the top of Home, or null if there is none. */
    suspend fun homeRecentlyPlayed(): Result<HomeShelf?>

    // ---- Search ----

    /** The first page of results for [query] under [filter]. */
    suspend fun searchPage(query: String, filter: SearchFilter, anonymous: Boolean = true): Result<SearchPage>

    /** The search page that [SearchPage.continuation] points at. */
    suspend fun searchContinuation(token: String, filter: SearchFilter): Result<SearchPage>

    /** Text completions for the search field. */
    suspend fun searchSuggestions(input: String): Result<List<String>>

    /** Playable cards to show under the search field while typing. */
    suspend fun searchTypeahead(input: String): Result<SearchPage>

    // ---- Library ----

    /** The Library tab: liked songs, saved songs and saved collections. */
    suspend fun library(): Result<LibraryPage>

    /** The account's listening history, newest first. */
    suspend fun history(): Result<List<Song>>

    /** The playlists a track can be added to. */
    suspend fun userPlaylists(): Result<List<UserPlaylist>>

    // ---- Albums and playlists ----

    /** The first page of an album's or playlist's tracks. */
    suspend fun browseSongs(browseId: String): Result<SongPage>

    /** The track page that [SongPage.continuation] points at. */
    suspend fun moreSongs(token: String): Result<SongPage>

    /** Every track of an album or playlist, following its pages to the end. */
    suspend fun allSongs(browseId: String): Result<List<Song>>

    // ---- Artists ----

    /** An artist's page: top songs, releases and related shelves. */
    suspend fun artistPage(browseId: String): Result<ArtistPage>
}

/**
 * Which [MusicSource] the UI reads from. YouTube Music until another
 * implementation is installed.
 */
object MusicSources {
    @Volatile
    var current: MusicSource = YtMusicRepository
}
