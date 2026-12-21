// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.WString
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.ptr.PointerByReference
import java.awt.Desktop
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

internal fun interface WindowsEvent : Callback {
    fun invoke(type: WString, data: WString): Int
}

internal interface WindowsNative : Library {
    // -1 unknown, 0 software only, 1 hardware, 2 virtual adapter with CPU OpenGL.
    fun codaGraphicsAdapter(): Int
    fun codaTitleBar(window: com.sun.jna.Pointer, enable: Int): Int
    fun codaTitleArea(window: com.sun.jna.Pointer, left: Int, rightInset: Int, height: Int, handle: Int,
                      x: Int, y: Int, endX: Int, endY: Int)
    fun codaTitleWatch(window: com.sun.jna.Pointer, callback: WindowsEvent?)
    fun codaPick(owner: com.sun.jna.Pointer?, callback: WindowsEvent, title: WString, directory: Int,
                 multi: Int, save: WString?, pattern: WString, defaultExtension: WString): Int
    fun codaDesktop(key: Long, callback: WindowsEvent)
    fun codaWeb(key: Long, callback: WindowsEvent, loader: WString, profile: WString, html: WString,
                agent: WString, caption: WString, button: WString, origin: WString)
    fun codaResource(key: Long, token: WString, mime: WString, bytes: ByteArray?, size: Int, status: Int, cors: Int): Int
    fun codaPost(key: Long, op: WString, a: WString, b: WString, c: WString, d: WString,
                 x: Long, y: Long, z: Long): Int
}

internal fun WindowsNative.respondResource(key: Long, token: String, mime: String, content: ByteArray?, cors: Boolean = false): Boolean {
    // JNA need not pin an empty array. Only a failed request has null content.
    val status = if (content == null) 403 else 200
    return codaResource(key, WString(token), WString(if (content == null) "text/plain" else mime),
        content?.takeIf { it.isNotEmpty() }, content?.size ?: 0, status, if (content != null && cors) 1 else 0) != 0
}

internal val dataRoot: Path get() = System.getProperty("coda.data")?.let { Path.of(it) } ?: Path.of(
    System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home") + "/.local/share", "Coda")
internal val home: Path get() = Path.of(System.getProperty("coda.home", ".")).toAbsolutePath().normalize()
internal val loaderPath get() = home.resolve("bin/WebView2Loader.dll").toString()

internal open class Mailbox {
    companion object {
        private val sequence = AtomicLong()
        val native: WindowsNative by lazy { Native.load(home.resolve("bin/coda_system.dll").toString(), WindowsNative::class.java) }
    }
    val key = sequence.incrementAndGet()
    fun post(op: String, a: String = "", b: String = "", c: String = "", d: String = "",
             x: Long = 0, y: Long = 0, z: Long = 0) =
        native.codaPost(key, WString(op), WString(a), WString(b), WString(c), WString(d), x, y, z) != 0
}

object WebRuntime {
    internal interface Loader : Library {
        fun GetAvailableCoreWebView2BrowserVersionString(folder: WString?, output: PointerByReference): Int
    }

    @Volatile private var detectedVersion: String? = null

    fun version(): String? {
        if (!Platform.isWindows()) return null
        detectedVersion?.let { return it }
        return runCatching {
            val dll = Native.load(loaderPath, Loader::class.java)
            val ptr = PointerByReference()
            if (dll.GetAvailableCoreWebView2BrowserVersionString(null, ptr) < 0) return null
            ptr.value?.let { try { it.getWideString(0) } finally { Ole32.INSTANCE.CoTaskMemFree(it) } }
        }.getOrNull()?.also { detectedVersion = it }
    }

    fun install() {
        Desktop.getDesktop().browse(URI("https://developer.microsoft.com/microsoft-edge/webview2/#download-section"))
    }
}
