#!/usr/bin/env bash
# Single release directory for installer and portable archive.
set -euo pipefail
cd "$(dirname "$0")/.."
export LC_ALL=C.UTF-8
version=$(sed -n 's/^version=//p' gradle.properties)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9.-]+)?$ ]] || exit 2
name=Coda-$version-windows-x64
stage=$PWD/build/stage
out=$PWD/build/distributions-windows
source_archive=true
skip_gradle=false
case ${1:-} in
    --candidate) source_archive=false ;;
    --skip-gradle) source_archive=false; skip_gradle=true ;;
    '') ;;
    *) echo "Usage: $0 [--candidate | --skip-gradle]" >&2; exit 2 ;;
esac
# Lock this worktree before touching shared staging paths. No lock file to
# delete or accidentally include in a source archive.
if command -v flock >/dev/null; then
    exec 9<.
    flock -n 9 || { echo "Cannot lock $PWD. Run one release.sh per worktree." >&2; exit 1; }
else
    echo "flock unavailable. Run one release.sh per worktree." >&2
fi
destination=$PWD/dist
if ! $source_archive; then
    destination=$destination/candidate
    [[ ! -L $destination ]] || { echo "Refusing symlink $destination" >&2; exit 1; }
fi
check_clean() {
    if [[ -n $(git status --porcelain --untracked-files=normal) ]]; then
        echo "Uncommitted changes. Use --candidate for a local build without a source archive." >&2
        exit 1
    fi
}
if $source_archive; then
    git rev-parse --is-inside-work-tree >/dev/null
    check_clean
    commit=$(git rev-parse HEAD)
fi
if $skip_gradle; then
    test -d "$stage/app"
    find "$stage" -mindepth 1 -maxdepth 1 ! -name app -exec rm -rf -- {} +
    rm -f "$stage/app/coda-launcher.jar"
else
    rm -rf "$stage"
    proxy=$(python3 scripts/gradle-proxy.py)
    export GRADLE_OPTS="${GRADLE_OPTS:-} ${proxy//$'\n'/ }"
    "${GRADLE_BIN:-./gradlew}" test jar stageWindows
fi

if $source_archive; then scripts/prepare.sh --sources; else scripts/prepare.sh; fi
mkdir -p "$stage/bin" "$stage/licenses/ffmpeg"
cp -r build/windows/runtime "$stage/"
cp build/windows/ffmpeg/bin/*.{exe,dll} "$stage/bin/"
cp build/windows/ffmpeg/{LICENSE,LICENSE.md,CREDITS,zlib-LICENSE} packaging/media-source.txt "$stage/licenses/ffmpeg/"
cp LICENSE NOTICE.md packaging/README.md "$stage/"
printf 'Coda Windows %s\nsource %s\n' "$version" "${commit:-local}" >"$stage/BUILD.txt"
if [[ -d licenses ]]; then cp -r licenses/. "$stage/licenses/"; fi
for script in native/*/build.sh; do
    role=$(basename "$(dirname "$script")")
    echo "Cross-compiling $role"
    bash "$script" "$stage/bin" "$PWD/build/windows/jdk"
    if [[ -d native/$role/licenses ]]; then
        mkdir -p "$stage/licenses/$role"
        cp -r "native/$role/licenses/." "$stage/licenses/$role/"
    fi
done
# The vendored notices occur in both Kotlin and native source trees. Keep
# one byte-identical copy next to the files its relative links refer to.
for notice in MeloX.md MeloX-LICENSE; do
    cmp "$stage/licenses/$notice" "$stage/licenses/playback/$notice"
    rm "$stage/licenses/$notice"
done
cmp "$stage/licenses/AMLL-TTML-DB.md" "$stage/licenses/dependencies/AMLL-TTML-DB.md"
rm "$stage/licenses/AMLL-TTML-DB.md"
sed -i 's|(licenses/MeloX.md)|(licenses/playback/MeloX.md)|g' "$stage/NOTICE.md"
sed -i 's|(https://github.com/FeoEarth/CodaWindows/blob/main/native/playback/licenses/BeatNet.md)|(BeatNet.md)|g' "$stage/licenses/playback/MeloX.md"
python3 scripts/trim-runtime.py "$stage"
scripts/launcher.sh "$stage" "$version"
# Exercise the actual delivery class path, without a test/Gradle dependency.
classpath=$(python3 scripts/desktop_classpath.py "$stage/app")
java -cp "$classpath" scripts/ReleaseRuntimeTest.java
python3 scripts/audit.py "$stage" >build/windows-audit.log
tail -n 1 build/windows-audit.log
(
    cd "$stage"
    find . -type f ! -name payload.sha256 -print0 | sort -z | xargs -0 sha256sum >payload.sha256
)
rm -rf "$out"
mkdir -p "$out"
installer=$out/$name-installer.exe
(cd build/windows/media-source && zip -q -0 -X "$out/Coda-$version-media-source.zip" *)
unzip -tq "$out/Coda-$version-media-source.zip"
(
    cd "$stage"
    zip -q -9 -X -r "$out/$name.zip" .
) &
zip_pid=$!
# Report actual uncompressed size in the setup summary and in Windows Apps.
app_kib=$(du --apparent-size -sk "$stage" | cut -f1)
makensis -V2 "-DWINNUM=${version%%-*}.0" "-DAPP_KIB=$app_kib" "-DAPP_MIB=$(( (app_kib + 1023) / 1024 ))" "-DSTAGE=$stage" "-DICONFILE=$PWD/build/launcher/Coda.ico" \
    "-DVERSION=$version" "-DOUTPUT=$installer" packaging/setup.nsi
wait "$zip_pid"
unzip -tq "$out/$name.zip"
python3 - "$out/$name.zip" "$stage" <<'PYTHON'
from pathlib import Path
import sys, zipfile
root = Path(sys.argv[2])
with zipfile.ZipFile(sys.argv[1]) as archive:
    packed = [i.filename for i in archive.infolist() if not i.is_dir()]
    expected = [f.relative_to(root).as_posix() for f in root.rglob("*") if f.is_file()]
    if sorted(packed) != sorted(expected):
        sys.exit("Portable file list mismatch")
    for path in packed:
        with archive.open(path) as src, (root / path).open("rb") as original:
            while True:
                chunk = original.read(1024 * 1024)
                if src.read(len(chunk) or 1) != chunk:
                    sys.exit("Portable file mismatch: " + path)
                if not chunk:
                    break
    print(f"Verified {len(packed)} portable files against the stage")
PYTHON
if command -v 7z >/dev/null; then
    scripts/verify-installer.sh "$installer" "$stage"
else
    echo '7z unavailable, NSIS extraction verification skipped' >&2
fi
if $source_archive; then
    check_clean
    [[ $(git rev-parse HEAD) == "$commit" ]]
    (cd build/windows/runtime-source && zip -q -0 -X "$out/Coda-$version-runtime-source.zip" *)
    unzip -tq "$out/Coda-$version-runtime-source.zip"
    git archive --format=zip --prefix="Coda-$version/" -o "$out/Coda-$version-source.zip" "$commit"
else
    echo "Local build without matching sources. Do not distribute." >&2
fi
(
    cd "$out"
    sha256sum *.zip *.exe >SHA256SUMS
    sha256sum --check SHA256SUMS
)
mkdir -p "$destination"
mv "$out"/* "$destination/"
echo "Outputs in $destination"
