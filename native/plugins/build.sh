#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out=$1
jdk=$2
mkdir -p "$out"
prefix=x86_64-w64-mingw32-
target=win32
library=quickjs-java-wrapper.dll
flags=(-static -s -Wl,--no-insert-timestamp)
if [[ ${3-} = linux ]]; then
  prefix=
  target=linux
  library=libquickjs-java-wrapper.so
  flags=(-fPIC)
fi
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
common=(-O2 -fno-strict-aliasing -Inative/quickjs -I"$jdk/include" -I"$jdk/include/$target" "-DCONFIG_VERSION=\"$(cat native/quickjs/VERSION)\"" "${flags[@]}")
pids=()
for source in cutils dtoa libregexp libunicode quickjs; do
  "${prefix}gcc" "${common[@]}" -c "native/quickjs/$source.c" -o "$scratch/$source.o" &
  pids+=($!)
done
for pid in "${pids[@]}"; do
  wait "$pid"
done
"${prefix}g++" "${common[@]}" -shared native/cpp/quickjs_context_jni.cpp "$scratch"/*.o -o "$out/$library"
