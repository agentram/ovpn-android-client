#!/usr/bin/env bash
# Android-only Go bridge tests need Linux descriptors and the patched Android
# TUN that the app ships, so they run on an emulator.
#
#   scripts/bridge_device_test.sh build <arm64-v8a|x86_64> <output>
#   scripts/bridge_device_test.sh run <binary>    # on $ANDROID_SERIAL
#   scripts/bridge_device_test.sh                 # build for $ANDROID_SERIAL and run
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
core="$root/.build/core"
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
adb="$ANDROID_HOME/platform-tools/adb"
[[ -x "$adb" ]] || adb=adb

build() {
  local abi="$1" output="$2" arch cc work
  case "$abi" in
    arm64-v8a) arch=arm64 cc=aarch64-linux-android29-clang ;;
    x86_64) arch=amd64 cc=x86_64-linux-android29-clang ;;
    *) echo "Unsupported ABI: $abi" >&2; return 1 ;;
  esac
  local ndk_bins=("$ANDROID_HOME"/ndk/28.2.13676358/toolchains/llvm/prebuilt/*/bin)
  test "${#ndk_bins[@]}" -eq 1
  test -d "$core/mobile/androidbridge" || python3 "$root/scripts/prepare_core.py"
  work="$(mktemp -d "${TMPDIR:-/tmp}/xraykeeper-bridge-test.XXXXXX")"
  trap 'rm -rf "$work"' RETURN
  git -C "$core" archive HEAD -- go.mod go.sum internal mobile | tar -xf - -C "$work"
  # Test the bridge of this checkout, committed or not.
  rm -rf "$work/mobile/androidbridge"
  cp -R "$root/mobile/androidbridge" "$work/mobile/androidbridge"
  mkdir -p "$(dirname "$output")"
  output="$(cd "$(dirname "$output")" && pwd)/$(basename "$output")"
  (
    cd "$work"
    bash mobile/androidbridge/patches/apply-android-xray.sh ./xray-android
    GOOS=android GOARCH="$arch" CGO_ENABLED=1 CC="${ndk_bins[0]}/$cc" \
      go test -c -trimpath -ldflags=-checklinkname=0 -o "$output" ./mobile/androidbridge
  )
}

run() {
  : "${ANDROID_SERIAL:?Set ANDROID_SERIAL to a disposable emulator}"
  local remote=/data/local/tmp/xraykeeper-bridge.test status=0
  "$adb" -s "$ANDROID_SERIAL" push "$1" "$remote" >/dev/null
  "$adb" -s "$ANDROID_SERIAL" shell "chmod 755 $remote && cd /data/local/tmp && $remote -test.v -test.timeout=3m" || status=$?
  "$adb" -s "$ANDROID_SERIAL" shell rm -f "$remote" || true
  return "$status"
}

case "${1:-}" in
  build) build "$2" "$3" ;;
  run) run "$2" ;;
  "")
    : "${ANDROID_SERIAL:?Set ANDROID_SERIAL to a disposable emulator}"
    abi="$("$adb" -s "$ANDROID_SERIAL" shell getprop ro.product.cpu.abi | tr -d '\r')"
    binary="$(mktemp "${TMPDIR:-/tmp}/xraykeeper-bridge.XXXXXX")"
    trap 'rm -f "$binary"' EXIT
    build "$abi" "$binary"
    run "$binary"
    ;;
  *) sed -n 5,7p "$0" >&2; exit 2 ;;
esac
