// SPDX-License-Identifier: AGPL-3.0-or-later
// Run from an isolated Windows test desktop. No file is opened or saved.
import coda.system.FilePickerKt;
import com.sun.jna.platform.win32.User32;
import java.awt.EventQueue;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import kotlin.Unit;

public final class PickerAudit {
    private static void check(String mode) {
        var title = "Coda 文件窗口检查 · " + mode;
        var observed = new AtomicBoolean();
        var files = FilePickerKt.pickFiles(null, title, mode.equals("folder"), mode.equals("multiple"),
            mode.equals("save") ? "示例.json" : null, List.of("json"), cancel -> {
                Thread.ofPlatform().daemon().start(() -> {
                    for (int n = 0; n < 100; n++) {
                        var handle = User32.INSTANCE.FindWindow(null, title);
                        if (handle != null && User32.INSTANCE.IsWindowVisible(handle)) {
                            observed.set(true);
                            break;
                        }
                        try { Thread.sleep(100); }
                        catch (InterruptedException ex) { break; }
                    }
                    // Exercise the same cancellation route as plugin revocation.
                    EventQueue.invokeLater(cancel::invoke);
                });
                return Unit.INSTANCE;
            });
        if (!observed.get() || !files.isEmpty()) throw new AssertionError("Unexpected picker result: " + mode);
        System.out.println("Visible and cancelled via EDT: " + mode);
    }

    public static void main(String[] args) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) throw new IllegalStateException("Needs Windows");
        Thread.ofPlatform().daemon().start(() -> {
            try { Thread.sleep(45000); } catch (InterruptedException ignored) { return; }
            System.err.println("Windows picker test timed out");
            Runtime.getRuntime().halt(124);
        });
        for (String mode : List.of("multiple","folder","save"))
            EventQueue.invokeAndWait(() -> check(mode));
        System.exit(0);
    }
}
