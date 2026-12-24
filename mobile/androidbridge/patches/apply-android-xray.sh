#!/usr/bin/env bash
set -euo pipefail
# Run against a disposable bridge checkout. The pinned module cache stays read-only.
# Patches Xray's Android TUN with the packet observer of the traffic trace.
test "$#" -eq 1
xray=github.com/xtls/xray-core
version=v1.260327.1-0.20261222153708-cb0b20ee851d
source=proxy/tun/tun_android.go
if [[ "$(go list -m -f '{{.Version}}' "$xray")" != "$version" ]]; then
    echo "Revalidate the Android patch for $xray against the newly pinned version." >&2
    exit 1
fi
go mod download "$xray"
upstream=$(go list -m -f '{{.Dir}}' "$xray")
if [[ "$(git hash-object "$upstream/$source")" != 1017458f42999cfc5245a0ea38205d2ee2ca1e8a ]]; then
    echo "Unexpected $xray source $source; the patch was not applied." >&2
    exit 1
fi
mkdir "$1"
cp -R "$upstream/." "$1/"
chmod -R u+w "$1"
git -C "$1" apply --unidiff-zero "$PWD/mobile/androidbridge/patches/xray-android-tun-observer.patch"
# A relative replace keeps the build's source paths neutral.
go mod edit -replace="$xray=$1"
