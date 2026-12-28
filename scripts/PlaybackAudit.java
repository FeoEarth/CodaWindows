// SPDX-License-Identifier: AGPL-3.0-or-later
// Companion to windows-playback.py. Only use a disposable profile and test copy.
import coda.core.Song;
import coda.online.LxRegistry;
import coda.playback.Output;
import coda.plugins.HttpMode;
import coda.plugins.LxAccessMode;
import coda.plugins.LxChoice;
import coda.plugins.LxReview;
import coda.plugins.PluginGrants;
import coda.plugins.PluginHost;
import coda.plugins.PluginImport;
import coda.ui.CommandsKt;
import coda.ui.PlayerPanel;
import coda.ui.Session;
import java.awt.Frame;
import java.awt.Robot;
import java.awt.event.KeyEvent;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.imageio.ImageIO;

public final class PlaybackAudit {
    // Use the same output seam as the audio tests. The real FFmpeg process,
    // timeline, mixer, lyrics, playback queue and plugin process remain active.
    static final class ClockedOutput implements Output {
        private int queued;
        private long last;
        private boolean playing;
        private boolean awaitingConsumption;
        static volatile long startedAt;
        static volatile long consumedAt;
        static volatile int gaps;
        static volatile long gapAt;
        static volatile int longestGap;
        public int getCapacity() { return coda.playback.OutputKt.BACKGROUND_RESERVE_FRAMES; }
        public int pending() {
            long now = System.nanoTime();
            if (playing) {
                int elapsed = (int)((now - last) * 48 / 1_000_000);
                if (awaitingConsumption && queued > 0 && elapsed > 0) {
                    consumedAt = now;
                    awaitingConsumption = false;
                }
                if (queued > 0 && elapsed > queued) {
                    gaps++;
                    int gap = (elapsed - queued + 47) / 48;
                    if (gap > longestGap) {
                        longestGap = gap;
                        gapAt = System.currentTimeMillis();
                    }
                }
                queued = Math.max(0, queued - elapsed);
            }
            last = now;
            return queued;
        }
        public void write(float[] pcm, int count) { queued += count; }
        public void play(boolean value) {
            last = System.nanoTime();
            if (value && !playing) {
                startedAt = last;
                awaitingConsumption = true;
            }
            playing = value;
        }
        public void close() {}
    }

    private static final boolean sustained = "1".equals(System.getenv("CODA_AUDIT_SUSTAINED"));
    private static final boolean linux = "Linux".equals(System.getProperty("os.name"));

    private static List<Song> tracks(Path profile) throws Exception {
        var album = Files.createDirectories(profile.resolve("data/library/covers")).resolve("audit.jpg");
        var image = new BufferedImage(1000, 1000, BufferedImage.TYPE_INT_RGB);
        for (int y=0; y<1000; y++) for (int x=0; x<1000; x++)
            image.setRGB(x,y, ((255*x/1000)<<16) | ((255*y/1000)<<8) | ((x+y)/8));
        if (!ImageIO.write(image, "jpg", album.toFile())) throw new AssertionError();
        int rate = 8000, bytes = 90 * rate * 2;
        var wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(bytes + 36).putInt(0x45564157)
            .putInt(0x20746d66).putInt(16).putShort((short)1).putShort((short)1)
            .putInt(rate).putInt(rate * 2).putShort((short)2).putShort((short)16)
            .putInt(0x61746164).putInt(bytes);
        for (int i=0; i<bytes/2; i++) wav.putShort((short)(Math.sin(i * .25) * 5000));
        var songs = new ArrayList<Song>();
        var lines = new StringBuilder();
        for (int i=0; i<30; i++) lines.append("[%02d:%02d.00]下一站就到家 %d%n".formatted(i/20,i*3%60,i));
        // Leave a fourth song in the queue. On a slow machine the third can
        // finish while the desktop is restoring after four minutes of playback.
        var titles = new ArrayList<>(List.of("清晨的站台", "沿河慢行", "归途"));
        if (sustained) titles.add("灯火");
        for (String title : titles) {
            Path file = Files.write(profile.resolve(title + ".wav"), wav.array());
            Files.writeString(profile.resolve(title + ".lrc"), lines);
            songs.add(new Song("local","test-" + songs.size(),title,"离线测试","城市漫步",
                90000L,album.toString(),file.toString(),null,"song","",""));
        }
        return songs;
    }

    private static void mark(PrintWriter out, String stage, Session s) {
        var p = s.getPlayer().getState().getValue();
        out.printf("phase %d %s position=%d playing=%b gaps=%d longestMs=%d gapAt=%d%n",
            System.currentTimeMillis(), stage, p.getPositionMs(), p.getPlaying(), ClockedOutput.gaps,
            ClockedOutput.longestGap, ClockedOutput.gapAt);
        if (linux) {
            var usage = coda.DesktopMemory.Companion.capture(false);
            out.printf("memory %s mainMiB=%s heapMiB=%d committedMiB=%d workers=%d workersMiB=%s decoders=%d decodersMiB=%s totalMiB=%s%n",
                stage,usage.getMainMiB(),usage.getHeapMiB(),usage.getCommittedMiB(),usage.getWorkerCount(),
                usage.getWorkersMiB(),usage.getDecoderCount(),usage.getDecodersMiB(),usage.getTotalMiB());
            out.println("heap " + stage + " " + RestoreOptions.read());
        }
    }

    private record RestoreOptions(long minimum, long maximum, long softMiB, long periodicMs) {
        static RestoreOptions read() {
            var vm = java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            return new RestoreOptions(Long.parseLong(vm.getVMOption("MinHeapFreeRatio").getValue()),
                Long.parseLong(vm.getVMOption("MaxHeapFreeRatio").getValue()),
                Long.parseLong(vm.getVMOption("SoftMaxHeapSize").getValue()) >> 20,
                Long.parseLong(vm.getVMOption("G1PeriodicGCInterval").getValue()));
        }
    }

    private static void checkPausedRelease(Frame f, Session s, PrintWriter out, RestoreOptions foreground) throws Exception {
        var player = s.getPlayer();
        player.pause();
        WindowAudit.awaitState(f,out,"pause",ignored -> !player.getState().getValue().getPlaying());
        long position = player.getState().getValue().getPositionMs();
        WindowAudit.edt(() -> { f.setExtendedState(Frame.ICONIFIED); return null; });
        WindowAudit.awaitState(f,out,"background pause",Session::getBackground);
        Thread.sleep(14200);
        mark(out,"parked",s);
        var usage = coda.DesktopMemory.Companion.capture(false);
        if (usage.getDecoderCount() != 0 || usage.getWorkerCount() != 0 || RestoreOptions.read().softMiB >= foreground.softMiB)
            throw new AssertionError("Idle resources or heap budget not released");
        if (player.getState().getValue().getPositionMs() != position)
            throw new AssertionError("Paused playback advanced");
        WindowAudit.edt(() -> { f.setExtendedState(Frame.NORMAL); f.toFront(); return null; });
        WindowAudit.awaitState(f,out,"foreground budget",state -> !state.getBackground()
            && !state.getReleaseHiddenUi() && foreground.equals(RestoreOptions.read()));
        long begin = System.nanoTime();
        player.resume();
        WindowAudit.awaitState(f,out,"resume from parked decoder",ignored -> {
            var p = player.getState().getValue();
            return p.getPlaying() && !p.getLoading() && p.getPositionMs() > position && p.getError() == null;
        });
        // State polling can trail the simulated device by a full UI wait.
        long start = ClockedOutput.startedAt, consumed = ClockedOutput.consumedAt;
        if (start < begin || consumed < start) throw new AssertionError("Missing new playback clock");
        out.printf(java.util.Locale.ROOT, "resume simulatedStartMs=%.2f simulatedConsumptionMs=%.2f observedMs=%.2f%n",
            (start-begin)/1e6, (consumed-begin)/1e6, (System.nanoTime()-begin)/1e6);
        mark(out,"resumed",s);
    }

    // Exercise both script engines without fetching any audio from the network.
    // A returned URL is only compared in memory. Playback uses the local WAVs.
    private static Runnable installSource(Session s) throws Exception {
        var owner = coda.Client.class.getDeclaredField("lx");
        owner.setAccessible(true);
        var lx = (LxRegistry)owner.get(s.getApp());
        var review = LxRegistry.class.getDeclaredField("reviewScript");
        review.setAccessible(true);
        review.set(lx,(kotlin.jvm.functions.Function1<LxReview,LxChoice>)(request -> {
            if (!Set.of("http://audio.example.org").equals(request.getHttpOrigins()))
                throw new AssertionError("Unexpected HTTP origin");
            return new LxChoice(Set.of(), false, false, LxAccessMode.Strict, false, false, false, HttpMode.Ask, true);
        }));
        lx.install("""
            // @name OfflineTest
            lx.on('request', async ()=>'http://audio.example.org/music');
            lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}});
            """,null,true);
        var song = new Song("kw","kw-test","Test");
        var selection = lx.tiers(song).getFirst().getSelection();
        return () -> {
            if (!"http://audio.example.org/music".equals(lx.resolve(song, selection, false)))
                throw new AssertionError("Missing LX response");
        };
    }

    private static void audit(Path profile, PrintWriter out, boolean tray) throws Exception {
        out.println("waiting for window");
        Frame f = WindowAudit.awaitWindow();
        out.println("window located");
        WindowAudit.awaitState(f,out,"home",Session::getOnboarded);
        var s = WindowAudit.edt(() -> CommandsKt.getSessions().get(f));
        var foreground = linux ? RestoreOptions.read() : null;
        mark(out,"ready",s);
        out.println("renderer " + WindowAudit.edt(() -> s.getGraphics().getRenderer()));
        out.println("renderer software-adapter=" + WindowAudit.edt(() -> {
            var layer = coda.ui.BackgroundSurfaceKt.mainLayer((javax.swing.JFrame)f);
            if (layer == null) return "unknown";
            return Boolean.toString(layer.getRenderInfo().contains("Microsoft Basic Render Driver"));
        }));
        var factory = coda.playback.DesktopPlayer.class.getDeclaredField("outputFactory");
        factory.setAccessible(true);
        factory.set(s.getPlayer(), (kotlin.jvm.functions.Function0<Output>)ClockedOutput::new);
        var owner = coda.Client.class.getDeclaredField("host");
        owner.setAccessible(true);
        var host = (PluginHost)owner.get(s.getApp());
        // No URLs, permissions or connections. Exercise the production worker
        // for both initial load and a second registration from the background.
        try (var src = Files.newInputStream(Path.of(WindowAudit.examples(profile)[0]))) {
            var pack = (PluginImport.Bundle)host.getPackages().inspect(src, "audit.codaplug", null);
            host.install(pack.getStaged(), new PluginGrants(), true, null);
            host.registration("review-dawn", "", null);
        }
        boolean dual = "1".equals(System.getenv("CODA_AUDIT_DUAL"));
        Runnable source = dual ? installSource(s) : () -> {};
        source.run();
        var player = s.getPlayer();
        var songs = tracks(profile);
        player.play(songs,0);
        WindowAudit.awaitState(f,out,"decoded audio",ignored -> player.getState().getValue().getPositionMs() >= 650);
        WindowAudit.edt(() -> { s.setOverlay(true); s.setFull(true); s.setPanel(PlayerPanel.Lyrics); return null; });
        Thread.sleep(2200);
        mark(out,"player",s);
        Thread.sleep(4900);
        mark(out,"hide",s);
        WindowAudit.edt(() -> {
            if (tray) f.dispatchEvent(new WindowEvent(f, WindowEvent.WINDOW_CLOSING));
            else f.setExtendedState(Frame.ICONIFIED);
            return null;
        });
        WindowAudit.awaitState(f,out,"hidden",Session::getBackground);
        Thread.sleep(10000);
        if (tray && WindowAudit.edt(f::isVisible)) throw new AssertionError("Tray hide was ignored");
        mark(out,"steady",s);
        int steadyGaps = ClockedOutput.gaps;
        if (sustained) {
            observeTransitions(out, s, host, source);
        } else {
            long pos = player.getState().getValue().getPositionMs();
            Thread.sleep(12000);
            if (player.getState().getValue().getPositionMs() - pos < 11000) throw new AssertionError("Stalled playback");
            mark(out,"switch",s);
            for (int i=1; i<=7; i++) {
                Song next = songs.get(i%3);
                player.play(songs,i%3);
                Thread.sleep(2800);
                var p = player.getState().getValue();
                if (!next.equals(p.getSong()) || !p.getPlaying() || p.getError()!=null || p.getPositionMs()<500)
                    throw new AssertionError("Transition " + i);
            }
            mark(out,"settled",s);
            Thread.sleep(6000);
            mark(out,"worker",s);
            host.registration("review-dawn", "", null);
            source.run();
            Thread.sleep(4500);
        }
        mark(out,"show",s);
        try (var peer = new coda.system.SingleInstance(profile.resolve("data"))) {
            if (peer.start(List.of(), ignored -> kotlin.Unit.INSTANCE)) throw new AssertionError("Missing primary");
        }
        WindowAudit.awaitState(f,out,"restored",state -> !state.getBackground() && f.isShowing() &&
            state.getOverlay() && state.getFull() && state.getPanel()==PlayerPanel.Lyrics && f.isFocused());
        mark(out,"active",s);
        Thread.sleep(900);
        WindowAudit.press(f,new Robot(),KeyEvent.VK_U,true);
        WindowAudit.awaitState(f,out,"queue shortcut",state -> state.getPanel()==PlayerPanel.Queue);
        Thread.sleep(1200);
        if (!player.getState().getValue().getPlaying()) throw new AssertionError("Playback stopped");
        mark(out,"done",s);
        if (linux) {
            if (!foreground.equals(RestoreOptions.read())) throw new AssertionError("Heap policy not restored");
            if (sustained && ClockedOutput.gaps != steadyGaps) throw new AssertionError("Background buffer underrun");
            if (!sustained && !Boolean.getBoolean("coda.audit.baseline")) checkPausedRelease(f,s,out,foreground);
        }
        WindowAudit.edt(() -> {
            s.getPrefs().putBoolean("minimizeToTray",false);
            f.dispatchEvent(new WindowEvent(f, WindowEvent.WINDOW_CLOSING));
            return null;
        });
    }

    private static void observeTransitions(PrintWriter out, Session s, PluginHost host, Runnable source) throws Exception {
        var player = s.getPlayer();
        var previous = player.getState().getValue();
        int changes = 0;
        for (int i=1; i<=24; i++) {
            Thread.sleep(10000);
            var current = player.getState().getValue();
            if (!current.getPlaying() || current.getError() != null || current.getSong() == null)
                throw new AssertionError("Playback interrupted at " + i);
            if (!current.getSong().equals(previous.getSong())) {
                mark(out,"changed" + ++changes,s);
            } else if (current.getPositionMs() - previous.getPositionMs() < 9100) {
                throw new AssertionError("No progress at " + i);
            }
            previous = current;
            if (i % 3 == 0) {
                mark(out,"wake" + i/3,s);
                host.registration("review-dawn", "", null);
                source.run();
            }
        }
        if (changes < 2) throw new AssertionError("Missing natural transitions");
        Thread.sleep(3500);
    }

    public static void main(String[] args) throws Exception {
        if (linux && (System.getenv("DISPLAY") == null ||
                !System.getenv("DISPLAY").equals(System.getenv("CODA_DISPOSABLE_X11"))))
            throw new IllegalStateException("A disposable X11 desktop is required");
        Path out = Path.of(System.getenv("CODA_AUDIT")).toAbsolutePath();
        if (!out.equals(Path.of(System.getenv("LOCALAPPDATA")).toAbsolutePath()))
            throw new IllegalArgumentException("Isolated data directory required");
        boolean tray = "tray".equals(System.getenv("CODA_SCENARIO"));
        var log = new PrintWriter(Files.newBufferedWriter(out.resolve("stages.txt")),true);
        log.println("configuring");
        Path profile = Files.createDirectory(out.resolve("profile"));
        var prefs = WindowAudit.isolatedPreferences(profile);
        prefs.putInt("width", 1200);
        prefs.putInt("height", 780);
        prefs.putBoolean("minimizeToTray",tray);
        prefs.putBoolean("hotkeys",false);
        prefs.putBoolean("updates.automatic",false);
        prefs.putInt("disclaimer.acceptedVersion",1);
        prefs.putBoolean("onboarding.completed",true);
        System.setProperty("coda.home",Path.of("").toAbsolutePath().toString());
        System.setProperty("sun.java2d.uiScale",tray ? "2" : "1");
        log.println("configured");
        Thread.ofPlatform().daemon().name("audit").start(() -> {
            try { audit(profile,log,tray); }
            catch (Throwable error) {
                log.println("audit failed");
                error.printStackTrace(log);
                log.close();
                Runtime.getRuntime().halt(2);
            }
        });
        if (linux) {
            // This fixture lives only in test classes, outside the Windows distribution.
            Class.forName("coda.playback.PlaybackWindowFixture").getMethod("run").invoke(null);
        } else coda.MainKt.main(new String[0]);
    }
}
