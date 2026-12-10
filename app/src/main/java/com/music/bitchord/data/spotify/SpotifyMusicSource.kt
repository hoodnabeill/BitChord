package com.music.bitchord.data.spotify

import com.music.bitchord.auth.SpotifyAuth
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.MusicSource
import com.music.bitchord.data.catalog.MusicSources
import com.music.bitchord.data.catalog.SearchPage
import com.music.bitchord.data.catalog.SongPage
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UserPlaylist
import com.music.bitchord.data.model.shelfLayoutFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import com.music.bitchord.data.DebugLog as Log

/**
 * BitChord's catalogue read from the signed-in user's Spotify account through
 * the Web API, returned as the models the screens already draw.
 *
 * Installed as [MusicSources.current] while a Spotify session exists (see
 * [install]); YouTube Music stays the source otherwise.
 *
 * Every Web API request goes through [req], which honours 429's
 * `Retry-After` and gives a 5xx one more try (rules in [SpotifyRetry]). 401s
 * are refreshed and retried one layer down, in [SpotifyHttp].
 */
object SpotifyMusicSource : MusicSource {

    private const val TAG = "SpotifyMusicSource"

    /** [allSongs] stops after this many pages (2,500 tracks at 50 a page). */
    private const val MAX_PAGES = 50

    private const val PAGE = SpotifyWebApi.PAGE_LIMIT
    private const val SEARCH_PAGE = SpotifyWebApi.SEARCH_LIMIT

    private const val SONG_TOKEN = "spsongs"
    private const val SEARCH_TOKEN = "spsearch"
    private const val KIND_LIKED = "liked"
    private const val KIND_PLAYLIST = "playlist"
    private const val KIND_ALBUM = "album"

    /** Album metadata from the first page, so a later page's tracks still carry the cover and name. */
    private val albumMeta = ConcurrentHashMap<String, SpAlbumRef>()

    /** Points the catalogue at Spotify while [signedIn], back at YouTube Music otherwise. */
    fun install(signedIn: Boolean) {
        MusicSources.current = if (signedIn) this else YtMusicRepository
    }

    val isActive: Boolean get() = MusicSources.current === this

    // ---- Home -----------------------------------------------------------------

    /**
     * Home, from what Development Mode still lets an app read about its user:
     * recent top tracks, top artists, their playlists, saved albums and
     * all-time top tracks. Recently played arrives on its own, ahead of these
     * ([homeRecentlyPlayed]). New releases, browse categories and an artist's
     * top tracks are closed to new apps, so Home carries none of them.
     *
     * Each shelf loads on its own; one that fails is left out rather than
     * failing the page, which only errors when every shelf does.
     */
    override suspend fun home(): Result<HomeFeed> = call("home") {
        coroutineScope {
            val shelves = listOf(
                async { trackShelf("Your top tracks") { topTracks("short_term", 20, 0) } },
                async {
                    optional {
                        val items = req { topArtists("medium_term", 20, 0) }.items.filterNotNull()
                            .mapNotNull { it.toShelfItem() }
                        HomeShelf("Your top artists", items)
                    }
                },
                async {
                    optional {
                        val items = req { myPlaylists(20, 0) }.items.filterNotNull().mapNotNull { it.toShelfItem() }
                        HomeShelf("Your playlists", items)
                    }
                },
                async {
                    optional {
                        val items = req { savedAlbums(20, 0) }.items.filterNotNull()
                            .mapNotNull { it.album?.toShelfItem() }
                        HomeShelf("Your albums", items)
                    }
                },
                async { trackShelf("All-time favourites") { topTracks("long_term", 20, 0) } },
            ).awaitAll()
            val loaded = shelves.mapNotNull { it.getOrNull() }.filter { it.items.isNotEmpty() }
            if (loaded.isEmpty()) shelves.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
            HomeFeed(loaded, continuation = null)
        }
    }

    /** Home is one page on Spotify: there is no continuation to follow. */
    override suspend fun moreHome(token: String): Result<HomeFeed> = Result.success(HomeFeed(emptyList(), null))

    override suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = call("home:recent") {
        val items = recentSongs().take(RECENT_LIMIT).map {
            ShelfItem(
                title = it.title,
                subtitle = it.artist,
                thumbnailUrl = it.thumbnailUrl,
                videoId = it.videoId,
                browseId = null,
            )
        }
        if (items.isEmpty()) null else HomeShelf(YtMusicRepository.RECENT_TITLE, items)
    }

    private const val RECENT_LIMIT = 20

    private suspend fun trackShelf(
        title: String,
        fetch: suspend SpotifyWebApi.() -> SpPaging<SpTrack>,
    ): Result<HomeShelf> = optional {
        val items = req(fetch).items.filterNotNull().mapNotNull { it.toShelfItem() }
        HomeShelf(title, items, layout = shelfLayoutFor(title, items, fromList = true))
    }

    // ---- Search ---------------------------------------------------------------

    override suspend fun searchPage(query: String, filter: SearchFilter, anonymous: Boolean): Result<SearchPage> =
        call("search:${filter.name}") { search(query, filter, offset = 0) }

    override suspend fun searchContinuation(token: String, filter: SearchFilter): Result<SearchPage> =
        call("search:more") {
            val parts = token.split('|', limit = 3)
            require(parts.size == 3 && parts[0] == SEARCH_TOKEN) { "Not a Spotify search page" }
            search(parts[2], filter, offset = parts[1].toInt())
        }

    /** Spotify has no suggestions endpoint; the search field falls back on the device's own history. */
    override suspend fun searchSuggestions(input: String): Result<List<String>> = Result.success(emptyList())

    override suspend fun searchTypeahead(input: String): Result<SearchPage> = call("search:typeahead") {
        val q = input.trim()
        if (q.length < 2) return@call SearchPage(emptyList(), null)
        val result = req { search(q, "track,artist", 4, 0) }
        val rows = buildList<SearchResult> {
            result.artists?.items?.filterNotNull()?.firstNotNullOfOrNull { it.toBrowseItem() }
                ?.let { add(SearchResult.Browse(it)) }
            result.tracks?.items?.filterNotNull()?.mapNotNull { it.toSong() }
                ?.forEach { add(SearchResult.Track(it)) }
        }
        SearchPage(rows, null)
    }

    private fun typesFor(filter: SearchFilter): String? = when (filter) {
        SearchFilter.ALL -> "track,artist,album,playlist"
        SearchFilter.SONGS, SearchFilter.LIBRARY -> "track"
        SearchFilter.ALBUMS -> "album"
        SearchFilter.ARTISTS -> "artist"
        SearchFilter.PLAYLISTS -> "playlist"
        // No music videos on Spotify.
        SearchFilter.VIDEOS -> null
    }

    private suspend fun search(query: String, filter: SearchFilter, offset: Int): SearchPage {
        val types = typesFor(filter) ?: return SearchPage(emptyList(), null)
        val q = query.trim()
        if (q.isEmpty()) return SearchPage(emptyList(), null)
        val result = req { search(q, types, SEARCH_PAGE, offset) }
        val songs = result.tracks?.items?.filterNotNull()?.mapNotNull { it.toSong() }.orEmpty()
        val rows = buildList<SearchResult> {
            songs.forEachIndexed { index, song ->
                // The unfiltered first page leads with its best track, as YouTube's top result did.
                if (index == 0 && offset == 0 && filter == SearchFilter.ALL) add(SearchResult.TopTrack(song))
                else add(SearchResult.Track(song))
            }
            result.artists?.items?.filterNotNull()?.mapNotNull { it.toBrowseItem() }
                ?.forEach { add(SearchResult.Browse(it)) }
            result.albums?.items?.filterNotNull()?.mapNotNull { it.toBrowseItem() }
                ?.forEach { add(SearchResult.Browse(it)) }
            result.playlists?.items?.filterNotNull()?.mapNotNull { it.toBrowseItem() }
                ?.forEach { add(SearchResult.Browse(it)) }
        }
        val more = listOfNotNull(result.tracks, result.artists, result.albums, result.playlists)
            .any { it.next != null }
        val continuation = if (more && rows.isNotEmpty()) "$SEARCH_TOKEN|${offset + SEARCH_PAGE}|$q" else null
        return SearchPage(rows, continuation)
    }

    // ---- Library --------------------------------------------------------------

    override suspend fun library(): Result<LibraryPage> = call("library") {
        coroutineScope {
            val liked = async { optional { likedPage(offset = 0) } }
            val playlists = async { optional { allMyPlaylists() } }
            val albums = async {
                optional {
                    collect(maxPages = 4) { offset -> req { savedAlbums(PAGE, offset) } }
                        .mapNotNull { it.album?.toShelfItem() }
                }
            }
            val likedResult = liked.await()
            val playlistsResult = playlists.await()
            if (likedResult.isFailure && playlistsResult.isFailure) throw likedResult.exceptionOrNull()!!

            val likedPage = likedResult.getOrNull()
            val likedSongs = likedPage?.songs.orEmpty()
            LikeState.seedLiked(likedSongs.mapTo(HashSet()) { it.videoId })

            val likedCard = ShelfItem(
                title = "Liked Songs",
                subtitle = likedPage?.let { "Playlist • ${likedCount ?: it.songs.size} songs" } ?: "Playlist",
                thumbnailUrl = SpotifyIds.LIKED_SONGS_ART,
                videoId = null,
                browseId = SpotifyIds.LIKED_SONGS,
            )
            val playlistCards = listOf(likedCard) +
                playlistsResult.getOrNull().orEmpty().mapNotNull { it.toShelfItem() }
            val shelves = listOf(
                HomeShelf(YtMusicRepository.PLAYLISTS_SHELF, playlistCards),
                HomeShelf("Albums", albums.await().getOrNull().orEmpty()),
            ).filter { it.items.isNotEmpty() }

            LibraryPage(
                likedSongs = likedSongs,
                librarySongs = emptyList(),
                shelves = shelves,
                likedContinuation = likedPage?.continuation,
            )
        }
    }

    /** The total Liked Songs count from the last first page read. */
    @Volatile private var likedCount: Int? = null

    override suspend fun history(): Result<List<Song>> = call("history") { recentSongs() }

    /** The playlists a track can be added to: the user's own and the collaborative ones. */
    override suspend fun userPlaylists(): Result<List<UserPlaylist>> = call("playlists") {
        val me = SpotifyAuth.session.value?.userId
        allMyPlaylists()
            .filter { me == null || it.owner?.id == me || it.collaborative }
            .mapNotNull { it.toUserPlaylist() }
    }

    private suspend fun allMyPlaylists(): List<SpPlaylist> =
        collect(maxPages = 6) { offset -> req { myPlaylists(PAGE, offset) } }

    private suspend fun recentSongs(): List<Song> =
        req { recentlyPlayed(50) }.items.filterNotNull()
            .mapNotNull { it.track?.toSong() }
            .distinctBy { it.videoId }

    // ---- Albums and playlists -------------------------------------------------

    override suspend fun browseSongs(browseId: String): Result<SongPage> = call("browse") {
        val bare = browseId.removePrefix("VL")
        when {
            bare == SpotifyIds.LIKED_SONGS -> likedPage(offset = 0)
            SpotifyIds.idOf(bare, SpotifyIds.ALBUM) != null -> albumFirstPage(SpotifyIds.idOf(bare, SpotifyIds.ALBUM)!!)
            SpotifyIds.idOf(bare, SpotifyIds.PLAYLIST) != null -> playlistFirstPage(SpotifyIds.idOf(bare, SpotifyIds.PLAYLIST)!!)
            else -> throw IOException("This page isn't on Spotify.")
        }
    }

    override suspend fun moreSongs(token: String): Result<SongPage> = call("browse:more") { nextSongs(token) }

    override suspend fun allSongs(browseId: String): Result<List<Song>> = call("all") {
        val first = browseSongs(browseId).getOrThrow()
        val songs = first.songs.toMutableList()
        var next = first.continuation
        var pages = 1
        while (next != null && pages < MAX_PAGES) {
            val page = nextSongs(next)
            songs += page.songs
            next = page.continuation
            pages++
        }
        songs
    }

    private suspend fun likedPage(offset: Int): SongPage {
        val page = req { savedTracks(PAGE, offset) }
        if (offset == 0) likedCount = page.total
        return SongPage(
            songs = page.items.filterNotNull().mapNotNull { it.track?.toSong() },
            continuation = page.nextToken(KIND_LIKED, "-"),
            header = if (offset == 0) {
                InnertubeParser.BrowseHeader(
                    title = "Liked Songs",
                    subtitle = "Playlist • ${page.total} songs",
                    thumbnailUrl = SpotifyIds.LIKED_SONGS_ART,
                )
            } else {
                null
            },
        )
    }

    private suspend fun albumFirstPage(id: String): SongPage {
        val full = req { album(id) }
        val ref = full.asRef()
        albumMeta[id] = ref
        val tracks = full.tracks
        return SongPage(
            songs = tracks?.items.orEmpty().filterNotNull().mapNotNull { it.toSong(albumFallback = ref) },
            continuation = tracks?.nextToken(KIND_ALBUM, id),
            header = InnertubeParser.BrowseHeader(
                title = full.name,
                subtitle = ref.headerLine(),
                thumbnailUrl = full.images.bestUrl(),
            ),
        )
    }

    private suspend fun playlistFirstPage(id: String): SongPage = coroutineScope {
        val meta = async { optional { req { playlist(id) } } }
        val items = try {
            req { playlistItems(id, PAGE, 0, "track") }
        } catch (e: HttpException) {
            // Development Mode only hands out the contents of the user's own playlists.
            if (e.code() == 403 || e.code() == 404) {
                throw IOException("Spotify only shares the songs of playlists you own or collaborate on.")
            }
            throw e
        }
        val info = meta.await().getOrNull()
        val me = SpotifyAuth.session.value?.userId
        SongPage(
            songs = items.items.filterNotNull().mapNotNull { it.entry?.toSong() },
            continuation = items.nextToken(KIND_PLAYLIST, id),
            owned = info?.owner?.id?.let { owner -> me != null && owner == me },
            header = info?.let {
                InnertubeParser.BrowseHeader(
                    title = it.name,
                    subtitle = it.subtitleLine(),
                    thumbnailUrl = it.images.bestUrl(),
                )
            },
        )
    }

    private suspend fun nextSongs(token: String): SongPage {
        val parts = token.split('|')
        require(parts.size == 4 && parts[0] == SONG_TOKEN) { "Not a Spotify page token" }
        val kind = parts[1]
        val id = parts[2]
        val offset = parts[3].toInt()
        return when (kind) {
            KIND_LIKED -> likedPage(offset).copy(header = null)
            KIND_ALBUM -> {
                val ref = albumMeta[id] ?: req { album(id) }.asRef().also { albumMeta[id] = it }
                val page = req { albumTracks(id, PAGE, offset) }
                SongPage(
                    songs = page.items.filterNotNull().mapNotNull { it.toSong(albumFallback = ref) },
                    continuation = page.nextToken(KIND_ALBUM, id),
                )
            }
            KIND_PLAYLIST -> {
                val page = req { playlistItems(id, PAGE, offset, "track") }
                SongPage(
                    songs = page.items.filterNotNull().mapNotNull { it.entry?.toSong() },
                    continuation = page.nextToken(KIND_PLAYLIST, id),
                )
            }
            else -> throw IOException("Unknown Spotify page")
        }
    }

    /** The token for the page after this one, or null at the end. */
    private fun SpPaging<*>.nextToken(kind: String, id: String): String? {
        if (next == null || items.isEmpty()) return null
        return "$SONG_TOKEN|$kind|$id|${offset + items.size}"
    }

    // ---- Artists --------------------------------------------------------------

    /**
     * An artist's page. Spotify no longer gives new apps an artist's top
     * tracks, so the song list is the artist's own tracks as search ranks them;
     * the releases come from the discography. Followers and popularity are gone
     * from the API, so the page's listener stats stay empty and hidden.
     */
    override suspend fun artistPage(browseId: String): Result<ArtistPage> = call("artist") {
        val id = SpotifyIds.idOf(browseId, SpotifyIds.ARTIST) ?: throw IOException("This artist isn't on Spotify.")
        coroutineScope {
            val releases = async {
                optional {
                    collect(maxPages = 2) { offset -> req { artistAlbums(id, "album,single", PAGE, offset) } }
                }
            }
            val profile = req { artist(id) }
            val songs = optional { artistSongs(id, profile.name) }.getOrNull().orEmpty()
            val all = releases.await().getOrNull().orEmpty()
                .sortedByDescending { it.releaseDate.orEmpty() }
            val (singles, albums) = all.partition { it.albumType.equals("single", ignoreCase = true) }
            val sections = listOf(
                HomeShelf("Albums", albums.mapNotNull { it.toShelfItem(onArtistPage = true) }),
                HomeShelf("Singles & EPs", singles.mapNotNull { it.toShelfItem(onArtistPage = true) }),
            ).filter { it.items.isNotEmpty() }
            ArtistPage(
                songs = songs,
                moreSongsBrowseId = null,
                sections = sections,
                thumbnailUrl = profile.images.bestUrl(),
                name = profile.name.takeIf { it.isNotBlank() },
            )
        }
    }

    /** Up to twenty of the artist's own tracks, as search ranks them. */
    private suspend fun artistSongs(id: String, name: String): List<Song> {
        if (name.isBlank()) return emptyList()
        val query = "artist:\"${name.replace("\"", "")}\""
        val out = LinkedHashMap<String, Song>()
        for (offset in listOf(0, SEARCH_PAGE)) {
            val page = req { search(query, "track", SEARCH_PAGE, offset) }.tracks ?: break
            page.items.filterNotNull()
                .filter { track -> track.artists.any { it.id == id } }
                .mapNotNull { it.toSong() }
                .forEach { song -> out.putIfAbsent(song.videoId, song) }
            if (page.next == null) break
        }
        return out.values.toList()
    }

    // ---- Liked Songs ----------------------------------------------------------

    /**
     * Saves [trackUri] to Liked Songs, or takes it out. Tries the current
     * `/me/library` endpoint first and the older `/me/tracks` one if Spotify
     * doesn't know the first (404, 405) or won't let this app use it (403).
     */
    suspend fun setLiked(trackUri: String, liked: Boolean): Result<Unit> = call("like") {
        val id = SpotifyIds.idOf(trackUri, SpotifyIds.TRACK) ?: throw IOException("This song isn't on Spotify.")
        val current = reqResponse { if (liked) saveToLibrary(trackUri) else removeFromLibrary(trackUri) }
        if (current.isSuccessful) return@call
        if (current.code() !in setOf(403, 404, 405)) throw HttpException(current)
        Log.d(TAG, "me/library answered ${current.code()}; using me/tracks")
        val older = reqResponse { if (liked) saveTracks(id) else removeTracks(id) }
        if (!older.isSuccessful) throw HttpException(older)
    }

    // ---- Plumbing -------------------------------------------------------------

    /** Every entry of a paged list, up to [maxPages] pages. */
    private suspend fun <T : Any> collect(maxPages: Int, fetch: suspend (offset: Int) -> SpPaging<T>): List<T> {
        val out = mutableListOf<T>()
        var offset = 0
        repeat(maxPages) {
            val page = fetch(offset)
            out += page.items.filterNotNull()
            if (page.next == null || page.items.isEmpty()) return out
            offset = page.offset + page.items.size
        }
        return out
    }

    /**
     * One Web API request, sent again after a 429 (once its `Retry-After` has
     * passed) or a passing server error, as [SpotifyRetry] decides.
     */
    private suspend fun <T> req(block: suspend SpotifyWebApi.() -> T): T {
        var attempt = 0
        while (true) {
            try {
                return SpotifyHttp.api.block()
            } catch (e: HttpException) {
                val retryAfter = e.response()?.headers()?.get("Retry-After")
                val wait = SpotifyRetry.delayMs(e.code(), retryAfter, attempt, System.currentTimeMillis()) ?: throw e
                attempt++
                Log.w(TAG, "HTTP ${e.code()}; retrying in ${wait}ms (attempt $attempt)")
                delay(wait)
            }
        }
    }

    /**
     * [req] for an endpoint answered as a bare [Response] (no body to read),
     * which Retrofit returns without throwing: a 429 or a passing server error
     * is thrown here so [req] waits out its `Retry-After` and sends it again.
     * Any other answer is returned for the caller to read.
     */
    private suspend fun <T> reqResponse(block: suspend SpotifyWebApi.() -> Response<T>): Response<T> = req {
        block().also { if (SpotifyRetry.isRetryable(it.code())) throw HttpException(it) }
    }

    /** Runs [block] for a part of a page that may fail on its own without failing the page. */
    private suspend fun <T> optional(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "optional part failed: ${e.message}")
        Result.failure(e)
    }

    private suspend fun <T> call(key: String, block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$key failed", e)
        Result.failure(readable(e))
    }

    /**
     * An error the screens can show as it is. Kept free of status codes: the
     * app reads "401"/"403" in a message as a YouTube rejection.
     */
    private fun readable(e: Exception): Exception = when (e) {
        is HttpException -> IOException(
            when (e.code()) {
                401 -> "Your Spotify session ended. Sign in again."
                403 -> "Spotify doesn't let this app read that."
                404 -> "Spotify couldn't find this."
                429 -> "Spotify is busy. Try again in a moment."
                else -> "Spotify didn't answer. Try again."
            },
            e,
        )
        is kotlinx.serialization.SerializationException -> IOException("Spotify sent something this app couldn't read.", e)
        // Offline or airplane mode. Worded so the app's own error mapping
        // (MainViewModel.friendly) shows its "no internet connection" text.
        else -> if (SpotifyRetry.isNetworkFailure(e)) IOException("Unable to resolve host api.spotify.com", e) else e
    }
}
