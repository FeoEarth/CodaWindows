// SPDX-License-Identifier: AGPL-3.0-or-later
// Port of FeoEarth/CodaAndroid transfer/TransferEngine.kt and TransferRemote.kt.
package coda.transfer

import coda.core.*
import coda.library.publicRecording
import coda.lyrics.LyricMatching
import coda.lyrics.recording
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal class TransferProblem(message: String) : Exception(message)
private fun stale(): Nothing = throw TransferProblem("歌单、登录或授权已变化，请刷新后重新预览")
internal data class CatalogLists(val sources: List<Entry>, val targets: List<Entry>, val links: Map<String,Link>)

internal class TransferEngine(
    private val api: Catalog, val from: String, val to: String,
    private val identity: (String) -> Triple<String,Long,String>,
    private val validate: suspend (String) -> Boolean, val append: Boolean,
    private val journalFor: (String) -> TransferJournal = { TransferJournal(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val versions = listOf(from,to).associateWith(identity)
    init { require(from != to && versions.values.all { it.third.isNotBlank() }) }
    private val journal = journalFor(digest(from,versions.getValue(from).first,versions.getValue(from).third,
        to,versions.getValue(to).first,versions.getValue(to).third))
    private val matches = mutableMapOf<String,List<Song>>()
    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        if (versions.any { (key,value) -> identity(key) != value }) stale()
    }
    private suspend fun <T> request(write: Boolean = false, operation: suspend () -> T): T {
        checkActive()
        pause(if (write) 1500 else 500)
        checkActive()
        return operation().also { checkActive() }
    }
    private suspend fun prepareWrite(id: String, pending: Link) {
        val previous = journal.save(id,pending)
        try {
            checkActive()
        } catch (e: Exception) {
            // No network request was dispatched. Only this pre-dispatch check is safe to roll back.
            journal.save(id,previous,archive = false)
            throw e
        }
    }
    private suspend fun verify() {
        for (id in versions.keys) if (!request { validate(id) }) throw TransferProblem("请先验证两边的登录状态")
    }
    private fun Entry.usable(source: String): Boolean {
        val info = JSONObject(raw)
        return sourceId == source && accountId == versions.getValue(source).third && category == Category.PLAYLIST &&
            id.isNotBlank() && title.isNotBlank() && info.optString("type","playlist") == "playlist" &&
            !info.optBoolean("isDaily") && (source == from || info.optBoolean("isOwned") &&
            !info.optBoolean("isLiked") && !info.optBoolean("isSubscribed") &&
            (info.isNull("ownerId") || info.get("ownerId").toString() == accountId))
    }
    private suspend fun lists(source: String): List<Entry> {
        val page = request { api.browse(source,"getUserPlaylists") }
        if (page.more || page.entries.distinctBy { it.id }.size != page.entries.size) stale()
        return page.entries.filter { it.usable(source) }
    }
    suspend fun catalog(): CatalogLists {
        verify()
        val sources = lists(from)
        val targets = lists(to)
        return CatalogLists(sources,targets,journal.readAll(sources))
    }
    private suspend fun read(entry: Entry, checkCount: Boolean = true): List<Song> {
        val page = request { api.detail(entry) }
        // Detail may override the summary after a playlist changes ownership.
        // A subscribed source can be read, but the destination must remain writable.
        val detail = page.detail ?: entry
        if (detail.id != entry.id || detail.sourceId != entry.sourceId || detail.accountId != entry.accountId ||
            detail.category != Category.PLAYLIST || entry.sourceId == to && !detail.usable(to)) stale()
        val count = maxOf(JSONObject(entry.raw).optInt("trackCount",-1),JSONObject(detail.raw).optInt("trackCount",-1))
        if (page.more || checkCount && count > page.songs.size || page.songs.any {
                it.sourceId != entry.sourceId || it.accountId != entry.accountId || !it.publicRecording()
            }) throw TransferProblem("歌单不完整、含私有曲目或缺少标识，已暂停")
        return page.songs
    }
    suspend fun search(query: String): List<Song> {
        require(query.isNotBlank() && query.length <= 180)
        return request { api.search(to,query) }.songs.filter {
            it.sourceId == to && it.accountId == versions.getValue(to).third && it.publicRecording()
        }.take(20)
    }
    private suspend fun match(
        song: Song, known: RecordingIndex, saved: JSONObject?, beforeSearch: () -> Unit,
    ): RowMatch {
        val local = known.rank(song)
        if (saved?.optBoolean("skip") == true) return RowMatch(song,local,skip = true)
        val chosen = saved?.optString("hit")?.takeIf(String::isNotBlank)
        val query = saved?.optString("query")?.takeIf(String::isNotBlank) ?:
            LyricMatching.keywords(song.recording()).firstOrNull()?.take(180)
        val restored = chosen?.let { key -> local.firstOrNull { it.song.fingerprint() == key }?.song }
        return if (restored != null) RowMatch(song,local,manual = restored,query = query)
        else if (chosen == null && local.firstOrNull()?.score != null || query.isNullOrBlank()) RowMatch(song,local)
        else {
            val hits = matches.getOrPut(query) {
                beforeSearch()
                search(query)
            }
            val ranked = rank(song,hits)
            val pick = chosen?.let { key -> ranked.firstOrNull { it.song.fingerprint() == key }?.song }
            RowMatch(song,ranked,manual = pick,query = query,needsReview = chosen != null && pick == null)
        }
    }
    suspend fun correct(plan: Plan,index: Int,next: RowMatch): Plan {
        checkActive()
        val row = plan.rows[index]
        require(row.song == next.song && (next.manual == null || row.options.any { it.song == next.manual }))
        // A restored skip has no remote candidates. Manual searches may also have replaced them.
        val result = if (!next.skip && next.manual == null) {
            match(row.song,RecordingIndex(plan.existing),null) {}
        } else next.copy(needsReview = false)
        checkActive()
        writing.withLock { checkActive(); journal.correct(plan.source.id,result,result.query) }
        return plan.copy(rows = plan.rows.map {
            if (it.song.id == row.song.id) result.copy(song = it.song) else it
        })
    }
    suspend fun preview(catalog: CatalogLists, source: Entry, target: Entry?, progress: (String) -> Unit): Plan {
        checkActive()
        if (source !in catalog.sources || target != null && target !in catalog.targets) stale()
        var link = journal.read(source.id,target?.id)
        if (target == null && (link.creating.isNotEmpty() || link.target.isNotEmpty()))
            throw TransferProblem("上次创建或绑定过歌单，请先在目标平台核对，刷新后选择已有歌单")
        val songs = read(source)
        val existing = target?.let { read(it) }.orEmpty()
        if (target != null && target.id == link.target && link.pending.isNotEmpty()) {
            val found = link.pending.intersect(existing.map { it.id }.toSet())
            if (found.isNotEmpty()) writing.withLock {
                checkActive()
                if (journal.read(source.id,target.id) != link) stale()
                link = link.copy(pending = link.pending-found,confirmed = link.confirmed+found)
                journal.save(source.id,link)
            }
        }
        val choices = journal.corrections(source.id)
        val known = RecordingIndex(existing)
        var searches = 0
        val rows = songs.mapIndexed { i,song ->
            checkActive()
            progress("匹配歌曲 ${i+1} / ${songs.size}")
            match(song,known,choices.optJSONObject(song.fingerprint())) {
                if (++searches > 200) throw TransferProblem("本轮已查询 200 次，请稍后继续预览")
            }
        }
        val name = target?.title ?: generateSequence(1) { it+1 }.map { n ->
            val suffix = if (n == 1) "" else " ($n)"
            val base = source.title.filterNot(Char::isISOControl).trim().ifEmpty { "迁移歌单" }
            base.take(base.offsetByCodePoints(0,minOf(20-suffix.length,base.codePointCount(0,base.length)))) + suffix
        }.first { name -> catalog.targets.none { it.title == name } }
        return Plan(source,target,name,link,existing,rows)
    }
    suspend fun execute(plan: Plan, progress: (String) -> Unit): Int = writing.withLock {
        verify()
        val id = plan.source.id
        val source = lists(from).singleOrNull { it.id == id && it.title == plan.source.title } ?: stale()
        val fresh = read(source)
        if (fresh.size != plan.rows.size || fresh.indices.any { fresh[it].fingerprint() != plan.rows[it].song.fingerprint() } ||
            journal.read(id,plan.destination?.id) != plan.baseline) stale()
        val additions = plan.additions
        require(additions.isNotEmpty() && additions.all {
            it.publicRecording() && it.sourceId == to && it.accountId == versions.getValue(to).third
        })
        val targets = lists(to)
        val target = if (plan.destination == null) {
            if (targets.any { it.title == plan.name } || plan.baseline != Link()) stale()
            val created = request(true) {
                prepareWrite(id,Link(creating = plan.name,sent = clock()))
                api.createFavoriteTarget(to,plan.name,privateList = true,expectedAccount = versions.getValue(to).third)
            }
            if (targets.any { it.id == created.id }) stale()
            val verified = lists(to).singleOrNull { it.id == created.id && it.title == plan.name } ?: stale()
            journal.save(id,Link(target = verified.id))
            verified
        } else targets.singleOrNull { it.id == plan.destination.id && it.title == plan.name } ?: stale()
        var original = read(target).map { it.id }
        if (original != plan.existing.map { it.id }) stale()
        var state = plan.baseline.takeIf { it.target == target.id } ?: Link(target = target.id)
        if (additions.any { it.id in state.pending } && (!plan.retry || clock()-state.sent < 30000L))
            throw TransferProblem("上次写入可能仍在生效，请等待 30 秒后重新预览")
        var verified = 0
        val chunks = additions.chunked(50)
        for (batch in if (append) chunks else chunks.asReversed()) {
            val ids = batch.map { it.id }
            progress("已回读确认 $verified / ${additions.size}")
            request(true) {
                state = state.copy(pending = state.pending+ids,sent = clock())
                prepareWrite(id,state)
                api.mutate(to,"updatePlaylistTracks",target,batch,enabled = true)
            }
            val actual = read(target,false).map { it.id }
            if (actual != (if (append) original+ids else ids+original))
                throw TransferProblem("目标曲目或顺序与预期不同，请核对后重新预览")
            original = actual
            state = state.copy(pending = state.pending-ids,confirmed = state.confirmed+ids)
            journal.save(id,state)
            verified += ids.size
        }
        verified
    }
    companion object { private val writing = Mutex() }
}
