#!/usr/bin/env bash
set -euo pipefail
# Run against a disposable bridge checkout. The pinned module cache stays read-only.
# Patches Xray's Android TUN (packet observer, endpoint release) and gVisor's
# fdbased endpoint (release the stop descriptors of each engine run).
test "$#" -eq 1
copy() {
    local module="$1" version="$2" target="$3" upstream
    if [[ "$(go list -m -f '{{.Version}}' "$module")" != "$version" ]]; then
        echo "Revalidate the Android patch for $module against the newly pinned version." >&2
        exit 1
    fi
    go mod download "$module"
    upstream=$(go list -m -f '{{.Dir}}' "$module")
    shift 3
    while (($#)); do
        if [[ "$(git hash-object "$upstream/$1")" != "$2" ]]; then
            echo "Unexpected $module source $1; the patch was not applied." >&2
            exit 1
        fi
        shift 2
    done
    mkdir "$target"
    cp -R "$upstream/." "$target/"
    chmod -R u+w "$target"
}
xray=github.com/xtls/xray-core
gvisor=gvisor.dev/gvisor
gvisor_dir="$(dirname "$1")/gvisor-android"
copy "$xray" v1.260327.1-0.20260728075948-5ca6f4b7d4dc "$1" \
    proxy/tun/tun_android.go f287bb1eac28f45554065f7dd39968cab4b2a9ba
copy "$gvisor" v0.0.0-20260122175437-89a5d21be8f0 "$gvisor_dir" \
    pkg/tcpip/link/fdbased/endpoint.go d60f22318eccbc6f258c3bae37bbc019371bb7c9 \
    pkg/tcpip/link/stopfd/stopfd.go b761aad478f9212b39ed55cfa8be15d1f5b8d1a8
patches="$PWD/mobile/androidbridge/patches"
git -C "$1" apply --unidiff-zero "$patches/xray-android-tun-observer.patch"
git -C "$gvisor_dir" apply --unidiff-zero "$patches/gvisor-android-stopfd.patch"
# A relative replace keeps the build's source paths neutral.
go mod edit -replace="$xray=$1" -replace="$gvisor=$gvisor_dir"
