# Checks, packages and signing

For maintainers and contributors. To build the app for yourself, see [build from source](build.md).

`VERSION` is the application version. Keep it aligned with the first numbered
changelog entry and the README. The pinned XrayKeeper core has its own version. The signing workflow requires the SHA of a published stable core tag.

## Checks

```sh
python3 -B scripts/check_release_metadata.py
git diff --check HEAD
actionlint
```

Run the checks of the Quality and Android workflows from a clean commit with
the tools from [build from source](build.md), `actionlint` and `gitleaks`:

```sh
scripts/check_local.sh
```

The script runs the repository checks, prepares the pinned core, tests and
scans the Go bridge, runs the Maven audit, JVM tests and lint, builds the
debug APK and AAB, and verifies them. It ends with `Android checks passed`.
Set `ANDROID_SERIAL` to a disposable, rootable emulator to include the VPN
journeys and the Android-only Go bridge tests (`scripts/bridge_device_test.sh`),
which restart the engine on a real Android kernel.

The Android build includes both ABIs and checks 16 KB APK alignment. Emulator
journeys use disposable profiles. The package job verifies the APK version and scans
the APK and AAB before uploading. The emulator verifies egress against a local
fixture. Public store signing and physical-device acceptance follow the
[Android release guide](android-release.md).

Run the VPN journeys locally on a disposable, rootable emulator with the
development APK:

```sh
cd .build/core
XRAYKEEPER_E2E_ANDROID_SERIAL="${ANDROID_SERIAL:?Set ANDROID_SERIAL to the emulator serial}" \
  XRAYKEEPER_E2E_ANDROID_APK="$PWD/apps/android/app/build/outputs/apk/debug/app-debug.apk" \
  python3 -B tests/e2e/run.py android
```

## GitHub Actions

Run the local checks before pushing. Scan the staged changes with
`gitleaks git --staged --redact=100 --no-banner` before committing.
**Repository Quality** runs on ready PRs into `main`. The **Android**
workflow runs on demand: add the `ci:full` label to a ready PR, or run it
manually with `package`, `emulator` or `all`. It runs the Go bridge, Maven
dependency audit, JVM tests and lint, then makes the versioned debug APK and
unsigned AAB. The emulator runs the Android-only Go bridge tests and its VPN
journeys with that exact APK.
The package job also runs on `main` when a Go or Gradle cache key input
changes, and monthly, so PRs restore warm caches; those runs upload nothing.
Download the files from the run summary. The debug APK installs separately
and uses the build runner's debug signing identity. For upgrades that
preserve app data, use a consistent signer.

### Pull request flow

1. Open the PR as a draft. Draft PRs run no jobs.
2. Push, then run `scripts/check_local.sh --post-status` on the PR head. When
   every check passes on a clean tree, it posts a `local/android` commit status on
   that commit; a failed run posts nothing. Without the flag, it writes
   nothing to GitHub.
3. Mark the PR ready right before merge so CI runs once. Add `ci:full` when
   the change needs hosted packages or emulator journeys.

## Build inputs and privacy

| Input | Where it belongs |
| --- | --- |
| `XRAYKEEPER_ANDROID_VERSION_CODE` | GitHub Actions variable. A development build has a default. Give every published APK or bundle a higher value than the one before. |
| Signing material (Android upload keystore and passwords) | Environment Secrets for a trusted, signed release job. Import into temporary storage and clean up after signing. |
| Private endpoints, VPN keys, activation codes, and device receipts | Server-side or provisioned to the intended user at runtime. Keep them out of build inputs, app bundles, logs, and fixtures. |

Development builds require no signing or service secrets. When creating a
signed distribution job, restrict its dedicated `release` Environment to the intended release
branches or tags. It currently permits `main`. Separate it from PR code and
caches. Upload only the resulting package. The development APK uses the separate `io.github.agentram.xraykeeper.tunnel.dev`
application ID.
The production package keeps its ID and encrypted storage from one version to the next.

The APK in GitHub Releases is built from the commit of its tag and signed on the
maintainer's computer; the signing key is not on GitHub. The release has the APK,
`SHA256SUMS.txt` and the fingerprint of the certificate. Every release needs a
higher `XRAYKEEPER_ANDROID_VERSION_CODE` and the same key: Android refuses an update
signed with another one.

With `XRAYKEEPER_ANDROID_SPLIT_APKS=true` the build also makes a smaller APK for each
processor type. The version code of the release is then a multiple of 10:

| APK | Version code | For |
| --- | --- | --- |
| `app-universal-release.apk` | code | Every supported phone |
| `app-arm64-v8a-release.apk` | code + 1 | Almost all phones |
| `app-x86_64-release.apk` | code + 2 | Emulators and some Chromebooks |

Check them with `python3 scripts/check_split_apks.py <folder> <code>`. All have the same
application ID and key, so each updates the others and keeps the access. A smaller APK
installs over the universal one of the same release. Going back to the universal APK works
with the next release, because Android refuses a lower version code.

The manual **Sign Android distribution** workflow is for a key kept on GitHub. It runs on `main` in the
`release` environment. Supply the original distribution keystore via
`XRAYKEEPER_ANDROID_KEYSTORE_B64` and the store password, key alias and key password
as separate Environment Secrets. Set `XRAYKEEPER_ANDROID_SIGNER_SHA256` to the public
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
