#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Run after Gradle test stageWindows. Never operate on a user's desktop.
set -euo pipefail
cd "$(dirname "$(realpath "$0")")/.."
[[ $(uname -s) == Linux ]]
umask 077
mode=${1:-catalog}
scale=1
screen=1680x1050x24
args=(WindowAudit 1)
sources=(scripts/WindowAudit.java)
case "$mode" in
  catalog) args=(CatalogWindowAudit); sources+=(scripts/CatalogWindowAudit.java) ;;
  memory)
    args=(CatalogWindowAudit memory)
    sources+=(scripts/CatalogWindowAudit.java)
    ;;
  search|search-hidpi)
    args=(CatalogWindowAudit search)
    sources+=(scripts/CatalogWindowAudit.java)
    if [[ $mode == search-hidpi ]]; then scale=2; screen=3080x2020x24; fi
    ;;
  light) ;;
  keys|gestures) args=(WindowAudit 1 "$mode") ;;
  audio|audio-hidpi)
    args=(OutputWindowAudit 1)
    sources+=(scripts/OutputWindowAudit.java)
    if [[ $mode == audio-hidpi ]]; then scale=2; screen=3080x2020x24; args=(OutputWindowAudit 2); fi
    ;;
  restore) args=(RestoreWindowAudit); sources+=(scripts/RestoreWindowAudit.java) ;;
  playback|sustained)
    args=(PlaybackAudit)
    sources+=(scripts/PlaybackAudit.java)
    export CODA_AUDIT_DUAL=1 CODA_AUDIT_SUSTAINED=0 CODA_SCENARIO=minimized
    if [[ $mode == sustained ]]; then CODA_AUDIT_SUSTAINED=1; fi
    ;;
  lyrics) args=(WindowAudit 1 lyrics) ;;
  compat) export SKIKO_RENDER_API=SOFTWARE_COMPAT ;;
  dark) args=(WindowAudit 2) ;;
  hidpi) scale=2; screen=3080x2020x24; args=(WindowAudit 2) ;;
  welcome) args=(WindowAudit 1 welcome) ;;
  guide) args=(GettingStartedAudit); sources+=(scripts/GettingStartedAudit.java) ;;
  *) echo "Usage: $0 [catalog|search|search-hidpi|memory|lyrics|audio|audio-hidpi|restore|playback|sustained|light|keys|gestures|dark|hidpi|compat|welcome|guide]" >&2; exit 2 ;;
esac
for tool in java javac xvfb-run Xvfb xauth dbus-run-session xfwm4 timeout; do
  command -v "$tool" >/dev/null || { echo "Missing: $tool" >&2; exit 1; }
done

# Use the exact same Skiko version as the staged Windows application.
shopt -s nullglob
bridge=(build/stage/app/skiko-awt-[0-9]*.jar)
if ((${#bridge[@]} != 1)) || [[ ! -d build/host/bin || ! -d build/classes/kotlin/test ]]; then
  echo "Run ./gradlew test stageWindows first" >&2; exit 1
fi
version=${bridge[0]##*/skiko-awt-}
version=${version%.jar}
cache=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.jetbrains.skiko
library=("$cache/skiko-awt-runtime-linux-x64/$version"/*/skiko-awt-runtime-linux-x64-"$version".jar)
if ((${#library[@]} != 1)); then
  echo "Expected one Gradle runtime for Skiko Linux x64 $version" >&2; exit 1
fi

out=$(mktemp -d "$PWD/build/window-$mode-XXXXXX")
echo "Window audit: $out"
export TMPDIR="$out/tmp"
export HOME="$TMPDIR/plugins/window"
export LOCALAPPDATA="$HOME" XDG_CONFIG_HOME="$HOME/config" XDG_CACHE_HOME="$HOME/cache" XDG_RUNTIME_DIR="$HOME/run"
mkdir -p "$HOME" "$XDG_RUNTIME_DIR" "$out/classes"
cleanup() {
  if [[ -f "$HOME/stages.txt" && ! -f "$out/metrics.txt" ]]; then cp "$HOME/stages.txt" "$out/metrics.txt"; fi
  rm -rf -- "$out/tmp" "$out/classes"
}
trap cleanup EXIT
cp="$out/classes:$PWD/build/classes/kotlin/test:${library[0]}:$PWD/build/stage/app/*"
javac --release 21 -encoding UTF-8 -proc:none -cp "$cp" -d "$out/classes" \
  "${sources[@]}"
xvfb-run -a -s "-screen 0 $screen -nolisten tcp" dbus-run-session -- \
  bash -eu -s -- "$out" "$scale" "$cp" "${args[@]}" <<'WINDOW_AUDIT'
  xfwm4 --compositor=off >"$1/wm.log" 2>&1 &
  wm=$!
  trap "kill $wm 2>/dev/null || true" EXIT
  export CODA_DISPOSABLE_X11="$DISPLAY"
  seconds=110
  vm=()
  if [[ $4 == RestoreWindowAudit || $4 == PlaybackAudit ]]; then
    seconds=180
    vm=(-Xms16m -XX:InitialHeapSize=24m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=22
        -XX:G1HeapRegionSize=1m -XX:ParallelGCThreads=2 -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1
        -XX:+ExplicitGCInvokesConcurrent -Xmx256m -XX:+UseG1GC -XX:ActiveProcessorCount=3)
    if [[ $4 == PlaybackAudit ]]; then
      export CODA_AUDIT="$LOCALAPPDATA"
      if [[ $CODA_AUDIT_SUSTAINED == 1 ]]; then seconds=420; fi
      if [[ -x build/media-host/bin/ffmpeg ]]; then vm+=("-Dcoda.tools=$PWD/build/media-host/bin"); fi
    fi
  elif [[ ${6:-} == lyrics ]]; then
    seconds=200
    vm=(-Xms24m -Xmx256m -XX:+UseG1GC -XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1)
  elif [[ ${5:-} == memory ]]; then
    seconds=300
    vm=(-Xms32m -Xmx256m -XX:+UseG1GC -XX:ActiveProcessorCount=3)
    if [[ ${CODA_AUDIT_C1:-} == 1 ]]; then
      # Match the launcher compiler and heap policy. For reachability probes
      # keep explicit GC synchronous and bound the test JVM to 256 MiB.
      vm=(-Xms16m -XX:InitialHeapSize=24m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=22
        -XX:G1HeapRegionSize=1m -XX:ParallelGCThreads=2 -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1
        -Xmx256m -XX:+UseG1GC -XX:ActiveProcessorCount=3 -Dcoda.audit.c1=true)
    fi
  fi
  timeout "$seconds" java "${vm[@]}" -Duser.home="$HOME" -Djava.io.tmpdir="$TMPDIR" -Dsun.java2d.uiScale="$2" \
    -Dskiko.renderApi="${SKIKO_RENDER_API:-SOFTWARE}" -Djava.library.path="$PWD/build/host/bin" \
    -cp "$3" "$4" "$1" "${@:5}"
WINDOW_AUDIT
if [[ -f "$HOME/stages.txt" ]]; then cp "$HOME/stages.txt" "$out/metrics.txt"; fi
tail -n 3 "$out/metrics.txt"
