# Releasing BitChord Spot

BitChord Spot's public APK is the `devRelease` variant: the `dev` flavor
(`com.hood.bitchordspot`, "BitChord Spot") with the `release` build type (R8,
resource shrinking, no Client ID prefill), arm64-v8a only. Nothing is built
locally: `.github/workflows/spotify-release.yml` builds and signs it on GitHub
Actions when a `v*` tag on `spotify-port` is pushed, and leaves it on a
**draft** GitHub Release. Publishing the draft is a person's decision.

Every push to `spotify-port` also builds `devRelease` unsigned at the end of
`spotify-port.yml` ("Release build check"), so an R8 or lint problem shows
up there before a tag is pushed. It is reported in the job summary and does
not fail the workflow.

## Once: the release key

The key signs every release for good: Android installs an update only over
an app signed with the same key. Keep the keystore and its password backed up
outside the repository (never commit them; `*.jks`, `*.keystore` and
`keystore.properties` are gitignored). It is not the fixed debug key in
`keys/debug.keystore`, and debug builds cannot be updated to a release in
place (uninstall the debug build first; its data goes with it).

1. Make the keystore. Use one password for the store and the key (a PKCS12
   keystore has only one).

   With a JDK's `keytool` (for instance the one inside Android Studio):

   ```bash
   keytool -genkeypair -v -storetype PKCS12 \
     -keystore ~/bitchordspot-release.p12 -alias bitchordspot \
     -keyalg RSA -keysize 4096 -validity 10000 \
     -dname "CN=BitChord Spot"
   ```

   Or with OpenSSL alone:

   ```bash
   openssl req -x509 -newkey rsa:4096 -sha256 -days 10000 -nodes \
     -subj "/CN=BitChord Spot" -keyout /tmp/bcs-key.pem -out /tmp/bcs-cert.pem
   openssl pkcs12 -export -name bitchordspot \
     -inkey /tmp/bcs-key.pem -in /tmp/bcs-cert.pem \
     -out ~/bitchordspot-release.p12
   shred -u /tmp/bcs-key.pem
   ```

2. Store it as secrets of `hoodnabeill/BitChord` (each `gh secret set`
   without `--body` asks for the value, so the password stays out of the
   shell history):

   ```bash
   base64 -w0 ~/bitchordspot-release.p12 | gh secret set RELEASE_KEYSTORE_B64 -R hoodnabeill/BitChord
   gh secret set RELEASE_KEYSTORE_PASSWORD -R hoodnabeill/BitChord
   gh secret set RELEASE_KEY_ALIAS -R hoodnabeill/BitChord --body bitchordspot
   gh secret set RELEASE_KEY_PASSWORD -R hoodnabeill/BitChord   # the same password
   ```

3. Optional but recommended: pin the certificate, so a release can never go
   out under another key. The workflow compares every APK's signer with it.

   ```bash
   openssl pkcs12 -in ~/bitchordspot-release.p12 -nokeys -clcerts \
     | openssl x509 -noout -fingerprint -sha256 \
     | sed 's/.*=//; s/://g' | tr 'A-F' 'a-f' \
     | gh variable set RELEASE_CERT_SHA256 -R hoodnabeill/BitChord
   ```

   (Add `-legacy` to the first `openssl` if it complains about the algorithm.)

## Each release

1. Bump `bitchordSpotVersionName` and `bitchordSpotVersionCode` in the root
   `build.gradle.kts` (the code only ever goes up), commit and push to
   `spotify-port`, and wait for `spotify-port.yml` to be green, release build
   check included.
2. Tag that commit with `v` + the version name and push the tag:

   ```bash
   git tag v1.0.0 && git push origin v1.0.0
   ```

   The workflow refuses a tag that does not match `bitchordSpotVersionName`
   or a commit that is not on `spotify-port`.
3. When it is green, open the draft release it made: it carries
   `BitChordSpot-v<version>_arm64-v8a.apk`, its `.sha256`, and notes with the
   disclaimer, the APK's SHA-256 and the certificate's. Edit the notes and
   publish it.

Once published, BitChord Spot's release builds offer it in the app: the
update checker (`data/AppUpdateChecker.kt`) reads
`hoodnabeill/BitChord`'s latest release, compares its tag with the running
version, and installs the `BitChordSpot-…_arm64-v8a.apk` asset after checking
its size, SHA-256 and package. Debug builds never check
(`PortFeatures.updates`). GitHub's "latest" skips drafts and pre-releases.

A manual run (Actions > "BitChord Spot release" > Run workflow, on
`spotify-port`) builds and signs the same way but only keeps the APK as a
workflow artifact. GitHub offers "Run workflow" only for workflow files that
are also on the repository's default branch.

The repository's front page shows the default branch's README: until
`spotify-port` is the default branch (or merged into it), visitors see
upstream BitChord's README rather than BitChord Spot's.
