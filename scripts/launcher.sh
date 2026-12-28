#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
stage=$1
version=$2
out=$PWD/build/launcher
rm -rf "$out"
mkdir -p "$out/classes"
convert src/main/resources/icon.png -define icon:auto-resize=256,128,64,48,32,24,16 "$out/Coda.ico"
{
    echo "#define CODA_VERSION \"$version\""
    numeric=${version%%-*}
    echo "#define CODA_NUMERIC ${numeric//./,},0"
    cat packaging/launcher.rc
} > "$out/launcher.rc"
x86_64-w64-mingw32-windres -I "$out" -I packaging "$out/launcher.rc" -O coff -o "$out/launcher.o"
x86_64-w64-mingw32-g++ -std=c++17 -Wall -Wextra -Werror -O2 -s -static -municode -mwindows \
    -Wl,--no-insert-timestamp,--dynamicbase,--nxcompat,--high-entropy-va \
    packaging/launcher.cpp "$out/launcher.o" -lshell32 -o "$stage/Coda.exe"
javac -proc:none --release 21 -cp "$stage/app/*" -d "$out/classes" packaging/{Bootstrap,Invocation}.java
jar --create --file "$stage/app/coda-launcher.jar" -C "$out/classes" .
python3 scripts/desktop_classpath.py "$stage/app" --header > "$out/desktop-classpath.h"
# The media session belongs to CodaVM.exe. Give shell consumers the same
# product name and icon while keeping the VM's UTF-8 manifest.
x86_64-w64-mingw32-windres -DCODA_VM -I "$out" -I packaging "$out/launcher.rc" -O coff -o "$out/virtual-machine.o"
x86_64-w64-mingw32-g++ -std=c++17 -Wall -Wextra -Werror -O2 -s -static \
    -I"$out" -Ibuild/windows/jdk/include -Ibuild/windows/jdk/include/win32 \
    -Wl,--no-insert-timestamp,--dynamicbase,--nxcompat,--high-entropy-va \
    packaging/virtual-machine.cpp "$out/virtual-machine.o" "$stage/runtime/bin/jli.dll" \
    -o "$stage/runtime/bin/CodaVM.exe"
javac --release 21 -cp "$out/classes" -d "$out/tests" packaging/InvocationTest.java
java -cp "$out/classes:$out/tests" coda.launcher.InvocationTest
