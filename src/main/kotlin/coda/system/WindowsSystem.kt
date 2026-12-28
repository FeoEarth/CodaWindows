// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.awt.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.concurrent.thread

internal const val TOGGLE_LYRICS = "lyrics-toggle"
internal const val UNLOCK_LYRICS = "lyrics-unlock"

class WindowsSystem : AutoCloseable {
    private val instance = SingleInstance(dataRoot)
    private val desktop = Mailbox()
    private var worker: Thread? = null
    private var icon: TrayIcon? = null
    @Volatile private var nativeTray = false
    private var lastTooltip = "Coda"
    private val keys = AtomicReference<CompletableFuture<Boolean>?>()
    // Bits 0..2 correspond to play/pause, previous and next on the desktop STA.
    val registeredKeys = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)
    @Volatile var mediaAvailable = false
        private set
    val trayAvailable get() = nativeTray || icon != null

    @JvmOverloads
    fun start(args: List<String>, onCommand: (String) -> Unit, onArgs: (List<String>) -> Unit,
              onPrimary: () -> Unit = {}): Boolean {
        if (!instance.start(args) { onCommand("show"); onArgs(it) }) return false
        // The fallback tray can initialize Java2D before the first window.
        onPrimary()
        if (!Platform.isWindows()) return true
        val ready = CompletableFuture<Boolean>()
        val trayReady = CompletableFuture<Boolean>()
        worker = thread(name = "Coda desktop STA", isDaemon = true) {
            try {
                Mailbox.native.codaDesktop(desktop.key) callback@{ type, data ->
                    runCatching {
                        when (type.toString()) {
                            "ready" -> {
                                mediaAvailable = data.toString() == "1"
                                ready.complete(mediaAvailable)
                            }
                            "tray" -> return@callback if (trayReady.complete(data.toString() == "1")) 1 else 0
                            "command" -> onCommand(data.toString())
                            "keys" -> {
                                val reply = data.toString()
                                val mask = reply.toIntOrNull()?.takeIf { it in 0..7 } ?: 0
                                registeredKeys.value = mask
                                keys.getAndSet(null)?.complete(reply == "off" || mask != 0)
                            }
                            else -> Unit
                        }
                    }
                    1
                }
            } catch (_: LinkageError) {
                ready.complete(false)
            } finally {
                ready.complete(false)
                trayReady.complete(false)
                nativeTray = false
                mediaAvailable = false
                registeredKeys.value = 0
                keys.getAndSet(null)?.complete(false)
            }
        }
        runCatching { ready.get(5, TimeUnit.SECONDS) }
        if (!trayReady.isDone && runCatching { desktop.post("tray", home.resolve("Coda.exe").toString()) }.getOrDefault(false)) {
            nativeTray = trayReady.completeOnTimeout(false, 2, TimeUnit.SECONDS).join()
        }
        // Keep the icon usable in development builds without the packaged launcher.
        if (!nativeTray && SystemTray.isSupported()) runCatching {
            val menu = PopupMenu()
            listOf("显示 Coda" to "show", "播放 / 暂停" to "toggle", "上一首" to "previous",
                "下一首" to "next", "显示 / 隐藏桌面歌词" to TOGGLE_LYRICS,
                "解锁桌面歌词" to UNLOCK_LYRICS, "退出" to "quit").forEach { (name, command) ->
                menu.add(MenuItem(name).apply { addActionListener { onCommand(command) } })
            }
            val tray = TrayIcon(ImageIO.read(requireNotNull(javaClass.getResource("/icon.png"))), "Coda", menu)
            tray.isImageAutoSize = true
            val interval = Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int ?: 500
            var lastClick = 0L
            tray.addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    if (e.button == java.awt.event.MouseEvent.BUTTON1 && e.clickCount == 1) {
                        lastClick = e.`when`
                        onCommand("show")
                    }
                }
            })
            tray.addActionListener {
                if (it.`when` == 0L || it.`when` - lastClick > interval) onCommand("show")
            }
            SystemTray.getSystemTray().add(tray)
            icon = tray
        }
        return true
    }

    fun notify(title: String, text: String) {
        if (nativeTray) desktop.post("notify", title.take(63), text.take(240))
        else icon?.displayMessage(title.take(64), text.take(240), TrayIcon.MessageType.INFO)
    }

    private val media = SystemMedia(desktop::post)

    fun update(title: String, artist: String, album: String, playing: Boolean, positionMs: Long, durationMs: Long,
               artwork: String? = null, artworkGeneration: Long = 0) {
        val label = if (artist.isBlank()) title else "$title · $artist"
        val tooltip = label.ifBlank { "Coda" }.take(120)
        if (nativeTray && lastTooltip != tooltip && desktop.post("tooltip", tooltip)) lastTooltip = tooltip
        icon?.let { if (it.toolTip != tooltip) it.toolTip = tooltip }
        if (mediaAvailable) media.update(title, artist, album, playing, positionMs, durationMs, artwork, artworkGeneration)
    }

    fun hotkeys(enabled: Boolean): Boolean {
        if (worker?.isAlive != true) return !enabled
        val reply = CompletableFuture<Boolean>()
        if (!keys.compareAndSet(null, reply)) return false
        if (!desktop.post("keys", x = if (enabled) 1 else 0)) {
            keys.compareAndSet(reply, null)
            return false
        }
        return runCatching { reply.get(2, TimeUnit.SECONDS) }.getOrDefault(false)
    }

    private val runKey = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private val command get() = "\"${home.resolve("Coda.exe")}\""
    var autoStart: Boolean
        get() = Platform.isWindows() && runCatching {
            Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, runKey, "Coda") == command
        }.getOrDefault(false)
        set(enabled) {
            check(Platform.isWindows()) { "仅 Windows 支持开机启动" }
            val hive = WinReg.HKEY_CURRENT_USER
            if (enabled) {
                check(home.resolve("Coda.exe").toFile().isFile) { "找不到 Coda 启动程序" }
                Advapi32Util.registryCreateKey(hive, runKey)
                Advapi32Util.registrySetStringValue(hive, runKey, "Coda", command)
            } else if (autoStart) Advapi32Util.registryDeleteValue(hive, runKey, "Coda")
        }

    override fun close() {
        icon?.let { SystemTray.getSystemTray().remove(it) }
        icon = null
        if (worker?.isAlive == true) {
            desktop.post("exit")
            if (worker != Thread.currentThread()) worker?.join(2000)
        }
        instance.close()
    }
}
