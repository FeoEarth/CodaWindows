#!/usr/bin/env bash
set -euo pipefail
installer=$(realpath "$1")
stage=$(realpath "$2")
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
"$(command -v 7z)" x -tNsis -y -bd "-o$temp" "$installer" >/dev/null
diff -qr "$stage" "$temp/\$INSTDIR.next"
echo 'Verified embedded NSIS files against the stage'
