# BitChord Spot: test checklist

What to try on a phone with the CI APK (`bitchord-spotify-devDebug` artifact
of the `Spotify port (dev debug APK)` workflow), and what each step should do.
Each item names the code path it exercises and what was fixed when it was
walked through by reading the code (there is no device or emulator on the dev
machine, so nothing here was tapped).

**Before you start**

- A Spotify **Premium** account (librespot only streams for Premium; a Free
  account gets the notice in 4.9). The Spotify app is **not** needed.
- The account is on the allow-list of the app in the Spotify developer
  dashboard (Development Mode apps only answer allow-listed users; everyone
  else gets 403 on every Web API call).
- Your own developer app at developer.spotify.com has the Redirect URI
  `http://127.0.0.1:5588/login` and "Web API" ticked (the setup page walks
  through it). Then "Sign in to play" (step 2 of the page) for playback.

Column **Phone** says whether the item can only be checked on a real phone
(everything that involves playback, the network or the OS lifecycle).
The rest is covered by the unit tests CI runs on every push.

---

## 1. Login and the Client ID setup

| # | Do this | Expect | Phone |
|---|---|---|---|
| 1.1 | Fresh install (uninstall first). Finish the welcome's name page. | The Spotify page opens by itself with the guide: "1 · Your Spotify app" (dashboard row, seven steps, Redirect URI with Copy), the Client ID field (prefilled in this dev build if the secret is set) and Connect, then "2 · Allow playback". | yes |
| 1.2 | Tap the dashboard row; tap Copy on the Redirect URI. | The browser opens developer.spotify.com/dashboard; `http://127.0.0.1:5588/login` is on the clipboard. | yes |
| 1.3 | Paste your Client ID, tap Connect. | A "Signing in to Spotify…" notification; the browser shows Spotify's consent page; accept. The browser shows "Signed in. You can go back to the app." and a "Back to the app" link that brings BitChord Spot back. The page now shows "Client ID connected" with your name; Home, Library and Search switch to your Spotify music. | yes |
| 1.4 | Tap "Sign in to play". | Browser again (librespot's consent, or straight back if already allowed); then the page shows "Signed in as" with your name and Sign out. | yes |
| 1.5 | Wrong Client ID, or one whose app lacks the Redirect URI. | Spotify's error page in the browser ("INVALID_CLIENT" / "redirect_uri: not matching configuration"); back in the app nothing changes; after two minutes "Spotify sign-in timed out. Try again." | yes |
| 1.6 | Start a sign-in and press Cancel on Spotify's page. | No error; the buttons are enabled again. | yes |
| 1.7 | Sign in, force-stop BitChord Spot, open it again. | Still signed in (both sessions come back from the encrypted stores), no setup page. | yes |
| 1.8 | Sign out (Spotify page, or Disconnect on Settings > Account & integrations). | Both sessions end, the engine credential in `files/librespot` is deleted, the catalogue goes back to YouTube Music; the Client ID is kept, so the setup shows the field prefilled with it and Connect is one tap. | yes |
| 1.9 | "Change" next to "Client ID connected". | The Web API session ends and the guide shows the field again. | yes |
| 1.10 | PKCE, authorize URL, redirect parsing. | Unit tests `SpotifyLoopbackTest`. | no |

Code: `auth/SpotifyLoopback.kt`, `auth/SpotifyAuth.kt` (`connect`, `signOut`,
`forgetClientId`), `auth/SpotifyStreamingAuth.kt`, `auth/LoginKeepAlive.kt`,
`ui/screens/SpotifyAccountScreen.kt`, `MainActivity` (first-run push),
`MainViewModel.followSpotifySession`.

Known: on a cold start the stored session is read off the main thread, so the
very first Home request can go to YouTube Music for a moment before the
Spotify session lands; its result is discarded (the load generation moves on)
and Home reloads from Spotify. If a YouTube Home ever flashes, that is why.

## 2. Token refresh

| # | Do this | Expect | Phone |
|---|---|---|---|
| 2.1 | Leave the app open (or in the background) for more than an hour, then browse. | Pages load; no sign-in prompt. The token was refreshed 5 minutes before expiry, or on the first request after the phone slept. | yes |
| 2.2 | Revoke the app at spotify.com/account/apps, then open BitChord (or wait for the next refresh). | Notice above the mini player: "Your Spotify session ended. Sign in to Spotify again." (also when the revocation is found while the app is still starting) Catalogue falls back to YouTube Music, the Spotify page offers sign-in again. | yes |
| 2.3 | Turn on airplane mode for a while past the token's expiry, then turn it off. | Pages show "No internet connection" while offline; after reconnecting the next request refreshes the token and loads. No sign-out. | yes |
| 2.4 | Refresh timing, short-lived tokens, rotated refresh tokens, `invalid_grant` vs other failures. | Unit tests `SpotifyTokensTest`. | no |

Code: `SpotifyAuth.accessToken` / `keepFresh` / `refresh`, `auth/SpotifyTokens.kt`,
`data/spotify/SpotifyHttp.kt` (401: refresh once and resend).

Fixed in this pass:
- A token living less than 10 minutes made the refresh timer fire in a tight
  loop (margin larger than the lifetime). The margin is now half the lifetime
  for short tokens; the issue time is stored with the session.
- A revoked session signed out silently; it now says so on the notice strip.
- An interrupted token wait inside the OkHttp interceptor could escape as a
  non-IO exception, which OkHttp rethrows on its worker thread (app crash).
  It is now reported as an IOException.

## 3. Rate limits and server errors (429, 5xx)

| # | Do this | Expect | Phone |
|---|---|---|---|
| 3.1 | Scroll quickly through a big Liked Songs (several thousand) and search a lot. | Pages may pause while a 429's `Retry-After` runs out (up to 30 s, 3 times), then load. A longer wait shows "Spotify is busy. Try again in a moment." | yes, hard to trigger |
| 3.2 | `Retry-After` in seconds and as an HTTP date, missing, zero, too long; 500/502/503/504 get one retry after 1 s; 4xx none. | Unit tests `SpotifyRetryTest`. | no |

Code: `SpotifyMusicSource.req`, `data/spotify/SpotifyRetry.kt`.

## 4. Playing from each screen

Every one of these goes through `MainActivity.playFrom` / `play` /
`playRadio` / `startRadio` into BitChord's own player (`PlaybackService`), as
for any other track. Spotify tracks are opened by
`librespot/LibrespotDataSource`, which starts the engine on first use
(`LibrespotSession`) and has librespot decode the track into a WAV stream.

| # | Do this | Expect | Phone |
|---|---|---|---|
| 4.1 | Home: tap a track in "Your top tracks", then a card in "Your playlists" / "Your albums" and play from the page. | Sound within a couple of seconds (the first play also starts the engine: a few seconds more); mini player shows the track at once (loading), then playing, with the right duration. | yes |
| 4.2 | Album page: tap track 5. | Track 5 plays; Next goes to track 6, Previous to 4. Seek bar drags and taps land where expected. | yes |
| 4.3 | Your own playlist: tap a track. | Same as 4.2, in playlist order. A playlist you don't own shows "Spotify only shares the songs of playlists you own or collaborate on." | yes |
| 4.4 | Liked Songs: tap a track. | Plays, then carries on through Liked Songs. | yes |
| 4.5 | Artist page: tap one of the artist's songs. | Plays, Next follows the artist's song list. | yes |
| 4.6 | Search: tap a track result, tap an album / artist / playlist result. | The track plays on its own (no AutoPlay batch: there is no Spotify station for this app); the others open their pages. | yes |
| 4.7 | History page: tap a track. | Plays from the recently played list. | yes |
| 4.8 | Page **Play** and **Shuffle** buttons; shuffle and repeat (off / all / one) in the player. | BitChord's own shuffle and repeat, as with any queue. Repeat one plays the song again from the start without a gap of more than a moment. | yes |
| 4.9 | Spotify Free account. | Notice above the mini player: "Playing music needs Spotify Premium. This Spotify account is on Spotify Free." Playback stops on that track (no skipping through the queue); the Spotify page offers "Sign in to play" again. Nothing crashes. | yes |
| 4.12 | Let a track play to its end, and the next. | No gap or click between them, and no bit of the old song at the start of the new one. | yes |
| 4.13 | A song Spotify can't play in your country (greyed out in the Spotify app). | Notice "Spotify can't play this song here."; the player skips to the next. | yes, hard to find |
| 4.10 | Like heart in the player / song menu. | Heart fills and the track shows up in Liked Songs in Spotify. Un-like removes it and drops the row from an open Liked Songs page. A 429 waits out `Retry-After` first; if Spotify still refuses, the heart goes back. | yes |
| 4.11 | Web API objects to BitChord's models (tracks, albums, playlist `item`/`track` entries, nulls, local files, episodes, search, queue). | Unit tests `SpotifyMappersTest`. | no |

Fixed in this pass:
- The Like heart called YouTube's rating API with a Spotify URI, so it always
  rolled back. It now saves to / removes from Liked Songs through the Web API
  (`PUT/DELETE /me/library?uris=`, falling back to `/me/tracks?ids=`).
  Note: liked state is seeded from the first 50 Liked Songs, so an older liked
  track can show an empty heart; tapping it just saves it again.

## 5. Queue

| # | Do this | Expect | Phone |
|---|---|---|---|
| 5.1 | While something plays, **Add to queue** / **Play next** on a song. | "Added to queue" notice; the song appears in BitChord's queue sheet in the right place and plays there. | yes |
| 5.2 | Add a whole album to the queue. | All its tracks queued in order. On a silent player, the album starts. | yes |
| 5.3 | Open the queue sheet after playing an album. | The album, with the current track marked. Tap a row: playback jumps there. | yes |
| 5.4 | Swipe to remove, drag to reorder, clear queue, Undo. | Work as in BitChord (the queue is BitChord's own now). | yes |

Code: BitChord's own queue in `PlaybackService` / `PlayerConnection`.

## 6. Background and foreground

| # | Do this | Expect | Phone |
|---|---|---|---|
| 6.1 | Play an album, press Home, wait for a few tracks. | Music carries on in order. BitChord's own notification and lock-screen controls show the track with its cover; play/pause/next/previous there work. | yes |
| 6.2 | Lock the phone for 15 minutes with music playing. | Carries on without stopping. | yes |
| 6.3 | Headset / Bluetooth buttons; unplugging headphones. | Play/pause/next work; unplugging pauses (BitChord's own behaviour). | yes |
| 6.4 | Sleep timer (timed and "after this song"). | BitChord's player pauses at the right moment. | yes |
| 6.5 | Pause for 20 minutes, then play. | Resumes where it was (the engine reconnects first if its session dropped: a few seconds' wait at most). | yes |

Code: `PlaybackService` (Media3 session and notification, no longer held
back), `librespot/LibrespotPcm` (the buffer that paces the decoder).

## 7. Engine and sign-in

| # | Do this | Expect | Phone |
|---|---|---|---|
| 7.1 | Sign out of playback (Spotify page), then tap a track. | Notice "Sign in to play first: Settings, Account & integrations, Spotify."; nothing plays, no skipping through the queue. | yes |
| 7.2 | Force-stop BitChord Spot, open it, play. | Plays without signing in again (the engine logs in with the credential it kept in `files/librespot`). | yes |
| 7.3 | Check the account's devices in another Spotify client while BitChord plays. | No "BitChord Spot" device is listed: the Connect device is kept hidden (BitChord's player, not Spotify Connect, owns the queue). | yes |
| 7.4 | Logcat tag `bitchordcore` / `LibrespotSession` on first play. | "engine started", then librespot loading the track. | yes |
| 7.5 | On an account Spotify refuses audio keys (librespot#1649; the owner's is one), play a song. | Within seconds, once: "Spotify is refusing songs right now. Try again in a minute." The song stays at the start and the player pauses on it; it does **not** skip through the queue. Logcat `LibrespotSession`: "audio keys: refused (1)". | yes |
| 7.6 | Same account: keep trying songs for over a minute (about 70 s of refusals with no key given). | Once (Soloist not set up): "Spotify refuses this account in players like this one. Set up Soloist, Spotify's own player, to play it: Settings, Account & integrations, Spotify." (With Soloist set up, songs play through it instead; see 12.15, 12.16.) Logcat "audio keys: refused (2)". Never "Couldn't reach Spotify to play that" while refusals go on, including on the next song after a 30 s start timeout. | yes |
| 7.7 | After 7.6, force-stop BitChord Spot, open it, play. | The first refusal says the account notice at once, not "try again in a minute" (`librespot_keys` prefs, `account_refused`). | yes |
| 7.8 | On a working account (or once keys come back), play a streamed song. | Plays as usual; no refusal notice. A kept account refusal is forgotten (Logcat "audio keys: given again" when it follows refusals). Signing out of playback also forgets it. | yes |

## 8. Airplane mode / offline

| # | Do this | Expect | Phone |
|---|---|---|---|
| 8.1 | Airplane mode on, open Home, Library, a playlist, search. | "No internet connection" on each page (was the raw exception text for timeouts and refused connections). Nothing crashes. | yes |
| 8.2 | Airplane mode on in the middle of a song. | The song plays on as far as it was already fetched/decoded (often to its end), then the player reports an error after about 10 s of silence and three tries; "Couldn't reach Spotify to play that..." | yes |
| 8.3 | Airplane mode on, play something new that isn't downloaded. | "Couldn't reach Spotify to play that. Check the connection and try again." at once, and the queue moves on (to the next downloaded song, if any). Nothing crashes. | yes |
| 8.4 | Airplane mode off again. | Pull to refresh / reopen a page loads it; the token is refreshed if it expired meanwhile. | yes |

Code: `SpotifyMusicSource.readable`, `SpotifyRetry.isNetworkFailure`,
`MainViewModel.friendly`.

## 9. Equaliser, crossfade, Automix (phase D)

| # | Do this | Expect | Phone |
|---|---|---|---|
| 9.1 | Settings: the Playback category is listed again; open it. | Output, Bit-perfect output, Loudness, Crossfade, Automix (and its model / performance rows), Skip silence, Sleep timer fade, Spatial audio and Equalizer rows, drawn exactly as upstream BitChord. Miscellaneous has Stop music on close again. | yes |
| 9.2 | Play a Spotify song, open Equalizer, pick a preset / drag a band. | The sound changes at once (EqualizerProcessor on the decoded PCM). | yes |
| 9.3 | Crossfade 8 s, Automix off. Play an album, seek to ~20 s before the end of a song. | About 8 s before the end the next song fades in while this one fades out; the title flips halfway. No gap, no stutter, no "Couldn't reach Spotify". Logcat `CrossfadeController`: "arm standard fade=8000ms". | yes |
| 9.4 | Same, but seek to ~10 s before the end (arms almost at once). | Still a blend, possibly a beat late; never a cut-off outgoing song or an error. | yes |
| 9.5 | Same, let three or four transitions run in a row with the screen off. | Every one blends; playback never stops. | yes |
| 9.6 | Automix on (let it fetch its models), play a playlist. | Transitions are blends (Spotify songs get Automix's no-analysis blend: no beat-matching). Nothing is fetched from YouTube for them (no `analysis head` lines for `spotify:` ids in the log). | yes |
| 9.7 | Loudness normalisation off, then on, across a loud and a quiet song. | Off: levels differ as mastered. On: levels even out from the next song (librespot's normalisation). With "Off on the phone's speaker" on, the speaker plays without it. | yes |
| 9.8 | Skip silence, Sleep timer with fade, Spatial audio. | Each works as on upstream BitChord. | yes |

## 10. Downloads (phase D)

| # | Do this | Expect | Phone |
|---|---|---|---|
| 10.1 | Settings: the Downloads category is back with Download quality and Wi-Fi only. | Quality choices read "160 kbps Ogg Vorbis..." / "320 kbps Ogg Vorbis, Spotify's best" / "No lossless from Spotify here; saved at 320 kbps". Sync downloaded playlists, Download liked songs and Export to Music are not there. | yes |
| 10.2 | A song's menu: Download. | The row (and the top-bar download button, the Library's Downloads link) are back. The download runs with its ring/notification and finishes; the song shows as downloaded. Logcat `SpotifyDownloads`: "saved spotify:track:... (OGG_VORBIS_320)". | yes |
| 10.3 | Download a whole album or playlist from its menu. | Tracks download one after another; the Downloads page shows the release with its cover. | yes |
| 10.4 | Check the files (Android Studio device explorer, or `adb shell run-as com.hood.bitchordspot ls -R files/spotify-downloads`). | `audio/<xx>/<id>` (encrypted, not playable by any other player) and `meta/<xx>/<id>.json`. Nothing in the shared Music folder. | yes |
| 10.5 | Play a downloaded song online. | Plays at once through BitChord's player (equaliser applies); logcat `bitchordcore` shows it loaded from the download, no CDN fetch. | yes |
| 10.6 | Airplane mode on, force-stop the app, open it, play from the Downloads page. | Plays (engine starts offline on the downloads); next/previous among downloads work; crossfade between two downloaded songs works. Songs that aren't downloaded are skipped with "Couldn't reach Spotify...". | yes |
| 10.7 | Airplane mode on mid-song with downloads in the queue. | The current song plays out; downloaded songs that follow play; no 15 s waits between them. | yes |
| 10.8 | Remove download (song menu or Downloads page). | The song leaves the Downloads page; its `audio` file and `meta` sidecar are both gone; playing it streams again. | yes |
| 10.9 | Cancel a running download from the download manager. | It stops within a chunk; no "Failed" row is left behind. | yes |
| 10.10 | Download while a song is playing. | Playback is never interrupted; the download may wait about 12 s after each track start (the core lets playback ask for keys first). | yes |
| 10.11 | Settings > Downloads quality Standard, download a new song. | Badge on the Downloads page reads "OGG · 160 kbps". | yes |

Code: `download/SpotifyDownloads.kt`, `Downloads.run` / `delete`,
`Song.toMediaItem`, `LibrespotSession.ensureReady`, `LibrespotPcm`.

## 11. Release build and updates (phase E)

The release APK comes from `spotify-release.yml` (see `docs/RELEASING.md`);
until a tag is pushed, the release build check at the end of
`spotify-port.yml` only proves `devRelease` builds.

| # | Do this | Expect | Phone |
|---|---|---|---|
| 11.1 | Uninstall the debug build (different key), install `BitChordSpot-v<version>_arm64-v8a.apk` from a draft or published release. | Installs as BitChord Spot; Settings > About shows the Spot version (1.0.0 for the first release). The Client ID field in the setup is empty (no prefill in a release). | yes |
| 11.2 | Walk sections 1, 4, 9 and 10 again on the release APK. | Same as on the debug build: nothing stripped by R8 (sign-in, playback, the engine's events, downloads). | yes |
| 11.3 | With 1.0.0 installed, publish a release with a higher version, open the app. | BitChord's update dialog offers it; Download fetches the `BitChordSpot-…_arm64-v8a.apk`, checks it and opens the installer; it updates in place, signed-in state kept. | yes |
| 11.4 | Debug build, any time. | Never offers an update (`PortFeatures.updates` is off in debug builds). | yes |

Code: `data/AppUpdateChecker.kt`, `PortFeatures.updates`, the `release`
build type and `dev` flavor in `app/build.gradle.kts`.

## 12. Soloist, Spotify's own player (phase S)

| # | Do this | Expect | Phone |
|---|---|---|---|
| 12.1 | Fresh install, finish the Client ID setup and "Sign in to play". On the Spotify page, under "3 · Spotify's own player": open the key page, make a Soloist key, paste it, Save key. | The field gives way to "Soloist key saved" with a masked key and Change. Rows drawn like the rest of the page. | yes |
| 12.2 | Tap Download Soloist. | Spinner and bar with "Downloading… N%", then "Soloist downloaded" with a tick and "Works for N more days". Logcat `SoloistDownload`: "Soloist downloaded (… bytes)". | yes |
| 12.3 | Sign-in row says to pick "*phone* (BitChord Spot)". Open a Spotify app on the same Wi-Fi (another phone, a computer, or this phone's Spotify app), devices button, choose it. | Within seconds the row reads "Signed in as …" with a tick. Logcat `Soloist`: "signed in"; `SoloistZeroConf`: "announced …". | yes |
| 12.4 | Force-stop, reopen. Play a song on the account librespot is refused on (the owner's). | It plays, no "Spotify refused…". Logcat `Soloist`: "play spotify:track:… at 0 ms"; `SoloistAudio`: "stream: 44100 Hz, 2 ch, float", "spotify:track:… begins at 0 ms". | yes |
| 12.5 | Seek forward and back several times, mid-song. | Each seek lands where asked within about a second; no old audio heard after the seek. `SoloistAudio`: "… begins at <ms>". | yes |
| 12.6 | Next, previous, pick a song in the queue. | Each starts within about a second and plays from its start. | yes |
| 12.7 | Crossfade 0, play an album with continuous tracks (a live or mixed album) to the end of a track. | Gapless: no silence or click between tracks; no bit of an unrelated song at a track's end. | yes |
| 12.8 | Equaliser preset, then Crossfade 8 s across two Soloist songs, then Automix on. | The equaliser changes Soloist's sound; transitions blend as with librespot (9.3–9.6). | yes |
| 12.9 | Lock the screen with a queue playing, leave 15 min. | Plays on through several tracks; lock screen and notification controls work. | yes |
| 12.10 | Pause, wait 2 minutes, play. | Resumes from the same place at once. Logcat `SoloistAudio`: "pausing Soloist" after ~20 s, "Soloist goes on" on play. | yes |
| 12.11 | Soloist build update: on the Spotify page tap "Soloist downloaded" (checks for a new build). | "Downloading…" then back to downloaded if Spotify has a newer build; otherwise it stays as it was (304). The next launch uses the new build. | yes |
| 12.12 | Fallback: Change the Soloist key and leave it empty (or a phone without Soloist set up). Play a song. | librespot plays as before (on a refused account: the refusal notice). Logcat: no `Soloist` "play" lines. | yes |
| 12.13 | Download a song, then play it with Soloist set up; play a podcast episode; airplane mode with downloads. | librespot plays all three (downloads, episodes and offline never go to Soloist). | yes |
| 12.14 | Turn Crossfade on in the Spotify app's own playback settings, play two songs here. | If the end of a song carries the start of an unrelated one, that is Spotify's crossfade: logcat `Soloist` warns "the account has Spotify's own crossfade on". Turn it off. | yes |
| 12.15 | On the account librespot is refused on, with Soloist **not** set up, play a song. | It stops on that song with "Spotify refuses this account in players like this one. Set up Soloist, Spotify's own player, to play it: Settings, Account & integrations, Spotify." Following that path reaches Soloist's steps. | yes |
| 12.16 | Same account, Soloist set up, force-stop, play a song at once. | Soloist plays it (it may take up to ~30 s on a cold start; no refusal notice). Play a podcast episode: it stops with "…Soloist couldn't take this one. Check Soloist in Settings, Account & integrations, Spotify." | yes |

Code: `playback/soloist/`, `LibrespotDataSource.startOnSoloist`,
`LibrespotPcm.markSoloist` / `offerSoloist`, `ui/screens/SoloistSetup.kt`.

---

## Unit tests

Run by CI on every push to `spotify-port` (step "Unit tests (Spotify port)"):

```
./gradlew :app:testDevDebugUnitTest \
  --tests 'com.music.bitchord.data.spotify.*' \
  --tests 'com.music.bitchord.auth.SpotifyTokensTest' \
  --tests 'com.music.bitchord.auth.SpotifyLoopbackTest' \
  --tests 'com.music.bitchord.UpdateAssetSelectionTest' \
  --tests 'com.music.bitchord.playback.librespot.*'
```

- `app/src/test/java/com/music/bitchord/auth/SpotifyTokensTest.kt`
- `app/src/test/java/com/music/bitchord/data/spotify/SpotifyRetryTest.kt`
- `app/src/test/java/com/music/bitchord/data/spotify/SpotifyMappersTest.kt`
- `app/src/test/java/com/music/bitchord/UpdateAssetSelectionTest.kt` (which
  release asset the updater takes; BitChord Spot's `BitChordSpot-` prefix)
- `app/src/test/java/com/music/bitchord/playback/librespot/KeyRefusalsTest.kt`
  (the 0/1/2 key-refusal states and which notice each says)

Upstream's own unit tests target the YouTube Music behaviour and are not run
by this workflow.
