#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
bin=$1
src=$(dirname "$(realpath "$0")")
cache=${CODA_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/coda-windows}
mkdir -p "$cache" "$bin" "$bin/../licenses/system"
v=1.0.4402.50
pkg="$cache/microsoft.web.webview2.$v.nupkg"
hash=ce932a5fc2e49a050839434eec3d31f8ff0b7cb8e2ffcc79cb541b256f4b1f2b
verify() { echo "$hash  $1" | sha256sum --check --status; }
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
if ! test -f "$pkg" || ! verify "$pkg"; then
  curl -fsSL --retry 3 "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/$v/${pkg##*/}" -o "$tmp/sdk"
  verify "$tmp/sdk"
  mv "$tmp/sdk" "$pkg"
fi
cd "$tmp"
unzip -q "$pkg" build/native/{include/WebView2.h,x64/WebView2Loader.dll} LICENSE.txt NOTICE.txt
cp build/native/x64/WebView2Loader.dll "$bin/"
for f in LICENSE NOTICE; do cp "$f.txt" "$bin/../licenses/system/WebView2-$f.txt"; done
echo '#include <eventtoken.h>' > EventToken.h
# MIDL relies on MSVC's uuid attribute. Supply the MinGW equivalent directly from the SDK.
python3 - <<'PY' > web-iids.h
import re,uuid
for guid, name in re.findall(r'MIDL_INTERFACE\("([0-9a-fA-F-]+)"\)\s+(\w+)\s*:',open('build/native/include/WebView2.h').read()):
    u=uuid.UUID(guid)
    print('__CRT_UUID_DECL('+name+', '+','.join(map(hex, (*u.fields[:3], *u.bytes[8:])))+')')
PY
x86_64-w64-mingw32-g++ -std=c++20 -O2 -s -shared -static -static-libgcc -static-libstdc++ \
    -DUNICODE -D_UNICODE -D_WIN32_WINNT=0x0A00 -I. -Ibuild/native/include \
    "$src/desktop.cpp" "$src/web.cpp" "$src/picker.cpp" "$src/titlebar.cpp" -o "$bin/coda_system.dll" \
    -lruntimeobject -lole32 -luuid -lshlwapi -lshcore -lshell32 -ladvapi32 -luser32 -lcomctl32 -ldwmapi -ldxgi -lgdi32 -lopengl32
