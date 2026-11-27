#!/usr/bin/env bash
set -euo pipefail
# Run against a disposable bridge checkout. The pinned module cache stays read-only.
test "$#" -eq 1
module=github.com/xtls/xray-core
version=$(go list -m -f '{{.Version}}' "$module")
if [[ "$version" != "v1.260327.1-0.20260728075948-5ca6f4b7d4dc" ]]; then
    echo "Revalidate the Android TUN patch against the newly pinned Xray version." >&2
    exit 1
fi
go mod download "$module"
upstream=$(go list -m -f '{{.Dir}}' "$module")
if [[ "$(git hash-object "$upstream/proxy/tun/tun_android.go")" != "f287bb1eac28f45554065f7dd39968cab4b2a9ba" ]]; then
    echo "Unexpected Xray Android TUN source; the patch was not applied." >&2
    exit 1
fi
mkdir "$1"
cp -R "$upstream/." "$1/"
chmod -R u+w "$1"
git -C "$1" apply --unidiff-zero "$PWD/mobile/androidbridge/patches/xray-android-tun-observer.patch"
# A relative replace keeps the build's source paths neutral.
go mod edit -replace="$module=$1"
