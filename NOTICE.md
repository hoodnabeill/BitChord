# Notice: BitChord Spot (Spotify port of BitChord)

This branch (`spotify-port`) is a non-commercial fork of
[BitChord](https://github.com/kushagrasinghx/BitChord) by Kushagra Singh
and the BitChord contributors listed in [MAINTAINERS.md](MAINTAINERS.md).
BitChord's screens, navigation, theme, now-playing screen and almost all of
its code are their work.

## What this fork changes

- Installs as **BitChord Spot** (`com.hood.bitchordspot`, the `dev` flavor),
  so it sits beside the real BitChord instead of replacing or clashing with it.
  It does not offer upstream's update downloads and does not claim
  BitChord's links (YouTube Music links, Listen Together invites,
  `bitchord://`).
- Music comes from the user's own Spotify account (Premium): sign-in in the
  browser, browsing with the Spotify Web API. Playback is moving from the
  Spotify App Remote SDK (the official Spotify app plays the audio) to a
  native engine inside this app, built on librespot and ported from Square
  (see below). Until that switch lands, the App Remote path is still the one
  in use.
- BitChord features that need BitChord's own audio player or YouTube Music
  (downloads, the equaliser, Automix, music videos, stream quality and
  sources, the song cache, local files, Listen Together, YouTube-only
  options) are switched off in one place, `app/src/main/java/com/music/bitchord/PortFeatures.kt`.
  Their code is still there.

## Licences

- BitChord and this fork: **GNU General Public License v3.0**, see
  [LICENSE](LICENSE). The fork's source is published under the same licence.
- Spotify App Remote SDK (`app/libs/spotify-app-remote-release-0.8.0.aar`):
  Apache License 2.0, see `app/libs/spotify-app-remote-LICENSE` and
  `app/libs/spotify-app-remote-NOTICE`.
- **Square** by Lelonio and contributors
  ([github.com/Lelonio/Square](https://github.com/Lelonio/Square)), GNU
  General Public License v3.0: the native playback core in `native/`
  (`Cargo.toml`, `src/`, `vendor/`) and the Kotlin bindings in
  `app/src/main/java/com/music/bitchord/playback/librespot/` are ported from
  Square's `native/` crate and its `NativeBridge` / `AudioOutput`. The
  Spotify sign-in (`app/src/main/java/com/music/bitchord/auth/SpotifyLoopback.kt`,
  `LoginKeepAlive.kt`, `EngineCredentials.kt`, `SpotifyStreamingAuth.kt`) is
  ported from Square's `auth/` (`SpotifyOAuth`, `LoginKeepAlive`,
  `EngineCredentials`, `TokenStore`), and the Client ID setup's steps and
  wording follow Square's onboarding. Package names were changed
  (`dev.lelonio.square` to `com.music.bitchord`) and Square's DJ module was
  left out. Square's licence is kept in `native/LICENSE-Square`.
- **librespot** by Paul Lietar and the librespot contributors
  ([github.com/librespot-org/librespot](https://github.com/librespot-org/librespot)),
  MIT licence: the Spotify engine. `librespot-core`, `librespot-playback` and
  `librespot-connect` 0.8 are vendored in `native/vendor/` with Square's local
  patches (described in `native/vendor/README.md`); the other librespot crates
  come from crates.io. The MIT licence is kept in
  `native/vendor/LICENSE-librespot`.
- Other third-party libraries keep their own licences, as in upstream
  BitChord, and the Rust crates in `native/Cargo.lock` keep theirs.

This project is not affiliated with or endorsed by Spotify or by the
BitChord authors. Spotify is a trademark of Spotify AB.
