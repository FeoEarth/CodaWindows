// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Extension
import coda.core.PlatformState
import coda.core.Source
import coda.plugins.PluginFailure
import kotlin.test.*

class GettingStartedTest {
    private val plugin = Extension("radio", "音乐", "1", false, emptySet(), emptySet(), listOf("one"), false, false)
    private val drive = setOf("getCloudTracks")
    private val guest = Source("one", "音乐", "radio", drive + "webLogin")

    @Test fun loginFollowsTheSameInstallationAndCurrentAccountThroughStatusUpdates() {
        val source = guest.copy(installation = "one", members = setOf("sendSmsCode","smsLogin","searchSongs"))
        val request = LoginRequest(source,"sms",null)
        assertTrue(source.copy(problem = "暂时不可用").supports(request))
        assertFalse(source.copy(account = "changed").supports(request))
        assertFalse(source.copy(installation = "changed").supports(request))
        assertFalse(source.copy(members = setOf("searchSongs")).supports(request))
        val pending = source.copy(signingIssue = coda.core.AccessIssue.SignerGuest)
        val message = PlatformState(listOf(pending),listOf(plugin)).installFeedback(emptyList())
        assertContains(message,"签名授权")
        assertFalse("去搜歌" in message)
    }

    @Test fun platformChoicesRetainLongNamesAndDistinguishDuplicateOrBuiltInLabels() {
        val long = guest.copy(name = "NetEase Cloud Music")
        val duplicate = guest.copy(id = "two", name = "音乐")
        val source = guest.copy(id = "three", name = "音乐")
        val conflict = guest.copy(id = "four", name = "本地")
        val options = sourceChoiceLabels(listOf(long, duplicate, source, conflict), "全部来源", true)
        assertEquals(listOf("", "local", "one", "two", "three", "four"), options.map { it.first })
        assertEquals(listOf("全部来源", "本地", long.name, "音乐 · two", "音乐 · three", "本地 · four"),
            options.map { it.second })
        assertEquals(listOf("" to "全部云盘", "one" to long.name), sourceChoiceLabels(listOf(long), "全部云盘", false))
        assertEquals(listOf("two" to "音乐 · two", "three" to "音乐 · three"),
            sourceChoiceLabels(listOf(duplicate, source), null, false))
    }

    @Test fun blockPastedLoginsBeforeTruncatingOrSuggesting() {
        for (sample in listOf(
            "\uFEFF{\n \"format\" : \"coda-login\", \"version\":1, \"accounts\":[]}",
            "https://example.org/index.json\n{\"credentials\": {}}",
            "search".repeat(65) + "\"credentials\":{",
            "Cookie: session=example", "   Authorization: Bearer demo", "MUSIC_U=example; userid=1",
            "name=another;__csrf=example", "{\"MUSIC_U\":\"example\"}", "https://example.org/?MUSIC_U=example",
        )) assertTrue(looksLikeLoginData(sample))
    }

    @Test fun loginFieldsCannotLeakThroughLocalizedFailureMessages() {
        val message = safeError(IllegalArgumentException("""导入失败 {"MUSIC_U":"sample"}"""))
        assertFalse("sample" in message)
        assertFalse("MUSIC_U" in message)
        assertEquals(LOGIN_PASTE_HINT, safeError(IllegalStateException(LOGIN_PASTE_HINT)))
    }

    @Test fun ordinaryQueriesAndSignedPluginLinksRemainUsable() {
        for (sample in listOf("Cookie", "Cookie Monster", "音乐", "coda-login", "Authorization",
            "https://example.org/index.json?token=demo&format=music", "https://example.org/cookie/music_u",
            "\n".repeat(50000) + "https://example.org/index.json")) assertFalse(looksLikeLoginData(sample))
    }

    @Test fun chooseAnOnlinePlatformOnlyWhenNecessary() {
        val empty = PlatformState()
        assertEquals(Page.PluginIndexes, empty.platformStep().page)
        assertEquals(Page.PluginIndexes, empty.copy(plugins = listOf(plugin.copy(lx = true))).platformStep().page)
        val installed = empty.copy(plugins = listOf(plugin))
        assertEquals(Page.Plugins, installed.platformStep().page)
        assertEquals(Page.Plugins, installed.platformStep(drive).page)
        assertEquals(Page.Plugins, installed.platformStep(provider = guest.id).page)
        assertEquals(Page.PluginIndexes, installed.platformStep(provider = "different").page)
    }

    @Test fun firstInstallationOffersSearchOnlyForANewUsableSource() {
        val search = guest.copy(members = setOf("searchSongs"))
        val state = PlatformState(plugins = listOf(plugin.copy(enabled = true)), sources = listOf(search))
        val first = state.installFeedback(emptyList())
        assertContains(first, "已安装")
        assertContains(first, "去搜歌")
        assertContains(state.installFeedback(listOf(plugin.copy(version = "0"))), "已更新")
        for (other in listOf(search.copy(problem = "offline"), search.copy(pluginId = "another"), search.copy(matchOnly = true))) {
            val text = state.copy(sources = listOf(other)).installFeedback(emptyList())
            assertFalse("去搜歌" in text)
            assertContains(text, "权限")
        }
    }

    @Test fun guestSearchDoesNotSayAnInstalledPlatformIsDisabled() {
        assertEquals("添加音乐平台", PlatformState().switcherLabel(0))
        val installed = PlatformState(sources = listOf(guest))
        assertEquals("平台与账号", installed.switcherLabel(0))
        assertEquals("1 个平台", installed.switcherLabel(1))
    }

    @Test fun savedListsSearchTheSameWayAsThePreviewAndDiscloseHiddenChecks() {
        val rows = listOf(coda.core.Offer("sample-one","音乐甲","1"), coda.core.Offer("other","音乐乙","2"))
        assertSame(rows, rows.matchingPlatforms("  "))
        val visible = rows.matchingPlatforms(" SAMPLE- ")
        assertEquals(listOf(rows.first()), visible)
        assertEquals(visible, rows.matchingPlatforms("甲"))
        assertEquals(1, hiddenSelections(visible, setOf("sample-one","other")))
        assertEquals(0, hiddenSelections(rows, setOf("sample-one","other")))
    }

    @Test fun signInOnlyToAPlatformThatProvidesTheFeature() {
        val state = PlatformState(sources = listOf(guest.copy(id = "two", members = setOf("webLogin")), guest))
        assertEquals(PlatformStep("登录账号", Page.Account, guest.id), state.platformStep(drive))
        assertEquals(Page.PluginIndexes, state.platformStep(setOf("getUserAlbums")).page)
        for (unavailable in listOf(guest.copy(matchOnly = true), guest.copy(problem = "offline"), guest.copy(members = drive))) {
            assertEquals(Page.PluginIndexes, state.copy(sources = listOf(unavailable)).platformStep(drive).page)
        }
        assertEquals(PlatformStep("管理账号", Page.Account, guest.id),
            state.copy(sources = listOf(guest.copy(account = "local"))).platformStep(drive))
        val saved = coda.core.Account(guest.id,"saved","示例",null)
        assertEquals(PlatformStep("管理账号", Page.Account, guest.id), state.copy(accounts = listOf(saved)).platformStep(drive))
        assertEquals("登录账号", state.copy(accounts = listOf(saved.copy(expired = true))).platformStep(drive).label)
    }

    @Test fun troubleshootingUsesFailureTypesAndNeverScriptMessages() {
        fun failure(code: String) = PluginFailure(code, "network auth-required https://example.org/?secret")
        for (code in listOf("auth-required", "verification-required", "login-session-expired"))
            assertEquals(RequestRecovery.Login, requestRecovery(failure(code)))
        for (error in listOf(failure("network"), failure("timeout"), java.net.UnknownHostException(), java.net.ConnectException()))
            assertEquals(RequestRecovery.Network, requestRecovery(error))
        assertEquals(RequestRecovery.Permission, requestRecovery(failure("permission-denied")))
        assertNull(requestRecovery(failure("no-stream")))
        assertNull(requestRecovery(IllegalArgumentException("network")))
        assertFalse("secret" in safeError(failure("network")))
        assertFalse("secret" in safeError(failure("no-stream")))
    }

    @Test fun localFilesPrivateCopiesAndOnlinePlaylistsHaveDistinctConsequences() {
        val job = coda.core.Download("x", coda.core.Song("radio", "1", "夏天"), coda.core.DownloadStatus.COMPLETE)
        val personal = downloadRemovalMessage(listOf(job), false)
        assertContains(personal, "无法撤销")
        assertContains(personal, "夏天")
        assertFalse(personal.contains("仅移除记录"))
        val exported = downloadRemovalMessage(List(7) { job.copy(file = "one.mp3") }, false)
        assertContains(exported, "仅移除记录")
        assertContains(exported, "另有 4 项")
        val pending = downloadRemovalMessage(listOf(job.copy(status = coda.core.DownloadStatus.RUNNING)), true)
        assertContains(pending, "暂停")
        assertContains(pending, "已完成的文件会保留")
        val remote = onlinePlaylistWarning("示例平台","夏天\n\u202e")
        assertContains(remote, "示例平台")
        assertContains(remote, "「夏天」")
        assertContains(remote, "其他设备")
    }
}
