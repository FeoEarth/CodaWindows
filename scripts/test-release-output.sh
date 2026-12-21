#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Exercise release.sh's real staging, ZIP and checksum steps with tiny local fixtures.
set -euo pipefail
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
cp "$(dirname "$0")/release.sh" "$root/release.sh"
cd "$root"
mkdir -p scripts tools dist packaging native/playback/licenses licenses/dependencies \
    build/windows/{runtime,ffmpeg/bin,media-source} build/stage/app
mv release.sh scripts/
echo version=1.2.3 >gradle.properties
touch LICENSE NOTICE.md packaging/{README.md,media-source.txt} scripts/{audit,desktop_classpath,gradle-proxy,trim-runtime}.py \
    licenses/{MeloX.md,MeloX-LICENSE,AMLL-TTML-DB.md} native/playback/licenses/{MeloX.md,MeloX-LICENSE} \
    licenses/dependencies/AMLL-TTML-DB.md native/playback/build.sh build/windows/media-source/media \
    build/windows/ffmpeg/{bin/tool.exe,bin/tool.dll,LICENSE,LICENSE.md,CREDITS,zlib-LICENSE}
for tool in scripts/{prepare,launcher,verify-installer}.sh tools/java; do
    printf '#!/bin/sh\nexit 0\n' >"$tool"
done
printf '#!/bin/sh\nmkdir -p build/stage/app\n' >tools/stage
cat >tools/makensis <<'STUB'
#!/usr/bin/env bash
for arg in "$@"; do
    if [[ $arg == -DOUTPUT=* ]]; then echo installer >"${arg#-DOUTPUT=}"; exit 0; fi
done
exit 1
STUB
chmod +x scripts/*.sh tools/*
export PATH="$PWD/tools:$PATH" GRADLE_BIN="$PWD/tools/stage"
for file in dist/Coda-1.2.3-{source.zip,runtime-source.zip,media-source.zip,windows-x64.zip,windows-x64-installer.exe} dist/SHA256SUMS; do
    echo "official $file" >"$file"
done
sha256sum dist/* >official.sha256
if command -v flock >/dev/null; then
    touch build/stage/untouched
    (
        flock -n 8
        if scripts/release.sh --candidate 2>err; then exit 1; fi
        grep 'Cannot lock' err
        test -f build/stage/untouched
    ) 8<.
fi
for mode in --candidate --skip-gradle; do
    rm -f dist/candidate/SHA256SUMS
    scripts/release.sh "$mode"
    sha256sum --check official.sha256
    (cd dist/candidate && test "$(wc -l <SHA256SUMS)" -eq 3 && sha256sum --check SHA256SUMS)
done
mv dist/candidate dist/previous
ln -s . dist/candidate
if scripts/release.sh --skip-gradle 2>err; then exit 1; fi
grep 'Refusing symlink' err
sha256sum --check official.sha256
