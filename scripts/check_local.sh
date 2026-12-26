#!/usr/bin/env bash
# Run the checks of the Quality and Android workflows locally.
# Requires JDK 17, the Android SDK packages from docs/build.md,
# Go, Python 3.12+, actionlint and gitleaks. Set ANDROID_SERIAL to a
# disposable, rootable emulator to also run the VPN journeys.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 installation}"
core="$root/.build/core"
android="$core/apps/android"
version_code="${XRAYKEEPER_ANDROID_VERSION_CODE:-10}"
tmp="$(mktemp -d "${TMPDIR:-/tmp}/xraykeeper-android-check.XXXXXXXX")"
trap 'rm -rf -- "$tmp"' EXIT

step() { printf '\n==> %s\n' "$*"; }

post_status=0
for arg in "$@"; do
  case "$arg" in
    --post-status) post_status=1 ;;
    *) echo "Usage: $0 [--post-status]" >&2; exit 2 ;;
  esac
done

# With --post-status, a passing run posts a commit status on the tested pull
# request head. A failed run posts nothing.
require_pr_head() {
  if [[ -n "$(git status --porcelain)" ]]; then
    echo "Commit or remove local changes before posting a status." >&2
    exit 1
  fi
  head="$(git rev-parse HEAD)"
  if [[ "$(gh pr view --json state,headRefOid -q '.state + " " + .headRefOid' 2>/dev/null || true)" != "OPEN $head" ]]; then
    echo "HEAD is not the pushed head of an open pull request; no status posted." >&2
    exit 1
  fi
}
if (( post_status )); then
  require_pr_head
  tested="$head"
fi

step "Repository quality"
# Require a version increase only for commits that are not yet on main and
# not from Dependabot, as the Quality workflow does.
base="$(scripts/release_base_version.sh)"
python3 -B scripts/check_release_metadata.py ${base:+--base-version "$base"}
python3 -B scripts/test_release_base_version.py
python3 -B scripts/test_mobile_artifact.py
python3 -B scripts/test_split_apks.py
python3 -B tests/e2e/test_android.py
actionlint
git archive HEAD | tar -xf - -C "$tmp"
gitleaks dir "$tmp" --redact=100 --no-banner

step "Prepare the pinned XrayKeeper source"
python3 scripts/prepare_core.py

step "Test the Go bridge and build both ABIs"
go -C "$core" test ./mobile/androidbridge
"$android/build-core.sh"

step "Scan dependencies"
"$android/build-core.sh" --audit-only
python3 -B scripts/audit_android_dependencies.py "$android"

step "JVM tests, lint, debug APK and release bundle"
(cd "$android" && XRAYKEEPER_ANDROID_VERSION_CODE="$version_code" ./gradlew --no-daemon \
  :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:bundleRelease)
apk="$android/app/build/outputs/apk/debug/app-debug.apk"
aab="$android/app/build/outputs/bundle/release/app-release.aab"
"$android/check-alignment.sh" "$apk"

step "Verify version and privacy of the artifacts"
version="$(cat "$core/APP_VERSION")"
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
test "$("$analyzer" manifest application-id "$apk")" = io.github.agentram.xraykeeper.tunnel.dev
test "$("$analyzer" manifest version-name "$apk")" = "$version"
test "$("$analyzer" manifest version-code "$apk")" = "$version_code"
python3 scripts/check_mobile_artifact.py "$apk" "$aab"

step "Build the smaller APKs"
split_code=$(( version_code * 10 ))
(cd "$android" && XRAYKEEPER_ANDROID_VERSION_CODE="$split_code" XRAYKEEPER_ANDROID_SPLIT_APKS=true \
  ./gradlew --no-daemon :app:assembleRelease)
splits="$(python3 -B scripts/check_split_apks.py "$android/app/build/outputs/apk/release" "$split_code")"
while read -r split; do python3 scripts/check_mobile_artifact.py "$split"; done <<< "$splits"

if [[ -n "${ANDROID_SERIAL:-}" ]]; then
  step "Go bridge tests on $ANDROID_SERIAL"
  scripts/bridge_device_test.sh
  step "Emulator journeys on $ANDROID_SERIAL"
  (cd "$core" && XRAYKEEPER_E2E_ANDROID_SERIAL="$ANDROID_SERIAL" XRAYKEEPER_E2E_ANDROID_APK="$apk" \
    python3 -B tests/e2e/run.py android)
else
  step "Skipping emulator journeys: set ANDROID_SERIAL to run them"
fi

step "Android checks passed for XrayKeeper Tunnel $version"

if (( post_status )); then
  require_pr_head
  if [[ "$head" != "$tested" ]]; then
    echo "HEAD changed during the checks; no status posted." >&2
    exit 1
  fi
  repo="$(gh repo view --json nameWithOwner -q .nameWithOwner)"
  gh api "repos/$repo/statuses/$tested" -f state=success -f context=local/android \
    -f description="Android checks passed for XrayKeeper Tunnel $version${ANDROID_SERIAL:+ with emulator journeys}" >/dev/null
  echo "Posted local/android success on $tested"
fi
