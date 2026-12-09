# CLAUDE.md – BitChord x Spotify port

This is a personal fork of BitChord (Kotlin Multiplatform + Jetpack Compose,
GPLv3). All port work happens on the `spotify-port` branch. Never push to
`main`, never force-push.

## Goal

A personal Android app with BitChord's screens and the user's Spotify library
underneath:

- Login: Spotify Auth library.
- Browsing: Spotify Web API.
- Playback: Spotify App Remote SDK; the official Spotify app plays the audio.
- Never use librespot or anything that pulls raw audio.

## Rules

- **Read `docs/SPOTIFY_PORT.md` first.** It maps where the YouTube Music
  (Innertube) calls live, the models the UI consumes, the playback service, every
  screen, and the files that change.
- **Keep BitChord's UI.** Screens, navigation, theming and the now-playing
  screen (`sharedUi/**`, `MiniPlayer`, `DetailScreen`, `AppNavigator`) stay as
  they are. Swap the data and playback underneath; only hide controls that have
  no Spotify equivalent.
- **Never commit the Spotify Client ID**, tokens, keystores or
  `local.properties`. CI writes `local.properties` from GitHub secrets
  (`SPOTIFY_CLIENT_ID`, `SPOTIFY_REDIRECT_URI`, `DEBUG_KEYSTORE_B64`).
- **No local builds.** There is no JDK, Gradle, Android SDK or adb on the dev
  machine; do not install them and do not run `./gradlew`. Every build runs in
  GitHub Actions (`.github/workflows/spotify-port.yml`) on pushes to
  `spotify-port`. Because nothing compiles locally, read surrounding code and
  imports carefully before each push, then check the run:
  `gh run list -R hoodnabeill/BitChord -b spotify-port -L 5`.
- The build target is `:app:assembleDevDebug` (dev flavor, applicationId
  `com.hood.bitchordspot`). `:tv`, `:wearos`, `web/`, `backend/` are out of scope.
