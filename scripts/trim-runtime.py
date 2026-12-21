#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Assemble the Windows classpath from pinned inputs. Never rewrite Gradle's cache."""
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
import re
import subprocess
import sys
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED, ZIP_STORED

# Classpath-only aliases. The actual runtime classes live in AndroidX.
# Fail if an upgrade introduces a class or service.
ALIASES = (
    'lifecycle-runtime-compose-desktop-2.9.6.jar', 'navigationevent-compose-desktop-1.1.0.jar',
)
PREVIEW = ('androidx/compose/desktop/ui/tooling/preview/', 'androidx/compose/ui/tooling/preview/')
ICON = re.compile(rb'androidx/compose/material/icons/[A-Za-z0-9_$/]+')
BC = re.compile(rb'org/bouncycastle/[A-Za-z0-9_$/]+')
JNA_DLL = 'com/sun/jna/win32-x86-64/jnidispatch.dll'


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def closure(roots, edges):
    pending = set(roots)
    keep = set()
    while pending:
        name = pending.pop()
        keep.add(name)
        pending.update(edges[name] - keep)
    return keep


def verifier(archive, roots):
    # Use the same Ed25519.validatePublicKeyFull and verify implementation.
    # Resolve multi-release variants for the bundled JVM, including nested
    # classes. No JCA provider is installed or discovered by the application.
    listing = subprocess.check_output(['jdeps', '--multi-release', '21', '-verbose:class',
                                       '-filter:none', str(archive)], text=True)
    edges, paths = defaultdict(set), {}
    for line in listing.splitlines():
        parts = line.split()
        if len(parts) < 4 or parts[1] != '->':
            continue
        owner, dep = parts[0], parts[2]
        version, _, name = owner.rpartition('/')
        if not name.startswith('org.bouncycastle.'):
            continue
        prefix = f'META-INF/versions/{version}/' if version else ''
        paths[name] = prefix + name.replace('.', '/') + '.class'
        target = dep.rpartition('/')[2]
        if target.startswith('org.bouncycastle.'):
            edges[name].add(target)
    # OkHttp also has an optional JSSE adapter. Its types are from bctls,
    # which is not present in the upstream bcprov jar or the Gradle graph.
    roots.intersection_update(paths)
    if roots != {'org.bouncycastle.math.ec.rfc8032.Ed25519'}:
        raise ValueError(f'Review new Bouncy Castle usage: {roots}')
    selected = closure(roots, edges)
    if len(selected) != 336 or any(n.startswith('org.bouncycastle.jce.provider.') for n in selected):
        raise ValueError('Review the JDK 21 Ed25519 dependency graph')
    return {name.replace('.', '/') + '.class': paths[name] for name in sorted(selected)}


def trim(stage):
    app = stage / 'app'
    inventory = stage / 'licenses/dependencies/JVM.md'
    notice = inventory.read_text()
    rows = {}
    for path in app.glob('*.jar'):
        if path.name == 'coda-launcher.jar' or path.name.startswith('coda-windows-'):
            continue
        # A Gradle publication may name its local file differently from its
        # versioned download URL (haze-jvm.jar). Require an explicit name.
        matches = [line for line in notice.splitlines()
                   if '/' + path.name + ')' in line or f'`{path.name}`' in line]
        if len(matches) != 1 or f'`{digest(path)}`' not in matches[0]:
            raise ValueError('Unverified runtime input: ' + path.name)
        rows[path] = matches[0]

    def write(path, entries, *, output=None, stored=False):
        # Reconstitute the selected entries, then byte-compare every class
        # and resource with its pinned upstream artifact before replacement.
        nonlocal notice
        original = digest(path)
        tmp = path.with_suffix('.tmp')
        with ZipFile(path) as src:
            with ZipFile(tmp, 'w') as dst:
                for name, source in entries.items():
                    info = ZipInfo(name)
                    info.external_attr = src.getinfo(source).external_attr
                    dst.writestr(info, src.read(source), compress_type=ZIP_STORED if stored else ZIP_DEFLATED,
                                 compresslevel=None if stored else 9)
            with ZipFile(tmp) as result:
                if result.namelist() != list(entries):
                    raise ValueError('Mismatched JAR contents')
                for name, source in entries.items():
                    if result.read(name) != src.read(source):
                        raise ValueError('Changed runtime bytecode or resource: ' + source)
        dest = output or path
        tmp.replace(dest)
        if dest != path:
            path.unlink()
        row = rows[path]
        notice = notice.replace(row, row.replace(f'`{original}`',
            f'`{digest(dest)}`（发行文件 {dest.name}，原始 SHA-256 {original}）'))

    bc, = app.glob('bcprov-*.jar')
    preview, = app.glob('ui-tooling-preview-desktop-*.jar')
    icons = sorted(app.glob('material-icons-*-desktop-*.jar'))
    if len(icons) != 2:
        raise ValueError('Expected the core and extended icon jars')
    roots, bc_roots, edges = set(), set(), {}
    for path in app.glob('*.jar'):
        if path in (bc, preview):
            continue
        with ZipFile(path) as jar:
            for entry in jar.namelist():
                if not entry.endswith('.class'):
                    continue
                data = jar.read(entry)
                if any(prefix.encode() in data for prefix in PREVIEW):
                    raise ValueError('Preview annotation used at runtime: ' + entry)
                refs = {n.decode() + '.class' for n in ICON.findall(data)}
                if path in icons:
                    edges[entry] = refs
                else:
                    roots.update(refs)
                bc_roots.update(n.decode().replace('/', '.') for n in BC.findall(data))

    for path in [*(app / name for name in ALIASES), preview]:
        with ZipFile(path) as jar:
            for n in jar.namelist():
                if n.endswith('/') or n in ('META-INF/MANIFEST.MF', 'META-INF/versions/9/module-info.class'):
                    continue
                if n.endswith('.kotlin_module') or (path == preview and n.startswith(PREVIEW) and n.endswith('.class')):
                    continue
                if n in ('META-INF/androidx/navigationevent/navigationevent-compose/LICENSE.txt',
                         'META-INF/org/jetbrains/compose/ui/ui-tooling-preview/LICENSE.txt'):
                    continue
                raise ValueError(f'Unexpected resource in {path.name}: {n}')
        notice = notice.replace(rows[path] + '\n', '')
        path.unlink()

    used = closure(roots & edges.keys(), {k: v & edges.keys() for k, v in edges.items()})
    for path in icons:
        with ZipFile(path) as src:
            keep = {n: n for n in src.namelist() if not n.endswith('/') and
                    (not n.endswith('.class') or n in used)}
        write(path, keep)
    print(f'Compose icons: retained {len(used)} of {len(edges)} classes')

    jna, = app.glob('jna-[0-9]*.jar')
    with ZipFile(jna) as jar:
        keep = {n: n for n in jar.namelist() if not n.endswith('/') and
                (n.startswith('META-INF/') or n.endswith('.class') or n == JNA_DLL)}
        if JNA_DLL not in keep:
            raise ValueError('Missing Windows x64 JNA dispatch library')
    write(jna, keep)

    # Construct a distinct lightweight library. The signed provider itself,
    # its service registration and provider signature files are not shipped.
    classes = verifier(bc, bc_roots)
    write(bc, classes, output=app / bc.name.replace('bcprov-jdk18on-', 'bc-ed25519-'))
    print(f'Ed25519: retained {len(classes)} original classes')

    # Solid compression across adjacent classes reduces the two download
    # sizes and avoids inflating these hot classes again at application start.
    for name in ('material3-desktop', 'foundation-desktop', 'ui-desktop', 'material-desktop',
                 'skiko-awt', 'kotlinx-coroutines-core-jvm', 'jna-platform', 'kotlinx-datetime-jvm',
                 'runtime-desktop', 'ui-text-desktop'):
        path, = app.glob(name + '-[0-9]*.jar')
        with ZipFile(path) as jar:
            keep = {n: n for n in jar.namelist()}
        write(path, keep, stored=True)
    inventory.write_text(notice.replace(f'{len(rows)} 个外部 JAR', f'{len(rows) - len(ALIASES) - 1} 个外部 JAR'))


if __name__ == '__main__':
    trim(Path(sys.argv[1]))
