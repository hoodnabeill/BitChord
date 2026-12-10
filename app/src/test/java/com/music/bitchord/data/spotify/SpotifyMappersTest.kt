package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.BrowseType
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web API responses (trimmed copies of real ones) decoded the way the app
 * decodes them and mapped into BitChord's models.
 */
class SpotifyMappersTest {

    private val json = SpotifyHttp.json

    private val trackJson = """
        {
          "id": "4uLU6hMCjMI75M1A2tKUQC",
          "name": "Never Gonna Give You Up",
          "uri": "spotify:track:4uLU6hMCjMI75M1A2tKUQC",
          "type": "track",
          "duration_ms": 213573,
          "explicit": false,
          "track_number": 1,
          "is_local": false,
          "popularity": 80,
          "artists": [
            {"id": "0gxyHStUsqpMadRV0Di1Qt", "name": "Rick Astley", "uri": "spotify:artist:0gxyHStUsqpMadRV0Di1Qt"}
          ],
          "album": {
            "id": "6eUW0wxWtzkFdaEFsTJto6",
            "name": "Whenever You Need Somebody",
            "album_type": "album",
            "release_date": "1987-11-12",
            "total_tracks": 10,
            "images": [
              {"url": "https://i.scdn.co/image/small", "width": 64, "height": 64},
              {"url": "https://i.scdn.co/image/large", "width": 640, "height": 640},
              {"url": "https://i.scdn.co/image/medium", "width": 300, "height": 300}
            ]
          }
        }
    """.trimIndent()

    @Test
    fun `a track maps into a Song keyed by its Spotify URI`() {
        val song = json.decodeFromString<SpTrack>(trackJson).toSong()
        assertNotNull(song)
        song!!
        assertEquals("spotify:track:4uLU6hMCjMI75M1A2tKUQC", song.videoId)
        assertEquals("Never Gonna Give You Up", song.title)
        assertEquals("Rick Astley", song.artist)
        assertEquals("https://i.scdn.co/image/large", song.thumbnailUrl)
        assertEquals("3:33", song.durationText)
        assertEquals("spotify:artist:0gxyHStUsqpMadRV0Di1Qt", song.artistId)
        assertEquals("spotify:album:6eUW0wxWtzkFdaEFsTJto6", song.albumId)
        assertEquals("Whenever You Need Somebody", song.albumName)
        assertEquals(1, song.trackNumber)
        assertEquals(false, song.isExplicit)
        assertEquals(1, song.artists.size)
    }

    @Test
    fun `local files, episodes and removed tracks are left out`() {
        assertNull(json.decodeFromString<SpTrack>("""{"id":"x","name":"Local","is_local":true}""").toSong())
        assertNull(json.decodeFromString<SpTrack>("""{"id":"x","name":"Pod","type":"episode"}""").toSong())
        assertNull(json.decodeFromString<SpTrack>("""{"id":null,"name":"Gone"}""").toSong())
    }

    @Test
    fun `nulls and unknown fields don't fail decoding`() {
        val track = json.decodeFromString<SpTrack>(
            """{"id":"abc","name":null,"artists":null,"duration_ms":null,"explicit":null,"new_field":{"a":1}}""",
        )
        val song = track.toSong()!!
        assertEquals("spotify:track:abc", song.videoId)
        assertEquals("", song.title)
        assertEquals("", song.artist)
        assertNull(song.durationText)
    }

    @Test
    fun `an album page's tracks borrow the album's cover and name`() {
        val album = json.decodeFromString<SpAlbum>(
            """
            {"id":"al1","name":"Album","album_type":"album","release_date":"2024-03-01",
             "artists":[{"id":"ar1","name":"A"}],
             "images":[{"url":"https://i.scdn.co/image/cover","width":640}],
             "tracks":{"items":[{"id":"t1","name":"One","duration_ms":60000,"track_number":1},null],"next":null,"total":1}}
            """.trimIndent(),
        )
        val songs = album.tracks!!.items.filterNotNull().mapNotNull { it.toSong(albumFallback = album.asRef()) }
        assertEquals(1, songs.size)
        assertEquals("https://i.scdn.co/image/cover", songs[0].thumbnailUrl)
        assertEquals("spotify:album:al1", songs[0].albumId)
        assertEquals("Album", songs[0].albumName)
        assertEquals("1:00", songs[0].durationText)
        assertEquals("Album • A • 2024", album.asRef().headerLine())
    }

    @Test
    fun `playlist entries read from item and from the older track field`() {
        val page = json.decodeFromString<SpPaging<SpPlaylistItem>>(
            """
            {"items":[
               {"item":{"id":"new","name":"New shape","type":"track"}},
               {"track":{"id":"old","name":"Old shape","type":"track"}},
               {"item":null,"track":null},
               null
             ],
             "next":"https://api.spotify.com/v1/playlists/p/items?offset=50","offset":0,"limit":50,"total":120}
            """.trimIndent(),
        )
        val songs = page.items.filterNotNull().mapNotNull { it.entry?.toSong() }
        assertEquals(listOf("spotify:track:new", "spotify:track:old"), songs.map { it.videoId })
        assertNotNull(page.next)
        assertEquals(120, page.total)
    }

    @Test
    fun `playlists count their entries from items or tracks`() {
        val now = json.decodeFromString<SpPlaylist>("""{"id":"p1","name":"Mine","items":{"total":12}}""")
        val before = json.decodeFromString<SpPlaylist>("""{"id":"p2","name":"Old","tracks":{"total":7}}""")
        assertEquals(12, now.trackCount)
        assertEquals(7, before.trackCount)
        val user = now.toUserPlaylist()!!
        assertEquals("spotify:playlist:p1", user.playlistId)
        // Spotify ids are already page ids; no YouTube "VL" in front.
        assertEquals("spotify:playlist:p1", user.browseId)
        assertEquals("12 songs", user.subtitle)
    }

    @Test
    fun `search results map into browse items of the right kind`() {
        val search = json.decodeFromString<SpSearch>(
            """
            {"artists":{"items":[{"id":"ar","name":"Artist","images":[]}],"next":null},
             "albums":{"items":[{"id":"al","name":"EP","album_type":"single","total_tracks":5,"release_date":"2021"}]},
             "playlists":{"items":[null,{"id":"pl","name":"List","owner":{"id":"o","display_name":"Owner"}}]}}
            """.trimIndent(),
        )
        val artist = search.artists!!.items.filterNotNull().single().toBrowseItem()!!
        assertEquals(BrowseType.ARTIST, artist.type)
        assertEquals("spotify:artist:ar", artist.browseId)
        val album = search.albums!!.items.filterNotNull().single().toBrowseItem()!!
        assertEquals(BrowseType.ALBUM, album.type)
        assertEquals("EP • 2021", album.subtitle)
        val playlists = search.playlists!!.items.filterNotNull().mapNotNull { it.toBrowseItem() }
        assertEquals(1, playlists.size)
        assertEquals(BrowseType.PLAYLIST, playlists[0].type)
        assertEquals("Playlist • Owner", playlists[0].subtitle)
    }

    @Test
    fun `recently played and the player queue decode`() {
        val recent = json.decodeFromString<SpRecentlyPlayed>(
            """{"items":[{"track":{"id":"t","name":"T"},"played_at":"2026-01-01T00:00:00Z"},null]}""",
        )
        assertEquals(listOf("spotify:track:t"), recent.items.filterNotNull().mapNotNull { it.track?.toSong()?.videoId })
        val queue = json.decodeFromString<SpPlayerQueue>(
            """{"currently_playing":{"id":"a","name":"A"},"queue":[{"id":"b","name":"B"},null,{"id":"c","name":"C","type":"episode"}]}""",
        )
        assertEquals(listOf("spotify:track:b"), queue.queue.mapNotNull { it?.toSong()?.videoId })
    }

    @Test
    fun `credit lines read like BitChord's`() {
        assertEquals("", emptyList<SpArtistRef>().credit())
        assertEquals("A", listOf(SpArtistRef(name = "A")).credit())
        assertEquals("A & B", listOf(SpArtistRef(name = "A"), SpArtistRef(name = "B")).credit())
        assertEquals(
            "A, B & C",
            listOf(SpArtistRef(name = "A"), SpArtistRef(name = ""), SpArtistRef(name = "B"), SpArtistRef(name = "C")).credit(),
        )
    }

    @Test
    fun `durations format as m ss or h mm ss`() {
        assertNull(durationText(0L))
        assertEquals("0:05", durationText(5_400L))
        assertEquals("59:59", durationText(3_599_000L))
        assertEquals("1:00:00", durationText(3_600_000L))
        assertEquals("1:02:03", durationText(3_723_000L))
    }

    @Test
    fun `release kinds`() {
        assertEquals("Single", SpAlbumRef(albumType = "single", totalTracks = 1).kind())
        assertEquals("EP", SpAlbumRef(albumType = "single", totalTracks = 4).kind())
        assertEquals("Compilation", SpAlbumRef(albumType = "compilation").kind())
        assertEquals("Album", SpAlbumRef(albumType = null).kind())
        assertNull(SpAlbumRef(releaseDate = "n/a").year())
    }

    @Test
    fun `largest image wins and blank urls are skipped`() {
        val images = listOf(SpImage("", 1000), SpImage("https://a", 300), SpImage("https://b", null))
        assertEquals("https://a", images.bestUrl())
        assertNull(emptyList<SpImage>().bestUrl())
    }

    @Test
    fun `ids and share links`() {
        assertEquals("abc", SpotifyIds.idOf("spotify:album:abc", SpotifyIds.ALBUM))
        assertEquals("p", SpotifyIds.idOf("VLspotify:playlist:p", SpotifyIds.PLAYLIST))
        assertNull(SpotifyIds.idOf("spotify:album:", SpotifyIds.ALBUM))
        assertNull(SpotifyIds.idOf("MPREb_123", SpotifyIds.ALBUM))
        assertEquals("https://open.spotify.com/track/t1", SpotifyIds.webUrl("spotify:track:t1"))
        assertEquals("https://open.spotify.com/playlist/p", SpotifyIds.webUrl("VLspotify:playlist:p"))
        assertNull(SpotifyIds.webUrl(SpotifyIds.LIKED_SONGS))
        assertTrue(SpotifyIds.webUrl("dQw4w9WgXcQ") == null)
    }
}
