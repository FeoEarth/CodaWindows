// SPDX-License-Identifier: AGPL-3.0-or-later
// Account list and ordering adapted from Coda 0.1.7 MusicAccountsSection.swift.
package coda.ui

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.*
import coda.core.*

internal fun loginTarget(platforms: List<Source>, accounts: List<Account>): Source? {
    val eligible = platforms.filter { it.canSignIn() }
    val signedIn = accounts.filterNot { it.expired }.mapTo(hashSetOf()) { it.sourceId }
    return eligible.firstOrNull { it.id !in signedIn } ?: eligible.firstOrNull()
}

@Composable
internal fun Session.SettingsAccounts(state: PlatformState, start: (LoginRequest) -> Unit) {
    val platforms = ordered(state.sources.filterNot { it.matchOnly })
    var sorting by remember(platforms.size > 1) { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    var login by remember { mutableStateOf<String?>(null) }
    Bar {
        Title("账号管理",Modifier.weight(1f).padding(start = 6.dp),15)
        if (platforms.size > 1) Pill(if (sorting) "完成" else "排序",if (sorting) R.Check else R.Reorder, enabled = !switching) {
            sorting = !sorting
        }
        if (!sorting) Glyph(R.ManageAccounts,"管理账号与登录状态") { go(Page.Account) }
    }
    Spacer(Modifier.height(6.dp))
    if (platforms.isEmpty()) {
        PreferenceLinks {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp,vertical = 9.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Icon(R.AccountCircle,null,Modifier.size(32.dp),colors.onSurfaceVariant)
                Column(Modifier.weight(1f)) {
                    Title("添加音乐平台",size = 14)
                    PreferenceNote("启用音乐插件后，即可在此登录或使用游客模式。")
                }
                val step = state.platformStep()
                Pill(step.label,R.Extension) { go(step.page) }
            }
            Column(Modifier.padding(9.dp)) { LoginClipboard() }
        }
        return
    }
    // One stable drag target per platform. Collapse additional accounts while
    // sorting so the row stride and moveSource's platform indices agree.
    val entries = cards(platforms,state.accounts)
    val visible = if (sorting) entries.filter { it.current } else entries
    for (entry in visible) key(entry.source.id,entry.account?.id) {
        val (source, account) = entry
        val active = entry.current && aggregation.includes(source)
        val index = platforms.indexOf(source)
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            val drag = if (!sorting) Modifier else Modifier.then(hand).pointerInput(source.id) {
                val stride = 70.dp.toPx()
                var rest = 0f
                detectDragGestures(onDragStart = { rest = 0f }) { event, distance ->
                    event.consume()
                    rest += distance.y
                    val rows = (rest / stride).toInt()
                    if (rows != 0) {
                        val current = ordered(online.state.value.sources.filterNot { it.matchOnly })
                        val from = current.indexOfFirst { it.id == source.id }
                        if (from >= 0) moveSource(source.id, rows.coerceIn(-from, current.lastIndex - from))
                        rest -= rows * stride
                    }
                }
            }
            Box(Modifier.weight(1f).then(drag)) {
                AccountOption(entry,state,active,!sorting && !switching) {
                    when {
                        account?.expired == true && !active -> go(Page.Account,source.id)
                        entry.current -> work { participate(source.id, account == null, !active) }
                        else -> {
                            switching = true
                            work {
                                try { online.select(source.id, account?.id) }
                                finally { switching = false }
                            }
                        }
                    }
                }
            }
            if (sorting) {
                Glyph(R.ArrowUpward,"上移",enabled = index > 0) { moveSource(source.id,-1) }
                Glyph(R.ArrowDownward,"下移",enabled = index < platforms.lastIndex) { moveSource(source.id,1) }
            } else Glyph(R.ChevronRight,"管理${reviewLabel(source.name)}账号") { go(Page.Account,source.id) }
        }
    }
    if (sorting) {
        PreferenceNote("拖动卡片调整平台顺序，同一平台的账号一起移动。", Modifier.padding(bottom = 16.dp))
        return
    }
    if (switching) PreferenceNote("正在切换账号…")
    PreferenceLinks {
        Column(Modifier.padding(9.dp), Arrangement.spacedBy(8.dp)) {
            val targets = platforms.filter { it.canSignIn() }
            val selected = targets.find { it.id == login } ?: loginTarget(targets,state.accounts)
            if (selected != null) {
                LoginPlatform(targets, selected) { login = it.id }
                val missing = state.missingAccess(selected.id, coda.core.AccessIssue.Login)
                    ?: selected.signingIssue?.let { coda.core.AccessHelp(it, selected.id) }
                if (missing != null) Bar {
                    PreferenceNote(missing.issue.label, Modifier.weight(1f))
                    AccessLink(missing)
                }
                LoginButtons(selected, start)
                HorizontalDivider(color = colors.outlineVariant)
            }
            LoginClipboard()
        }
    }
}
