# BitChord x Spotify: codebase map and port plan

This is the map for turning this fork into an Android app that keeps
BitChord's screens, navigation, theming and now-playing screen, with the user's
Spotify library underneath.

> **New direction (2026-12-10).** BitChord Spot becomes a **public** Spotify
> Premium client that plays the audio itself, the way the open-source app
> Square (github.com/Lelonio/Square, GPL-3.0) does: librespot in a Rust core
> instead of the Spotify app. This reverses the earlier "never librespot, never
> raw audio" rule. Playback moved onto librespot in phase C (section 9); the
> App Remote SDK and the need for the Spotify app are gone. Section 12
> describes the librespot core. Square's Liquid Glass UI, YouTube Music changes,
> the Web Playback SDK fallback, Spotify's DJ and decrypting downloads to plain
> files are not ported.
>
> **Phase S (2026-12-11)** reverses the earlier "Soloist out of scope" note:
> accounts librespot is refused every audio key on (librespot#1649) play
> through Spotify Soloist, Spotify's own player, run inside the app as Square
> does, into BitChord's same player path. See section 16 and `docs/SOLOIST.md`.

- **Login:** in the browser, authorization code with PKCE over the loopback
  redirect `http://127.0.0.1:5588/login`. Each user pastes their own Client ID
  in a guided first-run setup (Spotify caps each developer app at 5 users);
  playback signs in separately as librespot's client. See section 13.
- **Browsing:** Spotify Web API (`https://api.spotify.com/v1/...`) with the
  user's access token.
- **Playback:** librespot, in `native/` (Rust, ported from Square), loaded as
  `libbitchordcore.so` and driven from `APP/playback/librespot/`. It decodes
  into BitChord's own ExoPlayer (section 9), so the media session,
  notification, queue and audio processors are BitChord's. Spotify Premium is
  required. BitChord's equaliser, crossfade/Automix, playback settings and
  downloads came back in phase D by flipping their `PortFeatures` flags
  (section 14).

Only the phone app (`:app`, `dev` flavor, applicationId `com.hood.bitchordspot`)
matters. `:tv`, `:wearos`, `web/`, `backend/` and the desktop target are out of
scope and can be left alone as long as `:app:assembleDevDebug` builds.

All paths below are relative to the repo root. Package root is
`com.music.bitchord`. Abbreviations:

- `APP` = `app/src/main/java/com/music/bitchord`
- `SH` = `shared/src/jvmSharedMain/kotlin/com/music/bitchord`
- `SHC` = `shared/src/commonMain/kotlin/com/music/bitchord`
- `UI` = `sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui`

---

## 1. Module layout

| Module | What lives there | Port relevance |
|---|---|---|
| `:shared` (KMP: `commonMain`, `jvmSharedMain`) | Data models, Innertube client, `YtMusicRepository`, lyrics providers, TopPicks, queue timeline helpers | Models stay; Innertube is replaced by a Spotify repository |
| `:sharedUi` (KMP, Compose Multiplatform) | Home / Explore / Mixes / Library / Search screens, the whole now-playing player (`ui/player/*`), theme, components | **Keep as is.** Screens take plain models and callbacks, no network code |
| `:app` (Android) | `MainActivity` (all wiring), `MainViewModel` (all loading), `PlaybackService` (Media3 + ExoPlayer), auth, downloads, sources, settings, Android-only screens | Most changes happen here |
| `:tv`, `:wearos` | TV and watch apps | Not built by CI (`-Pbitchord.bundleWear=false`); ignore |

Build: `app/build.gradle.kts` reads `local.properties` into `localProps`
(lines ~24-40) and turns keys into `buildConfigField`s. Flavors: `dev`
(applicationId `com.hood.bitchordspot`) and `prod`. AARs go in `app/libs/`
(already holds `onnxruntime-android-1.28.0-automix.aar`, referenced with
`implementation(files("libs/..."))`).

---

## 2. Where the Innertube (YouTube Music) calls live

### 2.1 Low level: `SH/data/innertube/`

| File | Class / object | Role |
|---|---|---|
| `Innertube.kt` | `object Innertube` | Raw HTTP client for `music.youtube.com/youtubei/v1`. `browse()`, `browseMobile()`, `browseContinuation()`, `next()`, `webNext()`, `nextPlaylist()`, `search()`, `searchContinuation()`, `searchSuggestions()`, `searchTypeahead()`, `accountMenu()`, `accountsList()`, `accountSwitcher()`, `rate()`, `ratePlaylist()`, `setSubscribed()`, `sendFeedback()`, `createPlaylist()`, `deletePlaylist()`, `addToPlaylist()`, `removeFromPlaylist()`, `movePlaylistItems()`, `renamePlaylist()`, `playbackTracking()`, `pingPlayback()`, `pingWatchtime()`, `ensureVisitorData()`, `selectChannel()`, `ensureSessionScope()`. Returns `JsonObject`. |
| `InnertubeParser.kt` | `object InnertubeParser` | Turns Innertube JSON into `Song`, `HomeShelf`, `ShelfItem`, `BrowseItem`, `ArtistPage`, etc. Also `artistFromSubtitle()` used directly by `MainActivity`. |
| `StreamResolver.kt` | `object StreamResolver` | Resolves a videoId into a playable googlevideo URL (player clients, signature, PoToken). |
| `PlayerClient.kt`, `InnerTubeXResolver.kt`, `potoken/*` | | Stream-resolution helpers (InnerTubeX AAR, NewPipeExtractor, PoToken). |
| `UploadedTracks.kt` | | YouTube Music uploads. |

Android side: `APP/data/innertube/AndroidStreamHooks.kt` (wires InnerTubeX
into the stream resolver), `APP/data/innertube/PlaybackTracker.kt`
(watch-time pings back to YouTube), `APP/data/innertube/potoken/`.

### 2.2 The facade: `SH/data/YtMusicRepository.kt` -> `object YtMusicRepository`

Almost every caller goes through this object, so it is the seam to replace.
Every function returns `Result<T>` via a private `call(key) { ... }` wrapper.

| Function | Returns | Used by |
|---|---|---|
| `home()`, `moreHome(token)`, `homeSupplement(browseId)`, `homeRecentlyPlayed()` | `HomeFeed` / `List<HomeShelf>` / `HomeShelf?` | `MainViewModel.loadHome()`, `loadMoreHome()`; `PlaybackService` (Android Auto) |
| `quickPicks()`, `recents()`, `history()`, `recentHistory()`, `removeFromHistory(token)` | `List<Song>` | Home, History, Android Auto, TopPicks |
| `moodAndGenres()`, `moodGenreShelves(browseId, params)`, `moodGenreArtwork()` | `List<MoodGenreSection>` / `List<HomeShelf>` | Explore tab (`MainViewModel.loadExplore()`, `openMoodGenre()`) |
| `mixedForYou()`, `mixedForYouKeyed()` | `List<ShelfItem>` / `List<KeyedMix>` | Mixes tab (`MainViewModel.loadMixes()`), TopPicks |
| `searchPage(query, filter)`, `searchContinuation()`, `search()`, `searchSuggestions()`, `searchTypeahead()` | `SearchPage` / `List<SearchResult>` / `List<String>` | Search tab, `MainActivity` (artist lookup), `Autoplay`, `YouTubeSource`, `TrackAnalyzer`, `ArtistFacts`, `LyricsShareVideo` |
| `library()`, `syncLikedMusic()`, `libraryPlaylists()`, `userPlaylists()` | `LibraryPage` / `List<ShelfItem>` / `List<UserPlaylist>` | Library tab, playlist picker, Android Auto |
| `browseSongs(browseId)`, `moreSongs(token)`, `allSongs(browseId)`, `playlistEntries(browseId)` | `SongPage` / `List<Song>` | Album / playlist detail pages, `PlaylistSync`, `PlaybackService` |
| `artistPage(browseId)`, `artistLanding(browseId)`, `findArtistPageId(name)` | `ArtistPage` / `String?` | Artist detail page, `AndroidAppUiHost`, TopPicks |
| `radio(videoId)`, `watchQueue(target)`, `playlistAsAudio(id)` | `List<Song>` | Autoplay / stations, TopPicks |
| `songMenu(videoId)`, `rate(videoId, status)`, `setLibraryStatus(token)`, `releaseLibraryState()`, `setSaved()`, `setSubscribed()`, `playlistOwned()` | | Like button, long-press song menu, save album, follow artist |
| `createPlaylist()`, `addToPlaylist()`, `removeFromPlaylist()`, `reorderPlaylist()`, `renamePlaylist()`, `deletePlaylist()` | | Playlist editing (`MainViewModel`) |
| `account()`, `accountChannels()` | `Account` / `List<AccountChannel>` | Signed-in header, account settings |
| `resolveAudio(song)`, `resolveVideo(song)`, `cachedAudioVersion()`, `cachedVideoVersion()`, `rememberVideoVersion()`, `versionTimeMap()`, `trackLinks(videoId)` | | Audio/video version switching in the player (YouTube-only feature) |
| constants `HOME`, `LIKED`, `PLAYLISTS`, `RECENT` | | Browse ids used by `LibraryScreen`, `Downloads`, `PlaylistSync`, `MainActivity` |

Call counts per file (`grep YtMusicRepository`): `MainViewModel.kt` 64,
`PlaybackService.kt` 37, `MainActivity.kt` 23, `download/PlaylistSync.kt` 13,
`SH/data/TopPicks.kt` 11, then 1-3 each in `SpotifyImporter.kt`,
`playback/Autoplay.kt`, `ui/player/LyricsShareVideo.kt`, `ui/AndroidAppUiHost.kt`,
`playback/smart/TrackAnalyzer.kt`, `playback/DirectSourceGate.kt`,
`data/stats/ListeningRecorder.kt`, `data/stats/ArtistFacts.kt`,
`data/sources/YouTubeSource.kt`, `download/Downloads.kt`,
`UI/screens/LibraryScreen.kt` (the `PLAYLISTS` constant only),
`SH/data/SongInfoRepository.kt`, `SH/data/model/ArtistCredits.kt`.

Direct `Innertube.` use outside the repository: `PlaybackService.kt` (13),
`MainViewModel.kt` (12, account/session scope), `PlaybackTracker.kt`,
`SongInfoRepository.kt`, `lyrics/YouTubeLyrics.kt`, `BitChordApplication.kt`
(`Innertube.appLanguage`, visitor data), `ui/replay/year/BestParts.kt`.

### 2.3 Other YouTube-shaped plumbing

- **Stream sources:** `APP/data/sources/` -> `MusicSource.kt` (`SourceStream`),
  `SourceResolver.kt` (`object SourceResolver`: `resolve()`,
  `youtubeFallback()`, `substituteForYouTube()`, `targetIn(uri)`),
  `YouTubeSource.kt`, `JioSaavnSource.kt`, `AddonSource.kt`, `ModuleSource.kt`,
  `SourceRegistry.kt`. `SH/data/sources/TrackMatcher.kt`.
- **Downloads / cache:** `APP/download/*` (`Downloads.kt`, `Downloader.kt`,
  `PlaylistSync.kt`, `DownloadStore.kt`), `APP/playback/AudioCache.kt`,
  `ChunkedDataSource.kt`, `StreamChoice.kt`, `QualityUpgrade.kt`.
  None of this can exist with App Remote (no audio bytes reach the app).
- **Existing Spotify code (cookie / web-player based, must be replaced):**
  - `SH/data/spotify/SpotifyLibrary.kt` -> `object SpotifyLibrary`
    (`playlists()`, `tracks()`, `cover()`, `LIKED_ID`, `SPOTIFY_PAGE_PREFIX = "spotify:playlist:"`,
    data classes `SpotifyPlaylist`, `SpotifyTrack`). It calls the private
    `api-partner.spotify.com/pathfinder` GraphQL with a web-player bearer that
    `APP/data/canvas/SpotifyToken.kt` mints inside a WebView
    (`APP/auth/SpotifyLoginScreen.kt`). Wired in
    `APP/BitChordApplication.kt` (`SpotifyLibrary.auth = ...`).
  - `SH/data/spotify/SpotifyImporter.kt` (imports a Spotify playlist and
    matches each track to YouTube via `matchTrack()`).
  - `SHC/data/model/SpotifyMatch.kt` (`SPOTIFY_PENDING_PREFIX = "sp:"`,
    `SPOTIFY_MISSING_PREFIX`, `Song.isUnresolvedSpotify`).
  - `APP/data/spotify/LocalPlaylistStore.kt`, `APP/ui/screens/SpotifyLibraryScreen.kt`,
    `APP/ui/screens/SpotifyCanvasAuthScreen.kt`, `APP/ui/components/SpotifyImportAlert.kt`,
    `APP/data/canvas/SpotifyCanvas.kt`.
  - `MainViewModel.openSpotifyPage()` (~line 3067), reached from
    `openDetail()` when `browseId` starts with `SPOTIFY_PAGE_PREFIX`.
  - Route `AppRoute.Spotify` in `APP/ui/navigation/AppNavigator.kt`.
  The Web API port should replace `SpotifyLibrary`'s internals with official
  endpoints and drop the "match to YouTube" step entirely.

---

## 3. Data models the UI consumes

All in `SHC/data/model/Models.kt` unless noted. They are plain data classes;
the plan is to **keep them** and fill them from Spotify.

### `Song` (the track model, used everywhere)

```kotlin
data class Song(
    val videoId: String,          // universal track id; key for queue, likes, history
    val title: String,
    val artist: String,           // display credit line
    val thumbnailUrl: String?,
    val durationText: String? = null,   // "m:ss"; Song.durationMillis() parses it
    val artistId: String? = null,       // lead artist's browse id
    val artists: List<ArtistRef> = emptyList(),  // ArtistRef(name, browseId)
    val albumId: String? = null,
    val albumName: String? = null,
    val isVideo: Boolean = false,
    val setVideoId: String? = null,     // YouTube playlist entry id (for remove/reorder)
    val queueTier: QueueTier = QueueTier.CONTEXT,
    val queueEntryId: String? = null,
    val trackNumber: Int? = null,
    val isExplicit: Boolean? = null,
    val playbackSource: String? = null, val playbackSourceType: PlaybackSourceType? = null,
    val playbackSourceId: String? = null,
    val feedbackToken: String? = null,
    /* plus local-file / download / quality fields */
)
```

Spotify mapping: `videoId = "spotify:track:<id>"` (the track URI, which is
exactly what App Remote `play()`/`queue()` take), `artistId`/`ArtistRef.browseId
= "spotify:artist:<id>"`, `albumId = "spotify:album:<id>"`, `thumbnailUrl` =
largest `album.images[].url`, `durationText` from `duration_ms`,
`isExplicit = explicit`, `setVideoId` unused (Spotify removes by URI + position).
Note `Song.artworkAt(px)` / `String.artworkAt()` rewrite Google image size
hints; they must pass Spotify `i.scdn.co` URLs through unchanged (`artworkAt()` only rewrites `w<n>-h<n>` hints and Google/YouTube
hosts, so `i.scdn.co` URLs already pass through unchanged).

### Album / artist / playlist

There is no separate Album/Artist/Playlist class. Releases are identified by a
`browseId` plus `BrowseType { ALBUM, ARTIST, PLAYLIST, OTHER }` and shown as:

- `ShelfItem(title, subtitle, thumbnailUrl, videoId?, browseId?, isVideo, ...)` – a card in a shelf.
- `BrowseItem(browseId, title, subtitle, thumbnailUrl, type)` – a search hit.
- `HomeShelf(title, items: List<ShelfItem>, subtitle, moreBrowseId, moreParams, layout: ShelfLayout)` – a row of cards.
- `DetailPage(browseId, title, subtitle, thumbnailUrl, songs: UiState<List<Song>>, type, continuation, sections: List<HomeShelf>, suggestedSongs, library: LibraryState?, description, subscriberCountText, monthlyListenerCount, subscription: SubscriptionState?)` – album / playlist / artist page, held on `MainViewModel.detailStack`.
- `ArtistPage(songs, moreSongsBrowseId, sections, thumbnailUrl, name, description, subscriberCountText, monthlyListenerCount, subscription, radio, shuffle)` – repository result for an artist, folded into a `DetailPage`.
- `UserPlaylist(playlistId, title, subtitle, thumbnailUrl)` with `browseId = "VL$playlistId"` – the user's editable playlists (playlist picker). **YouTube-specific `VL` prefix;** Spotify needs its own mapping.
- `LibraryPage(likedSongs, librarySongs, shelves, likedContinuation, isEmpty)` – Library tab.
- `HomeFeed(shelves, continuation)`, `MoodGenreSection(title, items: List<MoodGenre>)`, `MoodGenre(title, browseId, params, thumbnailUrl, stripeColor)`, `KeyedMix(item, englishTitle)`.
- `SearchResult` sealed: `TopTrack(song)`, `Track(song)`, `Browse(item)`. `SearchFilter` enum carries Innertube `params` strings (replace with Spotify `type=` values).
- `Account(name, email, thumbnailUrl, ...)`, `AccountChannel(...)` (YouTube brand channels; drop).
- `LikeStatus { LIKE, DISLIKE, INDIFFERENT }` (Spotify has no dislike), `SongMenu(likeStatus, inLibrary, addToLibraryToken, removeFromLibraryToken)`, `LibraryState(playlistId, saved)`, `SubscriptionState(channelId, subscribed)`.
- `UiState<T>`: `Loading`, `Success(data)`, `Error(message)`.
- Other: `SHC/data/model/TopPicks.kt` (`TopPick`, `TopPickMood`), `SH/data/model/ArtistCredits.kt`, `SH/data/model/SearchHistoryEntity.kt`, `SH/playback/QueueTimeline.kt` (`QueueSource(title, type, id)`).

`MainViewModel.browseTypeOf(browseId)` (companion, ~line 2819) decides
ALBUM/ARTIST/PLAYLIST from download/local prefixes and YouTube id prefixes
(`UC` for artists, ...). With Spotify URIs this becomes
trivial (`spotify:album:` / `spotify:artist:` / `spotify:playlist:`).

---

## 4. Playback service and how the now-playing UI gets its state

### 4.1 Service: `APP/playback/PlaybackService.kt` -> `class PlaybackService : MediaLibraryService()`

- ~11,000 lines. `onCreate()` (~line 1434) builds an `ExoPlayer`
  (`ExoPlayer.Builder` ~line 4204) with a `ResolvingDataSource` whose resolver
  (~line 1547) turns the item URI `bitchord://watch?v=<videoId>` into a stream
  URL via `SourceResolver` / `StreamResolver`.
- `CrossfadeController` (`APP/playback/CrossfadeController.kt`) rides on top as
  volume automation; `StableSessionPlayer` (`APP/playback/StableSessionPlayer.kt`,
  a `SimpleBasePlayer` facade that projects a delegate `Player`) is what the
  `MediaLibrarySession` actually exposes:
  `MediaLibrarySession.Builder(this, facade, MediaLibraryCallback())` (~line 2014).
- `inner class MediaLibraryCallback : MediaLibrarySession.Callback` (~line 9514):
  `onCustomCommand` (queue undo/move, autoplay, shuffle, version swap, bounded
  context...), `onGetLibraryRoot` / `onGetChildren` / `onGetItem` / `onSearch`
  (Android Auto browse tree, backed by `YtMusicRepository.home`, `recents`,
  `quickPicks`, `libraryPlaylists`, `userPlaylists`, `browseSongs`),
  `onSetMediaItems` / `onAddMediaItems` -> `resolveMediaItems()`.
- Custom action constants at the top of the file (`ACTION_TOGGLE_AUTOPLAY`,
  `ACTION_TOGGLE_FAVORITE`, `ACTION_TOGGLE_SHUFFLE`, `ACTION_START_STATION`,
  `ACTION_SWAP_VERSION`, `ACTION_UPGRADE_QUALITY`, `ACTION_QUEUE_*`, ...) and
  `APP/playback/QueueScreenUndo.kt`.
- Supporting audio-pipeline code that becomes dead with App Remote:
  `AudioCache.kt`, `ChunkedDataSource.kt`, `CrossfadeController.kt`,
  `EqualizerProcessor.kt`, `LoudnessProcessor.kt`, `SpatialAudioProcessor.kt`,
  `TransitionFilterProcessor.kt`, `QualityUpgrade.kt`, `StreamChoice.kt`,
  `audio/*` (bit-perfect USB, precision sink), `dsd/*`, `loopmix/*`, `smart/*`
  (AutoMix / `TrackAnalyzer`), `cast/*`.

### 4.2 Client side: `APP/playback/PlayerConnection.kt`

- `@Composable fun rememberMediaController(): MediaController?` binds to
  `PlaybackService` with a `SessionToken`.
- `@Composable fun rememberPlayerState(controller): PlayerState` listens to the
  controller and produces:

  ```kotlin
  data class PlayerState(
      val song: Song? = null, val isPlaying: Boolean = false,
      val position: PlaybackPosition = PlaybackPosition(),   // sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/playback/PlaybackPosition.kt
      val durationMs: Long = 0L, val error: String? = null, val isLoading: Boolean = false,
      val repeatMode: Int = Player.REPEAT_MODE_OFF,
      val queue: List<Song> = emptyList(), val queueIndex: Int = 0,
      val hasPrevious: Boolean = false, val hasNext: Boolean = false,
      val isQualityUpgraded: Boolean = false,
  )
  ```
  Songs travel through the session as `MediaItem`s: `Song.toMediaItem()` /
  `MediaItem.toSong()` / `Song.toSongBundle()` / `songFromBundle()` (all in
  this file), metadata extras carry every `Song` field.
- Commands: `MediaController.playSongs(songs, startIndex)`,
  `playBoundedContext(...)`, `toggleAutoplay()`, `toggleShuffle()`,
  `upgradeQuality()`, `swapToVersion()`, `setQueueDragActive()`.

### 4.3 Who draws it

- `APP/MainActivity.kt` (~line 1128): `val controller = rememberMediaController()`,
  `val player = rememberPlayerState(controller)`.
- Play entry points in `MainActivity`: `playFrom(allSongs, allIndex, source, ...)`
  (~1579), `play` (~1646), `playRadio(song, source)` (~1682), `openTopPick`,
  `playMood`, `addToQueue` (~1842), `playNext` (~1874). They build queues with
  `SH/playback/QueueCoordinator` (`buildContextQueue`, `buildOneOffQueue`,
  `buildPartyPlaybackQueue`) and call `controller.playSongs(...)`.
- Full player: `UI/player/NowPlayingScreen.kt` -> `fun NowPlayingScreen(song,
  isPlaying, isLoading, position, durationMs, queue, queueIndex, hasPrevious,
  hasNext, repeatMode, shuffleEnabled, autoplayEnabled, likeStatus, onToggleLike,
  onPlayPause, onNext, onPrevious, onSeek, onSeekFraction, onToggleShuffle,
  onCycleRepeat, onJumpTo, onRemoveFromQueue, onMoveInQueue, onClearQueue,
  onOpenAlbum, onOpenArtist, ...)`, called once from `MainActivity` (~line 2643)
  with values from `player` and lambdas that call the controller.
  Its parts: `PlayerControls.kt`, `PlayerQueue.kt`, `PlayerLyrics.kt`,
  `LandscapePlayer.kt`, `ArtworkMeshBackdrop.kt`, `PlayerState.kt`
  (`rememberPlayerArtwork`, `rememberPlayerScrub`, `rememberPlayerVolume`).
- Mini player: `APP/ui/components/MiniPlayer.kt` -> `fun MiniPlayer(...)`,
  called from `MainActivity` (~line 4444).
- Platform hooks the player asks for: `interface PlayerHost`
  (`UI/player/PlayerHost.kt`), implemented by
  `APP/ui/player/AndroidPlayerHost.kt` and installed in `BitChordApplication`
  with `PlayerPlatform.install(AndroidPlayerHost(this))`. Covers canvas
  (`canvasFor`), music video, audio outputs, volume, cast, lyrics translation.
- Lyrics: `MainViewModel.loadLyrics()` / `lyrics` StateFlow, providers in
  `SH/data/lyrics/` (LrcLib, BetterLyrics, KuGou, Genius, ... are keyed by
  title/artist/duration and keep working; `YouTubeLyrics.kt` needs Innertube).

### 4.4 Port strategy for playback (the original App Remote plan; superseded, see section 9)

Keep `PlaybackService` + `MediaLibrarySession` + `MediaController` so
`rememberPlayerState`, `NowPlayingScreen`, `MiniPlayer`, the notification and
lockscreen keep working unchanged. Replace the ExoPlayer delegate with a new
`SpotifyRemotePlayer : SimpleBasePlayer` that:

- connects with `SpotifyAppRemote.connect(context, ConnectionParams, listener)`;
- maps `play/pause/seekTo/seekToNext/seekToPrevious/setShuffleModeEnabled/setRepeatMode`
  to `PlayerApi.resume/pause/seekTo/skipNext/skipPrevious/setShuffle/setRepeat`;
- maps "play this list from index i" to `PlayerApi.play(contextUri)` +
  `skipToIndex(contextUri, i)` when the list is an album/playlist, or
  `play(trackUri)` + `queue(trackUri)` for ad-hoc lists;
- subscribes to `PlayerApi.subscribeToPlayerState()` and turns
  `PlayerState.track` (uri, name, artist, album, duration, imageUri),
  `isPaused`, `playbackPosition`, `playbackOptions` into SimpleBasePlayer
  `State` (one `MediaItemData` built with `Song.toMediaItem()` so `toSong()`
  round-trips);
- artwork: `ImagesApi.getImage(imageUri)` or the Web API image URL.

Queue contents beyond "now playing" are not exposed by App Remote; read
`GET /v1/me/player/queue` from the Web API when the queue sheet opens.
App Remote on-demand playback needs Spotify Premium and the Spotify app
installed.

---

## 5. Screens and the data each needs

Tabs are `TAB_HOME = 0`, `TAB_EXPLORE = 1`, `TAB_RADIO = 2` (Mixes),
`TAB_LIBRARY = 3`, `TAB_SEARCH = 4` (constants at the bottom of
`MainActivity.kt`, composed in the `when` ~line 3560). Pushed pages are
`sealed interface AppRoute` in `APP/ui/navigation/AppNavigator.kt`; album /
artist / playlist pages live on `MainViewModel.detailStack` and are drawn by
`DetailScreen`.

| Screen (file -> composable) | Data it takes (ViewModel source) | Spotify source |
|---|---|---|
| Home – `UI/screens/HomeScreen.kt` -> `HomeScreen` | `state: UiState<List<HomeShelf>>` (`MainViewModel.home`, `loadHome()`, `loadMoreHome()`), `topPicks: List<TopPick>?` (`SH/data/TopPicks.kt`), `currentSong`, `isPlaying`, `listenerName`, mood shelf, recently-played shelf | `GET /me/player/recently-played`, `/me/top/tracks`, `/me/top/artists`, `/me/playlists`, `/me/albums`, `/browse/new-releases` |
| Explore – `UI/screens/ExploreScreen.kt` -> `ExploreScreen`, `MoodGenrePlaylistsScreen` | `UiState<List<MoodGenreSection>>` (`MainViewModel.explore`, `loadExplore()`), `moodGenreShelves` (`openMoodGenre()`) | `GET /browse/categories` (category playlists are restricted for new apps; fall back to `/search?type=playlist&q=<category>`) |
| Mixes – `UI/screens/MixesScreen.kt` -> `MixesScreen` | `UiState<List<KeyedMix>>` (`MainViewModel.mixes`, `loadMixes()`) | Spotify-made mixes are not readable by new apps; build from the user's own playlists / top artists, or hide the tab |
| Library – `UI/screens/LibraryScreen.kt` -> `LibraryScreen`, `LibraryGridPage`; phone parts in `APP/ui/screens/LibraryPhoneParts.kt` | `UiState<LibraryPage>` (`MainViewModel.library`, `loadLibrary()`), `playlists: List<UserPlaylist>` | `GET /me/tracks` (Liked Songs), `/me/playlists`, `/me/albums`, `/me/following?type=artist` |
| Search – `UI/screens/SearchScreen.kt` -> `SearchScreen` | `query`, `filter: SearchFilter`, `results: UiState<List<SearchResult>>?`, `suggestions`, `typeaheadResults`, `history` (`MainViewModel.onQueryChange()`, `submitSearch()`, `loadMoreSearchResults()`, `SearchHistory`) | `GET /search?type=track,album,artist,playlist` with `offset` paging; no suggestions endpoint (use local history or debounce full search) |
| Album / playlist / artist – `APP/ui/screens/DetailScreen.kt` -> `DetailScreen` | `page: DetailPage` (`MainViewModel.detailStack`, `openDetail()`, `closeDetail()`), `onToggleLibrary`, `onToggleSubscription` | `GET /albums/{id}`, `/albums/{id}/tracks`; `/playlists/{id}` + its tracks/items; `/artists/{id}`, `/artists/{id}/top-tracks`, `/artists/{id}/albums`; save: `PUT/DELETE /me/albums`, follow: `PUT/DELETE /me/following` |
| Now playing – `UI/player/NowPlayingScreen.kt` -> `NowPlayingScreen` | `PlayerState` via `rememberPlayerState(controller)`, `likeStatus` (`MainViewModel.likeStatuses`), `lyrics` | App Remote `PlayerState`; like = `PUT/DELETE /me/tracks`; queue = `GET /me/player/queue` |
| Mini player – `APP/ui/components/MiniPlayer.kt` -> `MiniPlayer` | `player.song`, `isPlaying`, `position` | same as above |
| History – `APP/ui/screens/HistoryScreen.kt` -> `HistoryScreen` (`AppRoute.History`) | `UiState<List<Song>>` (`MainViewModel.history`, `loadHistory()`) | `GET /me/player/recently-played?limit=50` |
| Spotify page – `APP/ui/screens/SpotifyLibraryScreen.kt` -> `SpotifyLibraryScreen` (`AppRoute.Spotify`) | `SpotifyLibrary.playlists()` | Becomes redundant once Library is Spotify; remove or repurpose as account page |
| Replay – `APP/ui/replay/ReplayScreen.kt` -> `ReplayScreen` (+ `replay/year/*`) | local listening stats (`APP/data/stats/ListeningStats.kt`, `ListeningRecorder.kt`) | Local stats keep working if the recorder is fed from App Remote state |
| Settings – `APP/ui/screens/SettingsSheet.kt` -> `SettingsScreen`, `SettingsChoicePage` | `APP/data/settings/AppSettings.kt` | Keep; hide audio-pipeline / source / download sections |
| Account – `APP/ui/screens/AccountAndScrobblingScreen.kt` | `MainViewModel.account`, `channels`, scrobbling | `GET /me`; drop channel switching |
| Sign in – `APP/auth/YtMusicLoginScreen.kt` (WebView Google login, `WebSessionMode`, `CapturedSession`, `AuthStore`), `APP/auth/SpotifyLoginScreen.kt` (WebView cookie login) | `MainViewModel.signedIn`, `onWebSession()` | Replace both with Spotify Auth library (`AuthorizationClient.openLoginActivity` / `AuthorizationRequest`), token kept in `APP/auth/EncryptedPrefs.kt`-style storage |
| Onboarding – `APP/ui/onboarding/OnboardingScreen.kt` | first-run flags | point sign-in at Spotify |
| Sources – `APP/ui/screens/SourcesScreen.kt` (`AppRoute.Sources`) | `SourceRegistry` | Not applicable; hide |
| Equalizer – `APP/ui/screens/EqualizerScreen.kt`, `EqualizerPresetPage` | `EqualizerProcessor` | Not applicable (audio is in the Spotify app); hide |
| Downloads – `APP/ui/components/DownloadManagerSheet.kt` -> `DownloadManagerPage` | `APP/download/Downloads.kt` | Not applicable; hide |
| Listen Together – `APP/ui/screens/ListenTogetherScreen.kt`, `ListenTogetherSheets.kt` | `APP/data/listentogether/ListenTogether.kt`, `PartySync.kt` | Out of scope; hide |
| Discord / Drive backup / Wear OS – `DiscordScreen.kt`, `DriveBackupScreen.kt`, `DriveDevicesScreen.kt`, `WearOsSettings.kt` | | Out of scope; leave or hide |
| Pickers / menus – `APP/ui/components/PlaylistPickerSheet.kt`, `SongActionsMenu.kt`, `BrowseActionsMenu.kt`, `ReorderPlaylistPage.kt`, `QueuePlaylistPicker.kt` | `MainViewModel.playlists`, `songMenu`, `addToPlaylists()`, `createPlaylist()`, `removeFromPlaylist()`, `reorderPlaylist()` | `POST /me/playlists`, `POST/DELETE/PUT /playlists/{id}/tracks` (or `/items`), `PUT /playlists/{id}` |
| Widget – `APP/widget/*` | media session | keeps working through the session |

---

## 6. Spotify API constraints to plan around

- New Web API apps (since Nov 2024) cannot use: recommendations, related
  artists, audio features/analysis, featured playlists, category playlists,
  30-second previews, and cannot read Spotify-owned algorithmic/editorial
  playlists. Development-mode apps are limited to allow-listed users, and
  Spotify has tightened development mode further since; check the current
  Web API docs before relying on any browse endpoint.
- App Remote needs the Spotify app installed and (for on-demand play) a
  Premium account. It exposes the current track, not the full queue.
- Spotify has no dislike, no "radio from track" endpoint for new apps
  (autoplay = let the Spotify app continue the context).
- Scopes likely needed: `user-read-private`, `user-read-email`,
  `user-library-read`, `user-library-modify`, `playlist-read-private`,
  `playlist-read-collaborative`, `playlist-modify-private`,
  `playlist-modify-public`, `user-read-recently-played`, `user-top-read`,
  `user-follow-read`, `user-follow-modify`, `user-read-playback-state`,
  `user-modify-playback-state`, `app-remote-control`, `streaming`.

---

## 7. Files that will need to change to swap YouTube Music for Spotify

### New files

- `SH/data/spotify/SpotifyApi.kt` – Web API client (OkHttp from `SH/data/Http.kt`, kotlinx.serialization), paging helpers.
- `SH/data/spotify/SpotifyRepository.kt` – same shape as `YtMusicRepository` (`home()`, `library()`, `searchPage()`, `browseSongs()`, `artistPage()`, `history()`, `rate()`, playlist edits ...) returning the existing models.
- `SH/data/spotify/SpotifyMappers.kt` – Web API JSON -> `Song`, `ShelfItem`, `BrowseItem`, `DetailPage`, `ArtistPage`, `UserPlaylist`, `LibraryPage`.
- `APP/auth/SpotifyAuth.kt` – Auth library login (`AuthorizationClient`), token storage and refresh.
- `APP/playback/SpotifyRemotePlayer.kt` – `SimpleBasePlayer` over App Remote (section 4.4).
- `app/libs/spotify-app-remote-release-*.aar` (the official App Remote SDK AAR, downloaded from Spotify's android-sdk GitHub releases).

### Build / config

- `app/build.gradle.kts` – (superseded in phase B: only `SPOTIFY_CLIENT_ID_PREFILL`, dev flavor) `buildConfigField`s for `SPOTIFY_CLIENT_ID` / `SPOTIFY_REDIRECT_URI` from `localProps`; `manifestPlaceholders` for `redirectSchemeName` / `redirectHostName` (Auth library requires them); `implementation("com.spotify.android:auth:<ver>")`, `implementation(files("libs/spotify-app-remote-release-*.aar"))`, `com.google.code.gson:gson` (App Remote needs it). Optionally drop InnerTubeX / NewPipe / onnxruntime later to shrink the APK.
- `app/src/main/AndroidManifest.xml` – `<queries><package android:name="com.spotify.music"/></queries>`, redirect intent filter if not merged from the Auth AAR.
- `.github/workflows/spotify-port.yml` – already writes `SPOTIFY_CLIENT_ID` / `SPOTIFY_REDIRECT_URI` to `local.properties`.

### Data layer

- `SH/data/YtMusicRepository.kt` – stop being the default; callers switch to `SpotifyRepository` (or put both behind one interface).
- `SH/data/spotify/SpotifyLibrary.kt`, `SpotifyImporter.kt` – replace the pathfinder/cookie internals with the Web API, remove YouTube matching.
- `SHC/data/model/Models.kt` – `SearchFilter` params, `UserPlaylist.browseId` (`VL` prefix), `artworkAt()` for `i.scdn.co`, `LikeStatus` (no dislike), comments that say "videoId".
- `SHC/data/model/SpotifyMatch.kt` – pending/missing prefixes no longer needed.
- `SH/data/TopPicks.kt` – built from `mixedForYou`, `watchQueue`, `recentHistory`, `artistLanding`; rebuild from `/me/top/*` or hide.
- `SH/data/SongInfoRepository.kt`, `SH/data/model/ArtistCredits.kt`, `SH/data/lyrics/YouTubeLyrics.kt` – Innertube users.

### App wiring

- `APP/ui/MainViewModel.kt` – every `load*()` / `open*()` / like / playlist function (64 repository calls), `browseTypeOf()`, `openDetail()`, `openSpotifyPage()`, `signedIn`, `account`, `onWebSession()`, `signOut()`, channel switching.
- `APP/MainActivity.kt` – tab content (~3560-3900), `playFrom` / `playRadio` / `addToQueue` / `playNext`, version-switch code (`cachedAudioVersion`, `resolveAudio`, `resolveVideo`, `trackLinks`, `versionTimeMap`), `NowPlayingScreen(...)` call (~2643), sign-in flow (`webSession`, `YtMusicLoginScreen`), `AppRoute.Spotify` page.
- `APP/BitChordApplication.kt` – `SpotifyLibrary.auth`, `Innertube.appLanguage`, InnerTubeX / source registry init.
- `APP/auth/AuthStore.kt`, `SignedIn.kt`, `WebSession.kt`, `YtMusicLoginScreen.kt`, `SpotifyLoginScreen.kt`, `AccountSessions.kt`, `AccountTransition*.kt`.
- `APP/ui/AndroidAppUiHost.kt` (`artistLanding`).
- `APP/ui/screens/SpotifyLibraryScreen.kt`, `SpotifyCanvasAuthScreen.kt`, `AccountAndScrobblingScreen.kt`, `SettingsSheet.kt` (hide YouTube / source / audio sections), `ui/onboarding/OnboardingScreen.kt`.
- `APP/ui/components/SongActionsMenu.kt`, `PlaylistPickerSheet.kt`, `BrowseActionsMenu.kt`, `SpotifyImportAlert.kt`.
- `APP/ui/navigation/AppNavigator.kt` – drop or repurpose routes (`Spotify`, `Sources`, `Equalizer`, `Downloads`, `ListenTogether`, `WearOs`).

### Playback

- `APP/playback/PlaybackService.kt` – swap the ExoPlayer delegate for `SpotifyRemotePlayer`; remove `ResolvingDataSource`, crossfade, audio processors, quality upgrade, cast; rework `MediaLibraryCallback` (custom commands, Android Auto tree) on top of `SpotifyRepository`.
- `APP/playback/PlayerConnection.kt` – `Song.toMediaItem()` (drop `bitchord://watch` URI building and `SourceRegistry`/`Downloads` lookups), `playSongs()`, `playBoundedContext()`, `upgradeQuality()`, `swapToVersion()`.
- `APP/playback/Autoplay.kt` (`radio`, `search`), `DirectSourceGate.kt`, `QualityUpgrade.kt`, `StreamChoice.kt`, `AudioCache.kt`, `CrossfadeController.kt`, `smart/TrackAnalyzer.kt`, `MusicLink.kt`, `PlayerDeepLink.kt` (open.spotify.com links instead of YouTube).
- `APP/data/innertube/PlaybackTracker.kt` – YouTube watch-time pings; remove.
- `APP/data/stats/ListeningRecorder.kt`, `ArtistFacts.kt` – `trackLinks` / `search` calls.
- `APP/download/*`, `APP/data/sources/*` – not applicable with App Remote; disconnect from the UI (leave code or delete).
- `APP/ui/player/AndroidPlayerHost.kt` – music video off, outputs/cast off, canvas via `SpotifyCanvas` if wanted.
- `APP/ui/player/LyricsShareVideo.kt` (`YtMusicRepository.search`).

### Must stay untouched (the point of the port)

`sharedUi/**` screens and player (`HomeScreen`, `ExploreScreen`, `MixesScreen`,
`LibraryScreen`, `SearchScreen`, `NowPlayingScreen` and all of `ui/player`),
`UI/theme/*`, `APP/ui/components/floatingtabbar/*`, `MiniPlayer.kt`,
`DetailScreen.kt` layout, `AppNavigator` mechanics. Change them only to hide
controls that have no Spotify equivalent (e.g. music-video toggle, dislike).

---

## 8. The seam between UI and data (in place)

- **`SH/data/catalog/MusicSource.kt`** – `interface MusicSource` (home,
  search, library, history, user playlists, album/playlist pages, artist
  page) plus `typealias SearchPage` / `SongPage` and `object MusicSources`
  (`current`, defaults to `YtMusicRepository`). `YtMusicRepository`
  implements it. `MainViewModel` reads every one of those calls through
  `musicSource` (= `MusicSources.current`); YouTube-only calls (playlist
  edits, likes, moods, mixes, account, version switching) still go to
  `YtMusicRepository` directly. A Spotify implementation is installed by
  setting `MusicSources.current`.
- **`APP/playback/PlaybackController.kt`** – `interface PlaybackController`
  (`state: StateFlow<PlayerState>`, live `isPlaying` / `durationMs` /
  `repeatMode`, `play`, `pause`, `skipToNext`, `skipToPrevious`, `seekTo`,
  `playQueue`, `moveQueueItem`, `toggleShuffle`, `setRepeatMode`).
  `MediaControllerPlayback` in `PlayerConnection.kt` implements it over the
  Media3 `MediaController` (the old `rememberPlayerState` logic moved into
  it). `MainActivity` gets it from `rememberPlaybackController(controller)`
  and reads `rememberPlayerState(playbackController)`; the now-playing
  screen, mini player and glass nav bar transport go through it. Media3-only
  commands (bounded context, radio, undo, version swap, autoplay) still use
  the `MediaController`.

## 9. Playback through librespot, inside BitChord's player (phase C)

The App Remote SDK, `SpotifyRemote` and `SpotifyPlayback` are gone, with the
Spotify Auth library and Gson. `MainActivity` drives `MediaControllerPlayback`
(the `PlaybackController` over BitChord's `PlaybackService`) for every track,
Spotify's included, so its queue, shuffle, repeat, seek, sleep timer, media
session, notification, lock screen and headset buttons are BitChord's own
again; `onUpdateNotification` no longer holds the notification back.

How a Spotify track reaches ExoPlayer:

- A Spotify `Song` becomes a `bitchord://watch?v=spotify:track:<id>` item as
  before. `LibrespotDataSource.Factory` wraps the whole data-source chain in
  `PlaybackService` and takes those URIs (`spotifyUriOf`) before the audio
  cache, `MusicOnlyPlayback` and the YouTube resolver ever see them: Spotify
  audio is never written to disk.
- `LibrespotDataSource` serves the track as a 16-bit stereo 44.1 kHz **WAV**
  (`Content-Type: audio/wav`, so the WAV extractor goes first). Opening it at
  byte `p` calls `LibrespotSession.ensureReady` (starts the engine on first
  use; reconnects a dropped session), `LibrespotPcm.begin(uri, p - 44)` and
  `NativeBridge.loadQueue([uri], positionMs)`, then waits for the engine's
  answer. The header states the length Spotify gives the track and the stream
  is exactly that long (padded with silence or cut by a few ms), so ExoPlayer
  knows the duration and seeks by reopening at a byte offset, which is a seek
  in the engine (librespot keeps the decoder when the same track is loaded
  again). Closing the source pauses the engine.
- `LibrespotPcm` is the object the Rust sink writes to (it replaces phase A's
  `LibrespotAudioOutput` AudioTrack). A bounded ring buffer (~12 s) blocks the
  sink when full, which paces the decoder to ExoPlayer's reading. Before the
  first packet after each track start or seek the sink calls
  `mark(uri, positionMs, durationMs)` (set on librespot's player thread in
  `start_playback` / `handle_command_seek`, patch in
  `vendor/librespot-playback/src/player.rs`, `PlayMark`), so the buffer keeps
  only the packets the reader asked for, lined up to the exact byte, and
  drops the tail of whatever was playing before. A song whose audio stops for
  10 s is asked for again from the same place (up to three times); a song
  that ends a little short is padded.
- Engine (`engine.rs`): **direct mode** (`set_direct`, `NativeBridge.setDirect`)
  sends every load, play, pause and seek straight to the player, never through
  Spirc, and ignores "another device is playing". The Connect device is kept
  hidden (`setConnectHidden(true)`): BitChord's player owns the queue, so a
  device other clients could start music on would decode into nothing.
  Publishing "<phone> (BitChord Spot)" as a Connect device was not cheap and
  was left out. Listening history is still reported from player events
  (`events.rs`). Trailing-silence early end and skip fades are off, and the
  crossfade is 0: the PCM is the song as decoded, with librespot's loudness
  normalisation when BitChord's Loudness row is on (section 14).
- Premium: `build_bundle` refuses a non-Premium account
  (`"premium account required"`). `LibrespotSession` then drops the playback
  sign-in (as Square does), says "Playing music needs Spotify Premium..." on
  the notice strip above the mini player (`LibrespotSession.messages`,
  collected in `MainActivity`), and throws `AccountProblem`; `recoverFrom`
  pauses on it instead of skipping through the queue. Not signed in to
  playback gives "Sign in to play first...". `unavailable` has its own
  notice; Spotify refusing audio keys (`key_refused`) is described below.
- **Key refusals** (phase R, after Square's `LibrespotPlayer.onKeyRefused`):
  some accounts are refused every audio key in players like this one
  (librespot#1649), and any account is refused for a minute after a burst of
  requests. The audio_key patch reports `key_refused` with a number: 0 keys
  are given again, 1 refused, 2 refused to the account (about 70 s of
  refusals with no key ever given). `LibrespotEngine` hands it to
  `LibrespotSession.onKeyRefused`; the pure state is `KeyRefusals` (unit
  tested). 0 clears everything. 1 says "Spotify is refusing songs right now.
  Try again in a minute." once per run of refusals. 2 says, once, that this
  account is refused in players like this one and that Soloist, Spotify's
  own player, is the way to play it. The account flag is kept across
  restarts (prefs `librespot_keys`, key `account_refused`, as Square's
  `square_keys`) so a fresh start says the right advice at once; it is
  forgotten when a key comes back, when a streamed (not downloaded) song
  starts (`LibrespotSession.onSongStreamed`), or on a playback sign-out.
  While refusals are active, a song that times out at the start (30 s) or
  comes back `unavailable` says the refusal notice, never "Couldn't reach
  Spotify", and throws `LibrespotSession.KeysRefused` (an `AccountProblem`),
  so `recoverFrom` pauses on it instead of skipping through the queue.
- **Routing to Soloist:** `LibrespotSession.accountRefused(context)`
  is true while the account is known to be refused (cheap, any thread;
  `LibrespotSession.accountRefusal` is the same as a `StateFlow`, and
  `refusingKeys` says whether a run of refusals is going on). How it meets
  Soloist (phase S) is in section 16, "Where it meets key refusals". Only a
  song streaming through the engine clears it.
- Spotify tracks get no AutoPlay batch (`youtubeSeedFor` returns null for
  `spotify:` ids) and no read-ahead (`AudioCache.prefetchQueue` skips them).
  "Start radio" plays the song on its own.

Phase D (section 14) shares this one decoder between BitChord's two
crossfade players and adds downloads.

## 10. What is switched off (in place)

- **`APP/PortFeatures.kt`** – one object of flags. On since phase D:
  `downloads`, `equalizer`, `automix`, `playbackSettings`. Off: `musicVideo`,
  `audioPipeline` (YouTube stream quality, sources, Dolby Atmos, the song
  cache, codec stats, revert/upgrade quality, copy log), `downloadSync`
  (playlist sync and liked-song downloads, which read YouTube Music),
  `musicFolderExport` (Spotify downloads stay encrypted in app storage),
  `youtubeSettings`, `listenTogether`, `localMusic`. `updates` (phase E) is
  on in release builds only and checks BitChord Spot's own releases. Each
  hides its feature at the entry point (settings row or category, menu row,
  library link, top-bar button, player surface, the search source switcher);
  the code behind stays and comes back if the flag is turned on.
- Settings categories switched off as a whole drop out through
  `SettingsCategory.available`, which `shows()` also checks, so search can't
  reach their rows either: only Local music now. Downloads (quality, Wi-Fi
  only) and Playback (output, bit-perfect USB, loudness, crossfade, Automix,
  skip silence, spatial audio, sleep-timer fade, equaliser) are back, and so
  is Stop music on close.
- Stored settings that would start background work from YouTube Music
  (playlist sync, liked-song downloads) or export to Music read as off in
  `AppSettings` whatever was saved.
- The sleep timer is BitChord's own again (it pauses BitChord's player).
- Share sends `open.spotify.com` links (`SpotifyIds.webUrl`).
- The manifest no longer declares upstream's YouTube Music / youtu.be links,
  Listen Together invites, Share-to-BitChord or "Open with" for audio files.
- Innertube and `YtMusicRepository` are **kept**: about 35 files still use
  them (playback service, view model, lyrics through `YouTubeLyrics`, Android
  Auto, stats). Removing them is a later clean-up once those callers move.
- The app installs as BitChord Spot (`com.hood.bitchordspot`, `dev` flavor);
  the Kotlin package stays `com.music.bitchord`. Credits and licences are in
  `NOTICE.md`.

## 11. Testing (in place)

- **`docs/TEST_CHECKLIST.md`** – what to try on the phone (login, token
  refresh, playing from each screen, queue, background, Spotify app killed,
  airplane mode) and what each step should do.
- Pure logic lives apart so it is unit tested in CI: `auth/SpotifyTokens.kt`
  (refresh timing, token responses), `data/spotify/SpotifyRetry.kt` (429
  `Retry-After`, one retry on 5xx, offline detection) and the mappers. Tests in
  `app/src/test/.../auth/SpotifyTokensTest.kt` and
  `app/src/test/.../data/spotify/`; the workflow runs only these, after the
  APK upload.
- Likes go to Spotify (`SpotifyMusicSource.setLiked`: `PUT/DELETE
  /me/library?uris=`, falling back to `/me/tracks?ids=`).
- The engine reconnects a dropped session the next time a track is opened
  (`LibrespotSession.ensureReady`), and a song whose audio stalls is asked
  for again from where it was (`LibrespotDataSource`).

---

## 12. The librespot core (phase A; wired in phase C)

Ported from Square's `native/` crate and its Kotlin bindings.

| Path | What it is |
|---|---|
| `native/Cargo.toml`, `native/Cargo.lock` | Crate `bitchordcore` (cdylib, `libbitchordcore.so`). librespot 0.8 with rustls (no OpenSSL to cross-compile). `native/` also holds upstream's C++ (`analyzer/`, `ffmpeg/`, `loopmix/`, ...); the Rust crate only uses `src/` and `vendor/`. |
| `native/src/lib.rs` | `JNI_OnLoad`, Android logger (tag `bitchordcore`). |
| `native/src/ffi.rs` | The JNI exports, `Java_com_music_bitchord_playback_librespot_NativeBridge_*`. Square's DJ exports were dropped with `dj.rs`. |
| `native/src/engine.rs` | Session, player, Spirc (Connect device), queue, reconnects, quality, crossfade. Events go to `NativeEvents.onEvent(type, uri, positionMs)`. |
| `native/src/sink.rs` | librespot sink that hands 16-bit PCM to the Kotlin output's `write(ByteBuffer, size, rate, channels)` (and `start()`, `stop()`, `writeVoice(...)`). |
| `native/src/remote.rs`, `events.rs` | Spotify Connect publishing (other devices see and control this phone) and listening-history events. |
| `native/src/downloads.rs` | Encrypted downloads (kept encrypted on disk, played by the engine). Driven by `APP/download/SpotifyDownloads.kt` since phase D (section 14). |
| `native/src/catalog.rs`, `pathfinder.rs` | Catalogue calls through the access point and Spotify's GraphQL gateway (rootlist, lyrics, canvas, liked songs...). Kept because removing them from `ffi.rs`/`engine.rs` is risky; BitChord Spot browses with the Web API. |
| `native/vendor/` | `librespot-core`, `-playback`, `-connect` 0.8 with Square's patches (see its README); MIT licence in `LICENSE-librespot`. |
| `APP/playback/librespot/NativeBridge.kt` | `object NativeBridge` (loads the library, every native call) and `interface NativeEvents`. |
| `APP/playback/librespot/LibrespotPcm.kt` | What the sink writes to (phase C; replaced phase A's AudioTrack output): the marked, bounded PCM buffer `LibrespotDataSource` reads. See section 9. |
| `APP/playback/librespot/LibrespotEngine.kt` | Start-up helper: `prepare(context)`, persisted Connect device id, `start(...)`, events as a `SharedFlow` (also forwarded to `LibrespotPcm`). |
| `APP/playback/librespot/LibrespotSession.kt`, `LibrespotDataSource.kt` | Engine start / Premium check / notices, and the WAV stream ExoPlayer reads. See section 9. |
| `APP/playback/librespot/KeyRefusals.kt` | The 0/1/2 key-refusal states and which notice each says (phase R). See section 9. |

Build: `cargoBuild` in `app/build.gradle.kts` runs
`cargo ndk -t arm64-v8a -P 26 -o app/build/rustJniLibs build --release` in
`native/` with NDK 27.0.12077973, before every `merge*JniLibFolders` task;
`-Pbitchord.skipRust=true` skips it. CI (`spotify-port.yml`) installs stable
Rust with the `aarch64-linux-android` target and cargo-ndk 4.1.2, caches
`~/.cargo` and `native/target`, and fails if the APK lacks
`lib/arm64-v8a/libbitchordcore.so`. R8 keep rules are in
`app/proguard-rules.pro`.

The engine is started by `LibrespotSession` with `SpotifyStreamingAuth.CLIENT_ID`
and `SpotifyStreamingAuth.accessToken()` (login5 refuses a token minted for
another Client ID; section 13). Phase C patches: `PlayMark` in
`vendor/librespot-playback/src/player.rs`, `mark(...)` in `sink.rs`, direct
mode in `engine.rs` / `ffi.rs` (`nativeSetDirect`).

---

## 13. Sign-in and the Client ID setup (phase B)

Ported from Square's `auth/` (`SpotifyOAuth`, `LoginKeepAlive`,
`EngineCredentials`, `TokenStore`, `WebApiAccount`) and its onboarding.

| Path | What it is |
|---|---|
| `APP/auth/SpotifyLoopback.kt` | PKCE pair, the authorize URL, a one-shot HTTP listener on `127.0.0.1:5588` that catches `/login?code=…&state=…`, and the token endpoint (exchange, refresh, `invalid_grant` as `TokenRejected`). The browser is opened with a plain `ACTION_VIEW`. The page it lands on links to `<applicationId>://return`. |
| `APP/auth/LoginKeepAlive.kt` | A `dataSync` foreground service held while the browser is up, so Android doesn't freeze the app and leave the browser's redirect unanswered. |
| `APP/auth/SpotifyAuth.kt` | The **Web API** session with the user's own Client ID (`clientId`, saved in plain prefs `spotify_setup`; a Client ID is public under PKCE). `connect(context, id)` saves it and runs the browser sign-in; changing it drops tokens issued for the old one. Tokens in the encrypted store `spotify_auth_secure`, refreshed with that Client ID. `signOut()` ends this and the playback sign-in; `forgetClientId()` starts the setup over. A session saved by a build from before this phase adopts that build's baked Client ID so it keeps refreshing. |
| `APP/auth/SpotifyStreamingAuth.kt` | The **playback** session as librespot's keymaster client `65b708073fc0480ea92a077233ca87bd` with librespot's scopes (`streaming`, …). Tokens in the encrypted store `spotify_stream_secure`; `accessToken()` refreshes under a lock. `signedIn` is true while there are tokens or the engine kept its own credential. |
| `APP/auth/EngineCredentials.kt` | The engine's reusable credential in `filesDir/librespot/reusable/credentials.json` (the `credentialsDir` `LibrespotEngine.start` passes). Deleted on sign-out. |
| `APP/auth/SpotifyRedirectActivity.kt` | No longer the redirect: only the target of the "Back to the app" link, it brings the app's task to the front. |
| `APP/ui/screens/SpotifyAccountScreen.kt` | The Spotify page (Settings > Account & integrations > Spotify, unchanged entry point). Signed in: name and Sign out, as before. Otherwise the guide: 1 · open the dashboard, seven numbered steps (Square's wording), the Redirect URI with Copy, the Client ID field and Connect; 2 · Sign in to play. Built from `SettingsGroup` / `SettingsRow` / `RowDivider`, the Wear OS install page's `Step`, `ActionPill` and `PrimaryButton` (shared as `SetupStep` / `SetupActionPill`), and `PillTextField`. |

First run: `MainActivity` passes `signedIn = true` to the welcome so it ends
after its first page instead of offering a YouTube sign-in, and pushes
`AppRoute.Spotify` once the welcome is done, or on any launch where no Client
ID was ever saved (once per launch). `BuildConfig.SPOTIFY_CLIENT_ID_PREFILL`
(dev flavor only, from the `SPOTIFY_CLIENT_ID` secret; empty in prod) only
prefills the Client ID field. The Spotify Auth library and App Remote left
the build in phase C.

What the user registers in their own app: Redirect URI
`http://127.0.0.1:5588/login`, API "Web API". No package name or SHA-1 is
needed (App Remote, which did need them, is gone).

---

## 14. Equaliser, crossfade, Automix and downloads (phase D)

The flags in `PortFeatures` (section 10) are flipped back; nothing was
redrawn. What makes each one work on Spotify audio:

- **Equaliser, spatial audio, skip silence, output and bit-perfect USB:**
  nothing to do. They are processors and sinks on BitChord's ExoPlayers,
  and the PCM `LibrespotDataSource` serves goes through them like any
  other track.
- **Loudness normalisation:** BitChord's own loudness stage has no figure for
  a Spotify track (`StreamResolver.loudnessDbFor` is YouTube's), so the two
  Loudness rows drive librespot's normalisation instead
  (`LibrespotSession.applyLoudness` → `NativeBridge.setNormalisation`, +5 dB
  pregain as in Square), read at every track start; "Off on the phone's
  speaker" follows `AudioOutputStatus.routeKind`.
- **Crossfade and Automix** run on `PlaybackService`'s two ExoPlayers
  (`CrossfadeController`): the incoming track is opened on the standby
  player while the outgoing one plays out, and the outgoing player may also
  be preloading the next track. There is one librespot player, so
  `LibrespotPcm` now keeps one `Read` (with its own ~12 s buffer) per open
  data source and gives the decoder to one of them at a time, the `owner`.
  A new read waits up to 6 s for the owner to be done with it: its whole song
  decoded, or its player not taking audio for 750 ms (its buffer is full).
  A read that loses the decoder plays out what it buffered; when its player
  wants more, `read` answers `NEED_ENGINE` and `LibrespotDataSource` asks
  for its place again (`start`), which waits the same way. At a plain
  crossfade the outgoing track is normally decoded to its end before the
  standby arms (fade + 4 s before the end), so the hand-over is immediate.
  `end` does not pause the engine while another read is waiting for it.
- **Automix analysis** reads the song cache (`TrackAnalyzer`), which Spotify
  audio never enters, so Spotify ids are skipped (`TrackAnalyzer.request`,
  `AudioCache.requestAnalysisHead`) and a Spotify pair gets Automix's
  no-analysis blend (the fixed-length equal-power crossfade). Feeding it
  Spotify's own analysis (`NativeBridge.tracksMixAnalysis`, as Square's
  Automix does) is a possible follow-up.
- **Downloads** (`APP/download/SpotifyDownloads.kt`): `Downloads.run` hands a
  `spotify:` track to `SpotifyDownloads.fetch`, which starts the engine
  (`LibrespotSession.ensureReady`), sets the download root
  (`filesDir/spotify-downloads`, also set before every engine start) and
  calls `NativeBridge.downloadTrack` (Square's `downloads.rs`, unchanged):
  the file exactly as Spotify's CDN serves it, still encrypted, under
  `audio/<xx>/<id>`, plus `meta/<xx>/<id>.json` with its key and metadata.
  Never decrypted to disk. One download at a time; progress comes from the
  engine's `download_progress` events; a cancel reaches the core through
  `NativeBridge.cancelDownload`; Spotify refusing keys is waited out twice
  (15 s). Download quality: Standard 160 kbps, High and Lossless 320 kbps
  (Spotify serves this app no lossless file); the quality descriptions say so.
  The record in `Downloads.saved` names the encrypted file (`file://`), so
  "is it here?", the Downloads page, collections and Remove download work
  as before; Remove also deletes the sidecar (`NativeBridge.removeDownload`).
  The cover is kept with `MediaTagger.persistArtwork` for offline display.
- **Playing a download:** `Song.toMediaItem` always gives a `spotify:` track
  the engine's `bitchord://watch?v=spotify:…` uri, downloaded or not. The
  engine's player looks the track up in the download root on every load
  (`DownloadLookup` patch) and decodes the local file through the same path
  into `LibrespotPcm`, so the equaliser and crossfade apply offline too.
  With the root set, songs heard to their end are also kept playable offline
  from librespot's audio cache (`downloads::remember_heard`).
- **Offline:** `LibrespotSession` checks the network at every track start
  (`ConnectivityManager`) and tells the engine (`setNetworkGone`,
  `setOfflineOnly`). With no network the engine starts on the downloads
  alone (`build_offline_bundle`; the playback token is not refreshed when the
  engine's kept credential exists), a dropped session is not reconnected,
  and a song that isn't downloaded fails at once with "Couldn't reach
  Spotify to play that" and the queue moves on to the next.
- **Still off:** music videos, YouTube stream quality/sources/Atmos, the song
  cache and codec stats, background download sync and liked-song downloads
  (they read YouTube Music), exporting to the Music folder, Listen Together,
  YouTube-only options, local music.

## 15. Public release (phase E)

BitChord Spot is published as an APK on this fork's GitHub Releases, never on
the Play Store. Step-by-step for the owner (release key, secrets, tagging):
`docs/RELEASING.md`.

- **README.md**: a BitChord Spot section on top (what it is, Premium only,
  the Client ID setup, a disclaimer as plain as Square's, credits to
  BitChord, Square and librespot, GPL-3.0); upstream's README follows,
  folded, unchanged. `NOTICE.md` carries the same disclaimer.
- **Version**: `bitchordSpotVersionCode` / `bitchordSpotVersionName` in the
  root `build.gradle.kts`, set on the `dev` flavor (1.0.0, code 100, above
  upstream's 43 so it installs over older Spot builds). Upstream's
  `bitchordVersion*` stay for the `prod` flavor and the watch app.
- **Release variant**: `devRelease`. The `release` build type signs with
  `keystore.properties` (written by CI from the `RELEASE_*` secrets);
  `-Pbitchord.requireReleaseSigning=true` makes a missing key fail the build
  instead of producing an unsigned APK. The build type blanks
  `SPOTIFY_CLIENT_ID_PREFILL` (a build type's field overrides a flavor's), so
  a public APK never carries a Client ID. R8 keeps the JNI surface through
  `proguard-rules.pro` (phase A).
- **`.github/workflows/spotify-release.yml`**: on a `v*` tag (and by hand),
  only for commits on `spotify-port` and only when the tag equals
  `v` + `bitchordSpotVersionName`. Builds `:app:assembleDevRelease` for
  arm64-v8a, checks the APK's package, `libbitchordcore.so`, Soloist's `libsq*.so`
  (since the merge of phase S) and signature
  (and, if the `RELEASE_CERT_SHA256` variable is set, that the certificate
  is the release one), renames it `BitChordSpot-v<version>_arm64-v8a.apk`
  plus a `.sha256`, and puts both on a **draft** release with the disclaimer
  in its notes. A manual run keeps the APK as an artifact only.
- **`spotify-port.yml`** builds `devRelease` unsigned after the unit tests
  ("Release build check", `continue-on-error`), so R8, resource shrinking
  and lint's release checks are tried on every push; the job summary shows
  its outcome.
- **Updates**: `AppUpdateChecker` reads
  `api.github.com/repos/hoodnabeill/BitChord/releases/latest` instead of
  upstream's, and the `dev` flavor's `UPDATE_APK_PREFIX` is
  `BitChordSpot-`, so it picks `BitChordSpot-…_arm64-v8a.apk` and never an
  upstream `BitChord-…` APK. `PortFeatures.updates` is `!BuildConfig.DEBUG`:
  debug builds are signed with another key and could not install a release
  over themselves. The dialog and its download/verify/install flow are
  BitChord's, unchanged.

---

## 16. Soloist, Spotify's own player (phase S)

Why: on some accounts Spotify refuses librespot every audio key
(librespot#1649), so phase C shows "Spotify refused to play this song on this
account". Square plays on the same accounts through **Spotify Soloist**,
Spotify's headless Linux arm64 player, run inside the app. Ported from Square
(GPL-3.0); user-facing notes in `docs/SOLOIST.md`.

| Path | What it is |
|---|---|
| `soloist/` | Square's runtime sources and README, unchanged: `launch/launch.c` (runs Soloist from a memfd, as the data dir cannot be executed), `pulse/pulse.c` (a libpulse that writes Soloist's PCM to a FIFO in packets), `seccomp/audit.c`, `seccomp/guard.c`. |
| `app/src/soloist/jniLibs/arm64-v8a/libsq*.so` | Square's prebuilt runtime, byte for byte: patched Debian glibc 2.41 (LGPL-2.1+), libgcc/libatomic (GPL-3.0 + GCC RLE), the launcher, libpulse, audit, guard. Packaged with an extra jniLibs srcDir, `keepDebugSymbols += "**/libsq*.so"` and `useLegacyPackaging = true`, so they are extracted to `nativeLibraryDir`, the only place an app targeting API 29+ may run code from. |
| `APP/playback/soloist/SoloistRuntime.kt` | Square's, unchanged: links under glibc's names in `filesDir/soloist/lib`, CA bundle, resolv.conf, the key file, the launch line and environment, Soloist's prefs (quality, normalisation). |
| `APP/playback/soloist/SoloistDownload.kt` | Square's, unchanged: Soloist's tar.gz from `soloist-builds.spotifycdn.com`, with progress, `If-Modified-Since` checks once a day and at every launch, a forced check when a run gives up. Never bundled. |
| `APP/playback/soloist/SoloistEngine.kt` | From Square's: the run (launch, log, restarts, stray processes, offline sign-in retries, give-up when a build expires or it keeps crashing), the WebSocket (signed in, playing, pause/resume/seek), the Connect play through the librespot session (`NativeBridge.remoteCommand`, Square's retries for a device Spotify does not know yet), setup state. `isSetUp(context)` is the switch the rest of the app reads. Square's queue edits, smart shuffle, DJ, own lists and song-placement clock are left out. |
| `APP/playback/soloist/SoloistAudio.kt` | After Square's: reads the FIFO (`H`, `A`, `P`, `R`, `F`, `L` packets), converts to 16-bit stereo 44.1 kHz, and hands it to `LibrespotPcm` instead of an AudioTrack. |
| `APP/playback/soloist/ZeroConf.kt` | Square's: announces Soloist's Connect sign-in service through `NsdManager` (Soloist's own mDNS finds no IPv4 address in the sandbox), as "*phone* (BitChord Spot)". |
| `APP/ui/screens/SoloistSetup.kt` | Soloist's three steps on the Spotify page (key, download with progress, sign-in), in the setup (as step 3) and once signed in. Built from `SettingsGroup`/`SettingsRow`/`RowDivider`, `SetupStep`, `SetupActionPill`, `PillTextField`, `PrimaryButton` and the Drive page's `DriveProgressBar`. |

**Not ported:** `ContextSort` (it names a playlist's sort for a context
Soloist plays; BitChord never sends Soloist a context, see below) and almost
all of `SoloistPlayer` (Square's player over Soloist's own queue).

### How a track plays

BitChord's queue stays the queue: Soloist is driven one track at a time from
BitChord's ExoPlayer, through the same `LibrespotDataSource` and
`LibrespotPcm` as librespot (section 9, section 14).

1. `LibrespotDataSource.start` asks `soloistDurationMs()`: a `spotify:track:`
   (not an episode), Soloist set up, online, not downloaded
   (`SpotifyDownloads.isDownloaded`), Soloist up and signed in within 12 s
   (`awaitReady`, which starts it), and the track's length known (librespot's
   metadata through the session, `NativeBridge.tracksMetadata`, the same
   length librespot's marks carry). Otherwise librespot plays as before.
2. `LibrespotPcm.begin(uri, byte, soloist = true)`: the read is marked as
   Soloist's, so librespot's sink never writes into it and Soloist's PCM
   never lands in a librespot read. librespot is paused.
3. `SoloistAudio.expect(read, uri, positionMs, durationMs)`, then
   `SoloistEngine.load`: a WebSocket `seek` (+ `play`) when Soloist already
   has that track (ExoPlayer's seeks reopen the source), else a Connect
   `play` of the track as its own context (`context://<uri>?spotify-apply-lenses=autoplay`,
   `seek_to`, shuffle/repeat off), exactly the body Square sends.
4. Soloist answers a play or a seek by flushing its stream (`F`) or opening a
   new one (`H`). The first music after that is the track at the place asked
   for: `SoloistAudio` marks it (`LibrespotPcm.markSoloist`, the same
   alignment as librespot's `mark`) and hands the PCM over
   (`offerSoloist`). A seek that brings no answer in 4 s is sent again as a
   play; a play that brings none in 20 s, or that Soloist refuses, falls back
   to librespot for that open.
5. The stream is cut at the track's stated length, as for librespot. The
   data source ends, ExoPlayer opens the next item while this one still plays
   from its buffer, and the next play is sent: **gapless**. Soloist's own
   autoplay after the track is dropped. Closing a source pauses Soloist when
   no other read wants it.
6. A flush or new stream with no command of ours behind it (Soloist's track
   ending a little early into the next, something else moving it): near the
   end the song is over (padded with silence), elsewhere the read stalls and
   the data source asks for its place again.
7. Paused in BitChord, the read's buffer fills and Soloist would block on the
   FIFO. After 20 s of that Soloist gets a real `pause`; what was on its way
   is held in `SoloistAudio` and handed over first when the player reads
   again, then Soloist is resumed.

So the queue, notification, lock screen, seek, sleep timer, equaliser,
crossfade and Automix are BitChord's, unchanged. Both crossfade players share
Soloist the way they share librespot (`LibrespotPcm` hands the decoder over).
libpulse is started with `SQUARE_XFADE_MS=0` and `SQUARE_XFADE_MAX_MS=0`: no
dissolves of its own, the PCM is the song as decoded. Soloist plays at
quality 4 (320 kbps, as librespot here), with Spotify's normalisation
following BitChord's Loudness row (read when Soloist starts).

Why not hand Soloist the queue (as Square does): BitChord's queue, shuffle,
repeat and Automix would no longer be BitChord's, and the queue would have to
be mirrored both ways. One track at a time costs a Connect play per track
(about half a second, hidden by ExoPlayer reading ahead) and keeps the rest
of the app as it was.

### Running and signing in

- `PlaybackService.onCreate` calls `SoloistEngine.startIfPossible` (key and
  binary present), so Soloist has signed in and Spotify knows its device by
  the first song (Spotify answers 404/410/502 for up to about 30 s after a
  device first signs in; the play retries meanwhile). The Spotify page starts
  it as soon as a key and the binary are there, for the pairing.
- Launch: `libsqlaunch.so soloist libsqld.so --library-path lib @BIN -n
  "<phone> (BitChord Spot)" -D data -C cache -z <MB> -i 100 -w 127.0.0.1:0 -v
  -k <key>`, environment from `SoloistRuntime.environment` plus
  `SQUARE_PCM_FIFO`. The key is never logged (lines are scrubbed).
- Sign-in is Square's: Connect pairing. Soloist serves ZeroConf; `ZeroConf`
  announces it; the user picks the device in a Spotify app on the same Wi-Fi.
  Square has no in-app sign-in for Soloist, so none was ported. (Building a
  ZeroConf `addUser` blob from librespot's stored credentials is a possible
  follow-up, untested.)
- A run that exits unasked is started again once; two quick exits in a row
  or an expired build give up (`failed`, shown on the Spotify page) and
  librespot plays until a new key, a new build or a new launch.

### targetSdk 36

Square targets 35, BitChord 36. Nothing in 36 changes what `launch.c`
relies on: since API 29 an app may not execute files from its data dir
(hence the memfd and `nativeLibraryDir`), and mapping an anonymous memfd as
code is what ART's JIT does. Android 17's refusal of an open of a memory file
by path is a platform SELinux rule, not a targetSdk one, and `launch.c`
already maps the descriptor it holds, keeping `/proc/self/fd/N` only as the
fallback where that mapping is refused.

### Where it meets key refusals (phase R, wired in the merge)

- `LibrespotDataSource.soloistDurationMs` plays a streamed song through
  Soloist whenever Soloist is set up, refused account or not. While
  `LibrespotSession.accountRefused` is true it waits up to 30 s (not 12 s)
  for Soloist to come up, since librespot would only be refused.
- Downloads, episodes, offline and a song Soloist gives up on still go to
  librespot. On a refused account that is where a refusal can still be said;
  it is also the only way the account flag clears (a song streaming through
  librespot).
- The account notice points to Soloist: "Set up Soloist, Spotify's own
  player, to play it: Settings, Account & integrations, Spotify"
  (`spotify_keys_refused_account`), or, when Soloist is already set up,
  "…Soloist couldn't take this one. Check Soloist in…"
  (`spotify_keys_refused_soloist`). `LibrespotSession.messageFor` picks one
  with `SoloistEngine.isSetUp`.
- A stall on Soloist's read never says the librespot refusal notice
  (`readPcm` checks `readOnSoloist`).

