# Notice: BitChord Spot (personal Spotify port of BitChord)

This branch (`spotify-port`) is a personal, non-commercial fork of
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
- Music comes from the user's own Spotify account: sign-in with the Spotify
  Auth library, browsing with the Spotify Web API, playback through the
  official Spotify app with the Spotify App Remote SDK. No audio passes
  through this app.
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
- Other third-party libraries keep their own licences, as in upstream
  BitChord.

This project is not affiliated with or endorsed by Spotify or by the
BitChord authors. Spotify is a trademark of Spotify AB.
