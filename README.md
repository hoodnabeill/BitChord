# BitChord Spot

**An unofficial Android client for Spotify Premium, with BitChord's screens.**

BitChord Spot is a fork of [BitChord](https://github.com/kushagrasinghx/BitChord)
that keeps BitChord's whole interface (home, search, library, the now-playing
screen, lyrics, the equaliser, crossfade and Automix) and puts your Spotify
account underneath it. It plays the music itself, the way the open-source app
[Square](https://github.com/Lelonio/Square) does: a native engine built on
[librespot](https://github.com/librespot-org/librespot) decodes Spotify tracks
straight into BitChord's own player. The official Spotify app is not needed.

[**Download**](#spot-download) · [**First launch**](#spot-first-launch) · [**Soloist**](#spot-soloist) · [**Disclaimer**](#spot-disclaimer) · [**Credits**](#spot-credits) · [**Building**](#spot-building)

> [!CAUTION]
> BitChord Spot re-implements Spotify's protocol, which Spotify's Terms of
> Service forbid. It is not affiliated with, endorsed by or connected to
> Spotify, and it is not made or supported by BitChord's authors. It is not on
> the Play Store and never will be. You use it at your own risk; see the
> [disclaimer](#spot-disclaimer).

## <a id="spot-download"></a>Download

- Android 8.0 or later, **64-bit phones only** (arm64-v8a).
- **Spotify Premium is required.** Free accounts cannot stream through
  librespot.
- APKs are attached to this fork's
  [GitHub Releases](https://github.com/hoodnabeill/BitChord/releases) as
  `BitChordSpot-v<version>_arm64-v8a.apk`. Once installed, the app checks
  those releases itself and offers each new version.
- It installs as **BitChord Spot** (`com.hood.bitchordspot`), next to
  BitChord if you have it, without replacing it.

## <a id="spot-first-launch"></a>First launch: your own Client ID

Spotify lets each developer app have only five users, so BitChord Spot ships
with no Client ID of its own. Everyone makes a free Spotify developer app
once, and the app walks you through it on the Spotify page that opens after
the welcome (later: Settings > Account & integrations > Spotify):

1. Open [developer.spotify.com/dashboard](https://developer.spotify.com/dashboard)
   and log in with the Spotify account you listen with.
2. Press **Create app**. Name and description: anything, for instance
   BitChord Spot. Website: leave it empty.
3. **Redirect URI**: `http://127.0.0.1:5588/login`, then press **Add** and
   check that it shows in the list under the field.
4. Under "Which API/SDKs are you planning to use?" tick **Web API**, accept
   the terms and press **Save**.
5. On the app's page press **Settings**, copy the **Client ID** under "Basic
   Information", paste it into BitChord Spot and press **Connect**. The
   browser opens to confirm.
6. **Sign in to play**: a second, one-tap sign-in lets the engine stream.

The Client secret is never needed: don't copy it or enter it anywhere. The
sign-in uses PKCE in your browser; your password never passes through the app.

What works: home, search, your library and playlists, likes, the queue,
lyrics, BitChord's equaliser, crossfade and Automix, and downloads for
offline listening (kept encrypted in the app's own storage, the way Square
keeps them). What doesn't: anything that needed YouTube Music or a YouTube
stream (music videos, Listen Together, YouTube-only options) and local files;
their entry points are hidden.

## <a id="spot-soloist"></a>If Spotify refuses your account: Soloist

Some Spotify accounts, mostly newer ones, are refused every audio key in
players like this one (librespot issue #1649, no fix upstream): they can sign
in and browse but not play a song. BitChord Spot then says "Spotify refuses
this account in players like this one" and points you to **Soloist**,
Spotify's own headless player for Linux on 64-bit ARM, which it can run inside
the app the way Square does. Soloist's audio goes into BitChord's own player,
so the queue, notification, lock screen, equaliser and crossfade work as for
any song. Soloist is optional; on an account that plays fine you can skip it.

- **Soloist is Spotify's software and is never part of BitChord Spot.** It is
  not in the APK and not in this repository, and it is never redistributed.
  The app downloads it on your phone from Spotify's own CDN
  (`soloist-builds.spotifycdn.com`), and again when Spotify publishes a new
  build (each build stops working about 90 days after its release).
- It needs **your own Soloist key**, from
  [developer.spotify.com/dashboard/soloist](https://developer.spotify.com/dashboard/soloist)
  (signed in with your Premium account). The key stays in the app's private
  storage and is used under Spotify's terms for Soloist.
- Set it up in Settings > Account & integrations > Spotify, under "Spotify's
  own player": paste the key and press **Save key**, tap **Download Soloist**
  (about 13 MB), then open a Spotify app on the **same Wi-Fi** (on this phone
  or another device), tap the devices button and pick "*your phone* (BitChord
  Spot)". That pairing is needed once; Soloist keeps its own sign-in.
- librespot stays: it plays when Soloist is not set up or can't take a song,
  and it always plays downloads, podcasts and anything offline. To stop using
  Soloist, press Change next to the saved key and leave the field empty.
- If your account has **Crossfade** on in a Spotify app's playback settings,
  turn it off: Soloist would mix songs itself, and BitChord makes its own.
- Soloist runs on a small runtime ported from Square
  (`app/src/soloist/jniLibs/arm64-v8a/libsq*.so`, sources in `soloist/`). Six
  of those libraries are the **GNU C Library** from Debian's
  `glibc 2.41-12+deb13u5` (arm64), under the **LGPL-2.1-or-later**: its
  source is Debian's source package of that version
  (`apt-get source glibc=2.41-12+deb13u5`, or snapshot.debian.org), and the
  only changes are the byte patches listed in `soloist/README.md`.
  `libsqgcc.so` and `libsqatomic.so` are Debian's libgcc_s and libatomic
  (GPL-3.0 with the GCC Runtime Library Exception). More in
  [docs/SOLOIST.md](docs/SOLOIST.md).

## <a id="spot-disclaimer"></a>Disclaimer

BitChord Spot is not affiliated with, endorsed by or connected to Spotify,
and it is not made, endorsed or supported by BitChord's authors (Kushagra
Singh and the BitChord contributors) or by Square's. Spotify is used on terms
it does not offer: BitChord Spot re-implements Spotify's protocol through
librespot, which Spotify's Terms of Service forbid, and Spotify may restrict
or close accounts that use such clients. It cannot be published on the Play
Store, and you use it at your own risk. There is no warranty of any kind; see
the [licence](LICENSE). Please report problems with this fork
[here](https://github.com/hoodnabeill/BitChord/issues), never to BitChord or
Square. Spotify is a trademark of Spotify AB.

## <a id="spot-credits"></a>Credits and licence

- **[BitChord](https://github.com/kushagrasinghx/BitChord)** by Kushagra
  Singh and the BitChord contributors ([MAINTAINERS.md](MAINTAINERS.md)),
  GPL-3.0. Its screens, navigation, theme, player and almost all of the code
  are their work; this fork only swaps what feeds them.
- **[Square](https://github.com/Lelonio/Square)** by Lelonio and
  contributors, GPL-3.0. The native playback core in `native/`, its Kotlin
  bindings, the browser sign-in, the downloads and the Client ID setup's steps
  and the Soloist runtime and player (`soloist/`, `playback/soloist/`) are
  ported from Square. Its licence is kept in `native/LICENSE-Square`.
- **[librespot](https://github.com/librespot-org/librespot)** by Paul Lietar
  and the librespot contributors, MIT. The Spotify engine, vendored with
  Square's patches in `native/vendor/` (licence in
  `native/vendor/LICENSE-librespot`).

BitChord Spot is free software under the **GNU General Public License v3.0**
([LICENSE](LICENSE)), like BitChord and Square. Its complete source is this
repository's `spotify-port` branch. [NOTICE.md](NOTICE.md) lists what was
taken from where and what this fork changed.

## <a id="spot-building"></a>Building

There is nothing to build locally: GitHub Actions builds the app.
`.github/workflows/spotify-port.yml` makes a debug APK on every push to
`spotify-port`, and `.github/workflows/spotify-release.yml` makes the signed
release APK when a `v*` tag is pushed and leaves it on a draft GitHub Release.
`docs/RELEASING.md` covers the signing key and the release steps.

---

<details>
<summary><b>BitChord's original README</b> (the app this fork is built on; its downloads, links and support are for BitChord, not for BitChord Spot)</summary>

<div align="center">

<br/>
<br/>

<img src="Logo.png" alt="BitChord app icon" width="200" />

# BitChord

### Aesthetic YouTube Music Client

<br/>

[![Latest release](https://img.shields.io/github/v/release/kushagrasinghx/BitChord?style=for-the-badge&labelColor=0d1117)](https://github.com/kushagrasinghx/BitChord/releases)
[![License](https://img.shields.io/github/license/kushagrasinghx/BitChord?style=for-the-badge&labelColor=0d1117)](https://github.com/kushagrasinghx/BitChord/blob/main/LICENSE)
[![Downloads](https://img.shields.io/github/downloads/kushagrasinghx/BitChord/total?style=for-the-badge&labelColor=0d1117)](https://github.com/kushagrasinghx/BitChord/releases)
[![Listening now](https://api.bitchord.kushagrasingh.in/api/stats/live/badge.svg)](https://api.bitchord.kushagrasingh.in/api/stats/live)

<br/>

[**Download**](#download) · [**Features**](#features) · [**Contributing**](#contributing) · [**Support**](#support) · [**Disclaimer**](#disclaimer)

<br/>

<a href="https://fmhy.net/mobile#youtube-music" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/available/fmhy/cozy.svg" alt="Featured on FMHY" height="55"/></a>
<a href="https://trendshift.io/repositories/177639?utm_source=repository-badge&amp;utm_medium=badge&amp;utm_campaign=badge-repository-177639" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/repositories/177639" alt="kushagrasinghx%2FBitChord | Trendshift" width="250" height="55"/></a>

</div>

> [!IMPORTANT]
> BitChord is not affiliated with, endorsed by, or connected to YouTube or Google in any way. Use it at your own discretion.

---

<div align="center">

<img src="Banner.png" alt="BitChord banner" width="100%" />

<h1><a id="features"></a>Features</h1>

<table>
  <tr>
    <td width="50%" valign="top">

#### Playback
- **Search, browse and play** anything available on YouTube Music.
- **Hi-Res lossless audio** — FLAC/ALAC from a configured module source, with YouTube Music as fallback.
- **Gapless playback with true crossfade**, adjustable 0–12s.
- **Automix [Beta]** — DJ-style transitions with beat-matching and tempo-stretching.
- **Offline downloads** — save tracks with embedded metadata.
- **Local music library** integration.
- **Background playback** via a proper foreground media session.
- **Apple-like lyrics animation** — credit to [binimum](https://github.com/binimum/am-lyrics).

#### Connectivity & Accounts
- **Sign in with your Google account** for personalized content.
- **Spotify integration** — connect your account to play your playlists and Liked Songs.
- **Discord Rich Presence** — in-app login, live track/artist/album and progress.
- **Scrobbling** to Last.fm and ListenBrainz.
- **Pluggable sources** — add, edit, test and health-check module sources.

    </td>
    <td width="50%" valign="top">

#### Experience
- **Animated album canvas** — motion artwork on the now-playing screen.
- **Word-synced lyrics** — word/syllable-level highlighting from multiple sources.
- **Lyrics providers** — credit to [lrc.red](https://lrc.red), [BiniLyrics](https://github.com/binimum), [BetterLyrics](https://github.com/better-lyrics/better-lyrics), [LyricsPlus](https://github.com/ibratabian17/YouLyPlus), [SimpMusic](https://github.com/maxrave-dev/SimpMusic), [Unison](https://unison.boidu.dev), [Megalobiz](https://www.megalobiz.com), [KuGou](https://www.kugou.com), [LRCLIB](https://lrclib.net) and [Genius](https://genius.com).
- **Dynamic, artwork-driven theming** — Material palette extracted from album art.
- **Frosted-glass UI** — Telegram-style translucent bars via Haze, Material 3 theming.

#### Controls & Tweaks
- **Per-network audio quality** — separate quality ceilings for Wi-Fi and mobile data.
- **Playback speed control** (0.5×–2.0×) and **skip silence**.
- **Sleep timer** — fixed presets or "stop after this track".
- **System equalizer** integration.
- **Bit-perfect USB exclusive output** — sends lossless tracks to a USB DAC unchanged, at each track's own rate and bit depth. Thanks to [Mornye](https://github.com/mornyeapp/Mornye) for the reference.
- **Stats for nerds** — codec, bit depth, sample rate, and more on the now-playing screen.

    </td>
  </tr>
</table>

</div>

---

<div align="center">

<h1><a id="download"></a>Download</h1>

<a href="https://github.com/kushagrasinghx/BitChord/releases" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/supported/android/cozy.svg" alt="Download for Android" height="55"/></a>

Grab the latest signed APK from the [Releases](https://github.com/kushagrasinghx/BitChord/releases) page. Sideloading requires enabling "Install unknown apps" for whichever app you download it with.


</div>

---

<div align="center">

<h1><a id="contributing"></a>Contributing</h1>

We welcome contributions to BitChord! Please review our [Contributing Guide](CONTRIBUTING.md) and [Code of Conduct](CODE_OF_CONDUCT.md) before submitting a Pull Request.

[**Contributing Guide**](CONTRIBUTING.md) · [**Code of Conduct**](CODE_OF_CONDUCT.md) · [**Maintainers**](MAINTAINERS.md) · [**Additional Docs**](ADDITIONAL.md)

### Thanks to all contributors ❤

<a href="https://github.com/kushagrasinghx/BitChord/graphs/contributors">
  <img src="https://raw.githubusercontent.com/kushagrasinghx/BitChord/contributors/contributors.svg" />
</a>

</div>

---

<div align="center">

<h1><a id="support"></a>Support</h1>

BitChord is free and always will be — if it's earned a spot in your rotation, you can chip in here:

<a href="https://ko-fi.com/kushagrasinghx" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/donate/kofi-singular-alt/cozy.svg" alt="Support me on Ko-fi" height="55"/></a>
<a href="https://paypal.me/kuxhagrasingh" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/donate/paypal-plural/cozy.svg" alt="Support us on PayPal" height="55"/></a>

<br/>
<img src="upi_support.jpg" alt="UPI Support" width="250" />

</div>

---

<div align="center">

<h1><a id="disclaimer"></a>Disclaimer & Legal Notice</h1>

BitChord is an independent, community-driven third-party audio player and client. It is **not** associated with Google LLC, YouTube Music, Deezer, Telegram, or any of their parent companies.

* **No Media Hosting:** BitChord does not host, upload, or store copyrighted music files. It operates strictly as an interface to scan local device storage or stream media directly from public, public-facing, or user-authenticated APIs.
* **Fair Use & API Usage:** This software is created solely for personal research, educational, and fair-use purposes. The user is entirely responsible for ensuring their usage aligns with their local copyright laws and YouTube Terms of Service.
* **No Ad-Blocking Guarantee:** While BitChord focuses on providing a clean listening environment, it does not guarantee permanent bypasses or modifications to commercial third-party platform conditions.
* **Copyleft:** BitChord is free software under the GPLv3. The license does not let anyone forbid others from selling or redistributing copies, but any distribution must come with the Corresponding Source under the same license.

</div>

---

<div align="center">

<h1><a id="license"></a>License</h1>

This project is licensed under the **GNU General Public License v3.0 (GPLv3)**. See the [LICENSE](LICENSE) file for details.

</div>

</details>
