#!/usr/bin/env python3
"""Exercise the Linux build of the release media tools with independent fixtures."""
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import math
from pathlib import Path
from struct import iter_unpack, unpack_from
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread


def run(*args):
    return subprocess.check_output(args, timeout=30)


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def decode(source, online=False, cpu_flags=None):
    flags = [] if cpu_flags is None else ['-cpuflags', cpu_flags]
    pcm = run(bin_dir/'ffmpeg', '-nostdin', '-v', 'error', '-xerror', '-threads', '1',
              *flags,
              '-protocol_whitelist', 'http,tcp' if online else 'file',
              '-format_whitelist', 'mp3,wav,aac,flac,ogg,mov,mp4,m4a,matroska,webm',
              '-i', source, '-map', '0:a:0', '-vn', '-sn', '-dn', '-threads', '1',
              '-ar', '48000', '-ac', '2', '-f', 'f32le', 'pipe:1')
    check(44000 < len(pcm)/8 < 53000, f'Unexpected PCM length: {len(pcm)}')
    samples = [s for s, in iter_unpack('<f', pcm)]
    check(all(map(math.isfinite, samples)) and .03 < max(map(abs, samples)) < 1, 'Bad PCM samples')
    return samples


def direct(root, suffix, codec, rate, channels, bits):
    # Include the low bits a conversion through Float32 would lose at full scale.
    half = 1 << (bits - 1)
    values = [-half, -half + 1, -half + 3, -1, 0, 1, half - 1, half - 2, half - 3]
    values += [(i * 1103515245 + 12345) % (2 * half) - half for i in range(12289 * channels - len(values))]
    raw = root / 'direct.raw'
    raw.write_bytes(b''.join(v.to_bytes(bits // 8, 'little', signed=True) for v in values))
    source = root / f'direct-{bits}-{rate}.{suffix}'
    run('ffmpeg', '-v', 'error', '-nostdin', '-f', f's{bits}le', '-ar', str(rate),
        '-ac', str(channels), '-i', raw, '-c:a', codec, source)
    wav = run(bin_dir/'ffmpeg', '-nostdin', '-v', 'error', '-xerror', '-threads', '1',
              '-protocol_whitelist', 'file', '-reinit_filter', '0', '-i', source, '-map', '0:a:0',
              '-vn', '-sn', '-dn', '-threads', '1', '-map_metadata', '-1', '-bitexact',
              '-c:a', 'pcm_f64le', '-f', 'wav', 'pipe:1')
    size, tag = unpack_from('<IH', wav, 16)
    data = 20 + size
    check(wav[:16] == b'RIFF\xff\xff\xff\xffWAVEfmt ' and wav[data:data+8] == b'data\xff\xff\xff\xff',
          'Unexpected direct pipe header')
    check(unpack_from('<HIIHH', wav, 22) == (channels, rate, rate * channels * 8, channels * 8, 64),
          'Wrong direct rate, channel count or sample width')
    if size == 40:
        check(tag == 0xfffe and unpack_from('<HHII', wav, 36) == (22, 64, {1: 4, 2: 3, 6: 0x3f}[channels], 3),
              'Wrong channel layout or subformat')
    else:
        check(size in (16, 18) and tag == 3 and channels <= 2, 'Unexpected legacy format')
    check(len(wav) == data + 8 + len(values) * 8, 'Direct frame count changed')
    check(all(v == f * half for v, (f,) in zip(values, iter_unpack('<d', wav[data+8:]))),
          f'{codec}: significant PCM bits changed')
    print(f'{codec} {rate} Hz {bits} bit {channels} ch, all {len(values)} samples exact')


def changing_rate(root):
    # Recreating the filter graph could silently resample the second segment
    # back to the first header. The release decoder must stop at that boundary.
    source = root / 'changing-rate.aac'
    source.write_bytes(b''.join(
        run('ffmpeg', '-v', 'error', '-nostdin', '-f', 'lavfi', '-i',
            f'sine=frequency=406:sample_rate={rate}:duration=0.7', '-ac', '2', '-c:a', 'aac', '-f', 'adts', 'pipe:1')
        for rate in (44100, 48000)))
    decoded = subprocess.run([bin_dir/'ffmpeg', '-nostdin', '-v', 'error', '-xerror', '-threads', '1',
                              '-protocol_whitelist', 'file', '-reinit_filter', '0', '-i', source, '-map', '0:a:0',
                              '-vn', '-sn', '-dn', '-threads', '1', '-map_metadata', '-1', '-bitexact',
                              '-c:a', 'pcm_f64le', '-f', 'wav', 'pipe:1'], capture_output=True, timeout=30)
    check(decoded.returncode > 0 and decoded.stdout.startswith(b'RIFF') and
          unpack_from('<I', decoded.stdout, 24)[0] == 44100 and
          44100 * 16 * .6 < len(decoded.stdout) < 44100 * 16 * .8,
          'Direct mode must stop on a mid-stream rate change')
    print('AAC 44100 to 48000 Hz format change stopped without resampling')


bin_dir = Path(sys.argv[1]).resolve()
with TemporaryDirectory() as tmp:
    root = Path(tmp)
    direct(root, 'wav', 'pcm_s16le', 44100, 1, 16)
    direct(root, 'wav', 'pcm_s24le', 48000, 6, 24)
    direct(root, 'wav', 'pcm_s32le', 192000, 2, 32)
    direct(root, 'm4a', 'alac', 88200, 2, 24)
    direct(root, 'flac', 'flac', 96000, 2, 24)
    changing_rate(root)
    fixtures = {
        'wav': (), 'mp3': (), 'flac': (), 'm4a': (), 'ogg': (), 'opus': (),
        'alac.m4a': ('-c:a', 'alac'), '96k.flac': ('-ar', '96000', '-sample_fmt', 's32'),
    }
    for name, options in fixtures.items():
        sample = root / ('音 乐.' + name)
        # Only the distribution ffmpeg from PATH generates fixtures.
        run('ffmpeg', '-loglevel', 'error', '-f', 'lavfi', '-i', 'sine=frequency=330:duration=1',
            '-metadata', 'title=Coda', *options, sample)
        probe = json.loads(run(bin_dir/'ffprobe', '-v', 'error', '-protocol_whitelist', 'file',
                               '-format_whitelist', 'mp3,flac,ogg,wav,mov,asf,aac,ape,wv,dsf,aiff,matroska,tta,mpc,ac3,caf,tak',
                               '-show_entries', 'format=format_name,duration:format_tags=title:stream=codec_type,codec_name,sample_rate',
                               '-of', 'json', '-i', sample))
        check(probe['streams'][0]['codec_type'] == 'audio', 'No audio stream')
        if sample.suffix == '.flac':
            check(probe['format']['tags']['title'] == 'Coda', 'Missing FLAC title')
        if name == '96k.flac':
            check(probe['streams'][0]['sample_rate'] == '96000', 'Wrong FLAC sample rate')
        if name == 'alac.m4a':
            check(probe['streams'][0]['codec_name'] == 'alac', 'Missing ALAC stream')
        actual = decode(sample)
        baseline = decode(sample, cpu_flags='0')
        check(len(actual) == len(baseline), f'{name}: CPU dispatch changed frame count')
        # Allow floating-point rounding in optimized decoders and resamplers.
        error = max(abs(a - b) for a, b in zip(actual, baseline))
        check(error < 1e-5, f'{name}: CPU dispatch changed PCM by {error}')
        print(name, 'probe + stereo float PCM + CPU dispatch OK')

    cover = root/'cover.mp3'
    run('ffmpeg', '-v', 'error', '-i', root/'音 乐.mp3', '-f', 'lavfi', '-i', 'color=blue:s=180x180',
        '-map', '0:a', '-map', '1:v', '-frames:v', '1', '-threads', '1',
        '-c:a', 'copy', '-c:v', 'png', '-disposition:v', 'attached_pic', cover)
    picture = run(bin_dir/'ffmpeg', '-v', 'error', '-protocol_whitelist', 'file', '-i', cover,
                  '-map', '0:v:0', '-frames:v', '1', '-vf', 'scale=720:720:force_original_aspect_ratio=decrease',
                  '-c:v', 'mjpeg', '-q:v', '3', '-f', 'image2pipe', 'pipe:1')
    check(picture[:2] == b'\xff\xd8' and picture[-2:] == b'\xff\xd9', 'Bad JPEG')
    print('Embedded PNG to scaled JPEG OK')
    (root/'音 乐.mp3').rename(root/'audio.mp3')
    with ThreadingHTTPServer(('127.0.0.1', 0), partial(SimpleHTTPRequestHandler, directory=tmp)) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            decode(f'http://127.0.0.1:{server.server_port}/audio.mp3', True)
            print('Loopback HTTP to PCM OK')
        finally:
            server.shutdown()
            worker.join()
