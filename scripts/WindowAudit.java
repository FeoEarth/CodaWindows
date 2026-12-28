// SPDX-License-Identifier: AGPL-3.0-or-later
// Only run on an isolated desktop. On Windows use a disposable LOCALAPPDATA
// as well: the updater locates its key there independently of coda.data.
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.PrintWriter;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.Predicate;
import coda.core.Song;
import coda.ui.CommandsKt;
import coda.ui.MenuGroup;
import coda.ui.ModalGate;
import coda.ui.Page;
import coda.ui.PlayerPanel;
import coda.ui.Session;
import kotlin.Unit;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import java.util.*;
import java.util.concurrent.*;
import java.util.prefs.*;
import javax.imageio.ImageIO;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import coda.plugins.InstallSummary;
import coda.plugins.PackageReview;
import coda.plugins.PluginInteractionKt;

public final class WindowAudit implements PreferencesFactory {
    private static final class Memory extends AbstractPreferences {
        private final Map<String,String> values = new HashMap<>();
        private final Map<String,Memory> children = new HashMap<>();
        Memory(Memory parent, String name) { super(parent, name); }
        protected void putSpi(String k, String v) { values.put(k, v); }
        protected String getSpi(String k) { return values.get(k); }
        protected void removeSpi(String k) { values.remove(k); }
        protected String[] keysSpi() { return values.keySet().toArray(String[]::new); }
        protected String[] childrenNamesSpi() { return children.keySet().toArray(String[]::new); }
        protected AbstractPreferences childSpi(String name) {
            return children.computeIfAbsent(name, n -> new Memory(this, n));
        }
        protected void removeNodeSpi() { ((Memory) parent()).children.remove(name()); }
        protected void syncSpi() {}
        protected void flushSpi() {}
    }
    private final Memory user = new Memory(null, ""), system = new Memory(null, "");
    public Preferences userRoot() { return user; }
    public Preferences systemRoot() { return system; }

    static <T> T edt(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        EventQueue.invokeLater(task);
        return task.get(12, TimeUnit.SECONDS);
    }

    static Frame awaitWindow() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        while (System.nanoTime() < deadline) {
            Frame frame = edt(() -> Arrays.stream(Frame.getFrames())
                .filter(f -> "Coda".equals(f.getTitle()) && f.isShowing() && f.getWidth() > 0 && f.getHeight() > 0)
                .findFirst().orElse(null));
            if (frame != null) return frame;
            Thread.sleep(150);
        }
        throw new TimeoutException("No showing Coda frame");
    }

    private record View(Rectangle bounds, Insets insets, GraphicsConfiguration gc,
                        boolean visible, boolean showing, boolean active, boolean focused, int dpi) {
        static View read(Frame frame) throws Exception {
            return edt(() -> new View(new Rectangle(frame.getLocationOnScreen(), frame.getSize()),
                frame.getInsets(), frame.getGraphicsConfiguration(), frame.isVisible(), frame.isShowing(),
                frame.isActive(), frame.isFocused(), frame.getToolkit().getScreenResolution()));
        }
    }

    static void capture(Frame frame, Path out, String name, PrintWriter log) throws Exception {
        Toolkit.getDefaultToolkit().sync();
        View view = View.read(frame);
        // DWM extends transparent resize borders beyond the visible frame.
        // Exclude those pixels to avoid capturing unrelated desktop content.
        Rectangle frameArea = new Rectangle(view.bounds);
        if (System.getProperty("os.name").startsWith("Windows")) {
            frameArea.x += view.insets.left;
            frameArea.width -= view.insets.left + view.insets.right;
            frameArea.height -= view.insets.bottom;
        }
        Rectangle rect = frameArea.intersection(view.gc.getBounds());
        if (!view.showing || !view.visible || rect.isEmpty()) throw new IllegalStateException("Frame unavailable");
        Robot robot = new Robot(view.gc.getDevice());
        var variants = robot.createMultiResolutionScreenCapture(rect).getResolutionVariants();
        BufferedImage pixels = (BufferedImage) variants.stream()
            .max(Comparator.comparingLong(i -> (long)i.getWidth(null) * i.getHeight(null))).orElseThrow();
        if (!View.read(frame).bounds.equals(view.bounds)) throw new IllegalStateException("Frame moved during capture");
        if (!ImageIO.write(pixels, "png", out.resolve(name + ".png").toFile())) throw new IllegalStateException("No PNG encoder");
        var tx = view.gc.getDefaultTransform();
        log.printf(Locale.ROOT, "%s bounds=%s clip=%s pixels=%dx%d scale=%.3fx%.3f captureScale=%.3fx%.3f " +
            "toolkitDpi=%d insets=%s visible=%s showing=%s active=%s focused=%s variants=%d%n",
            name, view.bounds, rect, pixels.getWidth(), pixels.getHeight(), tx.getScaleX(), tx.getScaleY(),
            pixels.getWidth() / (double)rect.width, pixels.getHeight() / (double)rect.height, view.dpi,
            view.insets, view.visible, view.showing, view.active, view.focused, variants.size());
    }

    private static boolean active(Frame frame) throws Exception {
        return edt(() -> frame.isShowing() && frame.isActive() && frame.isFocused());
    }

    // A review test may click only the confirmation of its own three freshly
    // generated, offline packages on an isolated CI runner with no personal data.
    private static final String[] IDS = {"review-dawn","review-dusk","review-north"};
    static String[] examples(Path dir) throws Exception {
        String[] paths = new String[4];
        for (int i = 0; i < IDS.length; i++) {
            String name = new String[]{"晨雾","暮色","北极星"}[i];
            String manifest = """
                {"id":"%s","name":"%s · 离线测试","author":"Coda 界面测试","coda":1,"version":"1.0.0",
                 "main":"index.js","description":"仅用于本机测试，无网络请求。","permissions":["storage"],
                 "hosts":[],"sources":[{"id":"%s","name":"%s","requires":["search@1"]}]}
                """.formatted(IDS[i], name, IDS[i], name);
            String js = "module.exports.activate=c=>c.sources.register({id:'" + IDS[i] +
                "',capabilities:{'search@1':{searchSongs:async()=>({items:[],hasMore:false})}}});";
            Path file = dir.resolve(name + ".codaplug");
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
                for (var part : Map.of("plugin.json",manifest,"index.js",js).entrySet()) {
                    zip.putNextEntry(new ZipEntry(part.getKey()));
                    zip.write(part.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
            paths[i] = file.toString();
        }
        paths[3] = Files.writeString(dir.resolve("无效包.codaplug"),"<html>not a plugin</html>").toString();
        return paths;
    }

    private static void review(Frame frame, Path out, PrintWriter log) throws Exception {
        var requests = PluginInteractionKt.getPluginInteractions().getCurrent();
        if (!(requests.getValue() instanceof PackageReview review) ||
            !review.getPages().stream().map(p -> p.getManifest().getId()).toList().equals(Arrays.asList(IDS)))
            throw new IllegalStateException("Unexpected review prompt");
        capture(frame, out, "review", log);
        View v = View.read(frame);
        int width = v.bounds.width - v.insets.left - v.insets.right;
        int height = v.bounds.height - v.insets.top - v.insets.bottom;
        Robot r = new Robot();
        r.mouseMove(v.bounds.x + v.insets.left + (width + Math.min(840, width - 24))/2 - 58,
                    v.bounds.y + v.insets.top + (height + Math.min(665, height - 24))/2 - 26);
        Thread.sleep(250);
        if (!active(frame) || !View.read(frame).bounds.equals(v.bounds) || requests.getValue() != review)
            throw new IllegalStateException("Lost review focus");
        r.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        for (int i = 0; i < 100 && !(requests.getValue() instanceof InstallSummary); i++) Thread.sleep(200);
        Thread.sleep(700);
        capture(frame, out, "result", log);
        if (!(requests.getValue() instanceof InstallSummary summary)) throw new IllegalStateException("No result");
        log.println("installed=" + summary.getInstalled().size() + " errors=" + summary.getErrors().size());
        if (summary.getInstalled().size()!=3 || summary.getErrors().size()!=1)
            throw new IllegalStateException("Expected 3 offline installations and 1 rejected input");
        if (!active(frame)) throw new IllegalStateException("Lost result focus");
        r.mouseMove(v.bounds.x + v.insets.left + width / 2, v.bounds.y + v.insets.top + 2);
        r.keyPress(KeyEvent.VK_ESCAPE);
        r.keyRelease(KeyEvent.VK_ESCAPE);
        Thread.sleep(800);
        if (requests.getValue()!=null) throw new IllegalStateException("Escape failed");
    }

    static List<Song> tracks(Path profile) throws Exception {
        // 30 seconds of silent mono PCM. The queue remains paused, including on runners
        // without an audio device. No artwork URLs, plugin identifiers or remote lyrics.
        int rate = 8000, bytes = 30 * rate * 2;
        var wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(bytes + 36).putInt(0x45564157) // RIFF, WAVE
            .putInt(0x20746d66).putInt(16).putShort((short)1).putShort((short)1)
            .putInt(rate).putInt(rate * 2).putShort((short)2).putShort((short)16)
            .putInt(0x61746164).putInt(bytes);
        var songs = new ArrayList<Song>();
        for (String title : List.of("清晨的站台", "沿河慢行", "归途")) {
            Path file = Files.write(profile.resolve(title + ".wav"), wav.array(), StandardOpenOption.CREATE_NEW);
            Files.writeString(profile.resolve(title + ".lrc"), """
                [00:00.00]清晨的光落在站台
                [00:05.00]风从河的那头吹来
                [00:10.00]脚步声轻轻响起
                [00:15.00]列车穿过雾里的城
                [00:20.00]看远处的云散开
                [00:25.00]下一站就到家
                """, StandardOpenOption.CREATE_NEW);
            songs.add(new Song("local", "audit-" + songs.size(), title, "离线测试", "城市漫步",
                30000L, null, file.toString(), null, "song", "", ""));
        }
        return songs;
    }

    static void awaitState(Frame frame, PrintWriter log, String label, Predicate<Session> expected)
            throws Exception {
        awaitState(frame, log, label, 5, expected);
    }

    private static void awaitState(Frame frame, PrintWriter log, String label, int seconds, Predicate<Session> expected)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        do {
            if (edt(() -> {
                Session s = CommandsKt.getSessions().get(frame);
                return s != null && expected.test(s);
            })) {
                log.println("verified " + label);
                return;
            }
            Thread.sleep(80);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Session did not reach " + label);
    }

    static void press(Frame frame, Robot robot, int key, boolean ctrl) throws Exception {
        if (!active(frame)) throw new IllegalStateException("Lost focus before " + KeyEvent.getKeyText(key));
        if (ctrl) robot.keyPress(KeyEvent.VK_CONTROL);
        try {
            robot.keyPress(key);
            robot.keyRelease(key);
        } finally {
            if (ctrl) robot.keyRelease(KeyEvent.VK_CONTROL);
        }
    }

    private static Frame desktopLyrics() {
        return Arrays.stream(Frame.getFrames()).filter(f ->
            f.isShowing() && "Coda · 桌面歌词".equals(f.getTitle())).findFirst().orElse(null);
    }

    private static boolean hoverLyrics(Frame frame, Robot keys) throws Exception {
        var session = edt(() -> CommandsKt.getSessions().get(frame));
        var bar = edt(() -> session.getPlayerOrigin().getFrame());
        boolean empty = session.getPlayer().getState().getValue().getSong() == null;
        View view = View.read(frame);
        double scale = view.gc.getDefaultTransform().getScaleX();
        int x = view.bounds.x + view.insets.left;
        int right = (int)Math.round(bar.getRight() / scale);
        double width = bar.getWidth() / scale;
        if (edt(session::getCompactWindow)) {
            if (!empty) return false;
            x += (int)Math.round(bar.getLeft() / scale) + 12 + 20; // empty artwork slot
        } else if (width >= 600) x += right - 14 - 36 * 3 - 6 - 18; // inset, volume, output, gap, queue, half a button
        else if (empty && width >= 420 && width < 480) x += right - 14 - 32 - 30 - 6 - 16; // empty More slot
        else return false;
        int y = view.bounds.y + view.insets.top + (int)Math.round((bar.getTop() + bar.getBottom()) / (2 * scale));
        keys.mouseMove(x, y);
        Thread.sleep(900);
        return true;
    }

    private static void clickLyrics(Frame frame, Robot keys, int mask) throws Exception {
        if (!active(frame)) throw new IllegalStateException("Lost focus before lyrics click");
        keys.mousePress(mask);
        try { Thread.sleep(80); }
        finally { keys.mouseRelease(mask); }
    }

    private static void verifyLyricDisplay(Frame frame, Robot keys, PrintWriter log, Predicate<Session> paused)
            throws Exception {
        var initial = edt(() -> CommandsKt.getSessions().get(frame).getPlayer().getState().getValue());
        Predicate<Session> unchanged = paused.and(s -> {
            var p = s.getPlayer().getState().getValue();
            return !s.getFull() && !s.getQueue() && Objects.equals(initial.getCurrentId(), p.getCurrentId()) &&
                initial.getPositionMs() == p.getPositionMs();
        });
        Predicate<Session> side = unchanged.and(s -> s.getLyricSide() && !s.getOverlay() && desktopLyrics() == null);
        Predicate<Session> off = unchanged.and(s -> !s.getLyricSide() && !s.getOverlay() && desktopLyrics() == null);
        press(frame, keys, KeyEvent.VK_L, true);
        awaitState(frame, log, "Ctrl+L sidebar", side);
        if (hoverLyrics(frame, keys)) {
            clickLyrics(frame, keys, InputEvent.BUTTON1_DOWN_MASK);
            awaitState(frame, log, "first click after lyrics hint", off);
            clickLyrics(frame, keys, InputEvent.BUTTON3_DOWN_MASK);
            awaitState(frame, log, "lyrics menu without toggling", off.and(s -> ModalGate.INSTANCE.getActive()));
            press(frame, keys, KeyEvent.VK_DOWN, false);
            press(frame, keys, KeyEvent.VK_ENTER, false);
            awaitState(frame, log, "choose sidebar with keyboard", side.and(s -> !ModalGate.INSTANCE.getActive()));
        }
        keys.keyPress(KeyEvent.VK_SHIFT);
        try { press(frame, keys, KeyEvent.VK_D, true); }
        finally { keys.keyRelease(KeyEvent.VK_SHIFT); }
        awaitState(frame, log, "desktop replaces sidebar", unchanged.and(s -> {
            Frame window = desktopLyrics();
            return !s.getLyricSide() && s.getOverlay() && window != null && !window.getFocusableWindowState();
        }));
        press(frame, keys, KeyEvent.VK_L, true);
        awaitState(frame, log, "sidebar replaces desktop", side);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "sidebar dismissed", off);
    }

    // Isolated X11 only. These post-GC reachability samples do not measure
    // normal pause times or imply a working-set budget on other platforms.
    private static void lyricMemory(Path profile, Path out, PrintWriter log) throws Exception {
        Frame frame = awaitWindow();
        awaitState(frame, log, "home", s -> s.getRoute().getPage() == Page.Home);
        var session = edt(() -> CommandsKt.getSessions().get(frame));
        var songs = tracks(profile);
        edt(() -> { session.getPlayer().enqueue(songs, false); return null; });
        awaitState(frame, log, "paused", s -> songs.getFirst().equals(s.getPlayer().getState().getValue().getSong()));
        Thread.sleep(1400);
        var initial = session.getPlayer().getState().getValue();
        var windows = new ArrayList<java.lang.ref.WeakReference<Frame>>();
        long mask = AWTEvent.KEY_EVENT_MASK | AWTEvent.MOUSE_EVENT_MASK | AWTEvent.MOUSE_MOTION_EVENT_MASK |
            AWTEvent.MOUSE_WHEEL_EVENT_MASK | AWTEvent.WINDOW_FOCUS_EVENT_MASK;
        int listeners = edt(() -> frame.getToolkit().getAWTEventListeners(mask).length);
        for (int round = 0; round <= 72; round++) {
            if (round != 0) {
                edt(() -> { session.setOverlay(true); return null; });
                awaitState(frame, log, "desktop", s -> s.getOverlay() && !s.getLyricSide() && desktopLyrics() != null);
                Thread.sleep(180);
                windows.add(edt(() -> new java.lang.ref.WeakReference<>(Objects.requireNonNull(desktopLyrics()))));
                edt(() -> { session.setLyricSide(true); return null; });
                awaitState(frame, log, "sidebar", s -> !s.getOverlay() && s.getLyricSide() && desktopLyrics() == null);
                Thread.sleep(180);
                edt(() -> { session.setLyricSide(false); return null; });
                awaitState(frame, log, "off", s -> !s.getOverlay() && !s.getLyricSide() && desktopLyrics() == null);
                Thread.sleep(180);
            }
            if (round != 4 && round % 12 != 0) continue;
            Thread.sleep(800);
            for (int i = 0; i < 3; i++) {
                edt(() -> null);
                System.gc();
                Thread.sleep(200);
            }
            var p = session.getPlayer().getState().getValue();
            if (p.getPlaying() || p.getError() != null || p.getPositionMs() != initial.getPositionMs() ||
                !p.getQueue().equals(initial.getQueue()) || !Objects.equals(p.getCurrentId(), initial.getCurrentId()))
                throw new AssertionError("Lyrics changed playback");
            int active = edt(() -> frame.getToolkit().getAWTEventListeners(mask).length);
            long retained = windows.stream().filter(w -> !w.refersTo(null)).count();
            long heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
            var rss = Files.readAllLines(Path.of("/proc/self/status")).stream()
                .filter(x -> x.startsWith("VmRSS:") || x.startsWith("VmHWM:")).toList();
            log.printf("lyrics round=%d retained=%d listeners=%d heapUsed=%d process=%s%n", round, retained, active, heap, rss);
            if (listeners != active || round == 72 && retained != 0)
                throw new AssertionError("Lyrics retained an input listener or a closed window");
        }
        // Change the disposable queue only after the memory samples. A desktop
        // window can outlive a track, but its open chooser must release focus.
        var keys = new Robot();
        if (!hoverLyrics(frame, keys)) throw new AssertionError("Expected a wide player");
        clickLyrics(frame, keys, InputEvent.BUTTON3_DOWN_MASK);
        awaitState(frame, log, "chooser before track change", s -> ModalGate.INSTANCE.getActive());
        session.getPlayer().remove(initial.getCurrentId());
        awaitState(frame, log, "chooser closes on track change", s -> !ModalGate.INSTANCE.getActive() &&
            songs.get(1).equals(s.getPlayer().getState().getValue().getSong()));
        edt(() -> { session.setOverlay(true); return null; });
        awaitState(frame, log, "desktop after track change", s -> s.getOverlay() && desktopLyrics() != null);
        clickLyrics(frame, keys, InputEvent.BUTTON3_DOWN_MASK);
        awaitState(frame, log, "chooser before clear", s -> ModalGate.INSTANCE.getActive());
        session.getPlayer().clear();
        awaitState(frame, log, "empty queue keeps only desktop", s -> s.getOverlay() && desktopLyrics() != null &&
            s.getPlayer().getState().getValue().getSong() == null && !ModalGate.INSTANCE.getActive());
        clickLyrics(frame, keys, InputEvent.BUTTON1_DOWN_MASK);
        awaitState(frame, log, "close desktop without a track", s -> !s.getOverlay() && desktopLyrics() == null);
        verifyEmptyLyrics(frame, keys, out, log, false);
        verifyEmptyLyrics(frame, keys, out, log, true);
        if (log.checkError()) throw new IllegalStateException("Cannot write metrics");
        EventQueue.invokeLater(() -> frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING)));
    }

    // A locked overlay has no close button of its own. Keep a way back
    // from every player layout even after the last song disappears.
    static void verifyEmptyLyrics(Frame frame, Robot keys, Path out, PrintWriter log, boolean compact) throws Exception {
        String label = compact ? "compact" : "narrow";
        edt(() -> {
            var s = CommandsKt.getSessions().get(frame);
            s.lockLyrics(true);
            frame.setBounds(48, 48, compact ? 560 : 900, 620);
            s.setOverlay(true);
            return null;
        });
        awaitState(frame, log, label + " empty player", s -> s.getCompactWindow() == compact &&
            s.getPlayer().getState().getValue().getSong() == null && s.getOverlay() && desktopLyrics() != null);
        keys.mouseMove(24, 24);
        Thread.sleep(700);
        capture(frame, out, "empty-" + label, log);
        if (!hoverLyrics(frame, keys)) throw new AssertionError("Unexpected " + label + " layout");
        clickLyrics(frame, keys, InputEvent.BUTTON3_DOWN_MASK);
        awaitState(frame, log, label + " empty chooser", s -> s.getOverlay() &&
            ModalGate.INSTANCE.getActive() && !s.getCommands().getMenu().getOpen());
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, label + " empty dismiss", s -> s.getOverlay() && !ModalGate.INSTANCE.getActive());
        clickLyrics(frame, keys, InputEvent.BUTTON1_DOWN_MASK);
        awaitState(frame, log, label + " empty close", s -> !s.getOverlay() && desktopLyrics() == null);
    }

    private static void verifyPlaybackOrder(Frame frame, Robot keys, PrintWriter log, Predicate<Session> paused)
            throws Exception {
        var player = edt(() -> CommandsKt.getSessions().get(frame).getPlayer());
        player.autoMix(true);
        awaitState(frame, log, "AutoMix on", paused.and(s -> player.getState().getValue().getAutoMix()));
        for (boolean shuffled : new boolean[]{true, false}) {
            if (!active(frame)) throw new IllegalStateException("Lost focus before playback order shortcut");
            keys.keyPress(KeyEvent.VK_SHIFT);
            try { press(frame, keys, KeyEvent.VK_S, true); }
            finally { keys.keyRelease(KeyEvent.VK_SHIFT); }
            awaitState(frame, log, "Ctrl+Shift+S shuffle=" + shuffled + " preserves AutoMix", s -> {
                var p = player.getState().getValue();
                return p.getShuffle() == shuffled && p.getAutoMix() && !p.getPlaying();
            });
        }
        player.autoMix(false);
        awaitState(frame, log, "original order restored", paused.and(s -> !player.getState().getValue().getAutoMix()));
    }

    private static void verifyRecents(Frame frame, Robot keys, List<Song> songs, Path out, PrintWriter log)
            throws Exception {
        var session = edt(() -> CommandsKt.getSessions().get(frame));
        var library = session.getLibrary();
        for (var song : songs)
            BuildersKt.<Unit>runBlocking(EmptyCoroutineContext.INSTANCE, (scope, c) -> library.played(song, c));
        boolean original = edt(() -> {
            boolean flow = session.getFlowDefault();
            session.setFlowDefault(false);
            session.go(Page.History, "", null, null, "");
            return flow;
        });
        Predicate<Session> history = s -> s.getRoute().getPage() == Page.History &&
            s.getLibrary().getState().getValue().getHistory().equals(songs.reversed());
        awaitState(frame, log, "local history newest first", history.and(s -> !s.getShowingFlow() && s.getSelectionKeys() != null));
        Thread.sleep(650);
        capture(frame, out, "history", log);
        if (!edt(session::getCompactWindow)) {
            press(frame, keys, KeyEvent.VK_BACK_SLASH, true);
            awaitState(frame, log, "history Cover Flow", history.and(s -> s.getShowingFlow() && s.getFlowKeys() != null));
            Thread.sleep(750);
            capture(frame, out, "history-flow", log);
            press(frame, keys, KeyEvent.VK_BACK_SLASH, true);
            awaitState(frame, log, "history list restored", history.and(s -> !s.getShowingFlow() && s.getSelectionKeys() != null));
        }
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "history returned home", s -> s.getRoute().getPage() == Page.Home);
        edt(() -> { session.setFlowDefault(original); return null; });
    }

    // A tooltip is shown only on the icon-only row. Its first click used to dismiss
    // the popup without selecting the underlying tab. Exercise real input after hover.
    static void clickTabs(Frame frame, Robot keys, PrintWriter log, Page... targets) throws Exception {
        View view = View.read(frame);
        int width = view.bounds.width - view.insets.left - view.insets.right;
        if (width < 776) throw new IllegalStateException("Expected desktop tabs");
        int bar = Math.min(1360, width - 40);
        int cell = Math.max(46, Math.min(56, Math.round(((bar - 20) * .46f - 16) / 7)));
        int left = view.bounds.x + view.insets.left + (width - bar) / 2 + 4;
        int y = view.bounds.y + view.bounds.height - view.insets.bottom - 38;
        List<Page> tabs = List.of(Page.Home, Page.Search, Page.Library);
        for (Page target : targets) {
            int tab = tabs.indexOf(target);
            if (tab < 0) throw new IllegalArgumentException("Unknown tab " + target);
            keys.mouseMove(left + cell * tab + cell / 2, y);
            Thread.sleep(900);
            if (!active(frame)) throw new IllegalStateException("Lost focus before tab click");
            keys.mousePress(InputEvent.BUTTON1_DOWN_MASK);
            try { Thread.sleep(80); }
            finally { keys.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); }
            awaitState(frame, log, "first click after hover " + target, s -> s.getRoute().getPage() == target);
        }
    }

    private static void checkChromeClicks(Frame frame, Robot keys, PrintWriter log) throws Exception {
        View view = View.read(frame);
        int width = view.bounds.width - view.insets.left - view.insets.right;
        if (width < 776) return; // compact labels use a different layout
        clickTabs(frame, keys, log, Page.Search, Page.Library, Page.Home);
        // Click the upper half of the menu button. F10 alone cannot catch a
        // system caption obscuring the application's integrated toolbar.
        int controls = edt(() -> CommandsKt.getSessions().get(frame).getTitleBar() == null ? 0 : 3 * 46);
        keys.mouseMove(view.bounds.x + view.insets.left + width - controls - 38,
            view.bounds.y + view.insets.top + 16);
        keys.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        try { Thread.sleep(80); }
        finally { keys.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); }
        awaitState(frame, log, "toolbar menu clickable", s -> s.getCommands().getMenu().getGroup() == MenuGroup.File);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "toolbar menu closed", s -> !s.getCommands().getMenu().getOpen());
        keys.mouseMove(view.bounds.x + view.bounds.width / 2, view.bounds.y + view.insets.top + 2);
    }

    private static void verifyIdleDetection(Frame frame, Robot keys, PrintWriter log) throws Exception {
        var session = edt(() -> CommandsKt.getSessions().get(frame));
        var activity = session.getActivity();
        var quality = edt(() -> session.getGraphics().getQuality());
        var mask = AWTEvent.KEY_EVENT_MASK | AWTEvent.MOUSE_WHEEL_EVENT_MASK | AWTEvent.WINDOW_FOCUS_EVENT_MASK;
        var toolkit = frame.getToolkit();
        int initial = toolkit.getAWTEventListeners(mask).length;
        int minutes = edt(activity::getMinutes);
        edt(() -> {
            if (activity.getEnabled() || activity.getQuiet()) throw new AssertionError("Idle detection must be opt-in");
            activity.waitMinutes(1);
            activity.detect(true);
            return null;
        });
        awaitState(frame, log, "one idle listener", s -> toolkit.getAWTEventListeners(mask).length == initial + 1);
        edt(() -> {
            // Advance the deadline without sleeping a minute in every window test.
            activity.remainingMillis(System.nanoTime() + TimeUnit.MINUTES.toNanos(2));
            if (!activity.getQuiet() || session.getGraphics().getQuality() != quality)
                throw new AssertionError("Idle changed the selected quality");
            return null;
        });
        press(frame, keys, KeyEvent.VK_SHIFT, false);
        awaitState(frame, log, "input resumes visuals", s -> !activity.getQuiet() && s.getGraphics().getQuality() == quality);
        edt(() -> { activity.detect(false); activity.waitMinutes(minutes); return null; });
        awaitState(frame, log, "idle listener detached", s -> toolkit.getAWTEventListeners(mask).length == initial);
    }

    private static void verifySurfaceRestore(Frame frame, Path out, PrintWriter log) throws Exception {
        var window = (javax.swing.JFrame) frame;
        var layer = edt(() -> coda.ui.BackgroundSurfaceKt.mainLayer(window));
        if (layer == null) throw new AssertionError("Missing main Compose surface");
        var originalSize = edt(layer::getSize);
        int originalState = edt(frame::getExtendedState);
        edt(() -> { frame.setExtendedState(originalState | Frame.ICONIFIED); return null; });
        try {
            // Coda keeps the full surface during brief trips to another window.
            awaitState(frame, log, "minimized surface parked", 10, s ->
                s.getBackground() && s.getReleaseHiddenUi() && layer.getWidth() == 1 && layer.getHeight() == 1);
        } finally {
            edt(() -> { frame.setExtendedState(originalState); frame.toFront(); return null; });
        }
        awaitState(frame, log, "restored live surface", s ->
            !s.getBackground() && !s.getReleaseHiddenUi() && frame.isFocused() && layer.isShowing() &&
            layer == coda.ui.BackgroundSurfaceKt.mainLayer(window) && originalSize.equals(layer.getSize()));
        // A hidden tray peer, unlike an iconified frame, receives no scheduled
        // paints. Check the recorded picture, not just the component bounds.
        var diagnostics = edt(() -> CommandsKt.getSessions().get(frame).getApp().getLog());
        edt(() -> { frame.setVisible(false); return null; });
        awaitState(frame, log, "hidden peer", s -> !layer.isShowing());
        var parked = edt(() -> coda.ui.BackgroundSurfaceKt.parkBackgroundSurface(window, diagnostics));
        if (parked == null) throw new AssertionError("Hidden peer was not parked");
        try {
            edt(() -> {
                try (var picture = layer.screenshot()) {
                    // At 150% Skiko rounds a one-point layer up to a two-point
                    // backing canvas to avoid half pixels. Check its real size.
                    int points = layer.getCanvas().getWidth();
                    if (layer.getWidth() != 1 || layer.getHeight() != 1 || points < 1 || points > 2 ||
                        layer.getCanvas().getHeight() != points)
                        throw new AssertionError("Hidden canvas did not shrink");
                    int edge = (int) (points * layer.getContentScale());
                    if (picture == null || edge < 1 || picture.getWidth() != edge || picture.getHeight() != edge)
                        throw new AssertionError("Hidden picture did not match the " + edge + "px backing canvas");
                    log.println("verified hidden picture released at " + edge + "px");
                }
                return null;
            });
        } finally {
            edt(() -> { frame.setVisible(true); parked.close(); frame.toFront(); return null; });
        }
        awaitState(frame, log, "restored hidden peer", s ->
            frame.isFocused() && layer.isShowing() && originalSize.equals(layer.getSize()));
        Thread.sleep(600);
        capture(frame, out, "restored", log);
    }

    private static void workflows(Frame frame, Robot keys, Path profile, Path out, PrintWriter log) throws Exception {
        awaitState(frame, log, "home", s -> s.getRoute().getPage() == Page.Home && !s.getCommands().getMenu().getOpen());
        checkChromeClicks(frame, keys, log);
        verifyIdleDetection(frame, keys, log);
        verifySurfaceRestore(frame, out, log);
        press(frame, keys, KeyEvent.VK_F10, false);
        awaitState(frame, log, "F10 file menu", s -> s.getCommands().getMenu().getGroup() == MenuGroup.File);
        Thread.sleep(600);
        capture(frame, out, "menu", log);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "menu dismissed", s -> !s.getCommands().getMenu().getOpen());
        press(frame, keys, KeyEvent.VK_COMMA, true);
        awaitState(frame, log, "Ctrl+, settings", s -> s.getRoute().getPage() == Page.Settings);
        Thread.sleep(850);
        capture(frame, out, "settings", log);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "settings returned home", s -> s.getRoute().getPage() == Page.Home);

        List<Song> songs = tracks(profile);
        edt(() -> {
            CommandsKt.getSessions().get(frame).getPlayer().enqueue(songs, false);
            return null;
        });
        Predicate<Session> paused = s -> {
            var p = s.getPlayer().getState().getValue();
            return !p.getPlaying() && p.getError() == null && songs.getFirst().equals(p.getSong()) &&
                songs.equals(p.getQueue().stream().map(item -> item.getSong()).toList());
        };
        awaitState(frame, log, "three paused local tracks", paused);
        verifyPlaybackOrder(frame, keys, log, paused);
        verifyLyricDisplay(frame, keys, log, paused);
        press(frame, keys, KeyEvent.VK_ENTER, true);
        awaitState(frame, log, "Ctrl+Enter player", paused.and(s -> s.getFull() && s.getPanel() == PlayerPanel.Artwork));
        Thread.sleep(1400);
        capture(frame, out, "player", log);
        press(frame, keys, KeyEvent.VK_U, true);
        awaitState(frame, log, "Ctrl+U queue", paused.and(s -> s.getFull() && s.getPanel() == PlayerPanel.Queue));
        Thread.sleep(800);
        capture(frame, out, "queue", log);
        // Present through the same Session entry points as the UI. Test Escape and a local write.
        // Neither a working audio endpoint nor credentials are required for these checks.
        var queue = paused.and(s -> s.getFull() && s.getPanel() == PlayerPanel.Queue);
        edt(() -> { CommandsKt.getSessions().get(frame).openQuality(); return null; });
        awaitState(frame, log, "quality over queue", queue.and(s ->
            s.getPlayerSheet() != null && ModalGate.INSTANCE.getActive()));
        Thread.sleep(700);
        capture(frame, out, "quality", log);
        // A destructive prompt above a sheet must focus Cancel and leave the sheet intact.
        var submitted = new java.util.concurrent.atomic.AtomicBoolean();
        edt(() -> {
            CommandsKt.getSessions().get(frame).ask("清空播放队列？", "将停止当前播放。", "清空",
                null, false, "", false, true, ignored -> {
                    submitted.set(true);
                    return kotlin.Unit.INSTANCE;
                });
            return null;
        });
        awaitState(frame, log, "nested warning", queue.and(s ->
            s.getPrompt() != null && s.getPlayerSheet() != null && ModalGate.INSTANCE.getNeedsBackdrop()));
        Thread.sleep(750);
        capture(frame, out, "warning", log);
        press(frame, keys, KeyEvent.VK_ENTER, false);
        // Prompt state is cleared before Compose disposes its key handler.
        var field = ModalGate.class.getDeclaredField("sheets");
        field.setAccessible(true);
        var layers = (java.util.List<?>) field.get(null);
        awaitState(frame, log, "Enter cancels warning only", queue.and(s ->
            s.getPrompt() == null && s.getPlayerSheet() != null && ModalGate.INSTANCE.getActive()));
        log.println("Modal layers immediately after cancellation: " + edt(layers::size));
        awaitState(frame, log, "warning handler disposed", queue.and(s ->
            s.getPrompt() == null && s.getPlayerSheet() != null && layers.size() == 1));
        keys.waitForIdle();
        if (submitted.get()) throw new IllegalStateException("Enter accepted a destructive action");
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "quality returned to paused queue", queue.and(s ->
            s.getPlayerSheet() == null && !ModalGate.INSTANCE.getActive()));
        edt(() -> { CommandsKt.getSessions().get(frame).create(List.of()); return null; });
        awaitState(frame, log, "playlist prompt", queue.and(s ->
            s.getPrompt() != null && ModalGate.INSTANCE.getActive()));
        Thread.sleep(750);
        capture(frame, out, "prompt", log);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "prompt returned to paused queue", queue.and(s ->
            s.getPrompt() == null && !ModalGate.INSTANCE.getActive()));
        edt(() -> { CommandsKt.getSessions().get(frame).openFavorite(songs.getFirst()); return null; });
        awaitState(frame, log, "favorite over queue", queue.and(s ->
            songs.getFirst().equals(s.getFavoriteSong()) && ModalGate.INSTANCE.getActive()));
        Thread.sleep(800);
        capture(frame, out, "favorite", log);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "favorite returned to paused queue", queue.and(s ->
            s.getFavoriteSong() == null && !ModalGate.INSTANCE.getActive()));

        edt(() -> { CommandsKt.getSessions().get(frame).create(songs); return null; });
        awaitState(frame, log, "save queue prompt", queue.and(s ->
            s.getPrompt() != null && ModalGate.INSTANCE.getActive()));
        Thread.sleep(750);
        for (int code : new int[] {KeyEvent.VK_7, KeyEvent.VK_2, KeyEvent.VK_5}) {
            press(frame, keys, code, false);
            Thread.sleep(100);
        }
        Thread.sleep(280);
        capture(frame, out, "name", log);
        press(frame, keys, KeyEvent.VK_ENTER, false);
        awaitState(frame, log, "saved local playlist without leaving queue", queue.and(s ->
            s.getPrompt() == null && !ModalGate.INSTANCE.getActive() && s.getRoute().getPage() == Page.Home &&
            s.getLibrary().getState().getValue().getPlaylists().stream().anyMatch(list ->
                "725".equals(list.getName()) && list.getSongs().equals(songs))));
        Thread.sleep(600);
        capture(frame, out, "saved", log);
        press(frame, keys, KeyEvent.VK_U, true);
        awaitState(frame, log, "queue restored cover", paused.and(s ->
            s.getFull() && s.getPanel() == PlayerPanel.Artwork));
        press(frame, keys, KeyEvent.VK_L, true);
        awaitState(frame, log, "lyrics selected", paused.and(s -> s.getFull() && s.getPanel() == PlayerPanel.Lyrics));
        press(frame, keys, KeyEvent.VK_U, true);
        awaitState(frame, log, "queue over lyrics", queue);
        press(frame, keys, KeyEvent.VK_U, true);
        awaitState(frame, log, "queue restored lyrics", paused.and(s -> s.getFull() && s.getPanel() == PlayerPanel.Lyrics));
        Thread.sleep(650);
        capture(frame, out, "lyrics", log);
        Thread.sleep(250);
        press(frame, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "player collapsed", paused.and(s ->
            !s.getFull() && !s.getQueue() && s.getRoute().getPage() == Page.Home));
        verifyRecents(frame, keys, songs, out, log);
    }

    private static Frame miniFrame() {
        return Arrays.stream(Frame.getFrames()).filter(f ->
            f.isShowing() && f.getTitle().contains("迷你播放器")).findFirst().orElse(null);
    }

    // Use a visible command for bare Space so this test needs no audio device.
    private static void dropAudit(Path profile, Path out, PrintWriter log, Frame frame, Robot mouse) throws Exception {
        var flavor = java.awt.datatransfer.DataFlavor.javaFileListFlavor;
        var transfer = new java.awt.datatransfer.Transferable() {
            public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors() {
                return new java.awt.datatransfer.DataFlavor[]{flavor};
            }
            public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor f) { return flavor.equals(f); }
            public Object getTransferData(java.awt.datatransfer.DataFlavor f)
                    throws java.awt.datatransfer.UnsupportedFlavorException {
                if (!isDataFlavorSupported(f)) throw new java.awt.datatransfer.UnsupportedFlavorException(f);
                return List.of(profile.resolve("归途.wav").toFile());
            }
        };
        var source = edt(() -> {
            var window = new javax.swing.JWindow();
            var label = new javax.swing.JLabel("Drag the local WAV");
            window.add(label);
            window.setBounds(25, 300, 164, 90);
            java.awt.dnd.DragSource.getDefaultDragSource().createDefaultDragGestureRecognizer(
                label, java.awt.dnd.DnDConstants.ACTION_COPY, e -> e.startDrag(null, transfer));
            window.setVisible(true);
            return window;
        });
        Thread.sleep(400);
        try {
            mouse.mouseMove(72,340);
            mouse.mousePress(InputEvent.BUTTON1_DOWN_MASK);
            try {
                for (int i=0;i<60;i++) { mouse.mouseMove(72+i*10,340); Thread.sleep(22); }
                Thread.sleep(350);
                capture(frame, out, "drop-hint", log);
            } finally { mouse.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); }
            awaitState(frame, log, "single-file play offer", 15, s -> s.getScanResult() != null &&
                s.getScanResult().getPlayKey() != null && !s.getPlayer().getState().getValue().getPlaying() &&
                s.getPlayer().getState().getValue().getQueue().size() == 80);
            Thread.sleep(520);
            capture(frame, out, "drop-success", log);
        } finally { edt(() -> { source.dispose(); return null; }); }
    }

    private static void gestureAudit(Path profile, Path out, PrintWriter log) throws Exception {
        Frame frame = awaitWindow();
        Robot mouse = new Robot();
        awaitState(frame, log, "active home", 15, s -> frame.isActive() && s.getRoute().getPage() == Page.Home);
        var session = edt(() -> CommandsKt.getSessions().get(frame));
        // Repeated songs must keep their individual queue identities during recycling.
        var songs = Collections.nCopies(80, tracks(profile).getFirst());
        edt(() -> { session.getPlayer().enqueue(songs, false); session.setQueue(true); return null; });
        awaitState(frame, log, "queue", s -> s.getPlayer().getState().getValue().getQueue().size() == songs.size());
        Thread.sleep(1800);
        Rectangle f = edt(frame::getBounds);
        var before = session.getPlayer().getState().getValue();
        // Start at the second upcoming handle in the 1200px, scale-1 sidebar.
        int hx = f.x + f.width - 54;
        mouse.mouseMove(hx, f.y + 326);
        Thread.sleep(460);
        capture(frame, out, "queue-start", log);
        mouse.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        try {
            for (int y = 328; y <= 690; y += 10) { mouse.mouseMove(hx, f.y + y); Thread.sleep(30); }
            Thread.sleep(2100);
            capture(frame, out, "queue-end", log);
        } finally { mouse.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); }
        awaitState(frame, log, "moved beyond first viewport", s -> {
            var moved = s.getPlayer().getState().getValue();
            var expected = new ArrayList<>(before.getQueue());
            int index = moved.getQueue().indexOf(expected.get(2));
            if (index < 12 || index >= expected.size()) return false;
            expected.add(index, expected.remove(2));
            return expected.equals(moved.getQueue()) && Objects.equals(before.getCurrentId(), moved.getCurrentId());
        });
        edt(() -> { session.setQueue(false); return null; });
        dropAudit(profile, out, log, frame, mouse);
        edt(() -> { session.changeOverlaySize(64); session.setOverlay(true); return null; });
        awaitState(frame, log, "overlay", s -> desktopLyrics() != null);
        Frame overlay = edt(WindowAudit::desktopLyrics);
        Thread.sleep(800);
        mouse.mouseMove(24, 24);
        if (edt(overlay::getFocusableWindowState)) throw new AssertionError("Lyrics should not steal focus");
        if (edt(overlay::getHeight) < 164) throw new AssertionError("First open must fit two large lines");
        capture(overlay, out, "lyric-large", log);
        edt(() -> { session.setLyricToolFocus(true); return null; });
        awaitState(frame, log, "keyboard toolbar", s -> overlay.isActive() &&
            overlay.getFocusOwner() != null && !overlay.isFocusOwner());
        Thread.sleep(500);
        capture(overlay, out, "lyric-tools", log);
        for (int i = 0; i < 3; i++) press(overlay, mouse, KeyEvent.VK_TAB, false);
        press(overlay, mouse, KeyEvent.VK_ENTER, false);
        awaitState(frame, log, "keyboard smaller type", s -> s.getOverlaySize() == 62);
        press(overlay, mouse, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "toolbar dismissed", s -> !s.getLyricToolFocus() && !overlay.getFocusableWindowState());
        Rectangle r = new Rectangle(380, 410, 780, 160);
        for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
            if (x == 0 && y == 0) continue;
            edt(() -> { overlay.setBounds(r); return null; });
            Thread.sleep(260);
            int px = r.x + r.width / 2 + x * (r.width / 2 - 2);
            int py = r.y + r.height / 2 + y * (r.height / 2 - 2);
            mouse.mouseMove(px, py);
            Thread.sleep(120);
            mouse.mousePress(InputEvent.BUTTON1_DOWN_MASK);
            try {
                for (int i = 1; i <= 10; i++) { mouse.mouseMove(px + 2*x*i, py + 2*y*i); Thread.sleep(26); }
            } finally { mouse.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); }
            Thread.sleep(320);
            Rectangle after = edt(overlay::getBounds);
            log.println("resize " + x + " " + y + " " + after);
            if (after.width < r.width + 12*Math.abs(x) || after.height < r.height + 12*Math.abs(y))
                throw new AssertionError("edge resize failed " + x + "/" + y);
        }
        edt(() -> { session.lockLyrics(true); return null; });
        awaitState(frame, log, "locked", s -> !overlay.isResizable());
        edt(() -> { session.lockLyrics(false); return null; });
        awaitState(frame, log, "unlocked", s -> overlay.isResizable());
        Thread.sleep(600);
        Rectangle saved = edt(overlay::getBounds);
        edt(() -> { session.setOverlay(false); return null; });
        awaitState(frame, log, "closed", s -> desktopLyrics() == null);
        edt(() -> { session.setOverlay(true); return null; });
        awaitState(frame, log, "restored", s -> desktopLyrics() != null && desktopLyrics().getBounds().equals(saved));
        edt(() -> { session.setOverlay(false); return null; });
        EventQueue.invokeLater(() -> frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING)));
    }

    private static void keyboardAudit(Path out, PrintWriter log) throws Exception {
        Frame frame = awaitWindow();
        Robot keys = new Robot();
        awaitState(frame, log, "active home", 15, s -> frame.isActive() && s.getRoute().getPage() == Page.Home);
        Thread.sleep(800);
        edt(() -> {
            var commands = CommandsKt.getSessions().get(frame).getCommands();
            commands.getKeys().put(coda.ui.Command.Toggle, 0);
            commands.getKeys().put(coda.ui.Command.Settings, KeyEvent.VK_SPACE);
            return null;
        });
        press(frame, keys, KeyEvent.VK_SPACE, false);
        awaitState(frame, log, "unhandled Space runs its binding", s -> s.getRoute().getPage() == Page.Settings);
        Thread.sleep(850);
        var point = edt(() -> {
            var commands = CommandsKt.getSessions().get(frame).getCommands();
            commands.reset();
            commands.getKeys().put(coda.ui.Command.Toggle, 0);
            commands.getKeys().put(coda.ui.Command.Mini, KeyEvent.VK_SPACE);
            return frame.getLocationOnScreen();
        });
        // Fixed 1200 dp wide disposable window at 1x. Focus the settings filter.
        keys.mouseMove(point.x + 930, point.y + 110);
        keys.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        keys.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        Thread.sleep(300);
        press(frame, keys, KeyEvent.VK_SPACE, false);
        awaitState(frame, log, "editor consumes Space", s -> s.getRoute().getFilter().equals(" ") && !s.getMini());
        press(frame, keys, KeyEvent.VK_TAB, false);
        Thread.sleep(300);
        press(frame, keys, KeyEvent.VK_SPACE, false);
        awaitState(frame, log, "focused clear button alone handles Space", s ->
            s.getRoute().getPage() == Page.Settings && s.getRoute().getFilter().isEmpty() && !s.getMini());
        // Clearing the field returns focus to the editor, which owns Ctrl+M.
        edt(() -> {
            var session = CommandsKt.getSessions().get(frame);
            session.getCommands().reset();
            session.go(Page.System, "", null, null, "");
            return null;
        });
        Thread.sleep(800);
        press(frame, keys, KeyEvent.VK_M, true);
        awaitState(frame, log, "mini player open", s -> s.getMini() && miniFrame() != null);
        Thread.sleep(800);
        Frame mini = edt(WindowAudit::miniFrame);
        capture(mini, out, "mini", log);
        edt(() -> { frame.setExtendedState(Frame.ICONIFIED); return null; });
        awaitState(frame, log, "main minimized", s -> (frame.getExtendedState() & Frame.ICONIFIED) != 0);
        Thread.sleep(400);
        var location = edt(mini::getLocationOnScreen);
        keys.mouseMove(location.x + mini.getWidth() - 57, location.y + 33);
        keys.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        keys.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        awaitState(frame, log, "return button restores main", s ->
            !s.getMini() && miniFrame() == null && frame.isActive() && (frame.getExtendedState() & Frame.ICONIFIED) == 0);
        Thread.sleep(500);
        press(frame, keys, KeyEvent.VK_M, true);
        awaitState(frame, log, "mini reopened", s -> s.getMini() && miniFrame() != null);
        Thread.sleep(800);
        Frame reopened = edt(WindowAudit::miniFrame);
        edt(() -> { reopened.toFront(); reopened.requestFocus(); return null; });
        awaitState(frame, log, "mini returns focus to content", s ->
            reopened.isActive() && reopened.getFocusOwner() != null && !reopened.isFocusOwner());
        press(reopened, keys, KeyEvent.VK_ESCAPE, false);
        awaitState(frame, log, "Escape only closes mini", s -> !s.getMini() && s.getRoute().getPage() == Page.System);
        EventQueue.invokeLater(() -> frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING)));
    }

    private static void audit(Path profile, Path out, boolean welcome, boolean batch, PrintWriter log) throws Exception {
        Frame frame = awaitWindow();
        Thread.sleep(4000);
        // The renderer can fall back after window creation. A compatibility
        // run must exercise that backend, not just request it at startup.
        if ("SOFTWARE_COMPAT".equals(System.getenv("SKIKO_RENDER_API"))) {
            awaitState(frame, log, "software compatibility renderer",
                s -> s.getGraphics().getRenderer() == org.jetbrains.skiko.GraphicsApi.SOFTWARE_COMPAT);
        }
        log.println("renderer=" + edt(() -> {
            var session = CommandsKt.getSessions().get(frame);
            return session == null ? null : session.getGraphics().getRenderer();
        }));
        if (batch) review(frame, out, log);
        capture(frame, out, "home", log);
        if (!welcome && active(frame)) {
            Robot keys = new Robot();
            workflows(frame, keys, profile, out, log);
            if (active(frame)) {
                keys.keyPress(KeyEvent.VK_CONTROL);
                try {
                    keys.keyPress(KeyEvent.VK_F);
                    keys.keyRelease(KeyEvent.VK_F);
                } finally { keys.keyRelease(KeyEvent.VK_CONTROL); }
                Thread.sleep(1200);
                capture(frame, out, "search", log);
                if (active(frame)) {
                    keys.keyPress(KeyEvent.VK_ESCAPE);
                    keys.keyRelease(KeyEvent.VK_ESCAPE);
                    Thread.sleep(800);
                    log.println("sent Ctrl+F and Esc");
                } else log.println("Esc skipped: no longer focused");
            }
        } else log.println("shortcuts skipped: welcome or unfocused");
        edt(() -> {
            // Give X11 an explicit origin on resize. At 2x the window manager
            // and AWT disagree on the title bar inset at the screen edge.
            if (System.getProperty("os.name").equals("Linux")) frame.setBounds(48, 48, 560, 370);
            else frame.setSize(560, 370);
            return null;
        });
        Thread.sleep(2000);
        capture(frame, out, "small", log);
        if (!welcome && active(frame)) {
            var previous = edt(() -> {
                var session = CommandsKt.getSessions().get(frame);
                var mode = session.getGraphics().getGlass().getMode();
                session.getGraphics().getGlass().select(coda.ui.GlassMode.Off);
                session.ask("下载说明", "请核对下载位置、音质和可用空间。".repeat(25),
                    "关闭", null, false, "", false, false, ignored -> kotlin.Unit.INSTANCE);
                return mode;
            });
            awaitState(frame, log, "small opaque alert", s -> s.getPrompt() != null && ModalGate.INSTANCE.getActive());
            Thread.sleep(750);
            capture(frame, out, "small-alert", log);
            press(frame, new Robot(), KeyEvent.VK_ESCAPE, false);
            awaitState(frame, log, "small alert dismissed", s -> s.getPrompt() == null && !ModalGate.INSTANCE.getActive());
            edt(() -> { CommandsKt.getSessions().get(frame).getGraphics().getGlass().select(previous); return null; });
        }
        View small = View.read(frame);
        Insets edge = Toolkit.getDefaultToolkit().getScreenInsets(small.gc);
        Rectangle work = new Rectangle(small.gc.getBounds());
        work.x += edge.left;
        work.y += edge.top;
        work.width -= edge.left + edge.right;
        work.height -= edge.top + edge.bottom;
        log.println("workArea=" + work);
        if (!work.contains(small.bounds)) throw new IllegalStateException("Window overflows work area");
        if (Toolkit.getDefaultToolkit().isFrameStateSupported(Frame.MAXIMIZED_BOTH)) {
            edt(() -> { frame.setExtendedState(Frame.MAXIMIZED_BOTH); return null; });
            Thread.sleep(1500);
            capture(frame, out, "maximized", log);
            edt(() -> { frame.setExtendedState(Frame.NORMAL); return null; });
            Thread.sleep(1800);
            View restored = View.read(frame);
            log.println("restored=" + restored.bounds);
            if (Math.abs(restored.bounds.width-small.bounds.width)>2 ||
                Math.abs(restored.bounds.height-small.bounds.height)>2 ||
                Math.abs(restored.bounds.x-small.bounds.x)>2 || Math.abs(restored.bounds.y-small.bounds.y)>2)
                throw new IllegalStateException("Restore mismatch");
        }
        log.println("posting WINDOW_CLOSING");
        if (log.checkError()) throw new IllegalStateException("Cannot write metrics");
        EventQueue.invokeLater(() -> frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING)));
    }

    static Preferences isolatedPreferences(Path profile) throws Exception {
        System.setProperty("user.home", profile.toString());
        System.setProperty("coda.data", Files.createDirectory(profile.resolve("data")).toString());
        System.setProperty("java.util.prefs.PreferencesFactory", WindowAudit.class.getName());
        if (!(Preferences.userRoot() instanceof Memory)) throw new IllegalStateException("Preferences isolation failed");
        return Preferences.userRoot().node("org/feoearth/coda/windows");
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3 || !args[1].matches("[12]") ||
            (args.length == 3 && !Set.of("welcome","review","lyrics","keys","gestures").contains(args[2])))
            throw new IllegalArgumentException("WindowAudit <outDirectory> <1|2> [welcome|review|lyrics|keys|gestures]");
        Path out = Files.createDirectories(Path.of(args[0]).toAbsolutePath());
        boolean welcome = args.length == 3 && args[2].equals("welcome");
        boolean batch = args.length == 3 && args[2].equals("review");
        boolean lyrics = args.length == 3 && args[2].equals("lyrics");
        boolean keys = args.length == 3 && args[2].equals("keys");
        boolean gestures = args.length == 3 && args[2].equals("gestures");
        if ((lyrics || keys || gestures) && (!"Linux".equals(System.getProperty("os.name")) || System.getenv("DISPLAY") == null ||
                !System.getenv("DISPLAY").equals(System.getenv("CODA_DISPOSABLE_X11"))))
            throw new IllegalStateException("This audit requires a disposable X11 desktop");
        if (batch && !"true".equals(System.getenv("GITHUB_ACTIONS")))
            throw new IllegalStateException("review mode requires a disposable GitHub Actions desktop");
        Path profile = Files.createTempDirectory("coda-window-audit-");
        Preferences prefs = isolatedPreferences(profile);
        prefs.putInt("width", 1200);
        prefs.putInt("height", 780);
        prefs.putInt("ui.theme", Integer.parseInt(args[1]));
        prefs.putBoolean("minimizeToTray", false);
        prefs.putBoolean("hotkeys", false);
        if (lyrics) prefs.putBoolean("ui.idleDetection", true);
        prefs.putBoolean("updates.automatic", false);
        if (!welcome) {
            prefs.putInt("disclaimer.acceptedVersion", 1);
            prefs.putBoolean("onboarding.completed", true);
        }
        PrintWriter log = new PrintWriter(Files.newBufferedWriter(out.resolve("metrics.txt")), true);
        log.printf("theme=%s welcome=%s requestedScale=%s java=%s%n", args[1], welcome,
            System.getProperty("sun.java2d.uiScale", "system"), Runtime.version());
        Thread.ofPlatform().daemon().name("audit-timeout").start(() -> {
            try { Thread.sleep(lyrics ? 180000 : 90000); } catch (InterruptedException ignored) { return; }
            System.err.println("WindowAudit timed out during startup, capture or shutdown");
            Runtime.getRuntime().halt(124);
        });
        Thread.ofPlatform().daemon().name("audit-capture").start(() -> {
            try {
                if (lyrics) lyricMemory(profile, out, log);
                else if (keys) keyboardAudit(out, log);
                else if (gestures) gestureAudit(profile, out, log);
                else audit(profile, out, welcome, batch, log);
            }
            catch (Throwable failure) {
                failure.printStackTrace(log);
                failure.printStackTrace();
                Runtime.getRuntime().halt(2);
            }
        });
        coda.MainKt.main(batch ? examples(profile) : new String[0]);
        throw new IllegalStateException("Desktop returned without closing the audit window");
    }
}
