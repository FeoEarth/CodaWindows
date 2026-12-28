// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import androidx.compose.runtime.*
import coda.ui.appIconPainter
import coda.ui.artworkKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import coda.playback.OutputBuffer
import coda.playback.OutputMode
import coda.plugins.PluginHost
import coda.plugins.pluginFile
import coda.system.WindowsSystem
import coda.system.BackgroundRecovery
import coda.system.TOGGLE_LYRICS
import coda.system.UNLOCK_LYRICS
import coda.ui.playerCaption
import coda.ui.mainLayer
import coda.ui.parkBackgroundSurface
import coda.ui.runCommand
import coda.ui.Command
import coda.system.dataRoot
import coda.system.home
import coda.ui.CodaApp
import coda.ui.ObserveWindowActivity
import coda.ui.ModalGate
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.toArgb
import coda.system.watchWindowChrome
import coda.system.startupFailure
import coda.ui.TrackMainBounds
import coda.ui.initialFrame
import coda.ui.loadMainBounds
import coda.ui.day
import coda.ui.night
import coda.ui.sessions
import coda.ui.warmUiFamily
import com.sun.jna.Platform
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.awt.EventQueue
import java.awt.Frame
import java.io.File
import java.nio.file.Path
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import kotlin.system.exitProcess

internal sealed interface DesktopEvent {
    data class Command(val name: String) : DesktopEvent
    data class Files(val paths: List<String>) : DesktopEvent
}
private fun absoluteArguments(args: Array<String>): List<String> {
    val cwd = Path.of(System.getProperty("coda.cwd",System.getProperty("user.dir")))
    return args.take(500).mapNotNull { arg ->
        when {
            arg == "--quit" -> arg
            arg.startsWith("--") -> null
            else -> runCatching { cwd.resolve(arg).toAbsolutePath().normalize().toString() }.getOrNull()
        }
    }
}
private suspend fun Client.openFiles(paths: List<String>) = withContext(Dispatchers.IO) {
    val (plugins,audio) = paths.filter { File(it).exists() }.partition(::pluginFile)
    if (audio.isNotEmpty()) {
        val songs = library.scan(audio)
        if (songs.isNotEmpty()) player.play(songs)
    }
    if (plugins.size == 1) online.install(plugins.first())
    else if (plugins.isNotEmpty()) online.installBatch(plugins)
}

// A tray-hidden Window can stop producing frames before its last recomposition.
// Own the lifetime of cleanup in application(), whose clock stays active.
@Composable
private fun BackgroundPlayback(client: Client, log: Diagnostics, background: Boolean) {
    val session = sessions.values.firstOrNull { it.app === client }
    val economy = background && session?.backgroundEconomy == true
    val quiet = !background && session?.activity?.quiet == true
    // Give the endpoint time to fill before detaching any idle resources.
    // Input restores the usual target without flushing already queued audio.
    val buffer = when {
        economy -> OutputBuffer.Background
        quiet -> OutputBuffer.Quiet
        else -> OutputBuffer.Interactive
    }
    val recovery = remember(session, economy) { if (economy) BackgroundRecovery() else null }
    DisposableEffect(client, buffer, recovery) {
        client.player.backgroundRecovery = recovery
        client.player.outputBuffer = buffer
        onDispose {
            client.player.outputBuffer = OutputBuffer.Interactive
            client.player.backgroundRecovery = null
        }
    }
    LaunchedEffect(session, background) { session?.background = background }
    if (session != null && !background) session.ObserveWindowActivity()
    if (session != null && (economy || quiet)) {
        LaunchedEffect(session, quiet) { client.watchMemory(session, quiet, recovery) }
    }
    LaunchedEffect(session, economy) {
        if (!economy || recovery == null) return@LaunchedEffect
        val window = session.window as? javax.swing.JFrame ?: return@LaunchedEffect
        val hiddenAt = System.nanoTime()
        launch { client.manageBackgroundMemory(log, recovery) }
        // Stop the clocks immediately. Brief trips to another window should
        // neither discard the artwork nor re-create the entire playback page.
        delay(3_500)
        session.releaseHiddenUi = true
        try {
            delay(500)
            val surface = parkBackgroundSurface(window, log) { session.releaseHiddenUi = false }
            try {
                delay(1_000)
                coda.online.decodeBitmaps.park(true)
                session.art.park(client.currentPicture.value?.let { (song, generation) ->
                    song.artworkKey(generation, 192, 256)
                })
                // Retain small glyph caches. The current titles are needed on
                // the first frame and a desktop lyrics window can still be live.
                org.jetbrains.skia.Graphics.purgeResourceCache()
                if (org.jetbrains.skia.Graphics.fontCacheUsed > 1024 * 1024)
                    org.jetbrains.skia.Graphics.purgeFontCache()
                launch { client.prepareRestore(session, recovery) }
                client.reclaimBackgroundMemory(log, hiddenAt, session.collection)
            } finally {
                coda.online.decodeBitmaps.park(false)
                surface?.close()
            }
        } finally { session.releaseHiddenUi = false }
    }
}

internal fun showWindow(client: Client, system: WindowsSystem, events: Channel<DesktopEvent>, log: Diagnostics, started: Long) {
    application(exitProcessOnExit = false) {
        val prefs = client.preferences
        var visible by remember { mutableStateOf(true) }
        val saved = remember { loadMainBounds(prefs) }
        val bounds = remember { saved.initialFrame() }
        val state = rememberWindowState(
            placement = if (saved.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            position = WindowPosition(bounds.x.dp,bounds.y.dp),
            width = bounds.width.dp, height = bounds.height.dp
        )
        fun dismiss() {
            if (system.trayAvailable && prefs.getBoolean("minimizeToTray",true)) {
                visible = false
                if (!prefs.getBoolean("trayHintShown", false)) {
                    system.notify("Coda 已收起到系统托盘", "点击托盘图标可返回，右键菜单可完全退出。")
                    prefs.putBoolean("trayHintShown", true)
                }
            } else exitApplication()
        }
        BackgroundPlayback(client, log, !visible || state.isMinimized)
        Window(onCloseRequest = ::dismiss, title = "Coda", state = state, visible = visible,
            icon = appIconPainter(),
            // A focused row can disappear when a panel closes. Listen at the window
            // boundary so keyboard navigation survives focus loss inside the page.
            onPreviewKeyEvent = { event ->
                if (ModalGate.active) ModalGate.handle(event) else sessions.values.firstOrNull { it.app === client && it.terms && it.onboarded }
                    ?.handleKey(event) == true
            }, onKeyEvent = { event ->
                sessions.values.firstOrNull { it.app === client && it.terms && it.onboarded }?.unhandledSpace(event) == true
            }) {
            TrackMainBounds(window,prefs,saved)
            CodaApp(client,window) { events.trySend(DesktopEvent.Command("show")) }
            val session = sessions[window]
            val playerVisible = session?.full == true
            val dark = playerVisible || when (session?.theme ?: prefs.getInt("ui.theme",0)) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            val caption = if (playerVisible) playerCaption.toArgb() else (if (dark) night else day).background.toArgb()
            if (visible) DisposableEffect(window, dark, caption) {
                val chrome = watchWindowChrome(window, dark, caption) { contrast, animations ->
                    sessions[window]?.let {
                        it.highContrast = contrast
                        it.clientAnimations = animations
                    }
                }
                onDispose { chrome.close() }
            }
            LaunchedEffect(Unit) {
                log.event("window.ready")
                log.record("performance.startup", elapsedMs = elapsedSince(started))
                var resumeAfterSleep = false
                for (event in events) {
                    try {
                        sessions[window]?.activity?.interact()
                        when (event) {
                            is DesktopEvent.Files -> {
                                if ("--quit" in event.paths) exitApplication()
                                else launch {
                                    runCatching { client.openFiles(event.paths) }.onFailure {
                                        if (it is java.util.concurrent.CancellationException) throw it
                                        log.event("file.import",it)
                                        system.notify("Coda","导入失败，请检查文件和权限")
                                    }
                                }
                            }
                            is DesktopEvent.Command -> when (val op = event.name) {
                                "show" -> {
                                    visible = true
                                    window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
                                    EventQueue.invokeLater {
                                        window.toFront()
                                        // AWT can focus the frame itself after a tray restore.
                                        // Route shortcuts back to the Compose canvas.
                                        window.mainLayer()?.requestFocus() ?: window.requestFocus()
                                    }
                                }
                                "quit" -> exitApplication()
                                TOGGLE_LYRICS -> sessions[window]?.takeIf { it.terms && it.onboarded }?.runCommand(Command.Overlay)
                                UNLOCK_LYRICS -> sessions[window]?.lockLyrics(false)
                                "toggle" -> client.player.toggle()
                                "play" -> client.player.resume()
                                "pause" -> client.player.pause()
                                "stop" -> { client.player.pause(); client.player.seek(0) }
                                "next" -> client.player.next()
                                "previous" -> client.player.previous()
                                "suspend" -> {
                                    // A default device can change while the system sleeps.
                                    resumeAfterSleep = client.player.state.value.playing &&
                                        (client.player.audioRoute.value.mode != OutputMode.Direct || client.player.endpoint.value != null)
                                    client.player.pause()
                                }
                                "resume" -> {
                                    client.player.deviceChanged()
                                    if (resumeAfterSleep) client.player.resume()
                                    resumeAfterSleep = false
                                }
                                else -> if (op.startsWith("seek:")) op.substringAfter(':').toLongOrNull()?.let(client.player::seek)
                            }
                        }
                    } catch (e: Exception) { log.event("command.failed",e) }
                }
            }
        }
    }
}

fun main(args: Array<String>) {
    try {
        launchDesktop(args)
    } catch (error: Throwable) {
        if (Platform.isWindows()) startupFailure() else error.printStackTrace()
        exitProcess(1)
    }
}

private fun launchDesktop(args: Array<String>) {
    val started = System.nanoTime()
    val paths = absoluteArguments(args)
    val events = Channel<DesktopEvent>(128)
    val system = WindowsSystem()
    val data = dataRoot.toFile().absoluteFile
    val primary = try {
        system.start(paths,{ events.trySend(DesktopEvent.Command(it)) },{ events.trySend(DesktopEvent.Files(it)) }) {
            if ("--quit" !in paths) coda.ui.configureRenderer(desktopPreferences)
        }
    } catch (failure: Throwable) {
        runCatching { Diagnostics(data).use { it.event("desktop.start.failed",failure) } }
        throw failure
    }
    if (!primary) return
    if ("--quit" in paths) { system.close(); return }
    val log = Diagnostics(data)
    log.beginSession()
    log.event("startup")
    if (Platform.isWindows()) {
        if (!system.trayAvailable) log.event("desktop.tray.unavailable")
        if (!system.mediaAvailable) log.event("desktop.media.unavailable")
    }
    Thread.setDefaultUncaughtExceptionHandler { _, error ->
        log.event("uncaught",error)
        if (!Platform.isWindows()) error.printStackTrace()
    }
    try {
        // Overlap native loading with plugin verification and reading the
        // library/queue. Skiko marks loading as started before it is complete.
        // Both the font warm-up and every image consumer must wait for success.
        val renderer = FutureTask { org.jetbrains.skiko.Library.load() }
        Thread({
            renderer.run()
            if (renderer.state() == Future.State.SUCCESS) warmUiFamily()
        }, "coda-renderer-warmup").apply { isDaemon = true; start() }
        val bin = if (Platform.isWindows()) home.resolve("bin") else Path.of(System.getProperty("coda.tools","/usr/bin"))
        val host = log.measure("plugins.restore") {
            PluginHost(data.resolve("plugins")) { system.notify("Coda",it) }.apply { attachDiagnostics(log) }
        }
        Client(data,bin,system,log,host, { events.trySend(DesktopEvent.Command("quit")) }, renderer::get).use { client ->
            if (paths.isNotEmpty()) events.trySend(DesktopEvent.Files(paths))
            showWindow(client,system,events,log,started)
        }
    } catch (error: Throwable) {
        log.event("application.failed",error)
        throw error
    } finally {
        events.close()
        try { system.close() }
        finally {
            log.event("shutdown")
            log.close()
        }
    }
    exitProcess(0)
}
