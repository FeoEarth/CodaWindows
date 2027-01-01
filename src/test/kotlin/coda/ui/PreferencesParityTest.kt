// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.*
import kotlin.test.*

class PreferencesParityTest {
    private val first = Source("one", "平台", "a", setOf("webLogin"))
    private val second = Source("two", "平台", "b", setOf("checkLogin", "createQr"))
    private val account = Account("one", "user", "已登录", null)

    @Test fun settingsDirectoryKeepsEachDestinationOnceAndSearchesLocalTerms() {
        fun pages(term: String) = settingsSections(term).flatMap { group -> group.links.map { it.page } }
        val expected = listOf(Page.Appearance, Page.Shortcuts, Page.Network, Page.Mix, Page.Lyrics,
            Page.CustomSources, Page.Plugins, Page.Storage, Page.LocalSettings, Page.Transfer, Page.Sync,
            Page.Devices, Page.System, Page.Logs, Page.Update)
        assertEquals(listOf(Page.Appearance), pages("GPU加速"))
        for (term in listOf("界面缩放", "字体大小", "DPI", "界面字号")) assertEquals(listOf(Page.Appearance), pages(term))
        assertEquals(listOf(Page.CustomSources, Page.Plugins), pages("http"))
        assertEquals(listOf(Page.Network), pages("系统代理"))
        for (term in listOf("手动代理", "代理地址", "SOCKS5")) assertEquals(listOf(Page.Network), pages(term))
        assertEquals(listOf(Page.Sync), pages("iPhone"))
        assertEquals(listOf(Page.Network), pages("proxy"))
        assertEquals(listOf(Page.Network), pages("直连"))
        assertEquals(listOf(Page.Shortcuts, Page.System), pages("热键"))
        assertEquals(listOf(Page.System), pages("全局热键"))
        assertEquals(listOf(Page.Network), pages("hi-res"))
        assertEquals(listOf(Page.Network), pages("无损"))
        assertEquals(listOf(Page.Update), pages("回退"))
        assertEquals(expected, pages("  "))
        assertEquals(listOf(Page.Account), pages("扫码"))
        assertEquals(listOf(Page.Account), pages("验证码"))
        assertEquals(listOf(Page.Sync), pages("恢复会话"))
        assertEquals(listOf(Page.Lyrics), pages("歌词字体"))
        assertEquals(listOf(Page.CustomSources, Page.Plugins), pages("撤销授权"))
        assertEquals(listOf(Page.Plugins), pages("token"))
        assertEquals(listOf(Page.System), pages(" webVIEW2 "))
        assertEquals(listOf(Page.Lyrics), pages("桌面歌词"))
        assertEquals(listOf(Page.Mix), pages("混音"))
        assertEquals(listOf(Page.Shortcuts, Page.System), pages("快捷键"))
        assertEquals(listOf(Page.Appearance, Page.Logs), pages("内存"))
        assertEquals(listOf(Page.Appearance), pages("后台省内存"))
        assertEquals(listOf(Page.Appearance), pages("后台内存优化"))
        assertEquals(listOf(Page.Appearance), pages("无操作检测"))
        assertEquals(listOf(Page.Appearance), pages("等待时间"))
        assertEquals(listOf(Page.Appearance), pages("GPU 加速"))
        assertEquals(listOf(Page.Appearance), pages("150MB"))
        assertEquals(listOf(Page.System), pages("Windows 集成"))
        assertEquals(listOf(Page.Mix), pages("AutoMix"))
        assertEquals(listOf(Page.CustomSources, Page.Plugins), pages("一键允许"))
        assertTrue(pages("no such setting").isEmpty())
    }

    @Test fun pluginSummaryExcludesLxAndFlagsProblems() {
        val plugin = Extension("id", "插件", "1.0", true, emptySet(), emptySet(), emptyList(), true, false)
        val custom = plugin.copy(id = "lx", lx = true, error = "failed")
        val state = PlatformState(plugins = listOf(custom))
        assertEquals("", state.pluginSummary())
        val installed = listOf(plugin, plugin.copy(id = "off", enabled = false), custom)
        assertEquals("已启用 1 / 2", state.copy(plugins = installed).pluginSummary())
        assertEquals("需要处理", state.copy(plugins = listOf(plugin.copy(error = "failed"))).pluginSummary())
    }

    @Test fun firstLoginSkipsMatchingAndIncompleteProviders() {
        val sources = listOf(first.copy(matchOnly = true), first.copy(members = setOf("createQr")))
        assertNull(loginTarget(sources, emptyList()))
        assertEquals(second, loginTarget(sources + second, emptyList()))
    }

    @Test fun loginDefaultsToFirstPlatformWithoutAValidAccountInUserOrder() {
        val platforms = listOf(first, second)
        assertEquals(second, loginTarget(platforms, listOf(account)))
        assertEquals(first, loginTarget(platforms, listOf(account.copy(expired = true))))
        val signedIn = listOf(account, account.copy(sourceId = "two"))
        assertEquals(second, loginTarget(platforms.reversed(), signedIn))
    }

    @Test fun bulkSelectionOnlyIncludesInstallsAndStrictUpgrades() {
        val installed = mapOf("id" to "1.10")
        val offer = Offer("id", "插件", "1.9")
        assertFalse(offer.canBatchInstall(installed))
        assertFalse(offer.copy(version = "1.10.0").canBatchInstall(installed))
        assertFalse(offer.copy(version = "invalid").canBatchInstall(installed))
        assertTrue(offer.copy(version = "1.11").canBatchInstall(installed))
        assertTrue(offer.canBatchInstall(emptyMap()))
        assertFalse(offer.copy(note = "宿主版本不兼容").canBatchInstall(emptyMap()))
    }

    @Test fun cachedUpdatesRetainTheirOwnSubscriptionAndExcludeUninstalledAndLxSources() {
        val plugin = Extension("id", "插件", "1.0", true, emptySet(), emptySet(), emptyList(), true, false)
        val update = Offer("id", "插件", "1.1")
        val other = update.copy(version = "2")
        val state = PlatformState(
            plugins = listOf(plugin, plugin.copy(id = "lx", lx = true)),
            subscriptions = listOf("a", "b"),
            indexes = mapOf(
                "a" to ExtensionIndex("甲", listOf(update, update.copy(id = "lx"), update.copy(id = "new"))),
                "b" to ExtensionIndex("乙", listOf(other)),
                "removed" to ExtensionIndex("已删除", listOf(update)),
            ),
        )
        assertEquals(listOf("a" to update, "b" to other), state.catalogUpdates())
    }
}
