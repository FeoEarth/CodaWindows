// SPDX-License-Identifier: AGPL-3.0-or-later
// Observe both JVM settings and a changed cover actually painted after restore.
// Disposable Linux X11 only. All media and preferences belong to this run.
import coda.core.Song;
import coda.ui.*;
import com.sun.management.HotSpotDiagnosticMXBean;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import javax.swing.JFrame;

public final class RestoreWindowAudit {
    private static final HotSpotDiagnosticMXBean vm =
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
    private static final int[] COLORS = {0x33e464,0x6132dc};
    private static final long MIB = 1024 * 1024;

    record Heap(long minimum, long maximum, long soft, long periodicMs) {
        static long read(String key) { return Long.parseLong(vm.getVMOption(key).getValue()); }
        static Heap sample() {
            return new Heap(read("MinHeapFreeRatio"),read("MaxHeapFreeRatio"),read("SoftMaxHeapSize"),
                read("G1PeriodicGCInterval"));
        }
    }

    private static Song artwork(Song track, int n) throws Exception {
        var dir = Files.createDirectories(Path.of(System.getProperty("coda.data"),"library","covers"));
        var file = dir.resolve("restore-" + n + ".jpg").toFile();
        var image = new BufferedImage(960,960,BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        g.setColor(new Color(COLORS[n]));
        g.fillRect(0,0,960,960);
        g.dispose();
        if (!ImageIO.write(image,"jpg",file)) throw new IllegalStateException("no JPEG writer");
        return new Song("local",track.getId(),track.getTitle(),track.getArtist(),track.getAlbum(),
            track.getDurationMs(),file.toString(),track.getPath(),null,"song","","");
    }

    private static boolean matches(Color actual, int expected) {
        var wanted = new Color(expected);
        return Math.abs(actual.getRed()-wanted.getRed()) < 10 && Math.abs(actual.getGreen()-wanted.getGreen()) < 10
            && Math.abs(actual.getBlue()-wanted.getBlue()) < 10;
    }

    private static Point locate(Robot probe, Rectangle bounds) {
        var img = probe.createScreenCapture(bounds);
        for (int y = img.getHeight()-100; y < img.getHeight()-6; y++) {
            for (int x = 8; x < img.getWidth()-8; x++) {
                if (matches(new Color(img.getRGB(x,y)),COLORS[0]) &&
                    matches(new Color(img.getRGB(x+6,y+5)),COLORS[0]))
                    return new Point(bounds.x+x+3,bounds.y+y+2);
            }
        }
        throw new AssertionError("initial cover not visible");
    }

    private static void inspect(Path profile, Path out, PrintWriter log, boolean baseline) throws Exception {
        var f = (JFrame)WindowAudit.awaitWindow();
        WindowAudit.awaitState(f,log,"home",s -> s.getRoute().getPage() == Page.Home);
        var s = WindowAudit.edt(() -> CommandsKt.getSessions().get(f));
        WindowAudit.edt(() -> { f.setBounds(100,80,1200,780); return null; });
        var tracks = WindowAudit.tracks(profile);
        var songs = List.of(artwork(tracks.get(0),0),artwork(tracks.get(1),1));
        s.getPlayer().enqueue(List.of(songs.getFirst()),false);
        WindowAudit.awaitState(f,log,"first cover",state -> songs.getFirst().equals(state.getPlayerDisplay().getSong()));
        var probe = new Robot();
        probe.mouseMove(12,12);
        Thread.sleep(1700);
        WindowAudit.capture(f,out,"initial",log);
        var point = locate(probe,WindowAudit.edt(f::getBounds));
        var foreground = Heap.sample();
        int original = WindowAudit.edt(f::getExtendedState);
        var layer = WindowAudit.edt(() -> BackgroundSurfaceKt.mainLayer(f));
        log.println("foreground " + foreground);
        var current = Runtime.getRuntime();
        for (int round = 1; round <= 6; round++) {
            WindowAudit.edt(() -> { f.setExtendedState(original | Frame.ICONIFIED); return null; });
            WindowAudit.awaitState(f,log,"minimized",Session::getBackground);
            Thread.sleep(5300);
            int index = round % 2;
            var song = songs.get(index);
            s.getPlayer().clear();
            s.getPlayer().enqueue(List.of(song),false);
            WindowAudit.awaitState(f,log,"hidden track change",state -> state.getReleaseHiddenUi()
                && layer.getWidth() == 1 && song.equals(state.getPlayerDisplay().getSong()));
            Thread.sleep(2400);
            var heap = Heap.sample();
            if (!baseline && (heap.soft() >= foreground.soft() || heap.maximum() >= foreground.maximum()))
                throw new AssertionError("heap unchanged " + heap);
            var ready = WindowAudit.edt(() -> {
                if (!baseline && s.getCompactWindow()) throw new AssertionError("parked scene switched to compact");
                var cache = s.getArt();
                var key = ArtKt.artworkKey(song,cache.getGeneration(),192,256);
                return cache.get(key) != null;
            });
            if (!baseline && !ready) throw new AssertionError("current local cover not warmed");
            var rss = Files.readAllLines(Path.of("/proc/self/status")).stream()
                .filter(line -> line.startsWith("VmRSS:")).findFirst().orElseThrow().replaceAll("[^0-9]","");
            long committed = current.totalMemory(), used = committed-current.freeMemory();
            if (matches(probe.getPixelColor(point.x,point.y),COLORS[index]))
                throw new AssertionError("unexpected hidden image");
            // Sample the screen independently. A synchronous query on the
            // event thread can wait behind another frame after pixels appear.
            var visible = new AtomicLong();
            long begin = System.nanoTime();
            var clock = WindowAudit.edt(() -> {
                f.setExtendedState(original);
                f.toFront();
                var timer = new javax.swing.Timer(4,event -> {
                    if (!s.getBackground() && !s.getReleaseHiddenUi() && layer.isShowing() && layer.getWidth() > 1) {
                        visible.compareAndSet(0,System.nanoTime()-begin);
                        ((javax.swing.Timer)event.getSource()).stop();
                    }
                });
                timer.start();
                return timer;
            });
            long painted = 0;
            while (System.nanoTime()-begin < 5_000_000_000L) {
                if (matches(probe.getPixelColor(point.x,point.y),COLORS[index])) {
                    painted = System.nanoTime()-begin;
                    break;
                }
                Thread.sleep(2);
            }
            if (painted == 0) {
                WindowAudit.capture(f,out,"failure",log);
                throw new AssertionError("new cover was not painted");
            }
            Thread.sleep(700);
            WindowAudit.edt(() -> { clock.stop(); return null; });
            if (visible.get() == 0) throw new AssertionError("surface still parked");
            if (!foreground.equals(Heap.sample())) throw new AssertionError("heap policy not restored");
            if (s.getPlayer().getState().getValue().getPlaying()) throw new AssertionError("unexpected playback");
            log.printf(Locale.ROOT,"round=%d ready=%b hiddenUsedMiB=%.2f hiddenCommitMiB=%.2f hiddenRSSKiB=%s " +
                "heapLimitMiB=%d min=%d max=%d visibleMs=%.2f newCoverMs=%.2f%n",round,ready,
                used/(double)MIB,committed/(double)MIB,rss,heap.soft()/MIB,heap.minimum(),heap.maximum(),
                visible.get()/1e6,painted/1e6);
            if (round == 1) WindowAudit.capture(f,out,"changed",log);
        }
        // A brief hide must not trigger a trim or a late settings write.
        WindowAudit.edt(() -> { f.setExtendedState(original | Frame.ICONIFIED); return null; });
        WindowAudit.awaitState(f,log,"short minimize",Session::getBackground);
        Thread.sleep(500);
        if (!foreground.equals(Heap.sample())) throw new AssertionError("early trim");
        WindowAudit.edt(() -> { f.setExtendedState(original); f.toFront(); return null; });
        WindowAudit.awaitState(f,log,"short restore",state -> !state.getBackground());
        log.println("verified six restores with changed covers and restored JVM settings");
        WindowAudit.edt(() -> {
            s.setBackgroundEconomy(false);
            f.setExtendedState(original | Frame.ICONIFIED);
            return null;
        });
        WindowAudit.awaitState(f,log,"minimized without economy",Session::getBackground);
        Thread.sleep(5800);
        if (!foreground.equals(Heap.sample()) ||
            WindowAudit.edt(() -> s.getReleaseHiddenUi() || layer.getWidth() <= 1))
            throw new AssertionError("economy disabled but resources parked");
        WindowAudit.edt(() -> { f.setExtendedState(original); f.toFront(); return null; });
        WindowAudit.awaitState(f,log,"restored without economy",state -> !state.getBackground());
        WindowAudit.edt(() -> { s.setBackgroundEconomy(true); return null; });
        EventQueue.invokeLater(() -> f.dispatchEvent(new WindowEvent(f, WindowEvent.WINDOW_CLOSING)));
    }

    public static void main(String[] args) throws Exception {
        if (!"Linux".equals(System.getProperty("os.name")) || System.getenv("DISPLAY") == null ||
            !System.getenv("DISPLAY").equals(System.getenv("CODA_DISPOSABLE_X11")))
            throw new IllegalStateException("A disposable X11 desktop is required");
        var out = Path.of(args[0]);
        var profile = Files.createTempDirectory("coda-restore-audit-");
        var prefs = WindowAudit.isolatedPreferences(profile);
        prefs.putInt("width",1200);
        prefs.putInt("height",780);
        prefs.putInt("ui.theme",1);
        prefs.putBoolean("minimizeToTray",false);
        prefs.putBoolean("hotkeys",false);
        prefs.putBoolean("updates.automatic",false);
        prefs.putInt("disclaimer.acceptedVersion",1);
        prefs.putBoolean("onboarding.completed",true);
        Thread.ofPlatform().daemon().name("restore-audit").start(() -> {
            try (var log = new PrintWriter(Files.newBufferedWriter(out.resolve("metrics.txt")),true)) {
                inspect(profile,out,log,Boolean.getBoolean("coda.audit.baseline"));
            } catch (Throwable failure) {
                failure.printStackTrace();
                Runtime.getRuntime().halt(2);
            }
        });
        coda.MainKt.main(new String[0]);
    }
}
