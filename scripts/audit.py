#!/usr/bin/env python3
"""Check the binaries that actually ship. Host JDK tools may inspect but never load them."""
from pathlib import Path
import hashlib
import mmap
import re
import struct
import subprocess
import sys
from zipfile import ZipFile

from desktop_classpath import windows_classpath

SYSTEM = set("""
advapi32 avicap32 avrt bcrypt cabinet cfgmgr32 comctl32 comdlg32 combase crypt32
cryptbase d2d1 d3d11 d3d12 d3dcompiler_47 dbghelp dnsapi dsound dwmapi dwrite dxgi
gdi32 imm32 iphlpapi kernel32 kernelbase mpr msimg32 msvcrt mswsock ncrypt netapi32
normaliz ntdll ole32 oleaut32 opengl32 powrprof propsys psapi rpcrt4 runtimeobject
secur32 setupapi shell32 shlwapi shcore user32 userenv usp10 uxtheme version
winhttp wininet winmm winscard winspool.drv wintrust ws2_32 wtsapi32
""".split())


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def pe(data, name):
    def u32(off):
        return struct.unpack_from('<I', data, off)[0]

    start = u32(60)
    signature, machine, count = struct.unpack_from('<4sHH', data, start)
    header = start + 24
    require(data[:2] == b'MZ' and signature == b'PE\0\0' and machine == 0x8664 and
            data[header:header+2] == b'\x0b\x02', f'{name}: expected AMD64 PE32+')
    section = header + struct.unpack_from('<H', data, start+20)[0]
    sections = [struct.unpack_from('<III', data, section+40*i+12) for i in range(count)]

    def offset(rva):
        for base, size, raw in sections:
            if base <= rva < base + size:
                return raw + rva - base
        raise ValueError(f'{name}: invalid RVA {rva}')

    def string(rva):
        pos = offset(rva)
        return data[pos:data.find(b'\0', pos)].decode('ascii')

    def directory(index):
        return u32(header + 112 + 8*index)

    imports = set()
    for index, stride, field in ((1, 20, 12), (13, 32, 4)):
        if directory(index):
            pos = offset(directory(index))
            while u32(pos + field):
                imports.add(string(u32(pos + field)).lower())
                pos += stride

    exports = set()
    if directory(0):
        table = offset(directory(0))
        n = u32(table + 24)
        if n:
            names = offset(u32(table + 32))
            exports = {string(u32(names + i*4)) for i in range(n)}
    print(name, '=>', ', '.join(sorted(imports)))
    return imports, exports


def audit(root):
    expected = {'Coda.exe', 'BUILD.txt', 'LICENSE', 'NOTICE.md', 'README.md',
                'app', 'bin', 'runtime', 'licenses'}
    actual = {f.name for f in root.iterdir()} - {'payload.sha256'}
    require(actual == expected, f'Unexpected release layout: {expected ^ actual}')
    media = {'avcodec-63.dll', 'avfilter-12.dll', 'avformat-63.dll', 'avutil-61.dll',
             'swresample-7.dll', 'swscale-10.dll'}
    tools = {'ffmpeg.exe', 'ffprobe.exe', 'coda-drive.exe', 'WebView2Loader.dll',
             'coda-playback.dll', 'coda_system.dll', 'quickjs-java-wrapper.dll'}
    require({f.name for f in (root/'bin').iterdir()} == tools | media, 'Unexpected bin/ payload')
    require({f.name for f in (root/'runtime/bin').glob('*.exe')} ==
            {'CodaVM.exe', 'java.exe', 'javaw.exe', 'jabswitch.exe'}, 'Unexpected runtime tools')
    require(all(f.is_file() and f.suffix == '.jar' for f in (root/'app').iterdir()), 'Non-JAR app entry')
    require(len(list((root/'app').glob('coda-windows-*.jar'))) == 1, 'Missing or duplicate main application')
    release = (root/'runtime/release').read_text()
    modules = set(re.search(r'^MODULES="([^"]+)"', release, re.M).group(1).split())
    required = {'java.desktop', 'java.prefs', 'java.xml', 'java.logging', 'java.sql',
                'jdk.httpserver', 'jdk.crypto.ec', 'jdk.crypto.mscapi', 'jdk.charsets',
                'jdk.localedata', 'jdk.unsupported', 'jdk.accessibility'}
    require(required <= modules, f'Missing runtime modules: {required - modules}')
    require('OS_ARCH="x86_64"' in (root/'runtime/release').read_text() or
            'OS_ARCH="amd64"' in (root/'runtime/release').read_text(), 'Wrong runtime arch')
    binary = {}
    names = set()
    classes = set()
    resources = set()
    jars = {}
    documented = set(re.findall(r'`([a-f0-9]{64})`', (root/'licenses/dependencies/JVM.md').read_text()))
    require(documented, 'Missing Windows JAR inventory')
    for f in sorted(root.rglob('*')):
        rel = f.relative_to(root).as_posix()
        require(rel.casefold() not in names and not f.is_symlink(), 'Unsafe path: '+rel)
        names.add(rel.casefold())
        require(f.suffix.lower() not in {'.h', '.lib', '.a', '.class', '.kt', '.java', '.pdb', '.log', '.map',
                                        '.py', '.ps1', '.sh', '.zip', '.js', '.ts', '.cpp'} and
                not re.search(r'(^|/)(tests?|samples?|fixtures?|docs|screenshots|src|[.]git)(/|$)', rel, re.I),
                'Development content: ' + rel)
        if f.is_file() and f.suffix.lower() == '.md':
            for link in re.findall(r'\]\(([^)\n]+)\)', f.read_text(encoding='utf-8')):
                if not link.startswith(('https://', 'http://', '#')):
                    target = (f.parent / link.split('#', 1)[0]).resolve()
                    require(target.is_relative_to(root) and target.is_file(), f'{rel}: broken local link {link}')
        if f.suffix.lower() in ('.dll', '.exe'):
            with f.open('rb') as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as data:
                binary[rel] = pe(data, rel)
        elif f.suffix == '.jar' and f.parent == root/'app':
            require('runtime-linux' not in rel and 'runtime-macos' not in rel, 'Host dependency: '+rel)
            with ZipFile(f) as jar:
                project = f.name == 'coda-launcher.jar' or f.name.startswith('coda-windows-')
                if not project:
                    jars[hashlib.sha256(f.read_bytes()).hexdigest()] = rel
                require(jar.testzip() is None, 'Corrupt jar: '+rel)
                for entry in jar.namelist():
                    require(not re.search(r'(^|/)(test|tests|demo|examples|sample|samples|fixtures|screenshots|src)/|'
                                          r'[.](kt|java|pdb|log|map|codaplugin|codaplug|so|jnilib)$', entry),
                            'Test or developer resource: ' + entry)
                    if project:
                        require(not re.search(r'(Test|TestKt|CatalogProbe|WindowAudit|ReleaseRuntimeTest)([$.]|$)', entry),
                                'Test class: ' + entry)
                    if entry.startswith('com/sun/jna/') and entry.endswith(('.a', '.so', '.dll', '.jnilib')):
                        require(entry == 'com/sun/jna/win32-x86-64/jnidispatch.dll', 'Foreign JNA library: ' + entry)
                    if entry.endswith('.class') and not entry.endswith('module-info.class'):
                        require(entry not in classes, 'Ambiguous classpath entry: '+entry)
                        classes.add(entry)
                    resources.add(entry)
                    if entry == 'playback/beatnet.fp16':
                        require(hashlib.sha256(jar.read(entry)).hexdigest() ==
                                '07925e7cb66cb1bf852ee7458c43e0ee3c51b5d04b42598006ed57530f95e07c', 'BeatNet model hash mismatch')
                        for component in ('BeatNet', 'MeloX'):
                            for suffix in ('.md', '-LICENSE'):
                                require((root/'licenses/playback'/(component+suffix)).is_file(), 'Missing BeatNet notices')
                    if entry == 'skiko-windows-x64.dll':
                        require(jar.getinfo('icudtl.dat').file_size > 0, 'Missing ICU data')
                        require(hashlib.sha256(jar.read(entry)).hexdigest() ==
                                jar.read(entry+'.sha256').decode().strip().lower(), 'Bad Skiko DLL hash')
                    if entry in ('skiko-windows-x64.dll', 'com/sun/jna/win32-x86-64/jnidispatch.dll'):
                        binary[entry] = pe(jar.read(entry), entry)

    require(documented == jars.keys(),
            f'JAR inventory drift: unexpected {[jars[h] for h in jars.keys() - documented]}, '
            f'missing {documented - jars.keys()}')
    for tool in ('bin/ffmpeg.exe', 'bin/ffprobe.exe'):
        require(media <= binary[tool][0], tool + ': missing shared media DLLs')
    # Inspect the exact build configuration outside the delivery tree.
    config = (Path(__file__).resolve().parents[1]/'build/windows/ffmpeg/config_components.h').read_text()
    protocols = set(re.findall(r'^#define CONFIG_(\w+)_PROTOCOL 1$', config, re.M))
    require(protocols == {'HTTP', 'TCP', 'FILE', 'PIPE'}, f'Unexpected FFmpeg protocols: {protocols}')
    for component in ('PCM_F32LE_ENCODER', 'PCM_F32LE_MUXER', 'PCM_F64LE_ENCODER', 'WAV_MUXER'):
        require(f'#define CONFIG_{component} 1' in config.splitlines(), 'Missing audio component: '+component)
    for required in ('coda/MainKt.class', 'coda/launcher/Bootstrap.class', 'icon.png',
                     'playback/beatnet.fp16', 'com/sun/jna/Native.class'):
        require(required in resources, 'Missing resource: '+required)
    for name, (imports, _) in binary.items():
        search = {Path(name).parent}
        if name.startswith('runtime/') or name.endswith('.dll'):
            search.add(Path('runtime/bin'))
            search.add(Path('runtime/bin/server'))
        for dll in imports:
            if dll.startswith(('api-ms-win-', 'ext-ms-win-')) or dll.removesuffix('.dll') in SYSTEM:
                continue
            require(any((folder / dll).as_posix().casefold() in names for folder in search),
                    f'{name}: unresolved dependency {dll}')

    for name in ('Coda.exe', 'runtime/bin/CodaVM.exe', 'runtime/bin/jli.dll', 'runtime/bin/java.exe', 'runtime/bin/javaw.exe', 'runtime/bin/server/jvm.dll',
                 'bin/ffmpeg.exe', 'bin/ffprobe.exe', 'bin/coda-drive.exe', 'skiko-windows-x64.dll',
                 'com/sun/jna/win32-x86-64/jnidispatch.dll'):
        require(name in binary, 'Missing PE: '+name)
    require('jli.dll' in binary['runtime/bin/CodaVM.exe'][0] and
            {'JLI_Launch', 'JLI_InitArgProcessing', 'JLI_CmdToArgs', 'JLI_GetStdArgc', 'JLI_GetStdArgs'}
            <= binary['runtime/bin/jli.dll'][1], 'Incompatible launcher ABI')
    require((windows_classpath(root / 'app') + '\0').encode('ascii') in (root / 'runtime/bin/CodaVM.exe').read_bytes(),
            'VM classpath differs from the staged JARs')
    for file in ('LICENSE', 'NOTICE.md', 'README.md', 'BUILD.txt', 'licenses/BouncyCastle-LICENSE', 'runtime/legal/java.base/LICENSE', 'licenses/ffmpeg/LICENSE',
                 'licenses/icloud/Go-LICENSE', 'licenses/icloud/rclone-MIT.txt', 'licenses/Lucide-LICENSE'):
        require((root/file).stat().st_size > 0, 'Missing attribution: '+file)
    for dll, required in {
        'coda_system': {'codaPost', 'codaDesktop', 'codaWeb', 'codaResource', 'codaPick',
                        'codaTitleBar', 'codaTitleArea', 'codaTitleWatch', 'codaGraphicsAdapter'},
        'WebView2Loader': {'CreateCoreWebView2EnvironmentWithOptions'},
    }.items():
        require(required <= binary[f'bin/{dll}.dll'][1], f'{dll}: incomplete exports')

    require(not any(name.startswith(('org/junit/', 'kotlin/test/', 'androidx/compose/desktop/ui/tooling/preview/'))
                    for name in resources), 'Test or preview tooling on classpath')
    audit_jni(root, binary)
    print(f'Checked {len(binary)} Windows AMD64 images and JNI descriptors')


def audit_jni(root, binary):
    # Compare JNI names against the compiled bytecode. Also pin descriptors:
    # successful symbol resolution alone would not catch changed parameter widths.
    for klass, dll, expected in (
        ('coda.playback.Wasapi', 'coda-playback',
         {'open': '(Ljava/lang/String;ZIIII)I', 'endpoints': '()[Ljava/lang/String;', 'writeBytes': '([BI)I',
          'activeEndpoint': '()Ljava/lang/String;', 'close': '()I', 'write': '([FI)I', 'play': '(Z)I', 'padding': '(Z)I'}),
        ('coda.playback.BeatNetNative', 'coda-playback', {'window': '([B[F[F)V'}),
        ('coda.ui.ArtworkRaster', 'coda-playback', {
            'renderPixels': '(Ljava/nio/ByteBuffer;IILjava/nio/ByteBuffer;IILjava/nio/ByteBuffer;II[F)Z'}),
        ('com.whl.quickjs.wrapper.QuickJSContext', 'quickjs-java-wrapper', {
            'nativeCreate': '(Z)J', 'nativeDestroy': '(J)V', 'nativeInterrupt': '(J)V',
            'nativeMemory': '(J)J', 'nativeLimit': '(JI)V', 'nativeDeadline': '(JJ)V',
            'nativeRun': '(JLjava/lang/String;Ljava/lang/String;[B[B)Ljava/lang/String;'}),
    ):
        listing = subprocess.check_output(['javap', '-p', '-s', '-classpath', str(root/'app/*'), klass], text=True)
        found = re.findall(r'\bnative \S+ (\w+)\(.*?\).*?;\s+descriptor: (\S+)', listing)
        require(len(found) == len(expected) and dict(found) == expected, f'ABI mismatch: {klass}: {found}')
        for method in expected:
            symbol = 'Java_' + klass.replace('.', '_') + '_' + method
            require(symbol in binary[f'bin/{dll}.dll'][1], 'Missing JNI export: '+symbol)


if __name__ == '__main__':
    audit(Path(sys.argv[1]).resolve())
