// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.platform.win32.WinUser
import kotlin.test.*

class WindowsSettingsTest {
    @Test fun settingsOpenThroughTheShellWithNoBrowserOrCommandLine() {
        val targets = mutableListOf<String>()
        for (page in listOf(WindowsSettings.Proxy, WindowsSettings.Sound)) {
            page.open { request ->
                assertEquals(request.size(), request.cbSize)
                assertEquals("open", request.lpVerb)
                assertNull(request.lpParameters)
                assertNull(request.lpDirectory)
                assertEquals(WinUser.SW_SHOWNORMAL, request.nShow)
                targets += request.lpFile
                true
            }
        }
        assertEquals(listOf("ms-settings:network-proxy", "ms-settings:sound"), targets)
    }

    @Test fun shellRefusalOrUnavailableNativeLibraryShowsManualSettingsPath() {
        val blocked = assertFailsWith<IllegalStateException> { WindowsSettings.Proxy.open { false } }
        assertContains(blocked.message.orEmpty(), "网络和 Internet → 代理")
        val missing = assertFailsWith<IllegalStateException> {
            WindowsSettings.Sound.open { throw UnsatisfiedLinkError("unavailable") }
        }
        assertContains(missing.message.orEmpty(), "系统 → 声音")
    }
}
