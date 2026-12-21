#!/usr/bin/env bash
set -euo pipefail
cd native/playback
mkdir -p "$1" "$1/../licenses/playback"
cp licenses/* "$1/../licenses/playback/"
x86_64-w64-mingw32-g++ -std=c++17 -O3 -ffp-contract=off -static -shared -Wl,--no-insert-timestamp -s \
 -I"$2/include" -I"$2/include/win32" beatnet/*.cpp wasapi.cpp artwork.cpp -lole32 -luuid -lavrt -o "$1/coda-playback.dll"
