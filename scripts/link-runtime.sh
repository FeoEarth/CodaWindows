#!/usr/bin/env bash
# Build the Windows image from the pinned Windows modules, never the host's.
set -euo pipefail
jdk=$1
out=$2
grep -q 'OS_NAME="Windows"' "$jdk/release"
grep -q 'OS_ARCH="x86_64"' "$jdk/release"
# jdeps reports only static dependencies. Retain provider modules for desktop
# integration, legacy lyrics encodings, locale data, TLS, Windows trust and ZIPs.
modules=(
  java.desktop java.instrument java.management java.naming java.net.http
  java.scripting java.security.jgss java.sql java.xml.crypto
  jdk.accessibility jdk.charsets jdk.crypto.ec jdk.crypto.cryptoki jdk.crypto.mscapi
  jdk.httpserver jdk.localedata jdk.management jdk.naming.dns jdk.net
  jdk.security.auth jdk.security.jgss jdk.unsupported jdk.unsupported.desktop jdk.zipfs
)
# JDK 21 level 1 shares constant strings, leaving code suitable for outer
# compression. Keep all locale, charset, TLS and accessibility providers.
jlink --compress=1 --module-path "$jdk/jmods" --add-modules "$(IFS=,; echo "${modules[*]}")" \
    --strip-debug --no-header-files --no-man-pages --output "$out"
# Windows import libraries are only used by native linkers.
for lib in jawt jvm; do
    if test -f "$out/lib/$lib.lib"; then unlink "$out/lib/$lib.lib"; fi
done
# Only remove standalone administration/developer tools. Keep jabswitch,
# the Java Access Bridge, the Coda and Java launchers and all module APIs.
for tool in jaccessinspector jaccesswalker jrunscript jwebserver keytool kinit klist ktab; do
    rm -f "$out/bin/$tool.exe"
done
jimage verify "$out/lib/modules"
cp "$jdk/NOTICE" "$out/"
# Retain jlink's actual MODULES and JAVA_VERSION plus the upstream provenance.
grep -E '^(OS_ARCH|OS_NAME|IMPLEMENTOR|SOURCE|BUILD_SOURCE|JAVA_RUNTIME_VERSION)=' "$jdk/release" >> "$out/release"
test -s "$out/bin/javaw.exe"
test -s "$out/lib/security/cacerts"
