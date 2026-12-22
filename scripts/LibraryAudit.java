// SPDX-License-Identifier: AGPL-3.0-or-later
// Synthetic catalog, bulk download and listening audits using the real persistence path.
import coda.core.*;
import coda.library.Catalog;
import coda.library.CatalogKt;
import coda.library.DesktopLibrary;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import kotlin.Pair;
import kotlin.coroutines.*;
import kotlinx.coroutines.*;
import org.json.JSONObject;

public final class LibraryAudit {
    private static final int LOCAL = 1_000, JOBS = 60;
    private interface Action { Object run(Continuation<? super Object> continuation); }
    private interface Edit { void run() throws Exception; }

    private static void await(Action job) throws Exception {
        BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, continuation) -> job.run(continuation));
    }

    // Fall back to individual edits when the batch method is unavailable.
    private static void batch(DesktopLibrary library, String name, Edit fallback, Object... args) throws Exception {
        var method = Arrays.stream(DesktopLibrary.class.getMethods()).filter(m -> m.getName().equals(name)).findFirst();
        if (method.isEmpty()) {
            fallback.run();
            return;
        }
        Object[] params = Arrays.copyOf(args, args.length + 1);
        await(c -> {
            params[args.length] = c;
            try { return method.get().invoke(library, params); }
            catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        });
    }

    private static void measure(Path root, String label, Edit action) throws Exception {
        try (var watcher = root.getFileSystem().newWatchService()) {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
            long start = System.nanoTime();
            action.run();
            double elapsed = (System.nanoTime() - start) / 1e6;
            int writes = 0;
            for (WatchKey key; (key = watcher.poll(200, TimeUnit.MILLISECONDS)) != null; key.reset()) {
                for (var event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) throw new AssertionError("Lost file events");
                    if (event.context().toString().endsWith(".tmp")) writes += event.count();
                }
            }
            if (writes == 0) throw new AssertionError("No writes");
            System.out.printf(Locale.ROOT,"%s jobs=%d elapsed=%.2f ms saves=%d catalog=%d B%n",
                label, JOBS, elapsed, writes, Files.size(root.resolve("catalog.json")));
        }
    }

    private static void audit(Path root) throws Exception {
        var entries = new ArrayList<coda.library.Entry>(LOCAL);
        for (int i=0; i<LOCAL; ++i) {
            var song = new Song("local", "l-" + i, "本地歌曲 " + i, "歌手 " + i%24);
            entries.add(new coda.library.Entry(song, "", 0L, 0L, false, false, false, false));
        }
        var catalog = new Catalog(new CollectionState(), entries, List.of(), List.of(), new JSONObject(),
            List.of(), 0L, Set.of(), Map.of(), "");
        Files.writeString(root.resolve("catalog.json"), catalog.json().toString());
        var started = new CountDownLatch(2);
        Resolver held = (song, selection, refresh, continuation) -> {
            started.countDown();
            return DelayKt.awaitCancellation(continuation);
        };
        try (var library = new DesktopLibrary(root, root, held)) {
            if (library.getState().getValue().getLocal().size() != LOCAL) throw new AssertionError("Incomplete catalog");
            var tier = new Selection("lossless", "test", "");
            // Occupy both workers so only the requested user actions write.
            for (String key : List.of("held-1", "held-2")) {
                await(c -> library.download(new Song("test", key, key), tier, false, c));
            }
            if (!started.await(10,TimeUnit.SECONDS)) throw new AssertionError("Missing worker");
            var rows = new ArrayList<Pair<Song, Selection>>(JOBS);
            for (int i=0; i<JOBS; ++i) rows.add(new Pair<>(new Song("test","id-" + i,"测试 " + i), tier));
            measure(root, "enqueue", () -> batch(library, "enqueueDownloads", () -> {
                for (var row : rows) await(c -> library.download(row.getFirst(), row.getSecond(), false, c));
            }, rows, false));
            var downloads = library.getState().getValue().getDownloads();
            var ids = new LinkedHashSet<String>();
            for (int i=0; i<JOBS; ++i) {
                var d = downloads.get(i + 2);
                if (!d.getSong().getKey().equals(rows.get(i).getFirst().getKey()) || d.getStatus()!=DownloadStatus.QUEUED)
                    throw new AssertionError("Order");
                ids.add(d.getId());
            }
            measure(root, "pause", () -> batch(library, "pauseDownloads", () -> {
                for (var id : ids) await(c -> library.pauseDownload(id, c));
            }, ids));
            if (library.getState().getValue().getDownloads().stream().filter(x -> x.getStatus()==DownloadStatus.PAUSED)
                .count()!=JOBS) throw new AssertionError("Pause");
            measure(root, "retry", () -> batch(library, "retryDownloads", () -> {
                for (var id : ids) await(c -> library.retryDownload(id, true, c));
            }, ids, true));
            if (library.getState().getValue().getDownloads().stream().filter(x ->
                x.getStatus()==DownloadStatus.QUEUED && ids.contains(x.getId()) && x.getWaitForUnmetered())
                .count()!=JOBS) throw new AssertionError("Retry");
            measure(root, "cancel", () -> batch(library, "cancelDownloads", () -> {
                for (var id : ids) await(c -> library.cancelDownload(id, c));
            }, ids));
            var remaining = library.getState().getValue().getDownloads();
            if (remaining.size()!=2 || remaining.stream().anyMatch(x -> ids.contains(x.getId())))
                throw new AssertionError("Cancel");
        }
    }

    private static void listening(Path root) throws Exception {
        var track = new Song("local", "example", "往日", "乐团", "音乐", 200_000, null, "D:/音乐/旧.flac");
        var rows = new ArrayList<coda.library.ListeningEvent>(10_000);
        for (int i=0; i<10_000; ++i) rows.add(new coda.library.ListeningEvent("past-" + i, track,
            1_600_000_000_000L - i*200_000L, 90_000, 200_000, "", ""));
        var catalog = new Catalog(new CollectionState(), List.of(), List.of(), rows, new JSONObject(),
            List.of(), 0L, Set.of(), Map.of(), "");
        var path = Files.writeString(root.resolve("catalog.json"), catalog.json().toString());
        Resolver unused = (song, selection, refresh, continuation) -> { throw new AssertionError("Network"); };
        var playing = new Song("local", "new", "现在", "乐团", "音乐", 240_000, null, "D:/音乐/新.flac");
        try (var library = new DesktopLibrary(root, root, unused);
             var watcher = root.getFileSystem().newWatchService()) {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
            long start = System.nanoTime();
            var item = new QueueItem(playing, "current");
            library.setPlayback(() -> new Playback(List.of(item), item.getId(), true, false,
                (System.nanoTime() - start) / 1_000_000L, 240_000, .8f, Repeat.OFF,
                false, false, new Selection(), "", null, null, "", false, null, null,
                null, false, "", "", 0, false, "", false, null));
            var journal = root.resolve("listening.json");
            while (Files.notExists(journal)) {
                var key = watcher.poll(15, TimeUnit.SECONDS);
                if (key==null || System.nanoTime()-start>20_000_000_000L) throw new AssertionError("No checkpoint");
                key.pollEvents();
                key.reset();
            }
            var delta = new JSONObject(Files.readString(journal)).getJSONArray("events");
            if (!delta.getJSONObject(0).getString("id").equals("new")) throw new AssertionError("Stale event");
            var recovered = CatalogKt.loadLibraryFiles(path, journal, null);
            if (recovered.getEvents().size()!=10_000 || !recovered.getEvents().getFirst().getTrack().equals(playing) ||
                !recovered.getEvents().getLast().getId().equals("past-9998")) throw new AssertionError("Crash recovery");
            System.out.println("listening rows=" + delta.length() + " journal=" + Files.size(journal) + " B");
        }
        var restored = CatalogKt.readCatalog(path).getEvents();
        if (restored.size()!=10_000 || !restored.getFirst().getTrack().equals(playing) ||
            Files.exists(root.resolve("listening.json"))) throw new AssertionError("Close");
    }

    private static final int SONGS = 20_000;
    private static final String LIST = "548DCDB7-F684-4965-865C-65F2F1B80BF1";
    // Generate separately so the builder and encoder do not contribute to the measured peak RSS.
    private static void seed(Path path) throws Exception {
        var entries = new ArrayList<coda.library.Entry>(SONGS);
        var songs = new ArrayList<Song>(SONGS);
        for (int i=0; i<SONGS; ++i) {
            var song = new Song("local", "id-" + i, "本地歌曲 " + i, "演唱者 " + i%64,
                "专辑 " + i%1024, 186_000L + i, null, "D:/音乐/曲目 " + i + ".flac");
            songs.add(song);
            entries.add(new coda.library.Entry(song, "a".repeat(64), 12_345_678L + i,
                1_700_000_000_000L + i, false, false, false, false));
        }
        var view = new CollectionState(List.of(), songs.subList(0, 2_000), songs.subList(0, 1_000),
            List.of(new Playlist(LIST, "全部歌曲", songs)), List.of(), List.of("D:/音乐"), "",
            false, null, List.of(), "", null);
        var catalog = new Catalog(view, entries, List.of(), List.of(), new JSONObject(),
            List.of(), 0L, Set.of(), Map.of(), "");
        Files.writeString(path, catalog.json().toString(), StandardOpenOption.CREATE_NEW);
        System.out.println("fixture=" + Files.size(path) + " B");
    }

    private static void catalog(Path root, Path fixture) throws Exception {
        var path = Files.copy(fixture, root.resolve("catalog.json"));
        Resolver unused = (song, selection, refresh, continuation) -> { throw new AssertionError("Network"); };
        long start = System.nanoTime();
        try (var library = new DesktopLibrary(root, root, unused)) {
            var view = library.getState().getValue();
            long loaded = System.nanoTime();
            if (view.getLocal().size()!=SONGS || view.getPlaylists().getFirst().getSongs().size()!=SONGS
                || view.getFavorites().size()!=2_000 || view.getHistory().size()!=1_000)
                throw new AssertionError("Incomplete catalog");
            var last = view.getLocal().getLast();
            if (last != view.getPlaylists().getFirst().getSongs().getLast()) throw new AssertionError("Duplicate song");
            await(c -> library.favorite(last, true, c));
            long stored = System.nanoTime();
            if (library.getState().getValue().getFavorites().getFirst() != last)
                throw new AssertionError("Favorite");
            System.out.printf(Locale.ROOT, "catalog songs=%d load=%.2f ms favorite=%.2f ms file=%d B%n",
                SONGS, (loaded-start)/1e6, (stored-loaded)/1e6, Files.size(path));
        }
        var saved = CatalogKt.readCatalog(path);
        if (saved.getEntries().size()!=SONGS || saved.getView().getFavorites().size()!=2_001 ||
            saved.getView().getFavorites().getFirst()!=saved.getEntries().getLast().getSong() ||
            saved.getView().getPlaylists().getFirst().getSongs().size()!=SONGS) throw new AssertionError("Restore");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("seed")) {
            seed(Path.of(args[1]));
            return;
        }
        var root = Files.createTempDirectory("library-audit-");
        try {
            if (args.length == 1 && args[0].equals("download")) audit(root);
            else if (args.length == 1 && args[0].equals("listening")) listening(root);
            else if (args.length == 2 && args[0].equals("catalog")) catalog(root, Path.of(args[1]));
            else throw new IllegalArgumentException("Use download, listening, seed <new file>, or catalog <fixture>");
        }
        finally {
            try (var paths = Files.walk(root)) {
                for (var file : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
