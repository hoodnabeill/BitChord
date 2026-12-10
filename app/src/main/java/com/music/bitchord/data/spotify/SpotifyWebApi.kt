package com.music.bitchord.data.spotify

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * The Spotify Web API endpoints the catalogue reads, as a Retrofit interface.
 *
 * Only endpoints still open to Development Mode apps after Spotify's
 * February 2026 changes: no top-tracks per artist, no browse/new releases, no
 * "several" batch lookups, and playlist contents through `/items` (and only
 * for playlists the user owns or collaborates on). Search caps `limit` at 10.
 *
 * The bearer token, the 401 refresh and the shared transport are added by
 * [SpotifyHttp]; 429 back-off happens in [SpotifyMusicSource]'s call wrapper.
 */
internal interface SpotifyWebApi {

    @GET("me/tracks")
    suspend fun savedTracks(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpSavedTrack>

    @GET("me/albums")
    suspend fun savedAlbums(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpSavedAlbum>

    @GET("me/playlists")
    suspend fun myPlaylists(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpPlaylist>

    @GET("playlists/{id}")
    suspend fun playlist(@Path("id") id: String): SpPlaylist

    @GET("playlists/{id}/items")
    suspend fun playlistItems(
        @Path("id") id: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
        @Query("additional_types") additionalTypes: String,
    ): SpPaging<SpPlaylistItem>

    @GET("albums/{id}")
    suspend fun album(@Path("id") id: String): SpAlbum

    @GET("albums/{id}/tracks")
    suspend fun albumTracks(
        @Path("id") id: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpTrack>

    @GET("artists/{id}")
    suspend fun artist(@Path("id") id: String): SpArtist

    @GET("artists/{id}/albums")
    suspend fun artistAlbums(
        @Path("id") id: String,
        @Query("include_groups") includeGroups: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpAlbumRef>

    /** [limit] is at most [SEARCH_LIMIT] for Development Mode apps. */
    @GET("search")
    suspend fun search(
        @Query("q") query: String,
        @Query("type") type: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpSearch

    @GET("me/top/tracks")
    suspend fun topTracks(
        @Query("time_range") timeRange: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpTrack>

    @GET("me/top/artists")
    suspend fun topArtists(
        @Query("time_range") timeRange: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): SpPaging<SpArtist>

    @GET("me/player/recently-played")
    suspend fun recentlyPlayed(@Query("limit") limit: Int): SpRecentlyPlayed

    // ---- Liked Songs. Spotify moved saving to one `/me/library` endpoint
    // that takes URIs in February 2026; the per-type `/me/tracks` one is the
    // fallback for an account or region still on the old API. 200 on success.

    @PUT("me/library")
    suspend fun saveToLibrary(@Query("uris") uris: String): Response<Unit>

    @DELETE("me/library")
    suspend fun removeFromLibrary(@Query("uris") uris: String): Response<Unit>

    @PUT("me/tracks")
    suspend fun saveTracks(@Query("ids") ids: String): Response<Unit>

    @DELETE("me/tracks")
    suspend fun removeTracks(@Query("ids") ids: String): Response<Unit>

    // ---- Playback helpers. The Spotify app plays the audio through App
    // Remote; these only fill the gaps App Remote leaves (see SpotifyPlayback).

    /** One track, for the artwork of a track App Remote reports without a usable image. */
    @GET("tracks/{id}")
    suspend fun track(@Path("id") id: String): SpTrack

    /** What the Spotify app will play next, which App Remote doesn't expose. */
    @GET("me/player/queue")
    suspend fun playerQueue(): SpPlayerQueue

    /**
     * Starts a list of tracks (or a context at a given track) on the active
     * device, the phone's Spotify app once App Remote has played on it.
     * 204 on success; 403 without Premium, 404 without an active device.
     */
    @PUT("me/player/play")
    suspend fun startPlayback(
        @Query("device_id") deviceId: String?,
        @Body body: SpStartPlayback,
    ): Response<Unit>

    companion object {
        const val BASE_URL = "https://api.spotify.com/v1/"

        /** Search's page size cap since February 2026. */
        const val SEARCH_LIMIT = 10

        /** The largest page every other list endpoint here accepts. */
        const val PAGE_LIMIT = 50
    }
}

// ---- Response models --------------------------------------------------------
//
// Every field the app doesn't strictly need is optional with a default, so a
// field Spotify drops (as it dropped popularity, followers and label) never
// breaks decoding. Lists hold nullable entries because Spotify does send
// `null` in place of a removed playlist or track.

@Serializable
internal data class SpPaging<T>(
    val items: List<T?> = emptyList(),
    val next: String? = null,
    val offset: Int = 0,
    val limit: Int = 0,
    val total: Int = 0,
)

@Serializable
internal data class SpImage(
    val url: String = "",
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
internal data class SpArtistRef(
    val id: String? = null,
    val name: String = "",
    val uri: String? = null,
)

/** A simplified album, as tracks, artist discographies and search carry it. */
@Serializable
internal data class SpAlbumRef(
    val id: String? = null,
    val name: String = "",
    @SerialName("album_type") val albumType: String? = null,
    val artists: List<SpArtistRef> = emptyList(),
    val images: List<SpImage> = emptyList(),
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("total_tracks") val totalTracks: Int? = null,
    val uri: String? = null,
)

/** A full album: the simplified fields plus its first page of tracks. */
@Serializable
internal data class SpAlbum(
    val id: String? = null,
    val name: String = "",
    @SerialName("album_type") val albumType: String? = null,
    val artists: List<SpArtistRef> = emptyList(),
    val images: List<SpImage> = emptyList(),
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("total_tracks") val totalTracks: Int? = null,
    val uri: String? = null,
    val tracks: SpPaging<SpTrack>? = null,
) {
    fun asRef() = SpAlbumRef(id, name, albumType, artists, images, releaseDate, totalTracks, uri)
}

@Serializable
internal data class SpTrack(
    val id: String? = null,
    val name: String = "",
    val uri: String? = null,
    /** "track" or "episode"; playlists can hold both. */
    val type: String? = null,
    val artists: List<SpArtistRef> = emptyList(),
    val album: SpAlbumRef? = null,
    @SerialName("duration_ms") val durationMs: Long = 0L,
    val explicit: Boolean = false,
    @SerialName("track_number") val trackNumber: Int? = null,
    @SerialName("is_local") val isLocal: Boolean = false,
)

@Serializable
internal data class SpArtist(
    val id: String? = null,
    val name: String = "",
    val uri: String? = null,
    val images: List<SpImage> = emptyList(),
    val genres: List<String> = emptyList(),
)

@Serializable
internal data class SpOwner(
    val id: String? = null,
    @SerialName("display_name") val displayName: String? = null,
)

/** How many entries a playlist holds; `items` since February 2026, `tracks` before. */
@Serializable
internal data class SpCount(val total: Int = 0)

@Serializable
internal data class SpPlaylist(
    val id: String? = null,
    val name: String = "",
    val description: String? = null,
    val uri: String? = null,
    val images: List<SpImage> = emptyList(),
    val owner: SpOwner? = null,
    val collaborative: Boolean = false,
    val items: SpCount? = null,
    val tracks: SpCount? = null,
) {
    val trackCount: Int? get() = (items ?: tracks)?.total
}

/** One playlist entry: `item` since February 2026, `track` before. */
@Serializable
internal data class SpPlaylistItem(
    val item: SpTrack? = null,
    val track: SpTrack? = null,
) {
    val entry: SpTrack? get() = item ?: track
}

@Serializable
internal data class SpSavedTrack(val track: SpTrack? = null)

@Serializable
internal data class SpSavedAlbum(val album: SpAlbumRef? = null)

@Serializable
internal data class SpSearch(
    val tracks: SpPaging<SpTrack>? = null,
    val artists: SpPaging<SpArtist>? = null,
    val albums: SpPaging<SpAlbumRef>? = null,
    val playlists: SpPaging<SpPlaylist>? = null,
)

@Serializable
internal data class SpPlayHistory(
    val track: SpTrack? = null,
    @SerialName("played_at") val playedAt: String? = null,
)

@Serializable
internal data class SpRecentlyPlayed(
    val items: List<SpPlayHistory?> = emptyList(),
    val next: String? = null,
)

@Serializable
internal data class SpPlayerQueue(
    @SerialName("currently_playing") val currentlyPlaying: SpTrack? = null,
    val queue: List<SpTrack?> = emptyList(),
)

/** Where [SpStartPlayback] starts: a position in the list, or a track URI in it. */
@Serializable
internal data class SpOffset(
    val position: Int? = null,
    val uri: String? = null,
)

/** Body of `PUT /me/player/play`. Unset fields are left out (defaults aren't encoded). */
@Serializable
internal data class SpStartPlayback(
    @SerialName("context_uri") val contextUri: String? = null,
    val uris: List<String>? = null,
    val offset: SpOffset? = null,
    @SerialName("position_ms") val positionMs: Long? = null,
)
