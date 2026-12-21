package coda.launcher;

import java.nio.file.Path;

public final class Bootstrap {

    public static void main(String[] ignored) {
        Path home = Path.of("").toAbsolutePath();
        System.setProperty("coda.home", home.toString());
        System.setProperty("coda.cwd", System.getenv("CODA_CWD"));
        coda.MainKt.main(Invocation.decode(System.getenv("CODA_INVOKE")));
    }
}
