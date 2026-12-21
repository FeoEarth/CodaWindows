#!/usr/bin/env bash
# Pinned Windows distributions, also used when testing an individual JNI build.
set -euo pipefail
cd "$(dirname "$0")/.."
cache=${CODA_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/coda-windows}
mkdir -p "$cache"
cache=$(realpath "$cache")
fetch() {
    local url=$1 hash=$2 path="$cache/${1##*/}"
    if ! echo "$hash  $path" | sha256sum -c --status 2>/dev/null; then
        echo "Downloading ${url##*/}" >&2
        local temp
        temp=$(mktemp "$cache/download.XXXXXXXX")
        curl -fLsS --retry 4 --proto '=https' --proto-redir '=https' "$url" -o "$temp"
        echo "$hash  $temp" | sha256sum -c >&2
        mv "$temp" "$path"
    fi
    echo "$path"
}

base=https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2
jdk=$(fetch "$base/OpenJDK21U-jdk_x64_windows_hotspot_21.0.13.1_2.zip" \
    bbebea1469996b276683c9299c227b294f85c847039c82633218186a4ad4fbf2)
ffmpeg=$(fetch https://ffmpeg.org/releases/ffmpeg-9.1.tar.xz \
    1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433)
zlib=$(fetch https://zlib.net/fossils/zlib-1.4.tar.gz \
    02dd159783677a749c04adbdd02b55b8a2bcc7e054f51b76b549199a916ad584)

mkdir -p build
dest=$(mktemp -d "$PWD/build/windows.XXXXXXXX")
trap 'rm -rf "$dest"' EXIT
unzip -q "$jdk" '*/include/*' '*/release' '*/jmods/*' '*/NOTICE' -d "$dest"
mv "$dest/jdk-21.0.13.1+2" "$dest/jdk"
bash scripts/link-runtime.sh "$dest/jdk" "$dest/runtime"
if [[ ${1:-} == --sources ]]; then
    source_tar=$(fetch "$base/OpenJDK21U-jdk-sources_21.0.13.1_2.tar.gz" \
        427e3eaec042f61c93258b5a42c86f3ddbad45a2ba95132dd4a3e3c07414bc8c)
    build_tar=$(fetch https://codeload.github.com/adoptium/temurin-build/tar.gz/8d9fd6fa96e5066571a13823b07c2934e5958d8b \
        0c9489a96b3c58c463327af7b33c147f2855da79a032ccad7aca2b9f377e5eea)
    mkdir "$dest/runtime-source"
    cp "$source_tar" packaging/runtime-source.txt "$dest/runtime-source/"
    cp "$build_tar" "$dest/runtime-source/temurin-build-8d9fd6fa96e5066571a13823b07c2934e5958d8b.tar.gz"
    cp scripts/link-runtime.sh "$dest/jdk/"{NOTICE,release} "$dest/runtime-source/"
fi
mkdir "$dest/media-source"
cp "$ffmpeg" "$zlib" scripts/build-ffmpeg.sh packaging/media-source.txt "$dest/media-source/"
# Reuse a local build only when inputs, compiler, assembler and output hashes match.
digest=$({
    sha256sum scripts/build-ffmpeg.sh "$ffmpeg" "$zlib"
    x86_64-w64-mingw32-gcc -v 2>&1
    if command -v nasm >/dev/null; then nasm -v; fi
} | sha256sum)
if [[ -f build/media-tools/inputs && $(cat build/media-tools/inputs) == "$digest" ]] &&
   (cd build/media-tools && sha256sum --check --status outputs); then
    echo "Using verified local FFmpeg build"
else
    echo "Building FFmpeg and zlib from source (build/ffmpeg.log)"
    scripts/build-ffmpeg.sh "$dest/media-source" "$dest/tools" >build/ffmpeg.log 2>&1 || {
        tail -n 40 build/ffmpeg.log >&2
        exit 1
    }
    echo "$digest" >"$dest/tools/inputs"
    (cd "$dest/tools" && sha256sum bin/*.exe bin/*.dll LICENSE LICENSE.md CREDITS zlib-LICENSE config_components.h >outputs)
    rm -rf build/media-tools
    mv "$dest/tools" build/media-tools
fi
mkdir "$dest/ffmpeg"
cp -r build/media-tools/{bin,LICENSE,LICENSE.md,CREDITS,zlib-LICENSE,config_components.h} "$dest/ffmpeg/"
test -s "$dest/jdk/include/win32/jni_md.h"
grep -q 'OS_NAME="Windows"' "$dest/jdk/release"
rm -rf build/windows
mv "$dest" build/windows
echo "Windows JNI headers ready in $PWD/build/windows/jdk"
