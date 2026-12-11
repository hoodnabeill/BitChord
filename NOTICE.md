# Notice: BitChord Spot (Spotify port of BitChord)

This branch (`spotify-port`) is a non-commercial fork of
[BitChord](https://github.com/kushagrasinghx/BitChord) by Kushagra Singh
and the BitChord contributors listed in [MAINTAINERS.md](MAINTAINERS.md).
BitChord's screens, navigation, theme, now-playing screen and almost all of
its code are their work.

## What this fork changes

- Installs as **BitChord Spot** (`com.hood.bitchordspot`, the `dev` flavor),
  so it sits beside the real BitChord instead of replacing or clashing with it.
  It never offers upstream's update downloads (its release builds check this
  fork's own releases on `hoodnabeill/BitChord` instead) and does not claim
  BitChord's links (YouTube Music links, Listen Together invites,
  `bitchord://`).
- Music comes from the user's own Spotify account (Premium): sign-in in the
  browser, browsing with the Spotify Web API. Playback runs inside this app:
  a native engine built on librespot and ported from Square (see below)
  decodes Spotify tracks into BitChord's own player. The official Spotify app
  is not needed.
- BitChord's equaliser, crossfade, Automix and playback settings work on the
  decoded Spotify audio. Downloads keep a Spotify track the way Square does:
  the encrypted file Spotify's CDN serves plus a sidecar with its key, in the
  app's own storage, never decrypted to disk, played back by the same engine,
  offline too.
- BitChord features that need YouTube Music or a YouTube stream (music
  videos, stream quality and sources, the song cache, background download
  sync, exporting downloads to the Music folder, Listen Together,
  YouTube-only options) and local files are switched off in one place,
  `app/src/main/java/com/music/bitchord/PortFeatures.kt`. Their code is still
  there.

## Licences

- BitChord and this fork: **GNU General Public License v3.0**, see
  [LICENSE](LICENSE). The fork's source is published under the same licence.
- **Square** by Lelonio and contributors
  ([github.com/Lelonio/Square](https://github.com/Lelonio/Square)), GNU
  General Public License v3.0: the native playback core in `native/`
  (`Cargo.toml`, `src/`, `vendor/`) and the Kotlin bindings in
  `app/src/main/java/com/music/bitchord/playback/librespot/` are ported from
  Square's `native/` crate and its `NativeBridge` / `AudioOutput` (BitChord
  Spot hands the engine's PCM to its own ExoPlayer instead of an AudioTrack;
  the play-mark and direct-mode patches are this fork's). Spotify downloads
  (`app/src/main/java/com/music/bitchord/download/SpotifyDownloads.kt`) drive
  Square's `native/src/downloads.rs` unchanged. The
  Spotify sign-in (`app/src/main/java/com/music/bitchord/auth/SpotifyLoopback.kt`,
  `LoginKeepAlive.kt`, `EngineCredentials.kt`, `SpotifyStreamingAuth.kt`) is
  ported from Square's `auth/` (`SpotifyOAuth`, `LoginKeepAlive`,
  `EngineCredentials`, `TokenStore`), and the Client ID setup's steps and
  wording follow Square's onboarding. Package names were changed
  (`dev.lelonio.square` to `com.music.bitchord`) and Square's DJ module was
  left out. Square's licence is kept in `native/LICENSE-Square`.
- **Square's Soloist runtime and player** (phase S), GPL-3.0 like the rest of
  Square: `soloist/` (`launch/launch.c`, `pulse/pulse.c`, `seccomp/audit.c`,
  `seccomp/guard.c`, README) and the prebuilt
  `app/src/soloist/jniLibs/arm64-v8a/libsq*.so` are Square's, copied byte for
  byte; `app/src/main/java/com/music/bitchord/playback/soloist/`
  (`SoloistRuntime`, `SoloistDownload`, `ZeroConf` unchanged but for the
  package; `SoloistEngine`, `SoloistAudio` adapted to feed BitChord's player)
  and the Soloist steps of the Spotify page follow Square's code and wording.
  Inside those libraries:
  - `libsqld.so`, `libsqc.so`, `libsqm.so`, `libsqpthread.so`, `libsqdl.so`,
    `libsqrt.so` are the **GNU C Library** from Debian's
    `glibc 2.41-12+deb13u5` (arm64), under the **GNU Lesser General Public
    License 2.1 or later**. Source: Debian's source package of that version
    (`apt-get source glibc=2.41-12+deb13u5`, or snapshot.debian.org); the only
    changes are the byte patches listed in `soloist/README.md`.
  - `libsqgcc.so` and `libsqatomic.so` are libgcc_s and libatomic from the same
    Debian release, under the **GPL-3.0 with the GCC Runtime Library
    Exception**.
  - **Spotify Soloist** itself is Spotify's software and is not included or
    redistributed: the app downloads it on the user's device from Spotify's
    CDN and runs it with the user's own Soloist key, under Spotify's terms for
    Soloist. See `docs/SOLOIST.md`.
- **librespot** by Paul Lietar and the librespot contributors
  ([github.com/librespot-org/librespot](https://github.com/librespot-org/librespot)),
  MIT licence: the Spotify engine. `librespot-core`, `librespot-playback` and
  `librespot-connect` 0.8 are vendored in `native/vendor/` with Square's local
  patches (described in `native/vendor/README.md`); the other librespot crates
  come from crates.io. The MIT licence is kept in
  `native/vendor/LICENSE-librespot`.
- Other third-party libraries keep their own licences, as in upstream
  BitChord, and the Rust crates in `native/Cargo.lock` keep theirs.

## Disclaimer

BitChord Spot re-implements Spotify's protocol (through librespot), which
Spotify's Terms of Service forbid. It is not affiliated with, endorsed by or
connected to Spotify, and it is not made, endorsed or supported by the
BitChord authors or by Square's. It is not on the Play Store. Use it at your
own risk; there is no warranty of any kind (see the licence). Spotify is a
trademark of Spotify AB.
