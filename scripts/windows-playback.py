#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Measure a trusted local Coda portable ZIP on an isolated Windows desktop.

Only the entry point of a temporary copy is replaced by the test fixture.
The launcher, runtime, app, native libraries and process creation are unchanged.
No account, desktop capture, real audio output or network access is needed.
"""
import argparse
import ctypes as c
from ctypes import wintypes as w
import os
from pathlib import Path
import statistics
import subprocess
import tempfile
import time
import zipfile


class Counters(c.Structure):
    # PROCESS_MEMORY_COUNTERS_EX2 (Win11 22H2+), with fallback to EX.
    _fields_ = [('size', w.DWORD), ('faults', w.DWORD)] + [(k, c.c_size_t) for k in (
        'peak', 'working', 'peakPaged', 'paged', 'peakNonPaged', 'nonPaged',
        'pageFile', 'peakPageFile', 'commit', 'privateWS', 'sharedCommit')]


class Entry(c.Structure):
    _fields_ = [('size', w.DWORD), ('refs', w.DWORD), ('pid', w.DWORD), ('heap', c.c_size_t),
                ('module', w.DWORD), ('threads', w.DWORD), ('parent', w.DWORD), ('priority', w.LONG),
                ('flags', w.DWORD), ('exe', w.WCHAR * 260)]


def api(name, result, *args):
    fn = getattr(kernel, name)
    fn.argtypes = args
    fn.restype = result
    return fn


def group(root):
    # Discard unrelated entries immediately. Only sample this test instance
    # and its descendants, including launchers, console hosts and workers.
    handle = snapshot(2, 0)
    if handle == w.HANDLE(-1).value:
        raise c.WinError(c.get_last_error())
    try:
        e = Entry()
        e.size = c.sizeof(e)
        children = {}
        valid = first(handle, c.byref(e))
        while valid:
            if e.exe.lower() in ('codavm.exe', 'conhost.exe', 'ffmpeg.exe', 'ffprobe.exe', 'coda-drive.exe'):
                children.setdefault(e.parent, []).append(e.pid)
            valid = advance(handle, c.byref(e))
        result = [root]
        for pid in result:
            result.extend(x for x in children.get(pid, []) if x not in result)
        return result
    finally:
        close(handle)


def measure(pid):
    handle = open_process(0x410, False, pid)
    if not handle:
        return None
    try:
        data = Counters()
        for size in (c.sizeof(data), 80):
            data.size = size
            if read(handle, c.byref(data), size):
                lower, upper, flags = c.c_size_t(), c.c_size_t(), w.DWORD()
                summary = f'{data.working/1e6:.1f}'
                if limits(handle, c.byref(lower), c.byref(upper), c.byref(flags)) and flags.value & 4:
                    summary += f'/{upper.value/1e6:.1f}'
                times = [c.c_uint64() for _ in range(4)]
                cpu = None
                if get_times(handle, *(c.byref(t) for t in times)):
                    cpu = (times[0].value, times[2].value + times[3].value)
                return data.working, data.privateWS if size > 80 else 0, summary, cpu, data.faults
        return None
    finally:
        close(handle)


def sample(root):
    processes = group(root.pid)
    values = [measure(pid) for pid in processes]
    if len(values) < 2 or any(not row for row in values):
        return None  # starting up or child has just exited, never count a partial group
    working = sum(row[0] for row in values)
    private = sum(row[1] for row in values) if all(row[1] for row in values) else None
    cpu = {(pid, row[3][0]): row[3][1] for pid, row in zip(processes, values) if row[3]}
    faults = values[1][4]
    return working, private, len(values), cpu, faults, ' '.join(row[2] for row in values)


def prepare(root, portable, jdk):
    with zipfile.ZipFile(portable) as archive:
        archive.extractall(root)
    # Only compile the offline test on this disposable copy. No classpath,
    # VM option or test-specific launch mode is added to the shipping program.
    source = Path(__file__).resolve().parent
    classes = root / 'audit-classes'
    classes.mkdir()
    entry = classes / 'Bootstrap.java'
    entry.write_text('''package coda.launcher;
        public final class Bootstrap {
            public static void main(String[] args) throws Exception {
                var path = java.nio.file.Path.of(System.getenv("CODA_AUDIT"), "bootstrap.txt");
                try (var out = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(path), true)) {
                    out.println("entered");
                    try {
                        Class.forName("PlaybackAudit").getMethod("main", String[].class).invoke(null, (Object)args);
                    } catch (Throwable t) {
                        t.printStackTrace(out);
                        throw t;
                    }
                }
            }
        }''', encoding='utf-8')
    subprocess.run([jdk / 'bin/javac.exe', '-encoding', 'UTF-8', '--release', '21', '-proc:none',
                    '-cp', str(root / 'app/*'), '-d', classes, source / 'WindowAudit.java',
                    source / 'PlaybackAudit.java', entry], check=True)
    entry.unlink()
    with zipfile.ZipFile(root / 'app/coda-launcher.jar', 'w') as jar:
        for path in classes.rglob('*.class'):
            jar.write(path, path.relative_to(classes).as_posix())


def report(scenario, samples, log):
    stages = {}
    gaps = {}
    for line in log.splitlines():
        if line.startswith('phase '):
            _, timestamp, phase, *_ = line.split()
            stages[phase] = int(timestamp)
            gaps[phase] = int(line.split('gaps=')[1].split()[0])
        elif line.startswith('renderer '):
            print(scenario, line, flush=True)
    if 'done' not in stages:
        raise RuntimeError('The playback test did not complete')
    print(scenario, 'restore to active (ms)', stages['active'] - stages['show'])
    maximum = 0
    phases = ['steady', 'switch', 'settled', 'worker', 'show']
    if args.sustained:
        phases = ['steady', *(f'wake{i}' for i in range(1, 9)), 'show']
    for start, end in [('player', 'hide'), *zip(phases, phases[1:])]:
        interval = [(at, v) for at, v in samples if stages[start] <= at < stages[end]]
        values = [v for _, v in interval]
        if len(values) < 10:
            raise RuntimeError(f'Insufficient samples in {start}')
        ws, private, count, cpu, faults, details = zip(*values)
        ticks = sum(b[k] - a[k] for a, b in zip(cpu, cpu[1:]) for k in a.keys() & b.keys())
        cpu_percent = ticks * .01 / (interval[-1][0] - interval[0][0])
        fault_rate = ((faults[-1] - faults[0]) & 0xffffffff) * 1000 / (interval[-1][0] - interval[0][0])
        if min(count) < 2 or max(count) < 3 or ((start == 'worker' or start.startswith('wake')) and max(count) < (6 if args.dual else 5)):
            raise RuntimeError(f'Incomplete process group in {start}')
        if start != 'player':
            maximum = max(maximum, max(ws))
        private_peak = f'{max(private)/1e6:.2f}' if all(private) else 'n/a'
        print(f'{scenario} {start:8} samples={len(values)} processes={min(count)}-{max(count)} '
              f'workingSetMB median={statistics.median(ws)/1e6:.2f} peak={max(ws)/1e6:.2f} '
              f'privateWorkingSetMB peak={private_peak} cpu(single core)={cpu_percent:.1f}% '
              f'faults/s={fault_rate:.0f} components(MB/cap)=[{details[ws.index(max(ws))]}]', flush=True)
    active = [v for at, v in samples if stages['active'] + 600 <= at < stages['done']]
    if active:
        print(scenario, 'restored', active[-1][-1], flush=True)
        if '/' in active[-1][-1]:
            raise AssertionError('A background limit remained after restore')
    if args.sustained and gaps['show'] != gaps['steady']:
        raise AssertionError('Buffer ran dry during sustained background playback')
    return maximum


def run(root, scenario):
    profile = root / scenario
    profile.mkdir()
    log = profile / 'stages.txt'
    env = dict(os.environ, LOCALAPPDATA=str(profile), CODA_AUDIT=str(profile), CODA_SCENARIO=scenario,
               CODA_AUDIT_DUAL='1' if args.dual else '0', CODA_AUDIT_SUSTAINED='1' if args.sustained else '0')
    samples = []
    with subprocess.Popen([root / 'Coda.exe'], env=env, cwd=root) as proc:
        try:
            started = time.monotonic()
            deadline = started + (390 if args.sustained else 150)
            last = None
            diagnostic = started + 15
            while proc.poll() is None:
                if log.exists():
                    text = log.read_text(encoding='utf-8', errors='replace')
                    if 'audit failed' in text:
                        raise RuntimeError('Playback assertion failed')
                    stage = [line for line in text.splitlines() if line.startswith("phase ")]
                    if stage and stage[-1] != last:
                        last = stage[-1]
                        print(scenario, last, flush=True)
                if time.monotonic() > deadline or (last is None and time.monotonic() > started + 55):
                    raise TimeoutError('Launcher timeout')
                row = sample(proc)
                if time.monotonic() > diagnostic:
                    print(scenario, 'components(MB/cap)', row[-1] if row else 'not available', flush=True)
                    diagnostic += 15
                if row:
                    samples.append((time.time_ns() // 1_000_000, row))
                time.sleep(.15)
            if proc.returncode:
                raise RuntimeError(f'Playback test exited with {proc.returncode}')
            for path in profile.rglob('*.log'):
                for line in path.read_text(encoding='utf-8', errors='replace').splitlines():
                    if 'desktop.background.' in line or 'desktop.surface.' in line:
                        print(line[:160])
            return report(scenario, samples, log.read_text(encoding='utf-8'))
        except BaseException:
            entry = profile / 'bootstrap.txt'
            print(entry.read_text(encoding='utf-8', errors='replace') if entry.exists() else 'Bootstrap never started')
            if log.exists():
                print(log.read_text(encoding='utf-8', errors='replace'))
            for path in profile.rglob('*.log'):
                for line in path.read_text(encoding='utf-8', errors='replace').splitlines()[-25:]:
                    if any(key in line.lower() for key in ('failed', 'error', 'background.', 'startup', 'uncaught')):
                        print(line[:200])
            for path in root.glob('hs_err_pid*.log'):
                print('\n'.join(path.read_text(encoding='utf-8', errors='replace').splitlines()[:12]))
            if proc.poll() is None:
                subprocess.run(['taskkill.exe', '/PID', str(proc.pid), '/T', '/F'], check=False)
            raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('portable', type=Path)
    parser.add_argument('--jdk', type=Path, default=Path(os.environ.get('JAVA_HOME_21_X64', os.environ.get('JAVA_HOME', '.'))))
    parser.add_argument('--maximum-mb', type=int, help='Fail if any measured background interval exceeds this value')
    parser.add_argument('--dual', action='store_true', help='Activate an offline LX source alongside the plugin')
    parser.add_argument('--sustained', action='store_true', help='Tray only: four minutes with automatic transitions and eight worker activations')
    args = parser.parse_args()
    if os.name != 'nt' or c.sizeof(c.c_void_p) != 8:
        parser.error('Use x64 Python on Windows')
    kernel = c.WinDLL('kernel32', use_last_error=True)
    read = api('K32GetProcessMemoryInfo', w.BOOL, w.HANDLE, c.POINTER(Counters), w.DWORD)
    limits = api('GetProcessWorkingSetSizeEx', w.BOOL, w.HANDLE, c.POINTER(c.c_size_t),
                 c.POINTER(c.c_size_t), c.POINTER(w.DWORD))
    open_process = api('OpenProcess', w.HANDLE, w.DWORD, w.BOOL, w.DWORD)
    get_times = api('GetProcessTimes', w.BOOL, w.HANDLE, *([c.POINTER(c.c_uint64)] * 4))
    close = api('CloseHandle', w.BOOL, w.HANDLE)
    snapshot = api('CreateToolhelp32Snapshot', w.HANDLE, w.DWORD, w.DWORD)
    first = api('Process32FirstW', w.BOOL, w.HANDLE, c.POINTER(Entry))
    advance = api('Process32NextW', w.BOOL, w.HANDLE, c.POINTER(Entry))
    with tempfile.TemporaryDirectory(prefix='coda-playback-') as directory:
        root = Path(directory)
        prepare(root, args.portable, args.jdk)
        peaks = [] if args.sustained else [run(root, 'minimize')]
        if (root / 'runtime/coda-desktop.jsa').is_file():
            check = subprocess.run([root / 'runtime/bin/CodaVM.exe', '-Xshare:on', '-XX:+UseG1GC',
                                    '-XX:+VerifySharedSpaces', '-XX:SharedArchiveFile=runtime\\coda-desktop.jsa',
                                    '-cp', 'app\\*', '-version'], cwd=root, timeout=20, capture_output=True)
            print('Class archive validation', check.returncode, flush=True)
            if check.returncode:
                print(check.stdout[:800], check.stderr[:400])
        peaks.append(run(root, 'tray'))
        if args.maximum_mb and max(peaks) > args.maximum_mb * 1_000_000:
            raise SystemExit('Playback working set target exceeded')
