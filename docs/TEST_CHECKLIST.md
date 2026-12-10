# BitChord Spot: test checklist

What to try on a phone with the CI APK (`bitchord-spotify-devDebug` artifact
of the `Spotify port (dev debug APK)` workflow), and what each step should do.
Each item names the code path it exercises and what was fixed when it was
walked through by reading the code (there is no device or emulator on the dev
machine, so nothing here was tapped).

**Before you start**

- Spotify app installed and signed in to the same account, **Premium** (App
  Remote's on-demand play needs it).
- The account is on the allow-list of the app in the Spotify developer
  dashboard (Development Mode apps only answer allow-listed users; everyone
  else gets 403 on every Web API call).
- Your own developer app at developer.spotify.com has the Redirect URI
  `http://127.0.0.1:5588/login` and "Web API" ticked (the setup page walks
  through it). Until playback moves onto librespot, App Remote also needs the
  Android package `com.hood.bitchordspot` with the SHA-1 of the fixed debug
  keystore registered in that app.

Column **Phone** says whether the item can only be checked on a real phone
(everything that involves the Spotify app, the network or the OS lifecycle).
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
`playRadio` / `startRadio` into `SpotifyPlayback.playList`.

| # | Do this | Expect | Phone |
|---|---|---|---|
| 4.1 | Home: tap a track in "Your top tracks", then a card in "Your playlists" / "Your albums" and play from the page. | The Spotify app starts the track within a couple of seconds; mini player shows it at once (loading), then playing. | yes |
| 4.2 | Album page: tap track 5. | Track 5 plays; Next goes to track 6 (album played as its Spotify context). | yes |
| 4.3 | Your own playlist: tap a track. | Same as 4.2, in playlist order. A playlist you don't own shows "Spotify only shares the songs of playlists you own or collaborate on." | yes |
| 4.4 | Liked Songs: tap a track. | Plays inside your Liked Songs context. | yes |
| 4.5 | Artist page: tap one of the artist's songs. | Plays, Next follows the artist's song list (handed to Spotify as a URI list). | yes |
| 4.6 | Search: tap a track result, tap an album / artist / playlist result. | Track plays on its own and Spotify continues with its autoplay; the others open their pages. | yes |
| 4.7 | History page: tap a track. | Plays from the recently played list. | yes |
| 4.8 | Page **Play** and **Shuffle** buttons. | Shuffle turns Spotify's shuffle on before the list starts; Play turns it off. | yes |
| 4.9 | Spotify Free account. | Notice: "Spotify couldn't play that. Playing on demand needs Spotify Premium." Nothing crashes. | yes |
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
| 5.1 | While something plays, **Add to queue** / **Play next** on a song. | "Added to queue" notice; the track shows up in the Spotify app's queue after the current one. | yes |
| 5.2 | Add a whole album to the queue. | Up to 100 tracks queued in order. With nothing loaded in Spotify, the album starts playing instead. | yes |
| 5.3 | Open the queue sheet after playing an album from BitChord. | The album, with the current track marked. Tap a row: playback jumps there. | yes |
| 5.4 | Start music in the Spotify app itself, then open BitChord's queue sheet. | Current track then Spotify's upcoming tracks (`GET /me/player/queue`). | yes |
| 5.5 | Swipe to remove, drag to reorder, clear queue. | Notice "Spotify doesn't let other apps change its queue..."; rows settle back. | yes |

Code: `SpotifyPlayback.enqueue` / `enqueueAll` / `jumpTo` / `publish`.

## 6. Background and foreground

| # | Do this | Expect | Phone |
|---|---|---|---|
| 6.1 | Play an album, press Home, wait for a few tracks. | Music carries on in order (it is a Spotify context, Spotify plays it). Lock screen and notification are the Spotify app's; BitChord shows no second notification. | yes |
| 6.2 | Play a search result list (ad-hoc list), background BitChord. | Carries on: the list was handed to Spotify as URIs. | yes |
| 6.3 | Come back to BitChord after skipping tracks from the lock screen. | Mini player and now-playing show the track Spotify is on, at the right position. | yes |
| 6.4 | Sleep timer (timed and "after this song"). | Spotify pauses at the right moment. | yes |

Code: `rememberSpotifyPlayback` (connects on every return to the
foreground), `SpotifyRemote`, `PlaybackService.onUpdateNotification`.

## 7. Spotify app killed

| # | Do this | Expect | Phone |
|---|---|---|---|
| 7.1 | With BitChord open and music playing, swipe the Spotify app away (or force-stop it). | Mini player keeps the last track, paused at the point it reached, also after Spotify reconnects with nothing loaded. BitChord reconnects within a few seconds (back-off 2 s, 4 s, ... up to 60 s), which starts the Spotify app again. | yes |
| 7.2 | Then tap Play. | If Spotify came back with the track loaded, it resumes. If it came back empty, BitChord plays the same track again (in its album / list) and seeks back to where it stopped. | yes |
| 7.3 | With BitChord in the background, swipe Spotify away. | Spotify stays closed. BitChord does not start it again until you open BitChord or press a control. | yes |
| 7.4 | Uninstall the Spotify app, open BitChord. | Notice: the Spotify app is missing. Reinstall it, come back to BitChord: it connects without restarting BitChord. | yes |
| 7.5 | Log out of the Spotify app. | Notice that the Spotify app is logged out when you try to play. | yes |

Fixed in this pass:
- When the link dropped, the mini player and queue went blank (the comment
  said the last track stays; the code dropped it). The last track now stays,
  stopped.
- Play after Spotify was killed only sent `resume`, which does nothing when
  Spotify restarts with no track loaded. It now replays the shown track.
- Reconnect attempts kept running with BitChord in the background, so
  BitChord restarted the Spotify app every minute after you swiped it away.
  Background reconnects are now skipped; foreground or the next command
  reconnects.

## 8. Airplane mode / offline

| # | Do this | Expect | Phone |
|---|---|---|---|
| 8.1 | Airplane mode on, open Home, Library, a playlist, search. | "No internet connection" on each page (was the raw exception text for timeouts and refused connections). Nothing crashes. | yes |
| 8.2 | Airplane mode on, play something downloaded in the Spotify app. | App Remote is local, so playback commands still work; the queue sheet and artwork fall back to what is known. | yes |
| 8.3 | Airplane mode on, play something not downloaded. | The Spotify app answers with its own offline error; BitChord shows "Spotify is offline..." or "Spotify couldn't play that." | yes |
| 8.4 | Airplane mode off again. | Pull to refresh / reopen a page loads it; the token is refreshed if it expired meanwhile. | yes |

Code: `SpotifyMusicSource.readable`, `SpotifyRetry.isNetworkFailure`,
`MainViewModel.friendly`.

---

## Unit tests

Run by CI on every push to `spotify-port` (step "Unit tests (Spotify port)"):

```
./gradlew :app:testDevDebugUnitTest \
  --tests 'com.music.bitchord.data.spotify.*' \
  --tests 'com.music.bitchord.auth.SpotifyTokensTest'
```

- `app/src/test/java/com/music/bitchord/auth/SpotifyTokensTest.kt`
- `app/src/test/java/com/music/bitchord/data/spotify/SpotifyRetryTest.kt`
- `app/src/test/java/com/music/bitchord/data/spotify/SpotifyMappersTest.kt`

Upstream's own unit tests target the YouTube Music behaviour and are not run
by this workflow.
