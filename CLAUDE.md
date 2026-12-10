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
- **BitChord's UI is off limits.** The owner loves it. Screens, components,
  navigation, theming, colours, typography, spacing, animations and the
  now-playing screen (`sharedUi/**`, `MiniPlayer`, `DetailScreen`,
  `AppNavigator`) keep their look exactly. Swap the data and playback
  underneath by mapping Spotify data into BitChord's existing models. New
  screens the plan requires (Spotify login) use only BitChord's existing
  components and theme. Features with no Spotify equivalent are hidden at their
  entry point, never redesigned around, and layouts are not reflowed to fill
  the gap. If a change seems to need a visual change, stop and ask the owner.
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
