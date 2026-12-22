// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.ShellAPI.SHELLEXECUTEINFO
import com.sun.jna.platform.win32.WinUser

// Desktop.browse launches the default web browser on Windows. Let the shell
// resolve the registered settings handler, accepting only these built-in pages.
internal enum class WindowsSettings(private val uri: String, private val path: String) {
    Proxy("ms-settings:network-proxy", "网络和 Internet → 代理"),
    Sound("ms-settings:sound", "系统 → 声音");

    fun open(execute: (SHELLEXECUTEINFO) -> Boolean = ::launchSettings) {
        val hint = "无法打开 Windows 设置，请按 Win + I，选择「$path」"
        val opened = try {
            execute(SHELLEXECUTEINFO().apply {
                fMask = SEE_MASK_NOASYNC or SEE_MASK_FLAG_NO_UI
                lpVerb = "open"
                lpFile = uri
                nShow = WinUser.SW_SHOWNORMAL
            })
        } catch (error: LinkageError) {
            throw IllegalStateException(hint, error)
        }
        check(opened) { hint }
    }
}

private const val SEE_MASK_NOASYNC = 0x100
private const val SEE_MASK_FLAG_NO_UI = 0x400

// The IO thread has no message loop. Finish the dispatch before releasing COM.
private fun launchSettings(request: SHELLEXECUTEINFO): Boolean {
    if (!Platform.isWindows()) return false
    val ole = Ole32.INSTANCE
    if (ole.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED or Ole32.COINIT_DISABLE_OLE1DDE).toInt() < 0) return false
    return try {
        Shell32.INSTANCE.ShellExecuteEx(request)
    } finally {
        ole.CoUninitialize()
    }
}
