// SPDX-License-Identifier: AGPL-3.0-or-later
// Paused, disposable desktop only. This checks the UI without opening a device.
import coda.playback.OutputMode;
import coda.ui.*;
import java.awt.*;
import java.awt.event.*;
import java.io.PrintWriter;
import java.nio.file.*;

public final class OutputWindowAudit {
    private static void inspect(Path out, Path profile, PrintWriter log) throws Exception {
        var frame = WindowAudit.awaitWindow();
        WindowAudit.awaitState(frame,log,"home",s -> s.getRoute().getPage() == Page.Home);
        var session = WindowAudit.edt(() -> CommandsKt.getSessions().get(frame));
        var player = session.getPlayer();
        var tracks = WindowAudit.tracks(profile);
        player.enqueue(tracks,false);
        WindowAudit.awaitState(frame,log,"paused",s -> tracks.getFirst().equals(s.getPlayerDisplay().getSong())
            && !s.getPlayerDisplay().getPlaying() && s.getAudioRoute().getMode() == OutputMode.Standard);
        var initial = player.getState().getValue();
        WindowAudit.edt(() -> { session.go(Page.Devices,"",null,null,""); return null; });
        WindowAudit.awaitState(frame,log,"devices",s -> s.getRoute().getPage() == Page.Devices);
        var keys = new Robot();
        keys.mouseMove(12,12);
        for (var mode : OutputMode.values()) {
            // Render a restored preference. Only Windows can acquire the two exclusive sinks.
            player.chooseOutputMode(mode);
            WindowAudit.awaitState(frame,log,mode.name(),s -> s.getAudioRoute().getMode() == mode
                && s.getAudioRoute().getDeviceFormat() == null && !s.getPlayerDisplay().getPlaying()
                && s.getDirectOutput() == (mode == OutputMode.Direct));
            Thread.sleep(1050);
            WindowAudit.capture(frame,out,mode.name(),log);
        }
        player.volume(.17f);
        player.autoMix(!initial.getAutoMix());
        WindowAudit.edt(() -> { session.setFull(true); return null; });
        WindowAudit.awaitState(frame,log,"full player",Session::getFull);
        Thread.sleep(900);
        WindowAudit.edt(() -> { session.go(Page.Devices,"",null,null,""); return null; });
        WindowAudit.awaitState(frame,log,"device sheet",s -> ModalGate.INSTANCE.getActive() && s.getPlayerSheet() != null
            && s.getPlayerSheet().getTool() == PlayerTool.Devices);
        Thread.sleep(1550);
        WindowAudit.capture(frame,out,"sheet",log);
        WindowAudit.edt(() -> { DevicesKt.selectOutputMode(session,OutputMode.Standard); return null; });
        WindowAudit.awaitState(frame,log,"shared output",s -> s.getAudioRoute().getMode() == OutputMode.Standard);
        WindowAudit.edt(() -> { DevicesKt.selectOutputMode(session,OutputMode.Direct); return null; });
        WindowAudit.awaitState(frame,log,"direct volume warning",s -> s.getPrompt() != null
            && s.getPrompt().getInfo().contains("音量") && s.getAudioRoute().getMode() == OutputMode.Standard);
        Thread.sleep(1500);
        WindowAudit.capture(frame,out,"warning",log);
        WindowAudit.press(frame,keys,KeyEvent.VK_ESCAPE,false);
        WindowAudit.awaitState(frame,log,"dismiss warning only",s -> s.getPrompt() == null
            && s.getPlayerSheet() != null && s.getAudioRoute().getMode() == OutputMode.Standard);
        // Pressing Enter a second time while opening the prompt must be safe.
        // This entire audit runs paused in a disposable profile, without an audio device.
        for (boolean confirm : new boolean[]{false,true}) {
            WindowAudit.edt(() -> { DevicesKt.selectOutputMode(session,OutputMode.Direct); return null; });
            WindowAudit.awaitState(frame,log,"confirm hardware volume",s -> s.getPrompt() != null
                && s.getPrompt().getConfirm().contains("调低") && s.getAudioRoute().getMode() == OutputMode.Standard);
            Thread.sleep(750);
            if (confirm) {
                WindowAudit.press(frame,keys,KeyEvent.VK_TAB,false);
                Thread.sleep(200);
            }
            WindowAudit.press(frame,keys,KeyEvent.VK_ENTER,false);
            WindowAudit.awaitState(frame,log,confirm ? "explicit direct confirmation" : "safe default cancellation",
                s -> s.getPrompt() == null && s.getPlayerSheet() != null && !s.getPlayerDisplay().getPlaying()
                    && s.getAudioRoute().getMode() == (confirm ? OutputMode.Direct : OutputMode.Standard));
        }
        Thread.sleep(450);
        WindowAudit.press(frame,keys,KeyEvent.VK_ESCAPE,false);
        WindowAudit.awaitState(frame,log,"dismiss sheet",s -> s.getPlayerSheet() == null && s.getFull());
        WindowAudit.edt(() -> {
            session.setFull(false);
            frame.setBounds(48,48,560,440);
            return null;
        });
        WindowAudit.awaitState(frame,log,"compact devices",s -> !s.getFull() && s.getRoute().getPage() == Page.Devices);
        Thread.sleep(1100);
        WindowAudit.capture(frame,out,"compact",log);
        var bounds = WindowAudit.edt(frame::getBounds);
        keys.mouseMove(bounds.x + bounds.width * 2 / 3, bounds.y + bounds.height / 2);
        keys.mouseWheel(13);
        Thread.sleep(800);
        WindowAudit.capture(frame,out,"compact-scroll",log);
        player.chooseOutputMode(OutputMode.Standard);
        WindowAudit.awaitState(frame,log,"preserved DSP controls and transport",s -> {
            var p = s.getPlayerDisplay();
            return s.getAudioRoute().getMode() == OutputMode.Standard && !p.getPlaying()
                && p.getVolume() == initial.getVolume() && p.getAutoMix() == initial.getAutoMix()
                && p.getPositionMs() == initial.getPositionMs() && p.getQueue().equals(initial.getQueue())
                && p.getCurrentId().equals(initial.getCurrentId()) && p.getError() == null;
        });
        EventQueue.invokeLater(() -> frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING)));
    }

    public static void main(String[] args) throws Exception {
        if (!"Linux".equals(System.getProperty("os.name")) || System.getenv("DISPLAY") == null ||
            !System.getenv("DISPLAY").equals(System.getenv("CODA_DISPOSABLE_X11")))
            throw new IllegalStateException("A disposable X11 desktop is required");
        var out = Path.of(args[0]);
        var profile = Files.createTempDirectory("coda-audio-audit-");
        var prefs = WindowAudit.isolatedPreferences(profile);
        prefs.putInt("width",1200);
        prefs.putInt("height",780);
        prefs.putInt("ui.theme",Integer.parseInt(args[1]));
        prefs.putBoolean("minimizeToTray",false);
        prefs.putBoolean("hotkeys",false);
        prefs.putBoolean("updates.automatic",false);
        prefs.putInt("disclaimer.acceptedVersion",1);
        prefs.putBoolean("onboarding.completed",true);
        Thread.ofPlatform().daemon().name("audio-ui-audit").start(() -> {
            try (var log = new PrintWriter(Files.newBufferedWriter(out.resolve("metrics.txt")),true)) {
                inspect(out,profile,log);
            } catch (Throwable failure) {
                failure.printStackTrace();
                Runtime.getRuntime().halt(2);
            }
        });
        coda.MainKt.main(new String[0]);
    }
}
