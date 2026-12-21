// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.Client
import coda.DesktopEvent
import coda.Diagnostics
import coda.desktopPreferences
import coda.plugins.PluginCipher
import coda.plugins.PluginHost
import coda.showWindow
import coda.system.WindowsSystem
import coda.system.dataRoot
import coda.ui.configureRenderer
import java.nio.file.Path
import java.security.SecureRandom
import kotlin.system.exitProcess
import kotlinx.coroutines.channels.Channel

/** Test classpath only. The Windows fixture uses the launcher and real DPAPI. */
object PlaybackWindowFixture {
    @JvmStatic fun run() {
        check(System.getProperty("os.name") == "Linux")
        check(System.getenv("DISPLAY") != null && System.getenv("DISPLAY") == System.getenv("CODA_DISPOSABLE_X11"))
        val data = Path.of(System.getProperty("java.io.tmpdir"), "plugins", "window", "profile", "data")
        check(data == dataRoot && data.toRealPath() == data)
        val bin = Path.of(System.getProperty("coda.tools", "/usr/bin"))
        val events = Channel<DesktopEvent>(16)
        fun command(op: String) { events.trySend(DesktopEvent.Command(op)) }
        WindowsSystem().use { system ->
            check(system.start(emptyList(), ::command, {}) { configureRenderer(desktopPreferences) })
            Diagnostics(data.toFile()).use { log ->
                val cipher = PluginCipher(SecureRandom().generateSeed(32))
                val host = PluginHost(data.resolve("plugins").toFile(), cipher)
                Client(data.toFile(),bin,system,log,host,{ command("quit") }).use { client ->
                    showWindow(client,system,events,log,System.nanoTime())
                }
            }
        }
        events.close()
        exitProcess(0)
    }
}
