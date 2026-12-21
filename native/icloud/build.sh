#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tooling="$here/../../build/go"
cache=${CODA_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/coda-windows}
mkdir -p "$tooling" "$cache" "$1" "$1/../licenses/icloud"
archive="$cache/go1.26.12.linux-amd64.tar.gz"
expected=625e6b3f7170876645a980a9c5813c1bba8b3182ba2d06f002b8dcbb599b9f1f
if ! test -f "$archive"; then
  curl --retry 3 -fsSL "https://dl.google.com/go/${archive##*/}" -o "$archive.tmp"
  echo "$expected  $archive.tmp" | sha256sum -c -
  mv "$archive.tmp" "$archive"
fi
echo "$expected  $archive" | sha256sum -c -
if ! test -x "$tooling/go/bin/go"; then tar -xzf "$archive" -C "$tooling"; fi
cp "$tooling/go/LICENSE" "$1/../licenses/icloud/Go-LICENSE"
export GOMAXPROCS=2 GOTOOLCHAIN=local CGO_ENABLED=0
target="$(realpath "$1")"
cd "$here/src"
"$tooling/go/bin/go" test ./...
GOOS=windows GOARCH=amd64 "$tooling/go/bin/go" build -buildvcs=false -trimpath -ldflags="-s -w" -o "$target/coda-drive.exe" .
