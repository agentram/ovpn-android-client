# Release and validation

`VERSION` is the application version. Keep it aligned with the first numbered
changelog entry and the README. The pinned OVPN core has its own version. The signing workflow requires the SHA of a published stable core tag.

## Checks

```sh
python3 -B scripts/check_release_metadata.py
git diff --check HEAD
actionlint
```

After preparing the source and building the Go AAR:

```sh
go -C .build/core test ./mobile/androidbridge
(cd .build/core/apps/android && ./gradlew :app:testDebugUnitTest :app:lintDebug)
python3 -B scripts/test_mobile_artifact.py
```

The Android build includes both ABIs and checks 16 KB APK alignment. Emulator
journeys use disposable profiles. The package job verifies the APK version and scans
the APK and AAB before uploading. The emulator verifies egress against a local
fixture. Public store signing and physical-device acceptance follow the
[Android release guide](android-release.md).

Run the VPN journeys locally on a disposable, rootable emulator with the
development APK:

```sh
cd .build/core
OVPN_E2E_ANDROID_SERIAL="${ANDROID_SERIAL:?Set ANDROID_SERIAL to the emulator serial}" \
  OVPN_E2E_ANDROID_APK="$PWD/apps/android/app/build/outputs/apk/debug/app-debug.apk" \
  python3 -B tests/e2e/run.py android
```

## GitHub Actions

Run the local checks before pushing. Scan the staged changes with
`gitleaks git --staged --redact=100 --no-banner` before committing.
**Repository Quality** and **Android** run on ready PRs into `main`. Android
runs the Go bridge, Maven dependency audit, JVM tests and lint, then makes the
versioned debug APK and unsigned AAB. The emulator runs its VPN journeys with
that exact APK. Download the files from the PR run summary after the checks
pass. The debug APK installs separately and uses the build runner's debug
signing identity. For upgrades that preserve app data, use a consistent signer.

The manual workflow supports `package`, `emulator` and `all` for targeted work.
Merging the PR leaves the existing artifacts available without rerunning jobs.

## Build inputs and privacy

| Input | Where it belongs |
| --- | --- |
| `OVPN_ANDROID_VERSION_CODE` | GitHub Actions variable. Defaults to 4 for development. Advance it for each store upload. |
| Signing material (Android upload keystore and passwords) | Environment Secrets for a trusted, signed release job. Import into temporary storage and clean up after signing. |
| Private endpoints, VPN keys, activation codes, and device receipts | Server-side or provisioned to the intended user at runtime. Keep them out of build inputs, app bundles, logs, and fixtures. |

Development builds require no signing or service secrets. When creating a
signed distribution job, restrict its dedicated `release` Environment to the intended release
branches or tags. It currently permits `main`. Separate it from PR code and
caches. Upload only the resulting package. The development APK uses the separate `io.github.agentram.ovpn.tunnel.dev`
application ID.
The production package keeps its original ID and encrypted storage.

The manual **Sign Android distribution** workflow runs on `main` in the
`release` environment. Supply the original distribution keystore via
`OVPN_ANDROID_KEYSTORE_B64` and the store password, key alias and key password
as separate Environment Secrets. Set `OVPN_ANDROID_SIGNER_SHA256` to the public
certificate fingerprint as 64 hexadecimal digits. The workflow checks the
signer and uploads signed packages. It does not publish them to a store.

For sideloaded upgrades, compare the certificate of the installed APK to the
new APK and validate `adb install -r` against the previous signed version.
For Google Play, validate upgrades through the same Play track because Play
can use a different application signing key from the upload key. Check that
a saved profile remains selected and reconnects. If the original sideload
signer is unavailable, issue fresh access and test reactivation before asking
users to remove the previous app.

### First launch and upgrade

In the signed app, test activation by code, QR and HTTPS link. Test an upgrade
with the same signer and check that the profile selection survives and that
previously claimed device subscriptions still refresh.
