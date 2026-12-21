// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.WString
import java.awt.*
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal fun pickerExtensions(save: String?, extensions: List<String>): List<String> =
    (listOfNotNull(save?.let { File(it).extension }) + extensions)
        .map { it.trim().removePrefix(".").lowercase() }
        .filter { it.matches(Regex("[a-z0-9_-]{1,32}")) }.distinct()

/** Synchronous to the caller, with a nested event loop for plugin cancellation and repaint. */
internal fun pickFiles(
    owner: Window?, title: String, directory: Boolean = false, multi: Boolean = false,
    save: String? = null, extensions: List<String> = emptyList(),
    onCancelReady: ((() -> Unit) -> Unit)? = null,
): List<File> {
    check(EventQueue.isDispatchThread())
    require(save == null || (!directory && !multi))
    val filters = pickerExtensions(save,extensions)
    if (!Platform.isWindows()) {
        // Development host only. AWT has no folder mode on X11, so choose the
        // containing folder of a placeholder name without creating a file.
        val mode = if (directory || save != null) FileDialog.SAVE else FileDialog.LOAD
        val dialog = when (owner) {
            is Dialog -> FileDialog(owner,title,mode)
            else -> FileDialog(owner as? Frame,title,mode)
        }
        var cancelled = false
        try {
            dialog.isMultipleMode = multi && !directory
            if (directory) dialog.file = "选择当前文件夹"
            if (save != null) dialog.file = save
            if (filters.isNotEmpty() && !directory)
                dialog.setFilenameFilter { _, name -> File(name).extension.lowercase() in filters }
            onCancelReady?.invoke { cancelled = true; dialog.dispose() }
            if (!cancelled) dialog.isVisible = true
            if (cancelled) return emptyList()
            return if (directory) dialog.files.mapNotNull { it.parentFile } else dialog.files.toList()
        } finally {
            dialog.dispose()
        }
    }

    val hwnd = owner?.takeIf { it.isDisplayable }?.let { Native.getComponentPointer(it) }
    val pattern = filters.joinToString(";") { "*.$it" }
    val cancelled = AtomicBoolean()
    onCancelReady?.invoke { cancelled.set(true) }
    val result = pickerLoop(cancelled) {
        val files = mutableListOf<File>()
        val callback = WindowsEvent { op, value ->
            when {
                cancelled.get() -> 1
                op.toString() == "file" -> { files.add(File(value.toString())); 0 }
                else -> 0
            }
        }
        val hr = Mailbox.native.codaPick(hwnd, callback, WString(title), if (directory) 1 else 0,
            if (multi) 1 else 0, save?.let(::WString), WString(pattern), WString(filters.firstOrNull().orEmpty()))
        when (hr) {
            0 -> files
            0x800704c7.toInt() -> emptyList() // HRESULT_FROM_WIN32(ERROR_CANCELLED)
            else -> throw IOException("无法打开系统文件选择器（0x${hr.toUInt().toString(16)}）")
        }
    }
    return if (cancelled.get()) emptyList() else result
}

internal fun <T> pickerLoop(cancelled: AtomicBoolean, show: () -> T): T {
    check(EventQueue.isDispatchThread())
    val queue = Toolkit.getDefaultToolkit().systemEventQueue
    var active: SecondaryLoop? = null
    var result: Result<T>? = null
    thread(name = "Coda-file-dialog-STA", isDaemon = true) {
        val outcome = runCatching(show)
        // Publish and wake together on the EDT. A fast completion is queued
        // until enter(), and a late one always wakes the current pump.
        EventQueue.invokeLater {
            result = outcome
            active?.exit()
        }
    }
    try {
        // With no AWT peers (an ownerless native dialog), AWT auto-shutdown
        // can stop a nested event pump even though Show is still running.
        // Re-enter with a fresh loop until the STA reports actual completion.
        while (result == null) {
            val loop = queue.createSecondaryLoop()
            active = loop
            if (Thread.currentThread().isInterrupted || !loop.enter())
                throw IOException("无法启动文件选择器")
        }
        return checkNotNull(result).getOrElse {
            throw IOException(it.takeIf { it is IOException }?.message ?: "无法启动系统文件选择器",it)
        }
    } finally {
        active = null
        if (result == null) cancelled.set(true) // STA polls this flag and closes the dialog.
    }
}
