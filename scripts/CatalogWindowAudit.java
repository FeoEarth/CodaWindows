// SPDX-License-Identifier: AGPL-3.0-or-later
// Linux only. Run on a disposable X11 desktop with the test classes and
// the synthetic QuickJS sources from CatalogWindowFixture. See docs/build.md.
import coda.online.CatalogWindowFixture;
import coda.system.MusicProxy;
import coda.ui.*;
import java.awt.*;
import java.awt.event.*;
import java.io.PrintWriter;
import java.nio.file.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class CatalogWindowAudit {
    private static Frame frame;
    private static Robot robot;
    private static PrintWriter log;
    private static Path out;

    private static void waitFor(String name, Predicate<Session> expected) throws Exception {
        WindowAudit.awaitState(frame, log, name, expected);
    }

    private static void change(Consumer<Session> fn) throws Exception {
        WindowAudit.edt(() -> {
            fn.accept(CommandsKt.getSessions().get(frame));
            return null;
        });
    }

    private static void capture(String name) throws Exception {
        Thread.sleep(1150);
        change(s -> {
            var route = s.getRoute();
            log.printf("%s page=%s requests=%d%n", name, route.getPage(), route.getCached().size());
        });
        WindowAudit.capture(frame, out, name, log);
    }

    // A size-only X11 configure event can leave AWT reporting (0, 0) for a
    // decorated window elsewhere on the screen. Anchor both sizes explicitly
    // and never feed the window manager's rounded 2x insets into the next move.
    private static void compact(String name, boolean minimum) throws Exception {
        int height = minimum ? 370 : 686;
        change(s -> frame.setBounds(minimum ? 48 : 75, minimum ? 48 : 54, 560, height));
        waitFor(name, s -> {
            var origin = frame.getLocationOnScreen();
            return s.getCompactWindow() && frame.getWidth() == 560 && frame.getHeight() == height &&
                origin.x > 0 && origin.y > 0;
        });
    }

    private static void minimum(String name, int selectSongs) throws Exception {
        compact("minimum client in " + name, true);
        capture(name);
        if (selectSongs > 0) {
            WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
            waitFor("select the visible results at minimum height", s ->
                s.getRoute().getSelected().size() == selectSongs);
            capture(name + "-online-selection");
            var first = WindowAudit.edt(() ->
                CommandsKt.getSessions().get(frame).getSelectionRows().invoke().getFirst().getKey());
            click(43, 232);
            waitFor("the first song is reachable above the compact player", s ->
                s.getRoute().getSelected().size() == selectSongs - 1 &&
                !s.getRoute().getSelected().containsKey(first));
            Thread.sleep(300);
            click(43, 232);
            waitFor("select the same song after resizing", s ->
                s.getRoute().getSelected().size() == selectSongs && s.getRoute().getSelected().containsKey(first));
            click(470, 186);
            waitFor("the source menu fits beside the batch actions", s -> ModalGate.INSTANCE.getActive());
            capture(name + "-sources");
            WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
            waitFor("dismiss only the source menu", s -> !ModalGate.INSTANCE.getActive() &&
                s.getRoute().getSelected().size() == selectSongs);
            WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
            waitFor("leave selection at minimum height", s ->
                s.getRoute().getPage() == Page.Search && s.getRoute().getSelected().isEmpty());
        }
        compact("restore " + name, false);
        Thread.sleep(600);
    }

    private static void open(Page page) throws Exception {
        change(s -> ChromeKt.shortcut(s, page));
        waitFor("open " + page, s -> s.getRoute().getPage() == page);
    }

    private static void flow(boolean enabled) throws Exception {
        WindowAudit.press(frame, robot, KeyEvent.VK_BACK_SLASH, true);
        waitFor(enabled ? "enter flow" : "exit flow", s ->
            s.getShowingFlow() == enabled && (!enabled || s.getFlowKeys() != null));
    }

    private static void selectHistory(String id) throws Exception {
        change(s -> {
            var source = s.getOnline().getState().getValue().getSources().stream()
                .filter(x -> x.getId().equals(id)).findFirst().orElseThrow();
            RecentsKt.selectRecents(s.getRoute(), new RecentSource.Platform(source));
        });
    }

    // Exercise the real row action and its confirmation, never the submit button.
    private static void reviewCloudAction() throws Exception {
        change(s -> {
            var song = s.getRoute().getCached().values().stream().flatMap(q -> q.getPage().getSongs().stream())
                .filter(t -> t.getSourceId().equals("dawn") && t.getTitle().contains("海岸")).findFirst().orElseThrow();
            var actions = DetailsKt.remoteActions(s, song, true);
            actions.stream().filter(a -> a.getFirst().equals("删除云盘歌曲"))
                .findFirst().orElseThrow().getSecond().invoke();
        });
        waitFor("cloud prompt names the correct source and song", s -> s.getPrompt() != null &&
            s.getPrompt().getDestructive() && s.getPrompt().getInfo().contains("朝雾") &&
            s.getPrompt().getInfo().contains("海岸") && ModalGate.INSTANCE.getActive());
        capture("cloud-confirm");
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("cancel preserves the cloud list", s -> s.getPrompt() == null && !ModalGate.INSTANCE.getActive() &&
            s.getRoute().getCached().values().stream().mapToInt(q -> q.getPage().getSongs().size()).sum() == 24);
    }

    private static Rectangle settingsColumn(int offset) throws Exception {
        return WindowAudit.edt(() -> {
            Point p = frame.getLocationOnScreen();
            return new Rectangle(p.x + frame.getWidth() / 2 + offset, p.y + frame.getInsets().top,
                1, frame.getHeight() - frame.getInsets().top - 80);
        });
    }

    private static boolean activeRed(int rgb) {
        var color = new Color(rgb);
        return color.getRed() > 180 && color.getGreen() < 140 && color.getBlue() < 140;
    }

    // Locate the two enabled red switches in the centered settings column.
    // Leave the labels, disk bar and bottom navigation out of the hit test.
    private static int[] enabledSwitches() throws Exception {
        var strip = robot.createScreenCapture(settingsColumn(340));
        var positions = new java.util.ArrayList<Integer>();
        int start = -1;
        for (int y = 0; y < strip.getHeight(); y++) {
            if (activeRed(strip.getRGB(0, y))) {
                if (start < 0) start = y;
            } else if (start >= 0) {
                if (y - start >= 15 && y - start <= 26) positions.add((y + start) / 2);
                start = -1;
            }
        }
        if (positions.size() != 2) throw new IllegalStateException("Missing settings switches: " + positions);
        return new int[] { positions.get(0), positions.get(1) };
    }

    private static void clickSetting(int offset) throws Exception {
        Point where = WindowAudit.edt(() -> {
            if (!frame.isFocused()) throw new IllegalStateException("Window lost focus");
            Point p = frame.getLocationOnScreen();
            p.translate(frame.getWidth() / 2 + 349, frame.getInsets().top + offset);
            return p;
        });
        robot.mouseMove(where.x, where.y);
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    private static void checkLyricSize() throws Exception {
        // Find the first active slider track down the middle of the page.
        // This avoids assuming the exact height of the localized rows above it.
        Rectangle column = settingsColumn(0);
        var strip = robot.createScreenCapture(column);
        for (int y = 0; y < strip.getHeight(); y++) {
            if (!activeRed(strip.getRGB(0, y))) continue;
            robot.mouseMove(column.x, column.y + y + 1);
            robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
            waitFor("lyric size midpoint", s -> s.getLyricSize() == 29);
            WindowAudit.press(frame, robot, KeyEvent.VK_LEFT, false);
            waitFor("fine tune lyric size after click", s -> s.getLyricSize() == 28 &&
                s.getApp().getPreferences().getInt("ui.lyricSize", -1) == 28);
            WindowAudit.press(frame, robot, KeyEvent.VK_RIGHT, false);
            waitFor("one step right", s -> s.getLyricSize() == 29);
            for (int i = 0; i < 3; i++) WindowAudit.press(frame, robot, KeyEvent.VK_LEFT, false);
            waitFor("successive lyric size edits", s -> s.getLyricSize() == 26 &&
                s.getApp().getPreferences().getInt("ui.lyricSize", -1) == 26);
            for (int i = 0; i < 3; i++) WindowAudit.press(frame, robot, KeyEvent.VK_RIGHT, false);
            waitFor("restore lyric size after rapid edits", s -> s.getLyricSize() == 29 &&
                s.getApp().getPreferences().getInt("ui.lyricSize", -1) == 29);
            return;
        }
        throw new IllegalStateException("Missing lyric size slider");
    }

    // Coordinates are in logical units relative to the disposable client area.
    private static void click(int x, int y) throws Exception {
        Point p = WindowAudit.edt(() -> {
            if (!frame.isShowing()) throw new IllegalStateException("Window lost");
            Point origin = frame.getLocationOnScreen();
            origin.translate(frame.getInsets().left + x, frame.getInsets().top + y);
            return origin;
        });
        robot.mouseMove(p.x, p.y);
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    private static void search() throws Exception {
        change(s -> frame.setBounds(48, 40, 1160, 860));
        open(Page.Search);
        change(s -> s.getRoute().setQuery("合辑"));
        waitFor("search merges two catalogs", s -> s.getRoute().getCombined() &&
            s.getRoute().getCached().values().stream().filter(q -> q.getPage().getSongs().size() == 12).count() == 2 &&
            s.getSelectionRows() != null && s.getSelectionRows().invoke() != null && s.getSelectionRows().invoke().size() == 12);
        capture("search");
        click(115, 253);
        waitFor("versions from the combined rail", s -> ModalGate.INSTANCE.getActive());
        capture("search-rail-versions");
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("close the popup without leaving search", s ->
            !ModalGate.INSTANCE.getActive() && s.getRoute().getPage() == Page.Search);
        change(s -> s.getRoute().setCombined(false));
        waitFor("full result list", s -> !s.getRoute().getCombined() && s.getSelectionRows() != null &&
            s.getSelectionRows().invoke() != null && s.getSelectionRows().invoke().size() == 12);
        capture("search-songs");
        click(930, 296);
        waitFor("versions from the single category", s -> ModalGate.INSTANCE.getActive());
        capture("search-versions");
        click(892, 427);
        waitFor("select the same recording on the second platform", s ->
            !ModalGate.INSTANCE.getActive() && s.getRoute().getSelected().size() == 1 &&
            s.getSelectionRows().invoke().getFirst().getSourceId().equals("dusk"));
        change(s -> s.getPlayer().enqueue(java.util.List.of(s.getSelectionRows().invoke().getFirst()), false));
        waitFor("seed a paused queue", s -> s.getPlayerDisplay().getSong() != null &&
            !s.getPlayerDisplay().getPlaying() && s.getPlayerDisplay().getSong().getSourceId().equals("dusk"));
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select all keeps the chosen version in display order", s ->
            s.getRoute().getSelected().getSize() == 12 &&
            s.getSelectionRows().invoke().equals(new java.util.ArrayList<>(s.getRoute().getSelected().getValues())));
        capture("search-selected");
        var selected = WindowAudit.edt(() -> java.util.List.copyOf(
            CommandsKt.getSessions().get(frame).getSelectionRows().invoke()));
        click(955, 71);
        waitFor("batch enqueue follows the visible sort and original platform", s -> {
            var slots = s.getPlayerDisplay().getQueue();
            return s.getRoute().getSelected().isEmpty() && slots.size() == 13 &&
                selected.equals(slots.stream().skip(1).map(coda.core.QueueItem::getSong).toList());
        });
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select again", s -> s.getRoute().getSelected().getSize() == 12);
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("preserve the playing version after clearing selection", s ->
            s.getRoute().getSelected().isEmpty() && s.getSelectionRows().invoke().getFirst().getSourceId().equals("dawn"));
        capture("search-paused");
        compact("compact search", false);
        capture("search-compact");
        minimum("search-minimum", 12);
        click(93, 302);
        waitFor("versions from the compact list", s -> ModalGate.INSTANCE.getActive());
        capture("search-compact-versions");
        click(342, 428);
        waitFor("insert the second platform version without starting playback", s -> {
            var p = s.getPlayerDisplay();
            return !ModalGate.INSTANCE.getActive() && !p.getPlaying() && p.getQueue().size() == 14 &&
                p.getQueue().get(1).getSong().getSourceId().equals("dusk") &&
                !p.getQueue().getFirst().getId().equals(p.getQueue().get(1).getId());
        });
        change(s -> s.setQueue(true));
        capture("search-queue");
        var next = WindowAudit.edt(() -> CommandsKt.getSessions().get(frame).getPlayerDisplay().getQueue().get(1));
        click(508, 161);
        waitFor("open the paused slot's actions", s -> ModalGate.INSTANCE.getActive());
        capture("search-queue-actions");
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("close only the menu", s -> s.getQueue() && !ModalGate.INSTANCE.getActive());
        Thread.sleep(300);
        click(508, 161);
        waitFor("reopen the same slot's actions", s -> ModalGate.INSTANCE.getActive());
        Thread.sleep(300);
        click(389, 549);
        waitFor("remove just the paused slot", s -> !s.getPlayerDisplay().getPlaying() &&
            s.getPlayerDisplay().getQueue().size() == 13 && next.getId().equals(s.getPlayerDisplay().getCurrentId()));
        open(Page.Pending);
        waitFor("paused synthetic tasks", s -> s.getSelectionKeys() != null &&
            s.getLibrary().getState().getValue().getDownloads().size() == 8);
        capture("tasks");
        click(146, 202);
        waitFor("first task selected", s -> s.getRoute().getDownloadPicks().getSize() == 1);
        Thread.sleep(300);
        robot.keyPress(KeyEvent.VK_SHIFT);
        try { click(146, 402); } finally { robot.keyRelease(KeyEvent.VK_SHIFT); }
        waitFor("shift selects the first four visible tasks", s -> {
            var jobs = s.getLibrary().getState().getValue().getDownloads();
            return jobs.subList(0, 4).equals(s.getRoute().getDownloadPicks().ordered(jobs));
        });
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select eight tasks", s -> s.getRoute().getDownloadPicks().getSize() == 8);
        capture("tasks-selected");
        minimum("tasks-minimum", 0);
        // Shrinking the viewport can scroll the focused task into view.
        // Return to the toolbar before using its original client coordinates.
        var panel = WindowAudit.edt(frame::getLocationOnScreen);
        robot.mouseMove(panel.x + 250, panel.y + 360);
        robot.mouseWheel(-10);
        waitFor("back at the batch toolbar after resize", s ->
            s.getRoute().getScroll().getFirstVisibleItemIndex() == 0 &&
            s.getRoute().getScroll().getFirstVisibleItemScrollOffset() == 0 &&
            s.getRoute().getDownloadPicks().getSize() == 8);
        Thread.sleep(300);
        click(485, 199);
        waitFor("review the exact number of pending tasks", s -> s.getPrompt() != null &&
            s.getPrompt().getDestructive() && s.getPrompt().getTitle().contains("8 个下载任务") &&
            s.getPrompt().getInfo().contains("另有 5 项") && s.getPrompt().getInfo().contains("已完成的文件会保留") &&
            ModalGate.INSTANCE.getActive());
        capture("tasks-confirm");
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("dismissing the prompt preserves all eight tasks and picks", s -> s.getPrompt() == null &&
            !ModalGate.INSTANCE.getActive() && s.getLibrary().getState().getValue().getDownloads().size() == 8 &&
            s.getRoute().getDownloadPicks().getSize() == 8);
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("escape clears only the task selection", s -> s.getRoute().getPage() == Page.Pending &&
            s.getRoute().getDownloadPicks().getSize() == 0);
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("reselect only the disposable fixture", s -> s.getRoute().getDownloadPicks().getSize() == 8 &&
            s.getLibrary().getState().getValue().getDownloads().stream().allMatch(job ->
                job.getSong().getTitle().startsWith("离线任务 ") && job.getStatus() == coda.core.DownloadStatus.PAUSED));
        Thread.sleep(350);
        click(485, 199);
        waitFor("repeat the task confirmation", s -> s.getPrompt() != null &&
            s.getPrompt().getConfirm().equals("移除任务") && ModalGate.INSTANCE.getActive());
        Thread.sleep(350);
        click(350, 446);
        waitFor("remove the eight fixtures and dismiss the selection", s -> s.getPrompt() == null &&
            s.getLibrary().getState().getValue().getDownloads().isEmpty() &&
            s.getRoute().getDownloadPicks().getSize() == 0 && s.getBusy() == 0);
        capture("tasks-cleared");
        pagination();
    }

    private static void pagination() throws Exception {
        open(Page.Search);
        change(s -> {
            var route = s.getRoute();
            route.setCombined(false);
            route.setSort(0);
            route.setQuery("分页");
        });
        waitFor("both providers have paged results", s -> "分页".equals(s.getRoute().getKeyword()) &&
            s.getSelectionRows() != null && s.getSelectionRows().invoke() != null &&
            s.getSelectionRows().invoke().size() == 24 &&
            s.getRoute().getCached().values().stream().filter(q -> q.getPage().getSongs().size() == 24).count() == 2);
        click(135, 80);
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("selecting query text leaves songs alone", s -> s.getRoute().getSelected().isEmpty());
        WindowAudit.press(frame, robot, KeyEvent.VK_TAB, false);
        click(143, 238);
        waitFor("select only the loaded page", s -> s.getRoute().getSelected().size() == 24);
        var original = WindowAudit.edt(() -> CommandsKt.getSessions().get(frame).getRoute().getSelected().toMap());
        capture("search-page-one");
        var point = WindowAudit.edt(() -> frame.getLocationOnScreen());
        robot.mouseMove(point.x + 250, point.y + 400);
        for (int page = 0; page < 2; page++) {
            for (int step = 0; step < 6; step++) robot.mouseWheel(8);
            int raw = page == 0 ? 37 : 50;
            waitFor("keep raw offsets through " + raw, s -> s.getRoute().getCached().values().stream()
                .filter(q -> q.getPage().getSongs().size() >= raw && !q.getLoading()).count() == 2);
        }
        waitFor("stop on the repeated page and preserve selection", s -> {
            var rows = s.getSelectionRows().invoke();
            return rows != null && rows.size() == 36 && rows.stream().map(coda.core.Song::getKey).distinct().count() == 36 &&
                original == s.getRoute().getSelected().toMap() &&
                s.getRoute().getCached().values().stream().filter(q -> q.getPage().getSongs().size() == 50 &&
                    q.getRound() == 2 && q.getError() == null && !q.getCanAutoPage()).count() == 2;
        });
        robot.mouseWheel(10);
        waitFor("manual load button is reachable above the compact player", s -> {
            var state = s.getRoute().getScrolls().get(new SearchPosition("", coda.core.Category.SONG, ""));
            if (state == null || state.getCanScrollForward()) return false;
            var layout = state.getLayoutInfo();
            var last = layout.getVisibleItemsInfo().getLast();
            return last.getIndex() == layout.getTotalItemsCount() - 1 &&
                last.getOffset() + last.getSize() <= layout.getViewportEndOffset() - layout.getAfterContentPadding();
        });
        capture("search-page-tail");
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select the new visible order", s -> s.getRoute().getSelected().size() == 36);
        change(s -> s.getRoute().setQuery("夜航"));
        waitFor("new query discards the old page and selection", s ->
            "夜航".equals(s.getRoute().getKeyword()) && s.getRoute().getSelected().isEmpty() &&
            s.getSelectionRows() != null && s.getSelectionRows().invoke() != null &&
            s.getSelectionRows().invoke().size() == 1 && s.getSelectionRows().invoke().getFirst().getTitle().equals("夜航"));
        capture("search-query-changed");
        change(s -> {
            s.getRoute().setCombined(true);
            s.getRoute().setPlatform("local");
            s.getRoute().setQuery("本地验收");
        });
        waitFor("single-category local search in the full list", s ->
            "本地验收".equals(s.getRoute().getKeyword()) && s.getSelectionRows() != null &&
            s.getSelectionRows().invoke() != null && s.getSelectionRows().invoke().size() == 20_000);
        capture("search-local");
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("20k local songs in visible order", s -> s.getRoute().getSelected().size() == 20_000 &&
            s.getSelectionRows().invoke().equals(new java.util.ArrayList<>(s.getRoute().getSelected().getValues())));
        capture("search-local-selected");
        var paused = WindowAudit.edt(() -> CommandsKt.getSessions().get(frame).getPlayerDisplay());
        for (int x : new int[]{357, 397}) {
            var prior = WindowAudit.edt(() -> CommandsKt.getSessions().get(frame).getNotice());
            click(x, 71);
            waitFor("unlinked backup keeps the queue and selection", s ->
                s.getNotice() != null && s.getNotice() != prior && s.getNotice().getMessage().contains("匹配本地文件") &&
                s.getRoute().getSelected().size() == 20_000 && !s.getPlayerDisplay().getPlaying() &&
                paused.getCurrentId().equals(s.getPlayerDisplay().getCurrentId()) &&
                paused.getQueue().equals(s.getPlayerDisplay().getQueue()));
        }
        capture("search-local-unlinked");
        minimum("search-minimum-selected", 0);
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("exit the large selection in place", s -> s.getRoute().getPage() == Page.Search &&
            s.getRoute().getSelected().isEmpty() && s.getSelectionRows().invoke().size() == 20_000);
    }

    // Test-only reachability probes. Collect outside the EDT after a completed
    // UI transition. These samples are not frame-time or application-GC data.
    private static void memorySample(int round,
            java.util.List<java.lang.ref.WeakReference<Object>> selections,
            java.util.List<java.lang.ref.WeakReference<Object>> requests) throws Exception {
        WindowAudit.edt(() -> null);
        System.gc();
        var heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        var status = Files.readAllLines(Path.of("/proc/self/status"));
        var rss = status.stream().filter(x -> x.startsWith("VmRSS:") || x.startsWith("VmHWM:")).toList();
        log.printf("memory round=%d heapUsed=%d heapCommitted=%d selections=%d/%d requests=%d/%d process=%s%n",
            round, heap.getUsed(), heap.getCommitted(),
            selections.stream().filter(w -> !w.refersTo(null)).count(), selections.size(),
            requests.stream().filter(w -> !w.refersTo(null)).count(), requests.size(), rss);
    }

    private static void memory() throws Exception {
        var selections = new java.util.ArrayList<java.lang.ref.WeakReference<Object>>();
        var requests = new java.util.ArrayList<java.lang.ref.WeakReference<Object>>();
        change(s -> frame.setBounds(48, 40, 880, 720));
        open(Page.Search);
        change(s -> s.getRoute().setCombined(false));
        int rounds = Boolean.getBoolean("coda.audit.c1") ? 48 : 32;
        var os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        long cpu = os.getProcessCpuTime(), start = System.nanoTime();
        for (int round = 1; round <= rounds; ++round) {
            change(s -> s.getRoute().setQuery("本地验收"));
            waitFor("local results ready", s -> s.getRoute().getKeyword().equals("本地验收") &&
                s.getSelectionRows() != null && s.getSelectionRows().invoke() != null &&
                s.getSelectionRows().invoke().size() == 20_000 && s.getRoute().getSelected().isEmpty());
            if (round == 1) {
                click(138, 79);
                WindowAudit.press(frame, robot, KeyEvent.VK_TAB, false);
            }
            WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
            waitFor("select 20k", s -> s.getRoute().getSelected().size() == 20_000);
            change(s -> selections.add(new java.lang.ref.WeakReference<>(s.getRoute().getSelected().toMap())));
            WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
            waitFor("release 20k", s -> s.getRoute().getSelected().isEmpty() && s.getRoute().getPage() == Page.Search);
            change(s -> s.getRoute().setQuery("合辑"));
            waitFor("rank remote results", s -> s.getRoute().getKeyword().equals("合辑") &&
                s.getRoute().getCached().values().stream().filter(q -> q.getPage().getSongs().size() == 12).count() == 2 &&
                s.getSelectionRows() != null && s.getSelectionRows().invoke() != null && s.getSelectionRows().invoke().size() == 12);
            change(s -> s.getRoute().getCached().values().stream().filter(q -> q.getPage().getSongs().size() == 12)
                .forEach(q -> requests.add(new java.lang.ref.WeakReference<>(q))));
            if (round == 1 || round % 4 == 0) memorySample(round, selections, requests);
        }
        change(s -> s.getRoute().setQuery("夜航"));
        waitFor("evict final groups", s -> s.getRoute().getKeyword().equals("夜航") &&
            s.getSelectionRows() != null && s.getSelectionRows().invoke() != null && s.getSelectionRows().invoke().size() == 1 &&
            s.getRoute().getCached().values().stream().noneMatch(q -> q.getPage().getSongs().size() == 12));
        log.printf("rounds=%d elapsedMs=%d cpuMs=%d%n",
            rounds, (System.nanoTime() - start) / 1_000_000, (os.getProcessCpuTime() - cpu) / 1_000_000);
        capture("memory-final");
        memorySample(rounds + 1, selections, requests);
    }

    private static void workflows(String mode) throws Exception {
        frame = WindowAudit.awaitWindow();
        robot = new Robot(frame.getGraphicsConfiguration().getDevice());
        robot.setAutoDelay(55);
        waitFor("two synthetic sources", s -> s.getOnline().getState().getValue().getSources().size() == 2);
        change(s -> s.setFlowDefault(false));
        if (!mode.equals("catalog")) {
            if (mode.equals("memory")) memory(); else search();
            log.println("done");
            Files.createFile(Path.of(System.getProperty("user.home"), "quit"));
            return;
        }
        open(Page.Home);
        capture("home");
        open(Page.Collections);
        waitFor("active albums only", s -> s.getRoute().getCached().size() == 2 &&
            s.getRoute().getCached().values().stream().allMatch(q -> q.getPage().getEntries().size() == 8));
        capture("albums");
        flow(true);
        capture("album-flow");
        flow(false);
        change(s -> s.getRoute().setFlowKind(4));
        waitFor("artists loaded", s -> s.getRoute().getCached().values().stream()
            .filter(q -> q.getPage().getEntries().size() == 6).count() == 2);
        capture("artists");
        open(Page.Cloud);
        waitFor("cloud songs and unmatched files", s -> s.getRoute().getCached().size() == 2 &&
            s.getRoute().getCached().values().stream().allMatch(q ->
                q.getPage().getSongs().size() == 12 && q.getPage().getFiles().size() == 1));
        capture("cloud");
        change(s -> s.getRoute().setQuery("海岸"));
        capture("cloud-filtered");
        reviewCloudAction();
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select both filtered cloud recordings", s -> s.getRoute().getSelected().getSize() == 2);
        WindowAudit.press(frame, robot, KeyEvent.VK_ESCAPE, false);
        waitFor("dismiss cloud selection", s -> s.getRoute().getSelected().isEmpty());
        change(s -> s.getRoute().setFilter("dawn"));
        capture("cloud-single");
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select one drive only", s -> s.getRoute().getSelected().getSize() == 1 &&
            s.getRoute().getSelected().getValues().iterator().next().getSourceId().equals("dawn"));
        open(Page.History);
        waitFor("local history by default", s -> s.getRoute().getRecentSource() instanceof RecentSource.Local);
        capture("local");
        waitFor("no platform requests for local history", s -> s.getRoute().getCached().isEmpty());
        selectHistory("dawn");
        waitFor("single requested platform", s -> s.getRoute().getCached().size() == 1 && s.getSelectionKeys() != null &&
            s.getRoute().getCached().values().stream().allMatch(q -> q.getPage().getSongs().size() == 12));
        capture("recent");
        WindowAudit.press(frame, robot, KeyEvent.VK_A, true);
        waitFor("select current platform only", s -> s.getRoute().getSelected().getSize() == 12 &&
            s.getRoute().getSelected().getValues().stream().allMatch(x -> x.getSourceId().equals("dawn")));
        selectHistory("dusk");
        waitFor("switch platform clears selection", s -> s.getRoute().getSelected().isEmpty() &&
            s.getRoute().getCached().size() == 2 &&
            s.getRoute().getCached().values().stream().allMatch(q -> q.getPage().getSongs().size() == 12));
        flow(true);
        capture("recent-flow");
        flow(false);
        open(Page.Network);
        capture("network");
        int proxy = enabledSwitches()[0];
        clickSetting(proxy);
        waitFor("switch music requests to direct", s -> !MusicProxy.INSTANCE.getEnabled() &&
            !s.getApp().getPreferences().getBoolean(MusicProxy.PREFERENCE, true));
        Thread.sleep(350);
        clickSetting(proxy);
        waitFor("restore system proxy for music", s -> MusicProxy.INSTANCE.getEnabled() &&
            s.getApp().getPreferences().getBoolean(MusicProxy.PREFERENCE, false));
        open(Page.Lyrics);
        capture("lyrics-size");
        checkLyricSize();
        open(Page.Storage);
        capture("storage");
        int[] switches = enabledSwitches();
        clickSetting(switches[1]);
        waitFor("fixed cache enabled", s -> !s.getApp().getPreferences().getBoolean("cache.automatic", true)
            && s.getApp().getPlaybackCacheMiB().getValue() == 768);
        capture("storage-manual");
        clickSetting(switches[0]);
        waitFor("cache disabled", s -> !s.getApp().getPreferences().getBoolean("cache.enabled", true)
            && s.getApp().getPlaybackCacheMiB().getValue() == 0);
        capture("storage-disabled");
        clickSetting(switches[0]);
        waitFor("fixed cache restored", s -> s.getApp().getPreferences().getBoolean("cache.enabled", false)
            && s.getApp().getPlaybackCacheMiB().getValue() == 768);
        Thread.sleep(300);
        clickSetting(switches[1]);
        waitFor("automatic cache restored", s -> s.getApp().getPreferences().getBoolean("cache.automatic", false));
        change(s -> frame.setBounds(75, 54, 560, 685));
        waitFor("compact storage", Session::getCompactWindow);
        capture("storage-compact");
        click(427, 141);
        waitFor("storage shortcut reaches the location controls", s ->
            s.getRoute().getScroll().getFirstVisibleItemIndex() == 1);
        capture("storage-locations");
        Point center = WindowAudit.edt(() -> {
            Point p = frame.getLocationOnScreen();
            p.translate(frame.getWidth() / 2, frame.getHeight() / 2);
            return p;
        });
        robot.mouseMove(center.x, center.y);
        robot.mouseWheel(12);
        waitFor("compact cache settings reachable", s -> s.getRoute().getScroll().getCanScrollBackward() &&
            !s.getRoute().getScroll().getCanScrollForward());
        capture("storage-scrolled");
        open(Page.History);
        selectHistory("dusk");
        waitFor("compact history list", s -> s.getSelectionKeys() != null && !s.getShowingFlow() &&
            s.getRoute().getCached().values().stream().anyMatch(q -> q.getPage().getSongs().size() == 12));
        capture("recent-compact");
        log.println("done");
        Files.createFile(Path.of(System.getProperty("user.home"), "quit"));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 && (args.length != 2 || !(args[1].equals("search") || args[1].equals("memory"))))
            throw new IllegalArgumentException("CatalogWindowAudit <outDirectory> [search|memory]");
        if (args.length == 2 && (!System.getProperty("os.name").equals("Linux") ||
            System.getenv("DISPLAY") == null || !System.getenv("DISPLAY").equals(System.getenv("CODA_DISPOSABLE_X11"))))
            throw new IllegalStateException("Require a disposable X11 session for search input");
        out = Files.createDirectories(Path.of(args[0]));
        log = new PrintWriter(Files.newBufferedWriter(out.resolve("metrics.txt")), true);
        Thread.ofPlatform().daemon().name("catalog-audit").start(() -> {
            try { workflows(args.length == 2 ? args[1] : "catalog"); }
            catch (Throwable ex) {
                ex.printStackTrace(log);
                ex.printStackTrace();
                if (frame != null) try { capture("failure"); } catch (Exception ignored) {}
                Runtime.getRuntime().halt(2);
            }
        });
        CatalogWindowFixture.main(args.length == 2 ? new String[]{"search"} : new String[0]);
    }
}
