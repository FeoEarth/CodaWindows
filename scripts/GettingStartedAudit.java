// SPDX-License-Identifier: AGPL-3.0-or-later
// Run only via test-window-linux.sh in its own Xvfb session. No real clipboard or account.
import coda.ui.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.io.PrintWriter;
import java.nio.file.*;
import java.util.function.Predicate;

public final class GettingStartedAudit {
    private static Frame frame;
    private static Robot robot;
    private static PrintWriter log;
    private static Path out;

    private static void verify(String name, Predicate<Session> expected) throws Exception {
        WindowAudit.awaitState(frame, log, name, expected);
    }

    private static void capture(String name) throws Exception {
        Thread.sleep(900);
        WindowAudit.capture(frame, out, name, log);
    }

    // Locate a solid primary button in the 1x light theme, independently of title bar insets.
    private static Point primary(boolean guide) throws Exception {
        var bounds = WindowAudit.edt(() -> new Rectangle(frame.getLocationOnScreen(), frame.getSize()));
        var image = robot.createScreenCapture(bounds);
        int start = -1, left = 0, right = 0;
        var buttons = new java.util.ArrayList<Point>();
        for (int y = 0; y < image.getHeight(); y++) {
            int min = image.getWidth(), max = 0, count = 0;
            for (int x = 0; x < image.getWidth(); x++) {
                Color color = new Color(image.getRGB(x, y));
                if (color.getRed() > 180 && color.getGreen() < 140 && color.getBlue() < 140) {
                    min = Math.min(min, x);
                    max = x;
                    count++;
                }
            }
            if (count >= (guide ? 200 : 55)) {
                if (start < 0) start = y;
                if (y == start + 4) { left = min; right = max; }
            } else if (start >= 0) {
                if (y - start > 18 && y - start <= 44)
                    buttons.add(new Point(bounds.x + (left + right) / 2, bounds.y + (start + y) / 2));
                start = -1;
            }
        }
        if (buttons.size() != (guide ? 2 : 1)) throw new IllegalStateException("Primary buttons " + buttons);
        return buttons.getLast();
    }

    private static void click(Point point) throws Exception {
        if (!WindowAudit.edt(() -> frame.isFocused() && frame.getBounds().contains(point)))
            throw new IllegalStateException("Lost focus or moved outside window");
        robot.mouseMove(point.x, point.y);
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    private static void paste(String sample) throws Exception {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(sample), null);
        WindowAudit.press(frame, robot, KeyEvent.VK_V, true);
        Thread.sleep(600);
    }

    private static void compose(String value, int committed) throws Exception {
        WindowAudit.edt(() -> {
            var receiver = frame.getFocusOwner();
            if (receiver == null) throw new IllegalStateException("No editor focused");
            var text = new java.text.AttributedString(value).getIterator();
            receiver.dispatchEvent(new InputMethodEvent(receiver, InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
                text, committed, java.awt.font.TextHitInfo.leading(value.length() - committed), null));
            return null;
        });
    }

    private static void selectSearch(int length) throws Exception {
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        verify("search text selected", s -> {
            var owner = frame.getFocusOwner();
            var input = owner == null ? null : owner.getInputMethodRequests();
            var selected = input == null ? null : input.getSelectedText(null);
            return selected != null && selected.getEndIndex() - selected.getBeginIndex() == length;
        });
    }

    private static void verifySearchInput() throws Exception {
        selectSearch("Example song".length());
        paste("音乐🎧");
        verify("Unicode search paste", s -> "音乐🎧".equals(s.getRoute().getKeyword()));
        WindowAudit.press(frame, robot, KeyEvent.VK_BACK_SPACE, false);
        verify("backspace deletes full emoji", s -> "音乐".equals(s.getRoute().getKeyword()));
        selectSearch("音乐".length());
        compose("yin", 0);
        verify("pinyin displayed", s -> "yin".equals(s.getRoute().getQuery()));
        Thread.sleep(800); // Longer than the suggestion and results debounce.
        verify("preedit does not trigger search", s -> s.getRoute().getKeyword().isEmpty());
        compose("音", 1);
        verify("candidate replaces pinyin", s -> "音".equals(s.getRoute().getKeyword()));
        compose("yue", 0);
        verify("next composition", s -> "音yue".equals(s.getRoute().getQuery()));
        compose("乐", 1);
        verify("search committed text", s -> "音乐".equals(s.getRoute().getKeyword()));
        selectSearch("音乐".length());
        var prefix = "a".repeat(255);
        paste(prefix + "🎧");
        verify("length limit keeps whole characters", s -> prefix.equals(s.getRoute().getKeyword()));
        compose("yin", 0);
        verify("preedit can extend past the limit", s -> (prefix + "yin").equals(s.getRoute().getQuery()));
        Thread.sleep(800);
        verify("do not submit truncated pinyin", s -> s.getRoute().getKeyword().isEmpty());
        compose("音", 1);
        verify("apply limit after confirmation", s -> (prefix + "音").equals(s.getRoute().getKeyword()));
        selectSearch(256);
        paste("音乐");
        verify("restore short query", s -> "音乐".equals(s.getRoute().getKeyword()));
        compose("live", 0);
        verify("new composition", s -> "音乐live".equals(s.getRoute().getQuery()) &&
            s.getRoute().getKeyword().isEmpty());
        compose("live", 4);
        verify("commit unchanged text", s -> "音乐live".equals(s.getRoute().getKeyword()));
        compose("yinyue", 0);
        verify("pending candidate before navigation", s -> "音乐liveyinyue".equals(s.getRoute().getQuery()));
        WindowAudit.edt(() -> { ChromeKt.shortcut(CommandsKt.getSessions().get(frame), Page.Library); return null; });
        verify("leave search while composing", s -> s.getRoute().getPage() == Page.Library);
        Thread.sleep(850);
        WindowAudit.edt(() -> { ChromeKt.shortcut(CommandsKt.getSessions().get(frame), Page.Search); return null; });
        verify("return to search", s -> s.getRoute().getPage() == Page.Search);
        Thread.sleep(950); // Give a mistakenly restored composition time to submit.
        verify("restore only confirmed text", s -> "音乐live".equals(s.getRoute().getQuery()) &&
            "音乐live".equals(s.getRoute().getKeyword()));
        selectSearch("音乐live".length());
        compose("yin", 0);
        verify("pending replacement before click", s -> "yin".equals(s.getRoute().getQuery()));
        WindowAudit.clickTabs(frame, robot, log, Page.Library, Page.Search);
        Thread.sleep(950);
        verify("tab click does not confirm pinyin", s -> "音乐live".equals(s.getRoute().getQuery()) &&
            "音乐live".equals(s.getRoute().getKeyword()));
    }

    private static void workflows() throws Exception {
        frame = WindowAudit.awaitWindow();
        robot = new Robot();
        Thread.sleep(3600);
        verify("first-run choices", s -> s.getTerms() && !s.getOnboarded());
        capture("guide");
        click(primary(true));
        verify("choose a music platform", s -> s.getOnboarded() && s.getRoute().getPage() == Page.PluginIndexes
            && s.getOnline().getState().getValue().getSubscriptions().isEmpty());
        capture("platforms");
        Point first = primary(false);
        click(first);
        verify("trusted source decision", s -> s.getPrompt() != null && s.getPrompt().getInfo().contains("GJY1026")
            && s.getPrompt().getInitial() == null && ModalGate.INSTANCE.getActive());
        capture("confirm-source");
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        verify("cancel leaves no subscription or plugin", s -> s.getPrompt() == null && !ModalGate.INSTANCE.getActive()
            && s.getOnline().getState().getValue().getSubscriptions().isEmpty()
            && s.getOnline().getState().getValue().getPlugins().isEmpty());
        Thread.sleep(500);
        click(new Point(first.x + 120, first.y));
        verify("custom link field", s -> s.getPrompt() != null && s.getPrompt().getHttps());
        capture("custom");
        String sample = "{\"format\":\"coda-login\",\"version\":1,\"accounts\":[]}";
        paste("https://example.invalid/index.json");
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        paste(sample);
        WindowAudit.press(frame, robot, KeyEvent.VK_ENTER, false);
        capture("blocked");
        verify("blocked paste invalidates previous link and Enter", s -> s.getPrompt() != null && s.getBusy() == 0
            && s.getOnline().getState().getValue().getSubscriptions().isEmpty());
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        verify("link field closes", s -> s.getPrompt() == null && !ModalGate.INSTANCE.getActive());
        Thread.sleep(400);
        WindowAudit.press(frame, robot, KeyEvent.VK_F, true);
        verify("open search", s -> s.getRoute().getPage() == Page.Search);
        Thread.sleep(700);
        paste(sample);
        verify("block before search suggestions", s -> s.getNotice() != null && s.getNotice().getMessage().contains("登录数据")
            && s.getRoute().getQuery().isEmpty() && s.getRoute().getKeyword().isEmpty());
        capture("blocked-search");
        paste("Example song");
        verify("search works after rejected paste", s -> "Example song".equals(s.getRoute().getKeyword()));
        verifySearchInput();
        capture("local-only");
        click(primary(false));
        verify("local-only results link to online setup", s -> s.getRoute().getPage() == Page.PluginIndexes);
        WindowAudit.edt(() -> { ChromeKt.shortcut(CommandsKt.getSessions().get(frame), Page.Library); return null; });
        verify("library navigation", s -> s.getRoute().getPage() == Page.Library);
        WindowAudit.edt(() -> { ChromeKt.shortcut(CommandsKt.getSessions().get(frame), Page.Cloud); return null; });
        verify("cloud without plugins opens platform setup", s -> s.getRoute().getPage() == Page.PluginIndexes
            && s.getOnline().getState().getValue().getAccounts().isEmpty());
        WindowAudit.edt(() -> { frame.setBounds(65, 65, 560, 370); return null; });
        verify("small window", Session::getCompactWindow);
        verify("small platform page", s -> s.getRoute().getPage() == Page.PluginIndexes);
        verify("cloud guidance fades", s -> s.getNotice() == null);
        capture("platforms-compact");
        Point center = WindowAudit.edt(() -> {
            Point p = frame.getLocationOnScreen();
            p.translate(frame.getWidth() / 2, frame.getHeight() / 2);
            return p;
        });
        robot.mouseMove(center.x, center.y);
        robot.mouseWheel(9);
        verify("local installer reachable", s -> s.getRoute().getScroll().getCanScrollBackward()
            && !s.getRoute().getScroll().getCanScrollForward());
        capture("platforms-files");
        log.println("done");
        EventQueue.invokeLater(() -> frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING)));
    }

    public static void main(String[] args) throws Exception {
        if (!System.getProperty("os.name").equals("Linux") || System.getenv("DISPLAY") == null ||
            !System.getenv("DISPLAY").equals(System.getenv("CODA_DISPOSABLE_X11")))
            throw new IllegalStateException("Require a disposable X11 session");
        out = Files.createDirectories(Path.of(args[0]));
        log = new PrintWriter(Files.newBufferedWriter(out.resolve("metrics.txt")), true);
        var prefs = WindowAudit.isolatedPreferences(Files.createTempDirectory("coda-guide-audit-"));
        prefs.putInt("width", 1200);
        prefs.putInt("height", 780);
        prefs.putInt("ui.theme", 1);
        prefs.putInt("disclaimer.acceptedVersion", 1);
        prefs.putBoolean("minimizeToTray", false);
        prefs.putBoolean("hotkeys", false);
        prefs.putBoolean("updates.automatic", false);
        Thread.ofPlatform().daemon().name("getting-started-audit").start(() -> {
            try { workflows(); }
            catch (Throwable ex) {
                ex.printStackTrace(log);
                ex.printStackTrace();
                if (frame != null) try { capture("failure"); } catch (Exception ignored) {}
                Runtime.getRuntime().halt(2);
            }
        });
        coda.MainKt.main(new String[0]);
    }
}
