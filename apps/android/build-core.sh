#!/usr/bin/env bash
set -euo pipefail

android_dir="$(cd -- "$(dirname -- "$0")" && pwd)"
cd "$android_dir/../.."
repo="$PWD"
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 installation}"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
if [[ ! -f "$ANDROID_NDK_HOME/source.properties" ]]; then
    echo "Install Android NDK 28.2.13676358" >&2
    exit 1
fi

# gomobile records its local module replacement in the engine's build info.
# Build tracked sources under a neutral temporary path rather than a home checkout.
work="$(mktemp -d /tmp/ovpn-android-build.XXXXXX)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/core" "$work/tools"
git -C "$repo" archive HEAD -- go.mod go.sum LICENSE internal mobile | tar -xf - -C "$work/core"
cd "$work/core"
export GOBIN="$work/tools"
export PATH="$GOBIN:$JAVA_HOME/bin:$PATH"
if [[ "${1:-}" == "--audit-only" ]]; then
    go install golang.org/x/vuln/cmd/govulncheck@v1.8.0
    # The patched Xray and gVisor copies are local replacements that the
    # vulnerability database cannot match. Check every pinned module first;
    # a module scan needs one package at the module root.
    mkdir "$work/modules"
    cp go.mod go.sum "$work/modules/"
    echo 'package modules' > "$work/modules/doc.go"
    govulncheck -C "$work/modules" -scan module
fi
bash mobile/androidbridge/patches/apply-android-xray.sh ./xray-android
if [[ "${1:-}" == "--audit-only" ]]; then
    ndk_bins=("$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
    test "${#ndk_bins[@]}" -eq 1
    GOOS=android GOARCH=arm64 CGO_ENABLED=1 \
        CC="${ndk_bins[0]}/aarch64-linux-android29-clang" \
        govulncheck ./mobile/androidbridge
    GOOS=android GOARCH=amd64 CGO_ENABLED=1 \
        CC="${ndk_bins[0]}/x86_64-linux-android29-clang" \
        govulncheck ./mobile/androidbridge
    exit
fi
go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
# Match upstream Xray Android builds for the pinned anet dependency.
gomobile bind -target=android/arm64,android/amd64 -androidapi 29 \
    -javapkg io.github.agentram.ovpn -trimpath -ldflags="-s -w -checklinkname=0" \
    -o "$work/androidbridge.aar" ./mobile/androidbridge
xray_dir="$(go list -m -f '{{.Dir}}' github.com/xtls/xray-core)"
mkdir -p "$work/assets/licenses" "$android_dir/app/libs"
cp LICENSE "$work/assets/licenses/OVPN.txt"
cp "$xray_dir/LICENSE" "$work/assets/licenses/Xray-core.txt"
go list -m -f '{{.Path}} {{.Version}}' github.com/xtls/xray-core > "$work/assets/licenses/Xray-core-version.txt"
cp "$(go list -m -f '{{.Dir}}' gvisor.dev/gvisor)/LICENSE" "$work/assets/licenses/gVisor.txt"
printf '%s, with the changes in mobile/androidbridge/patches\n' \
    "$(go list -m -f '{{.Path}} {{.Version}}' gvisor.dev/gvisor)" > "$work/assets/licenses/gVisor-version.txt"
"$JAVA_HOME/bin/jar" uf "$work/androidbridge.aar" -C "$work" assets
mv "$work/androidbridge.aar" "$android_dir/app/libs/androidbridge.aar"
