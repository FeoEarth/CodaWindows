// SPDX-License-Identifier: AGPL-3.0-or-later
// Manual Windows check. No profile, media, network or saved system changes.
// Always submit zero-valued samples. Exclusive use must be explicitly selected.
import coda.playback.OutputMode;
import coda.playback.PcmEncoding;
import coda.playback.PcmFormat;
import coda.playback.UnsupportedAudio;
import coda.playback.WindowsOutput;

public final class WasapiAudit {
    private static void play(OutputMode mode, PcmFormat wanted) throws Exception {
        try (var sink = new WindowsOutput(null, mode, wanted)) {
            var actual = sink.getFormat();
            if (sink.getActiveEndpoint().isBlank()) throw new AssertionError("Missing active endpoint");
            if (actual.getRate() != wanted.getRate() || actual.getChannels() != wanted.getChannels()
                    || actual.getMask() != wanted.getMask() || !wanted.encodings(mode).contains(actual.getEncoding()))
                throw new AssertionError("Unexpected device format " + actual.getLabel());
            int quantum = actual.getRate() / 100;
            int frames = Math.min(sink.getCapacity(), quantum * 6);
            if (frames <= 0 || sink.pending() != 0) throw new AssertionError("Nonempty device at open");
            var raw = new byte[quantum * actual.getStride()];
            var pcm = new float[quantum * 2];
            for (int at = 0; at < frames; at += quantum) {
                int count = Math.min(quantum, frames - at);
                if (mode == OutputMode.Direct) sink.writeDirect(raw, count);
                else sink.write(pcm, count);
            }
            int queued = sink.pending();
            if (queued <= 0 || queued > sink.getCapacity()) throw new AssertionError("Missing padding");
            sink.play(true);
            long start = System.nanoTime();
            while (sink.pending() != 0) {
                if (System.nanoTime() - start > 3_000_000_000L) throw new AssertionError("Device stalled");
                Thread.sleep(2);
            }
            long drained = System.nanoTime() - start;
            sink.play(false);
            System.out.printf(java.util.Locale.ROOT,
                "PASS %s requested=%s opened=%s capacityFrames=%d capacityMs=%.2f submitted=%d queued=%d drainMs=%.2f%n",
                mode, wanted.getLabel(), actual.getLabel(), sink.getCapacity(),
                sink.getCapacity() * 1000.0 / actual.getRate(), frames, queued, drained / 1_000_000.0);
        }
    }

    private static boolean exclusive(OutputMode mode, PcmFormat wanted) throws Exception {
        try {
            play(mode, wanted);
            return true;
        } catch (UnsupportedAudio unavailable) {
            System.out.printf("UNAVAILABLE %s requested=%s %s%n", mode, wanted.getLabel(), unavailable.getHint());
            return false;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !(args[0].equals("--shared") || args[0].equals("--exclusive")))
            throw new IllegalArgumentException("Choose --shared or --exclusive for the default output device");
        if (!System.getProperty("os.name").startsWith("Windows")) throw new IllegalStateException("Requires Windows");
        var mixer = new PcmFormat(48000,2,3,PcmEncoding.Float32);
        play(OutputMode.Standard, mixer);
        if (args[0].equals("--shared")) return;
        boolean dsp = exclusive(OutputMode.Exclusive, mixer);
        int available = 0;
        for (int rate : new int[]{44100,48000,88200,96000,176400,192000}) {
            for (var encoding : new PcmEncoding[]{PcmEncoding.Pcm16,PcmEncoding.Pcm24,PcmEncoding.Pcm32,PcmEncoding.Float32}) {
                if (exclusive(OutputMode.Direct,new PcmFormat(rate,2,3,encoding))) available++;
            }
        }
        // The device should be open to other applications again after close.
        play(OutputMode.Standard, mixer);
        System.out.println("Exclusive DSP=" + dsp + " direct formats=" + available + "/24");
        if (!dsp || available == 0) throw new AssertionError("Exclusive support was not demonstrated on this device");
    }
}
