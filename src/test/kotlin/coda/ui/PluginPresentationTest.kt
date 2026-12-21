// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Extension
import coda.core.ExtensionDetails
import coda.core.ExtensionSource
import coda.core.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PluginPresentationTest {
    @Test fun singleSourceRowsExplainThePluginInsteadOfRepeatingTheTitleAndStatus() {
        val source = ExtensionSource("平台", linkedSetOf("search@1","songs@1","lyrics@1","playback.audio@1","auth@1"),
            null,null,emptyList(),null,"music",null,emptySet(),"owner")
        val details = ExtensionDetails(true,null,null,"hash",null,"local",emptySet(),emptySet(),emptyList(),
            false,false,emptySet(),mapOf("music" to source),emptyMap())
        val plugin = Extension("owner","平台","1",true,emptySet(),emptySet(),listOf("music"),false,false,
            modes = mapOf("music" to "Enabled"),details = details)
        assertEquals("搜索、播放、歌词、登录",plugin.sourceSummary())
        assertEquals(plugin.sourceSummary(),plugin.copy(enabled = false).sourceSummary())
        assertEquals("平台 · 搜索、播放、歌词、登录",plugin.copy(name = "另一个名称").sourceSummary())
        assertEquals("未启用 · 需确认权限",plugin.copy(details = details.copy(approved = false)).sourceSummary())
        assertEquals("平台 · 停用",plugin.copy(modes = mapOf("music" to "Disabled")).sourceSummary())
    }

    @Test fun loginButtonsRequireCompleteMethods() {
        val source = Source("source", "平台", "owner", setOf("createQr", "smsLogin"))
        assertTrue(source.loginModes().isEmpty())
        assertEquals(setOf("web"), source.copy(members = setOf("checkLogin", "sendSmsCode", "webLogin")).loginModes())
        assertEquals(setOf("qr", "sms"), source.copy(members = source.members + setOf("checkLogin", "sendSmsCode")).loginModes())
    }

    @Test fun listAndDetailAgreeWhenSourceModesAreDormant() {
        val plugin = Extension("owner", "平台", "1", true, emptySet(), emptySet(), listOf("a", "b"),
            updateable = false, rollback = false, modes = linkedMapOf("a" to "Enabled", "b" to "MatchOnly"))
        assertEquals("a · 启用，b · 只用于匹配", plugin.sourceSummary())
        val disabled = plugin.copy(enabled = false)
        assertEquals("a · 停用，b · 停用", disabled.sourceSummary())
        assertEquals("停用", disabled.sourceModeLabel("MatchOnly"))
        assertEquals("未知状态", plugin.sourceModeLabel("other"))
        assertEquals("加载失败 · 测试异常", plugin.copy(error = "测试\n\u202e异常").sourceSummary())
    }
}
