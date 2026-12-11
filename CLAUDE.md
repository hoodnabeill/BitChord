# CLAUDE.md – BitChord x Spotify port

This is a fork of BitChord (Kotlin Multiplatform + Jetpack Compose, GPLv3).
All port work happens on the `spotify-port` branch. Never push to `main`,
never force-push, never create tags or releases.

## Goal

Since 2026-12-10 BitChord Spot is a **public** Android app: a Spotify Premium
client with BitChord's screens that plays the audio itself, the way the
open-source app Square does (github.com/Lelonio/Square, GPL-3.0; a read-only
clone sits next to this repo in `../Square`).

- Login: in the browser, PKCE over the loopback redirect
  `http://127.0.0.1:5588/login` (`auth/SpotifyLoopback.kt`, after Square).
  Two sign-ins: the Web API with the user's **own** Client ID, pasted in the
  guided setup on the Spotify page (`auth/SpotifyAuth.kt`,
  `ui/screens/SpotifyAccountScreen.kt`; Spotify caps each developer app at 5
  users), and playback as librespot's client (`auth/SpotifyStreamingAuth.kt`).
  No Client ID is baked into the app; a dev build may only prefill the setup.
- Browsing: Spotify Web API.
- Playback: librespot, in the Rust core under `native/` (ported from Square's
  `native/`, librespot 0.8 with Square's patches in `native/vendor/`), loaded
  as `libbitchordcore.so` through
  `app/src/main/java/com/music/bitchord/playback/librespot/`. This
  **reverses** the old "never use librespot" rule. The engine runs in direct
  mode and decodes one track at a time into BitChord's **own** ExoPlayer
  (`LibrespotDataSource` serves the PCM as a WAV stream), so BitChord's media
  session, notification, queue, seek and audio processors apply. The App
  Remote SDK and the need for the Spotify app are gone; Spotify Premium is
  required.
- BitChord's equaliser, crossfade/Automix, playback settings and downloads
  are back (phase D) through their `PortFeatures` flags, never by redesigning
  them. Both crossfade players share the one librespot decoder
  (`LibrespotPcm` hands it over between reads). Downloads are Square's:
  `download/SpotifyDownloads.kt` drives `native/src/downloads.rs`, which keeps
  Spotify's encrypted file plus a sidecar under `filesDir/spotify-downloads`
  (never decrypted to disk); the engine plays them itself, offline too, so a
  Spotify track's playback uri is always the engine's (`Song.toMediaItem`).
- **Soloist (phase S, 2026-12-11; reverses the earlier "Soloist out of
  scope" note).** Some accounts are refused every audio key by librespot
  (librespot#1649), so, as Square does, BitChord Spot can play through
  Spotify Soloist, Spotify's own headless Linux arm64 player, run inside the
  app (`playback/soloist/`, `docs/SOLOIST.md`). Soloist is **never bundled**:
  it is downloaded on the phone from Spotify's CDN and re-downloaded when
  Spotify publishes a new build; each user pastes their own Soloist key,
  kept only in app data. Its runtime (patched Debian glibc, Square's
  launcher, libpulse and seccomp helpers) ships prebuilt as
  `app/src/soloist/jniLibs/arm64-v8a/libsq*.so`, sources in `soloist/`.
  Soloist's PCM goes through `SoloistAudio` into the same `LibrespotPcm`
  reads, so BitChord's queue, notification, EQ and crossfade apply; librespot
  stays the fallback and plays downloads. `SoloistEngine.isSetUp(context)`
  says whether Soloist is the player.
- Square re-implements Spotify's protocol against Spotify's Terms of Service;
  BitChord Spot carries the same disclaimer.
- Not ported from Square: its Liquid Glass UI or any screen's look, YouTube
  Music changes, the Web Playback SDK fallback, decrypting downloads to plain
  files, Spotify's DJ, Soloist's own queue / smart shuffle / Jams.
- Credits for Square and librespot live in `NOTICE.md`; keep their licence
  files (`native/LICENSE-Square`, `native/vendor/LICENSE-librespot`).

## Rules

- **Read `docs/SPOTIFY_PORT.md` first.** It maps where the YouTube Music
  (Innertube) calls live, the models the UI consumes, the playback service, every
  screen, and the files that change.
- **BitChord's UI is off limits.** The owner loves it. Screens, components,
  navigation, theming, colours, typography, spacing, animations and the
  now-playing screen (`sharedUi/**`, `MiniPlayer`, `DetailScreen`,
  `AppNavigator`) keep their look exactly. Swap the data and playback
  underneath by mapping Spotify data into BitChord's existing models. New
  screens the plan requires (Spotify login, Client ID setup) use only BitChord's existing
  components and theme. Features with no Spotify equivalent are hidden at their
  entry point, never redesigned around, and layouts are not reflowed to fill
  the gap. If a change seems to need a visual change, stop and ask the owner.
- **Never commit the Spotify Client ID**, tokens, keystores or
  `local.properties`. CI writes `local.properties` from GitHub secrets
  (`SPOTIFY_CLIENT_ID`, only a prefill for the dev build's setup;
  `DEBUG_KEYSTORE_B64`).
- **No local builds.** There is no JDK, Gradle, Android SDK, NDK, Rust
  toolchain or adb on the dev machine; do not install them and do not run
  `./gradlew` or `cargo`. Every build runs in
  GitHub Actions (`.github/workflows/spotify-port.yml`) on pushes to
  `spotify-port`. Because nothing compiles locally, read surrounding code and
  imports carefully before each push, then check the run:
  `gh run list -R hoodnabeill/BitChord -b spotify-port -L 5`.
- The build target is `:app:assembleDevDebug` (dev flavor, applicationId
  `com.hood.bitchordspot`), arm64-v8a only. The public release is
  `devRelease`, built and signed only by `.github/workflows/spotify-release.yml`
  on a `v*` tag the owner pushes (draft release; `docs/RELEASING.md`). Never
  push tags or create releases yourself; never commit the release key. `:tv`, `:wearos`, `web/`,
  `backend/` are out of scope.
- The Rust core is built by the app's `cargoBuild` task (cargo-ndk,
  arm64-v8a, NDK 27.0.12077973) into `app/build/rustJniLibs`; CI installs the
  Rust toolchain and cargo-ndk and checks the APK carries
  `lib/arm64-v8a/libbitchordcore.so` and every `libsq*.so` of Soloist's
  runtime. Never rebuild or edit those prebuilt `libsq*.so` (Square's, byte
  for byte; see `soloist/README.md`). JNI names are
  `Java_com_music_bitchord_playback_librespot_NativeBridge_*`: renaming or
  moving `NativeBridge` means renaming them in `native/src/ffi.rs` too.
