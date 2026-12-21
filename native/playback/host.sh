#!/usr/bin/env bash
set -euo pipefail
mkdir -p "$1"
g++ -std=c++17 -Wall -Wextra -Werror -fsyntax-only native/playback/pcm_format_test.cpp
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
g++ -std=c++17 -O3 -ffp-contract=off -fPIC -shared -I"$jdk/include" -I"$jdk/include/linux" \
 native/playback/beatnet/*.cpp native/playback/artwork.cpp -o "$1/libcoda-playback.so"
