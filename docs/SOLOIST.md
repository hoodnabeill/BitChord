# Soloist: Spotify's own player inside BitChord Spot

Some Spotify accounts, mostly newer ones, are refused every audio key when
they play through librespot, on every device (librespot issue #1649; there is
no fix upstream). On such an account librespot can sign in and browse but not
play a single song. For those accounts BitChord Spot can play through
**Spotify Soloist** instead, the way the open-source app Square does.

## What it is

- Soloist is Spotify's own headless player for Linux on 64-bit ARM. BitChord
  Spot runs it inside the app, on a small glibc runtime adapted to Android's
  app sandbox, and takes its audio into BitChord's own player, so the queue,
  notification, lock screen, equaliser and crossfade work as for any song.
- **Soloist is Spotify's software and is never part of BitChord Spot.** It is
  not in the APK and not in this repository. The app downloads it on the
  phone, from Spotify's own CDN
  (`https://soloist-builds.spotifycdn.com/soloist_release_arm64.tar.gz`), and
  downloads it again when Spotify publishes a new build (each build stops
  working about 90 days after its release). It is never redistributed.
- It needs **your own Soloist key**, from
  <https://developer.spotify.com/dashboard/soloist> (signed in with your
  Premium account). The key stays in the app's private storage on the phone,
  and is used under Spotify's terms for Soloist.
- 64-bit phones (arm64-v8a) only. Spotify Premium is required, as for all
  playback.
- librespot stays: it plays when Soloist is not set up, could not start or
  refuses a song, and it always plays downloads, podcasts and anything while
  offline.

## Setting it up

Settings, Account & integrations, Spotify. Under "Spotify's own player":

1. **Key.** Open the Soloist key page, log in with the Spotify account you
   listen with, make a key, copy it, paste it in the field and press Save key.
2. **Download.** Tap Download Soloist. About 13 MB from Spotify's servers,
   with progress. Once it is there the row says how many days the build has
   left; tapping it checks for a newer one (the app also checks once a day).
3. **Sign in.** Soloist starts and appears on the network as a Spotify Connect
   device named "*your phone* (BitChord Spot)". Open the Spotify app on a phone
   or computer on the **same Wi-Fi** (the Spotify app on this same phone works
   too), tap the devices button and choose that device. Soloist signs in with
   the account that app uses and keeps its own credentials from then on: this
   is needed only once. The row then says "Signed in as ...".

From then on Spotify songs play through Soloist. There is no way yet to sign
Soloist in from BitChord Spot alone: Square has none either (it signs Soloist
in the same way, by Connect pairing), so this step needs a Spotify app once.

To stop using Soloist, press Change next to the saved key and leave the field
empty: librespot plays again.

## Good to know

- If your Spotify account has **Crossfade** turned on in a Spotify app's
  playback settings, Soloist mixes the next song into the end of each one by
  itself. BitChord Spot makes its own crossfades, so turn Spotify's off.
- Soloist shows up in other Spotify apps' device lists while it runs. Playing
  something on another device takes Soloist's playback away, as with any
  Spotify device.

## The runtime and its licences

The runtime is Square's (github.com/Lelonio/Square, GPL-3.0), copied byte for
byte into `app/src/soloist/jniLibs/arm64-v8a/` with its sources and notes in
`soloist/` (see `soloist/README.md` for how it works and how it is built):

- `libsqld.so`, `libsqc.so`, `libsqm.so`, `libsqpthread.so`, `libsqdl.so`,
  `libsqrt.so`: the GNU C Library from Debian's `glibc 2.41-12+deb13u5`
  (arm64), under the **LGPL-2.1-or-later**. Its source is Debian's source
  package of that version (`apt-get source glibc=2.41-12+deb13u5`, or
  snapshot.debian.org); the only changes are the byte patches listed in
  `soloist/README.md` ("glibc patches"), applied to the built `ld.so` and
  `libc.so.6`.
- `libsqgcc.so`, `libsqatomic.so`: libgcc_s and libatomic from the same Debian
  release, under the **GPL-3.0 with the GCC Runtime Library Exception**.
- `libsqlaunch.so` (`soloist/launch/launch.c`), `libsqpulse.so`
  (`soloist/pulse/pulse.c`), `libsqaudit.so` and `libsqguard.so`
  (`soloist/seccomp/`): Square's own, GPL-3.0.
- Soloist itself: Spotify's, not included, see above.
