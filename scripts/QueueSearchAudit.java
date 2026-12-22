// SPDX-License-Identifier: AGPL-3.0-or-later
// Standalone JDK 21 audit with synthetic input. See docs/build.md.
import coda.core.*;
import coda.online.AggregateSearchKt;
import coda.online.RecordingGroup;
import coda.playback.DesktopPlayer;
import coda.playback.MixOptions;
import coda.playback.PlaybackFile;
import coda.playback.Saved;
import coda.ui.ElementsKt;
import coda.ui.ExploreKt;
import coda.ui.SelectionScope;
import coda.ui.SongSelection;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;

public final class QueueSearchAudit {
    private static final int SIZE = 20_000, WARMUP = 6, SAMPLES = 15;
    private static final com.sun.management.ThreadMXBean memory =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static volatile Object sink;
    private interface Task { Object run() throws Exception; }

    private static void measure(String label, int repeats, Task task) throws Exception {
        measure(label, WARMUP, repeats, task);
    }

    private static void measure(String label, int warmup, int repeats, Task task) throws Exception {
        for (int i = 0; i < warmup; i++) sink = task.run();
        long[] times = new long[SAMPLES], bytes = new long[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            long before = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            for (int j = 0; j < repeats; j++) sink = task.run();
            times[i] = (System.nanoTime() - start) / repeats;
            bytes[i] = (memory.getCurrentThreadAllocatedBytes() - before) / repeats;
        }
        Arrays.sort(times);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT, "%-28s %9.3f ms  %11d B allocated%n",
            label, times[SAMPLES / 2] / 1e6, bytes[SAMPLES / 2]);
        sink = null;
    }

    private static void durations() throws Exception {
        measure("format 1000 durations", 20, 4, () -> {
            for (int i = 0; i < 1000; i++) sink = ElementsKt.time(i * 7391L);
            return sink;
        });
    }

    private static void selection() throws Exception {
        var rows = new ArrayList<Song>(SIZE);
        for (int i = 0; i < SIZE; i++) rows.add(new Song("local", "song-" + i, "测试" + i, "艺术家"));
        rows.forEach(Song::getKey);
        var selection = new SongSelection();
        var scope = new SelectionScope(0, "", "", false, 0, false, null);
        selection.replace(rows.subList(0, 15));
        System.out.println("preserves row order=" +
            new ArrayList<>(selection.values()).equals(rows.subList(0, 15)));
        measure("select all (keyboard)", 3, () -> {
            selection.clear();
            selection.replace(rows);
            return selection.toMap();
        });
        try {
            Method include = SongSelection.class.getMethod("include", List.class);
            measure("select all (button)", 2, () -> {
                selection.clear();
                include.invoke(selection, rows);
                return selection.toMap();
            });
        } catch (NoSuchMethodException baseline) {
            measure("select all (button)", 2, () -> {
                selection.clear();
                for (var row : rows) selection.set(row.getKey(), row);
                return selection.toMap();
            });
        }
        measure("shift range", 2, () -> {
            selection.clear();
            selection.pick(rows, SIZE - 1, false, scope);
            selection.pick(rows, 0, true, scope);
            return selection.toMap();
        });
        measure("toggle off and on", 5, () -> {
            selection.pick(rows, 10, false, scope);
            selection.pick(rows, 10, false, scope);
            return selection.toMap();
        });
        if (selection.size() != SIZE) throw new AssertionError("Wrong selection count");
        var page = new Page("", "", rows, List.of(), List.of(), true, List.of(), null, List.of());
        var next = new Page("", "", rows.subList(SIZE - 50, SIZE), List.of(), List.of(), true, List.of(), null, List.of());
        if (ExploreKt.advancesShelf(page, next)) throw new AssertionError("Repeated page");
        measure("repeat page (last 50)", 4, () -> ExploreKt.advancesShelf(page, next));
    }

    private static List<RecordingGroup> group(List<List<Song>> pages) throws Exception {
        return BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, continuation) ->
            AggregateSearchKt.groupRecordings(pages, Set.of("a", "b", "c"), continuation));
    }

    private static List<RecordingGroup> coldGroup(List<List<Song>> pages) throws Exception {
        coda.library.SongsKt.releaseRawAnalysis();
        coda.lyrics.LyricTitle.Companion.clearCache();
        coda.lyrics.LyricTextIdentity.INSTANCE.clearCaches();
        return group(pages);
    }

    private static void search(boolean cold) throws Exception {
        for (int overlap : List.of(0, 20, 100)) {
            var pages = new ArrayList<List<Song>>();
            for (String source : List.of("a", "b", "c")) {
                var rows = new ArrayList<Song>();
                for (int i = 0; i < 300; i++) {
                    String title = "星空下的旋律 " + (i % 100 < overlap ? "" : source) + i;
                    String artist = "演奏者 " + i % 23;
                    String raw = """
                        {"name":"%s","artists":[{"name":"%s"}],"data":{"id":"%s%d"}}""".formatted(title, artist, source, i);
                    rows.add(new Song(source, Integer.toString(i), title, artist, "专辑 " + i / 10,
                        180000 + i, null, null, raw));
                }
                pages.add(rows);
            }
            var groups = group(pages);
            if (groups.size() != 900 - 6 * overlap) throw new AssertionError("Wrong ranking count");
            System.out.printf("overlap=%d%% groups=%d fingerprint=%d%n", overlap, groups.size(), groups.hashCode());
            Task search = cold ? () -> coldGroup(pages) : () -> group(pages);
            measure("group " + overlap + "% overlap", 40, 5, search);
            if (overlap == 20) {
                var sparse = List.of(pages.getFirst(), List.<Song>of(), List.<Song>of());
                measure("first source arrived", 4, cold ? () -> coldGroup(sparse) : () -> group(sparse));
            }
        }
    }

    // Isolate the page in its own stack frame. Keep only weak probes for
    // complete songs and for raw strings, whose lifetime can differ.
    private static void rotate(int round, int extra, List<WeakReference<?>> songs,
                               List<WeakReference<?>> rawData) throws Exception {
        var pages = new ArrayList<List<Song>>();
        String filler = "x".repeat(extra);
        for (String source : List.of("a", "b", "c")) {
            var rows = new ArrayList<Song>();
            for (int i = 0; i < 300; i++) {
                String id = round + "-" + i;
                String artist = "歌手" + i % 31;
                String raw = """
                    {"artists":[{"name":"%s","aliases":["A"]}],"data":{"id":"%s%s","note":"%s"}}"""
                    .formatted(artist, source, id, filler);
                var song = new Song(source, id, "测试 " + id, artist, "专辑 " + i / 10, 180000 + i, null, null, raw);
                songs.add(new WeakReference<>(song));
                rawData.add(new WeakReference<>(raw));
                rows.add(song);
            }
            pages.add(rows);
        }
        if (group(pages).size() != 300) throw new AssertionError("Unexpected grouping");
    }

    private static void retained(String phase, List<WeakReference<?>> songs, List<WeakReference<?>> rawData)
        throws InterruptedException {
        System.gc();
        Thread.sleep(100);
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long live = songs.stream().filter(ref -> !ref.refersTo(null)).count();
        long raw = rawData.stream().filter(ref -> !ref.refersTo(null)).count();
        System.out.printf("%s heap=%d B songs=%d/%d raw=%d/%d%n",
            phase, used, live, songs.size(), raw, rawData.size());
    }

    private static void searchMemory() throws Exception {
        for (int extra : List.of(0, 1500)) {
            var songs = new ArrayList<WeakReference<?>>();
            var raw = new ArrayList<WeakReference<?>>();
            for (int i = 0; i < 24; i++) {
                rotate(i, extra, songs, raw);
                if ((i + 1) % 8 == 0) retained("extra=" + extra + " round=" + (i + 1), songs, raw);
            }
            coda.library.SongsKt.releaseRawAnalysis();
            coda.lyrics.LyricTitle.Companion.clearCache();
            coda.lyrics.LyricTextIdentity.INSTANCE.clearCaches();
            retained("extra=" + extra + " released", songs, raw);
        }
    }

    private static void queue(Path data, String scenario) throws Exception {
        var file = new PlaybackFile(data.toFile());
        var rows = new ArrayList<QueueItem>(SIZE);
        for (int i = 0; i < SIZE; i++) {
            var track = new Song("local", "id-" + i, "测试歌曲 🎼 " + i, "艺术家 " + i % 100, "专辑 " + i / 10,
                480000, null, "C:/Music/album" + i / 10 + "/track" + i + ".flac");
            rows.add(new QueueItem(track, new UUID(0, i).toString()));
        }
        Method save;
        try { save = PlaybackFile.class.getMethod("save", Saved.class, boolean.class); }
        catch (NoSuchMethodException baseline) { save = PlaybackFile.class.getMethod("save", Saved.class); }
        final Method write = save;
        final boolean periodic = save.getParameterCount() == 2;
        // Keep the same audit usable before and after output modes were added.
        var constructor = Arrays.stream(Saved.class.getConstructors())
            .filter(c -> !c.isSynthetic() && c.getParameterCount() >= 5)
            .findFirst().orElseThrow();
        Object[] fields = new Object[constructor.getParameterCount()];
        fields[1] = rows;
        fields[2] = new MixOptions();
        if (fields.length == 6) fields[5] = Saved.class.getMethod("getMode").invoke(new Saved());
        long[] position = {0};
        Task tick = () -> {
            position[0] += 5000;
            var player = new Playback(rows, rows.get(123).getId(), true, false, position[0], 480000,
                .8f, Repeat.OFF, false, false, new Selection(), "", null, null, "", false, null, null,
                null, false, "", "", 0, false, "", false, null);
            fields[0] = player;
            var snapshot = Saved.class.cast(constructor.newInstance(fields));
            if (periodic) write.invoke(file, snapshot, scenario.equals("queue") && position[0] > 5000);
            else write.invoke(file, snapshot);
            return snapshot;
        };
        if (scenario.equals("volume") || scenario.equals("seek")) {
            tick.run();
            controls(data, scenario.equals("volume"));
            return;
        }
        measure(scenario.equals("queue") ? "queue progress" : "queue full save", 1, tick);
        Path main = data.resolve("playback.json"), pointer = data.resolve("playback-progress.json");
        System.out.printf("full=%d B latest=%d B%n", Files.size(main), Files.size(Files.isRegularFile(pointer) ? pointer : main));
        var restored = new PlaybackFile(data.toFile()).load(error -> { throw new AssertionError(error); });
        var state = restored.getPlayer();
        if (!state.getQueue().equals(rows) || !rows.equals(restored.getOrdered()) ||
            !rows.get(123).getId().equals(state.getCurrentId()) || state.getPositionMs() != position[0] ||
            state.getPlaying()) throw new AssertionError("Failed playback round trip");
        System.out.println("queue round trip verified");
    }

    // Count atomic replacements in a disposable directory, including the final
    // close. The player restores paused and must never resolve a stream.
    private static void controls(Path data, boolean volumeGesture) throws Exception {
        Resolver offline = (song, selection, refresh, continuation) -> { throw new AssertionError("Unexpected audio"); };
        float level = 0;
        long position = 0;
        int writes = 0;
        try (var watcher = data.getFileSystem().newWatchService()) {
            data.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
            try (var player = new DesktopPlayer(data.toFile(), data.toFile(), offline)) {
                if (player.getState().getValue().getQueue().size() != SIZE) throw new AssertionError("Empty queue");
                if (volumeGesture) {
                    for (int i = 0; i < 120; i++) {
                        level = .1f + .007f * i;
                        player.volume(level);
                        Thread.sleep(12);
                    }
                    // Let the last gesture settle before the separate close.
                    Thread.sleep(700);
                    if (player.getState().getValue().getVolume() != level) throw new AssertionError("Live volume");
                } else {
                    // Space out commands to expose duplicate saves from a single
                    // jump. A rapid burst would be conflated by the disk writer.
                    for (int i = 1; i <= 15; ++i) {
                        position = i * 1234L;
                        player.seek(position);
                        Thread.sleep(700);
                        if (player.getState().getValue().getPositionMs() != position) throw new AssertionError("Live seek");
                    }
                }
            }
            for (WatchKey key; (key = watcher.poll(200, TimeUnit.MILLISECONDS)) != null; key.reset()) {
                for (var event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) throw new AssertionError("Lost file events");
                    if (event.context().toString().endsWith(".tmp")) writes += event.count();
                }
            }
        }
        var saved = new PlaybackFile(data.toFile()).load(error -> { throw new AssertionError(error); }).getPlayer();
        boolean restored = volumeGesture ? saved.getVolume() == level : saved.getPositionMs() == position;
        if (writes == 0 || saved.getQueue().size() != SIZE || !restored || saved.getPlaying())
            throw new AssertionError("Failed to persist the gesture");
        String label = volumeGesture ? "volume steps=120" : "seek commands=15";
        System.out.println(label + " temp files including close=" + writes + " paused queue verified");
    }

    public static void main(String[] args) throws Exception {
        if (!memory.isThreadAllocatedMemorySupported()) throw new UnsupportedOperationException("Thread allocation counter");
        memory.setThreadAllocatedMemoryEnabled(true);
        if (args.length != 1) throw new IllegalArgumentException("QueueSearchAudit selection|time|search|search-cold|search-memory|queue|full|volume|seek");
        switch (args[0]) {
            case "time" -> durations();
            case "selection" -> selection();
            case "search", "search-cold" -> search(args[0].equals("search-cold"));
            case "search-memory" -> searchMemory();
            case "queue", "full", "volume", "seek" -> {
                var dir = Files.createTempDirectory("coda-audit-");
                try { queue(dir, args[0]); }
                finally {
                    try (var list = Files.list(dir)) {
                        for (var file : list.toList()) Files.delete(file);
                    }
                    Files.delete(dir);
                }
            }
            default -> throw new IllegalArgumentException("Unknown scenario");
        }
    }
}
