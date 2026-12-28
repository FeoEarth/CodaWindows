// SPDX-License-Identifier: AGPL-3.0-or-later
// Run outside the distribution, with only the packaged jars and JNI library.
// Optionally supply the unmodified qishui 1.1.1 archive and a public PNG as local files.
import coda.core.Page;
import coda.online.*;
import coda.plugins.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.Unit;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import okhttp3.HttpUrl;

public final class ImportAudit {
    private static final String SOURCE = """
        // @name Import
        lx.on('request',async()=> 'https://example.org/song');
        lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}});
        """;
    private static final String ORIGIN = "https://example.org/source.js";

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    private static void lx(File root) {
        var count = new AtomicInteger();
        var choice = new LxChoice(Set.of("example.org"),true,false,LxAccessMode.Strict,false,false,false,HttpMode.Blocked,null);
        var first = "lx.request('https://optional.example.org/check',(error)=>{if (error) {\n" + SOURCE + "}});\r\n";
        try (var registry = new LxRegistry(root, null, ask -> { count.incrementAndGet(); return AddressChoice.Deny; }, review -> choice)) {
            registry.install(first,ORIGIN,true);
            var id = registry.list().getFirst().getId();
            for (int n = 1; n < 16; n++) registry.install(SOURCE + "// " + n, null,true);
            var clipboard = (LxClipboardItem.Script)LxClipboardKt.parseLxClipboard("\uFEFF" + first,false).getFirst();
            check(clipboard.getText().equals(first));
            registry.install(clipboard.getText(),ORIGIN,true);
            registry.review(id);
            check(count.get() == 1);
            var binding = registry.binding(id);
            try {
                registry.update(id, origin -> "throw new Error('broken')");
                throw new AssertionError("accepted broken update");
            } catch (Exception e) {
                check(e instanceof LxInstallFailure failure && failure.getIssue() == LxIssue.Script);
            }
            check(registry.binding(id).equals(binding));
            check(registry.update(id, origin -> SOURCE + "// updated"));
            check(!registry.binding(id).equals(binding));
            try {
                registry.install(SOURCE + "// extra",null,true);
                throw new AssertionError("accepted 17 sources");
            } catch (Exception e) {
                check(e instanceof LxInstallFailure failure && failure.getIssue() == LxIssue.Full);
            }
        }
        try (var registry = new LxRegistry(root,null, ask -> AddressChoice.Deny, review -> choice)) {
            registry.restore();
            check(registry.list().size() == 16);
            for (var item : registry.list()) {
                check(item.getEnabled() && item.getError() == null);
                registry.binding(item.getId());
            }
        }
        System.out.println("LX optional request, clipboard, reload at capacity, failed update rollback and restore passed");
    }
    private static void startup(File root) throws Exception {
        var origin = java.net.URI.create("https://busy.example.org");
        var source = """
            // @author Sample
            if (lx.currentScriptInfo.author !== 'Sample' || lx.currentScriptInfo.homepage !== '') throw Error('metadata')
            lx.request('https://busy.example.org/check', (error, response, body) => {
                if (!error || response !== null || body !== null) throw Error('unexpected response')
            """ + SOURCE + "})";
        var folder = Files.createDirectories(root.toPath().resolve("本地音源"));
        var file = Files.writeString(folder.resolve("启动检查 01.js"),source).toAbsolutePath();
        var cooldown = LxServiceCooldown.INSTANCE;
        cooldown.note(origin,429,"120");
        try {
            for (boolean offline : new boolean[]{false,true}) {
                var path = new File(root,offline ? "offline" : "limited");
                var choice = new LxChoice(Set.of(),false,false,LxAccessMode.Strict,false,false,offline,HttpMode.Blocked,null);
                var count = new AtomicInteger();
                try (var host = new PluginHost(new File(root,"plugins"),new PluginCipher(new byte[32]),message -> Unit.INSTANCE);
                     var registry = new LxRegistry(path,null,r -> { count.incrementAndGet(); return AddressChoice.Allow; },r -> choice)) {
                    var management = new Management(new Gateway(host,registry,null),null);
                    BuildersKt.<Unit>runBlocking(EmptyCoroutineContext.INSTANCE,(scope,c) -> management.install(file.toString(),c));
                    check(count.get() == (offline ? 0 : 1));
                    check(registry.list().getFirst().getSources().equals(java.util.List.of("kw")));
                }
                try (var registry = new LxRegistry(path,null,r -> { throw new AssertionError(); },r -> choice)) {
                    registry.restore();
                    check(registry.list().getFirst().getError() == null);
                    registry.binding(registry.list().getFirst().getId());
                }
            }
        } finally { cooldown.clear(); }
        System.out.println("LX Unicode file import, startup during cooldown, offline initialization and restore passed");
    }
    private static void qishui(Path root, Path file) throws Exception {
        try (var host = new PluginHost(root.resolve("plugins").toFile(),new PluginCipher(new byte[32]),message -> Unit.INSTANCE);
             var registry = new LxRegistry(root.resolve("empty").toFile(),null,ask -> AddressChoice.Deny,review -> { throw new AssertionError(); });
             var stream = Files.newInputStream(file)) {
            var stage = ((PluginImport.Bundle)host.getPackages().inspect(stream,"qishui.codaplugin",null)).getStaged();
            var digest = stage.getDigest();
            check(digest.equals("6e72190e6bf96eec5a428945b2b1c7f9e2b43a2fab7dc8afd0c2cf7be0d5c130"));
            var denied = new PluginGrants().getDeniedFeatures();
            var offline = new PluginGrants(Set.of("storage","secrets"),Set.of(),Map.of(),denied,false,false,HttpMode.Blocked);
            host.install(stage,offline,true,Map.of("qishui",SourceMode.Enabled));
            var gate = new Gateway(host,registry,null);
            BuildersKt.<Unit>runBlocking(EmptyCoroutineContext.INSTANCE,(scope,c) -> gate.refresh(c));
            var source = gate.source("qishui");
            check(source.getCanBrowseShelves() && !source.getMembers().contains("getShelves"));
            var catalog = new MusicCatalog(gate);
            Page page = BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE,
                (scope,c) -> catalog.browse("qishui","getShelves",0,"",c));
            check(page.getEntries().size() == 1 && page.getEntries().getFirst().getId().equals("recommended"));
            var grants = new PluginGrants(Set.of("net"),Set.of("*.qishui.com"),Map.of(),denied,false,false,HttpMode.Blocked);
            for (int cdn : new int[]{3,6}) {
                var image = HttpUrl.get("https://p"+cdn+"-luna.douyinpic.com/img/cover.png");
                check(ArtworkRulesKt.displayOrigin(digest,"qishui",grants,image));
                check(!ArtworkRulesKt.displayOrigin(digest,"qishui",offline,image));
            }
        }
        System.out.println("Verified Qishui archive, static playlist shelf, artwork rules and disabled network access");
    }
    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("CodaImports");
        try {
            lx(root.resolve("sources").toFile());
            startup(root.resolve("startup").toFile());
            if (args.length > 0) qishui(root,Path.of(args[0]));
            if (args.length > 1) {
                var jpeg = ArtworkKt.displayJpeg(Files.readAllBytes(Path.of(args[1])));
                check(jpeg.length > 4 && jpeg[0] == -1 && jpeg[1] == -40);
                System.out.println("Artwork decode passed");
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
