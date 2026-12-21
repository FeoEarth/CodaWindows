#!/usr/bin/env bash
# Rebuild the unmodified Coda media tools from the adjacent upstream tarballs.
# Usage: build-ffmpeg.sh SOURCE_DIRECTORY OUTPUT_DIRECTORY [host]
set -euo pipefail
export LC_ALL=C
sources=$(realpath "$1")
mkdir -p "$2"
out=$(realpath "$2")
cd "$sources"
sha256sum --check <<'SUMS'
1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433  ffmpeg-9.1.tar.xz
02dd159783677a749c04adbdd02b55b8a2bcc7e054f51b76b549199a916ad584  zlib-1.4.tar.gz
SUMS
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
tar -xf zlib-1.4.tar.gz -C "$tmp"
tar -xf ffmpeg-9.1.tar.xz -C "$tmp"
jobs=${CODA_JOBS:-$(nproc 2>/dev/null || echo 2)}
cd "$tmp/zlib-1.4"
target=(--enable-cross-compile --target-os=mingw32 --arch=x86_64 --cross-prefix=x86_64-w64-mingw32-
        --extra-ldflags=-static-libgcc --extra-libs=-l:libwinpthread.a --enable-shared --disable-static "--extra-ldflags=-Wl,--no-insert-timestamp")
suffix=.exe
if [[ ${3:-} == host ]]; then
    target=(--disable-shared --enable-static)
    suffix=
    ./configure --static
    make -j"$jobs" libz.a
else
    make -j"$jobs" -f win32/Makefile.gcc PREFIX=x86_64-w64-mingw32- libz.a
fi
cd "$tmp/ffmpeg-9.1"
# Select optimized routines on the playback machine, never the build CPU.
asm=--disable-x86asm
if command -v nasm >/dev/null; then
    asm=--enable-x86asm
else
    echo "NASM unavailable, building FFmpeg without hand-optimized x86 assembly" >&2
fi
# Include audio demuxers used by Decoder.kt and MediaProbe.kt. Cover art needs
# PNG (zlib), JPEG, scaling and image2pipe. No remote playlist demuxers.
./configure "${target[@]}" "$asm" --enable-runtime-cpudetect --disable-autodetect --disable-doc --disable-debug \
    --disable-everything --disable-avdevice --disable-ffplay \
    --enable-zlib --extra-cflags=-I../zlib-1.4 --extra-ldflags=-L../zlib-1.4 \
    --enable-ffmpeg --enable-ffprobe --enable-protocol=file,pipe,http,tcp \
    --enable-demuxer=mp3,wav,aac,flac,ogg,mov,matroska,ape,asf,aiff,wv,tta,dsf,iff,ac3,eac3,mpc,mpc8,amr,caf,tak \
    --enable-decoder=aac,aac_latm,alac,amrnb,amrwb,ape,ac3,eac3,dca,dsd_*,flac,mp1float,mp2float,mp3float,mp3on4float,mpc7,mpc8,opus,pcm_*,adpcm_ima_wav,adpcm_ima_qt,adpcm_ms,tak,tta,vorbis,wavpack,wma*,mjpeg,png,bmp,webp,gif,rawvideo \
    --enable-parser=aac,aac_latm,ac3,dca,flac,mjpeg,mpegaudio,opus,png,tak,vorbis,webp \
    --enable-encoder=pcm_f32le,pcm_f64le,pcm_s16le,mjpeg,png,rawvideo,flac \
    --enable-muxer=pcm_f32le,wav,flac,mp3,image2pipe,rawvideo \
    --enable-filter=scale,aresample,format,rotate,transpose,hflip,vflip
if [[ $asm == --enable-x86asm ]]; then grep -q '^#define HAVE_X86ASM 1$' config.h; fi
grep -q '^#define CONFIG_RUNTIME_CPUDETECT 1$' config.h
grep -q '^#define CONFIG_ZLIB 1$' config.h
grep -q '^#define CONFIG_GPL 0$' config.h
grep -q '^#define CONFIG_NONFREE 0$' config.h
for option in PCM_F32LE_MUXER PCM_F32LE_ENCODER PCM_F64LE_ENCODER WAV_MUXER MJPEG_ENCODER PNG_ENCODER PNG_DECODER \
              HTTP_PROTOCOL TCP_PROTOCOL FILE_PROTOCOL PIPE_PROTOCOL MP3FLOAT_DECODER \
              FLAC_DECODER PCM_S16LE_DECODER WAV_DEMUXER MOV_DEMUXER SCALE_FILTER; do
    grep -q "^#define CONFIG_$option 1$" config_components.h || { echo "Missing $option" >&2; exit 1; }
done
make -j"$jobs" "ffmpeg$suffix" "ffprobe$suffix"
mkdir -p "$out/bin"
cp "ffmpeg$suffix" "ffprobe$suffix" "$out/bin/"
if [[ -n $suffix ]]; then
    # Keep the two tools and their versioned DLLs together. Never ship .lib
    # import libraries, headers or an MSYS toolchain with the runtime.
    for lib in avcodec avfilter avformat avutil swresample swscale; do
        dll=(lib"$lib"/"$lib"-[0-9]*.dll)
        [[ ${#dll[@]} == 1 && -s ${dll[0]} ]]
        cp "${dll[0]}" "$out/bin/"
        x86_64-w64-mingw32-strip --strip-unneeded "$out/bin/${dll[0]##*/}"
    done
fi
cp COPYING.LGPLv2.1 "$out/LICENSE"
cp LICENSE.md CREDITS "$out/"
cp ../zlib-1.4/LICENSE "$out/zlib-LICENSE"
cp config_components.h "$out/"
