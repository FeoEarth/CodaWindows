// SPDX-License-Identifier: AGPL-3.0-or-later
// Desktop presentation of Coda Android transfer/TransferSettings and TransferSongs.
package coda.ui

import coda.measure
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.core.Entry
import coda.core.Source
import coda.transfer.*
import kotlinx.coroutines.*

@Composable
internal fun Session.TransferPanel() {
    val registry by online.state.collectAsState()
    val sources = registry.sources.filter { !it.account.isNullOrBlank() &&
        it.members.containsAll(listOf("validate","getUserPlaylists","getPlaylistDetail")) }
    val targets = sources.filter { it.members.containsAll(listOf("searchSongs","updatePlaylistTracks")) }
    if (targets.isEmpty() || sources.size < 2) {
        Blank(R.SwapHoriz,"请登录两个支持歌单迁移的来源",
            "两边需提供账号验证、歌单列表和详情。目标还需提供搜索和添加歌曲。") {
            Pill("管理账号") { go(Page.Account) }
        }
        return
    }
    key(sources) {
        var to by remember { mutableStateOf(targets.first()) }
        var from by remember { mutableStateOf(sources.first { it != to }) }
        key(from,to) {
            TransferBody(from,to,sources,targets,{ from = it },{ to = it })
        }
    }
}

private data class Replacement(val query: String, val suggestions: List<Suggestion>)

@Composable
private fun Session.TransferBody(
    from: Source, to: Source, sources: List<Source>, targets: List<Source>,
    chooseFrom: (Source) -> Unit, chooseTo: (Source) -> Unit,
) {
    val jobs = rememberCoroutineScope()
    var task by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("先读取歌单，再预览匹配。仅发送曲名、歌手等检索信息。") }
    var engine by remember { mutableStateOf<TransferEngine?>(null) }
    var lists by remember { mutableStateOf<CatalogLists?>(null) }
    var source by remember { mutableStateOf<Entry?>(null) }
    var destination by remember { mutableStateOf<Entry?>(null) }
    var plan by remember { mutableStateOf<Plan?>(null) }
    var expanded by remember { mutableIntStateOf(-1) }
    var replacement by remember(expanded) { mutableStateOf<Replacement?>(null) }
    val working = task != null
    fun run(event: String, label: String, operation: suspend () -> Unit) {
        if (task != null || !jobs.isActive) return
        status = label
        task = jobs.launch(start = CoroutineStart.LAZY) {
            try { diagnostics.measure(event) { operation() } }
            catch (e: CancellationException) { status = "操作已停止。已提交的修改可能保留，请重新读取并预览，核对后再提交。"; throw e }
            catch (e: Exception) {
                status = if (e is TransferProblem) e.message.orEmpty() else "操作未确认。请检查网络和授权，刷新后重新预览。"
            } finally { task = null }
        }
        task?.start()
    }
    fun select(entry: Entry?, catalog: CatalogLists) {
        plan = null
        source = entry
        val link = catalog.links[entry?.id]
        destination = catalog.targets.singleOrNull { it.id == link?.target }
        status = when {
            entry == null -> "当前没有可迁移的歌单"
            !link?.creating.isNullOrBlank() -> "请核对上次创建的《${link.creating}》，选择已有目标。"
            link?.pending?.isNotEmpty() == true -> "上次有写入未确认，请重新预览以核实"
            else -> "只会新增歌曲，不删除或覆盖原有曲目"
        }
    }
    fun reload() = run("transfer.catalog", "正在验证账号并读取歌单…") {
        plan = null
        lists = null
        val (service,catalog) = withContext(Dispatchers.IO) {
            val value = TransferEngine(online,from.id,to.id,app::transferIdentity,app::validateTransfer,app.transferAppend(to.id))
            value to value.catalog()
        }
        engine = service
        lists = catalog
        select(catalog.sources.firstOrNull { it.id == source?.id } ?: catalog.sources.firstOrNull(),catalog)
    }
    fun edit(p: Plan,index: Int,next: RowMatch) = run("transfer.edit", "正在更新预览…") {
        plan = withContext(Dispatchers.IO) {
            // Only a confirmed pick may replace the options used to validate a correction.
            val checked = if (next.options === p.rows[index].options) p else p.copy(
                rows = p.rows.mapIndexed { i,row -> if (i == index) row.copy(options = next.options) else row }
            )
            requireNotNull(engine).correct(checked,index,next)
        }
        replacement = null
        status = "已更新预览"
    }
    PreferenceFeed {
        item {
            PreferenceHeading("歌单迁移")
            Panel {
                PreferenceActions {
                    Choices("从  ${from.name}", if (working) emptyList() else sources.filter { it != to }.map { it.name to { chooseFrom(it) } })
                    Choices("到  ${to.name}", if (working) emptyList() else targets.map { target -> target.name to {
                        if (target == from) chooseFrom(sources.first { it != target })
                        chooseTo(target)
                    } })
                    if (working) Pill("停止操作", R.Stop) { task?.cancel() }
                    else Pill("读取歌单",R.Refresh) { reload() }
                }
                Text(status)
                val catalog = lists
                val selected = source
                val target = destination
                val service = engine
                if (catalog != null && selected != null && service != null) {
                    val registry by online.state.collectAsState()
                    fun label(s: Source) = registry.accounts.firstOrNull { it.sourceId == s.id && it.id == s.account }
                        ?.name?.takeIf { it.isNotBlank() }?.let(::reviewLabel) ?: reviewLabel(s.name)
                    Caption("来源账号  " + label(from) + "    ·    目标账号  " + label(to))
                    val canCreate = "createPlaylist" in to.members && catalog.links[selected.id] == Link()
                    var targetIndex = if (target == null && canCreate) 0 else -1
                    val choices = buildList<Pair<String,() -> Unit>> {
                        if (canCreate) add("新建私密歌单" to { destination = null; plan = null })
                        catalog.targets.forEach { entry ->
                            if (entry.id == target?.id) targetIndex = size
                            add(entry.title to { destination = entry; plan = null })
                        }
                    }
                    Bar {
                        Caption("来源")
                        Choices(selected.title, if (working) emptyList() else catalog.sources.map { it.title to { select(it,catalog) } },
                            selectedIndex = catalog.sources.indexOfFirst { it.id == selected.id })
                    }
                    PreferenceActions {
                        Caption("目标")
                        if (choices.isEmpty()) Caption("没有可写入的自建歌单")
                        else Choices(target?.title ?: if (canCreate) "新建私密歌单" else "请选择目标", if (working) emptyList() else choices,
                            selectedIndex = targetIndex)
                        Pill("预览匹配",enabled = !working && (target != null || canCreate)) {
                            run("transfer.preview", "正在读取曲目…") {
                                plan = null
                                expanded = -1
                                plan = withContext(Dispatchers.IO) { service.preview(catalog,selected,target) { status = it } }
                                status = "请核对匹配结果。未匹配及有歧义的歌曲不会自动写入。"
                            }
                        }
                    }
                }
            }
        }
        val p = plan
        val service = engine
        if (p != null && service != null) {
            item {
                Panel {
                    Title(p.name)
                    Text(p.summary.ifEmpty { "空歌单" })
                    Caption("按来源顺序加入目标歌单${if (service.append) "末尾" else "开头"}，每批最多 50 首并回读确认。")
                    if (p.retry || Change.Uncertain in p.changes) Toggle("重新提交未确认曲目（至少等待 30 秒）",p.retry, enabled = !working) {
                        plan = p.copy(retry = it)
                    }
                    if (p.restore || Change.Removed in p.changes) Toggle("恢复目标中已移除的曲目",p.restore, enabled = !working) {
                        plan = p.copy(restore = it)
                    }
                    Pill("确认迁移 ${p.additions.size} 首",strong = true, enabled = !working && p.additions.isNotEmpty()) {
                        val intent = if (p.destination == null) "新建私密歌单" else "写入已有歌单"
                        ask("$intent《${p.name}》？","将向${to.name}添加 ${p.additions.size} 首。提交后无法自动撤销。","确认迁移") {
                            if (plan === p) run("transfer.apply", "正在复核两边的歌单…") {
                                lists = null
                                plan = null
                                val count = withContext(Dispatchers.IO) { service.execute(p) { status = it } }
                                status = "已回读确认 $count 首。可重新读取歌单核对。"
                                refresh++
                            }
                        }
                    }
                }
            }
            itemsIndexed(p.rows) { i,row ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Bar {
                        Caption("${i+1}")
                        Line(row.song.title + " · " + row.song.artist,Modifier.weight(1f))
                        Caption(p.changes[i].label)
                        Pill(if (expanded == i) "收起" else "校正",enabled = !working) { expanded = if (expanded == i) -1 else i }
                    }
                    row.choice?.let { Caption("→ ${it.title} · ${it.artist} · ${it.album}  ${time(it.durationMs)}") }
                    if (expanded == i) {
                        Bar {
                            Pill("搜索替代",enabled = !working) {
                                ask("在${to.name}中查找","请输入歌名或歌手","搜索",replacement?.query ?: row.song.title) { q ->
                                    if (plan === p) run("transfer.search", "正在搜索替代录音…") {
                                        val options = withContext(Dispatchers.IO) { rank(row.song,service.search(q.trim())) }
                                        replacement = Replacement(q.trim(),options)
                                        status = "找到 ${options.size} 个候选，请手动选择"
                                    }
                                }
                            }
                            Pill("跳过",enabled = !working) { edit(p,i,row.copy(skip = true,manual = null)) }
                            Pill("自动匹配",enabled = !working) { edit(p,i,row.copy(skip = false,manual = null)) }
                        }
                        val alternate = replacement
                        if (working) Caption(status)
                        if (alternate != null) Bar {
                            Caption("「" + alternate.query + "」 · " + alternate.suggestions.size + " 个候选",Modifier.weight(1f))
                            Pill("返回原候选",enabled = !working) { replacement = null }
                        }
                        val options = alternate?.suggestions ?: row.options
                        options.forEach { candidate ->
                            val song = candidate.song
                            Bar {
                                Column(Modifier.weight(1f)) {
                                    Line("${song.title} · ${song.artist}")
                                    Caption("${song.album}  ${time(song.durationMs)} · ${candidate.label}")
                                }
                                Pill("选用",enabled = !working) {
                                    edit(p,i,row.copy(options = options,query = alternate?.query ?: row.query,
                                        manual = song,skip = false))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
