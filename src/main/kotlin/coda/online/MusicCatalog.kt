// SPDX-License-Identifier: AGPL-3.0-or-later
// Format 1 member arguments verified against PluginSDK and Android Script* callers.
package coda.online

import coda.core.*
import coda.plugins.PluginFailure
import kotlinx.coroutines.*
import org.json.*
import java.util.concurrent.ConcurrentHashMap

// A plugin may also declare a public playlist shelf (e.g. Qishui PC).
// Never retry on an authentication, quota, permission or transport failure.
internal suspend fun Source.recommendedPreview(error: PluginFailure, load: suspend (String) -> Page): Page {
    if (!canBrowseShelves || matchOnly || error.code !in setOf("rejected","refused") ||
        error.responseStatus !in 200..299) throw error
    val shelf = shelves.firstOrNull {
        it.tier == "recommended" && it.title == sections.getValue("getRecommendedCollections")
    } ?: throw error
    val page = load(shelf.id)
    if (page.entries.isEmpty()) throw error
    // Keep the home preview non-paged. The full shelf owns its cursor in Explore.
    return page.copy(description = "平台未提供首页推荐，正在显示探索中的推荐歌单", more = false)
}

// Format 1 home blocks, following Android ScriptDiscovery.
// A declaration controls both type and guest visibility. Legacy feeds have no declarations.
internal fun homeFeedPage(source: String, account: String, schema: List<JSONObject>, body: JSONObject,
                          selected: String = "", installation: String = ""): Page {
    val declared = schema.mapNotNull { row -> row.text("slot")?.let { it to row } }.toMap()
    val slots = if (declared.isEmpty()) body.keySet().sorted() else declared.keys
    val blocks = mutableListOf<HomeBlock>()
    val failures = mutableListOf<String>()
    for (slot in slots) {
        if (selected.isNotEmpty() && slot != selected) continue
        val spec = declared[slot]
        if (account.isBlank() && spec?.optBoolean("requiresLogin") == true) continue
        val title = spec?.text("title") ?: slot
        if (!body.has(slot) && spec?.optBoolean("optional") == true) continue
        val data = body.opt(slot)
        if (spec == null && data !is JSONArray && (data as? JSONObject)?.optJSONArray("items") == null) continue
        try {
            val array = data.array()
            val rows = array.rows()
            require(rows.size == array.length())
            val lists = when (spec?.text("layout")) {
                "songs" -> false
                "playlists" -> true
                else -> slot in setOf("playlists", "radios") || rows.firstOrNull()?.has("trackCount") == true
            }
            blocks += if (lists) HomeBlock(slot, title, emptyList(), rows.map { it.entry(source, account, Category.PLAYLIST, installation) })
                else HomeBlock(slot, title, rows.map { it.song(source, account, installation) }, emptyList())
        } catch (invalid: Exception) {
            if (invalid is CancellationException) throw invalid
            failures += title
        }
    }
    val issue = if (failures.isEmpty()) "" else "未能载入：" + failures.joinToString("、")
    if (blocks.isEmpty() && failures.isNotEmpty()) error(issue)
    return Page(if (selected.isBlank()) sections.getValue("getHomeFeed") else blocks.firstOrNull()?.title ?: selected,
        description = issue, songs = blocks.flatMap { it.songs }, entries = blocks.flatMap { it.entries }, homeBlocks = blocks)
}

// A running scene must not borrow the cursor of a separately opened detail page.
internal class SceneContinuation : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SceneContinuation>
    var state: String? = null
    val excluded = linkedSetOf<String>()
}

// Each UI request stages cursor changes until it accepts the corresponding page.
internal class CatalogCursors(previous: Map<String, String>) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<CatalogCursors>
    val values = ConcurrentHashMap(previous)
}

/** Classify the plugin rows once. A playlist may contain the same track more than once. */
internal fun partitionSongRows(rows: List<JSONObject>) =
    rows.partition { it.has("id") || it.optJSONObject("song") != null }

internal fun validCloudId(value: Any?) = value is Number || value is String && value.isNotBlank()

// A playlist has its own order and may even belong to another user. The account's
// likes are a membership index, only a fallback for sources without playlist detail.
internal fun Entry.playlistReader(members: Set<String>): String? {
    if ("getPlaylistDetail" in members) return "getPlaylistDetail"
    if ("getLikedSongs" in members) {
        val item = runCatching { JSONObject(raw) }.getOrNull()
        if (item?.optBoolean("isLiked") == true && item.opt("isOwned") != false && !item.optBoolean("isSubscribed") &&
            item.text("ownerId")?.let { it == accountId } != false) return "getLikedSongs"
    }
    return "getToplistPreview".takeIf { it in members }
}

internal class MusicCatalog(private val gate: Gateway) : Catalog {
    private val fallbackCursors = ConcurrentHashMap<String, String>()
    private suspend fun pageCursors() = currentCoroutineContext()[CatalogCursors]?.values ?: fallbackCursors
    private val size = 50
    override suspend fun createTarget(source: String, name: String): Entry =
        createFavoriteTarget(source,name,true,gate.snapshot(source).third)

    override suspend fun createFavoriteTarget(source: String, name: String, privateList: Boolean, expectedAccount: String): Entry {
        val record = gate.owner(source)
        val account = record.active(source).orEmpty()
        require(account.isNotBlank() && expectedAccount == account) { "请核对登录账号" }
        require(name.isNotBlank() && gate.allowed(source,"mutations"))
        val response = gate.call(source,"createPlaylist",name,privateList,account = account,expected = record) as JSONObject
        // A successful create returns a playlist belonging to this account.
        require(response.text("ownerId")?.let { it == account } != false)
        if (response.isNull("isOwned")) response.put("isOwned",true)
        return response.entry(source,account,Category.PLAYLIST,record.installation).also {
            require(it.editablePlaylist()) { "新歌单未确认编辑权限，请刷新后核对" }
        }
    }
    private fun page(
        installation: String, source: String, account: String, category: Category, payload: Any?, offset: Int = 0, title: String = "", paged: Boolean = false,
    ): Page {
        val array = payload.array()
        val rows = array.rows()
        val info = payload as? JSONObject
        val more = rows.isNotEmpty() && (info?.opt("hasMore") as? Boolean
            ?: (info?.opt("total") as? Number)?.let { offset + rows.size < it.toLong() }
            ?: (paged && rows.size >= size))
        require(rows.isNotEmpty() || array.length() == 0) { "插件返回的列表无效" }
        return if (category == Category.SONG) {
            val (tracks, files) = partitionSongRows(rows)
            require(rows.isEmpty() || tracks.isNotEmpty() || rows.all { it.has("cloudId") }) { "缺少歌曲 ID" }
            Page(title, files.mapNotNull { it.text("fileName") }.joinToString("\n"),
                songs = tracks.map { it.song(source, account, installation) }, more = more)
        } else Page(title, entries = rows.map { it.entry(source, account, category, installation) }, more = more)
    }

    override suspend fun search(source: String, query: String, category: Category, offset: Int): Page =
        search(source,query,category,offset,null)

    suspend fun playbackCandidates(target: MatchCatalog, query: String): List<Song> =
        search(target.id,query,Category.SONG,0,target).songs

    private suspend fun search(source: String, query: String, category: Category, offset: Int, target: MatchCatalog?): Page {
        val member = when (category) {
            Category.SONG -> "searchSongs"
            Category.ARTIST -> "searchArtists"
            Category.PLAYLIST -> "searchPlaylists"
            Category.ALBUM -> "searchAlbums"
            else -> error("不支持此分类")
        }
        val record = gate.owner(source)
        target?.checkCurrent(gate)
        // Coda 1e8deb6 AudioSourceTrackMatcher.candidateLimit. Avoid paging
        // through an entire browsing result and loading covers for audio lookup.
        val limit = if (target == null) size else PLAYBACK_CANDIDATES
        val account = record.active(source).orEmpty()
        val response = gate.call(source, member, query, limit, offset, account = account, expected = record)
        val result = page(record.installation, source, account, category, response, offset, query, paged = true)
        // Playback resolves sparse rows only after ranking the usable hits.
        if (target != null) return result.copy(songs = result.songs.take(limit))
        val page = result
        val missing = page.songs.filter { it.kind == "song" && (it.title.isBlank() || it.cover == null) }
            .distinctBy { it.id }.take(limit)
        if (missing.isEmpty() || "getSongs" !in gate.source(source).members) return page
        val found = try {
            gate.call(source, "getSongs", JSONArray(missing.map(Song::wire)), account = account, expected = record)
                .array().rows().filter { it.text("id") != null }.map { it.song(source, account, record.installation) }.associateBy { it.key }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            // Gateway diagnoses failed invocations. Never discard otherwise usable search hits.
            if (record !== gate.owner(source) || missing.any { it.title.isBlank() } || error is JSONException) throw error
            return page
        }
        return page.copy(songs = page.songs.map { song ->
            val detail = found[song.key] ?: return@map song
            if (song.title.isBlank()) detail.copy(cover = song.cover ?: detail.cover)
            else song.copy(cover = song.cover ?: detail.cover)
        })
    }

    override suspend fun browse(source: String, member: String, offset: Int, query: String): Page {
        val record = gate.owner(source)
        val account = record.active(source).orEmpty()
        val cursors = pageCursors()
        val key = "browse:${record.installation}:${record.revision}:$source:$member:$query"
        suspend fun read(vararg params: Any?) = gate.call(source, member, *params, account = account, expected = record)
        val response = when (member) {
            "getShelves" -> {
                val current = gate.source(source)
                require(current.canBrowseShelves && current.installation == record.installation && current.account.orEmpty() == account)
                val dynamic = if ("getShelves" in current.members) read() else null
                if (dynamic != null && dynamic.array().length() > 0) dynamic
                else JSONArray().apply {
                    current.shelves.forEach { put(JSONObject().put("id",it.id).put("title",it.title).put("tier",it.tier)) }
                }
            }
            "getRecommendedCollections" -> try {
                read(size)
            } catch (error: PluginFailure) {
                return gate.source(source).recommendedPreview(error) { shelf ->
                    val alternate = gate.call(source, "getSectionItems", shelf, 0, size, account = account, expected = record)
                    page(record.installation,source,account,Category.PLAYLIST,alternate,title = sections.getValue(member))
                }
            }
            "getTopArtists" -> read(size)
            "getRecentSongs" -> read(gate.meta(source,"library@1").optInt("recentPlaysLimit", 100).coerceIn(1, 1000))
            "getHomeFeed" -> {
                val blocks = gate.meta(source, "coda.home@1").optJSONArray("blocks").rows()
                if (account.isBlank() && blocks.isNotEmpty() && blocks.all { it.optBoolean("requiresLogin") })
                    return Page(sections.getValue(member), "登录后可查看推荐")
                return homeFeedPage(source, account, blocks, read(offset == 0) as JSONObject, query, record.installation)
            }
            "getHomeSongs" -> read(query.toIntOrNull() ?: 0)
            "getCategoryPlaylists" -> read(query.ifBlank { "全部" }, "hot", size, offset)
            "getHighQualityPlaylists" -> read(query.ifBlank { "全部" }, size, if (offset > 0) cursors[key]?.toLongOrNull() ?: 0L else 0L)
            "getNewAlbums" -> read(size, offset)
            "getPlayRanking" -> read(null, query != "all")
            "getListeningRank" -> read(query.toIntOrNull() ?: gate.meta(source,"coda.stats@1")
                .optJSONArray("periods").rows().firstOrNull()?.optInt("value") ?: 0)
            "getProfileStatistics" -> read(account.ifEmpty { error("请先登录") })
            "suggestions" -> read(query, 8)
            // Preserve zero-argument first reads for providers that return an entire library.
            // Only callers with an explicit continuation request a subsequent page.
            "getLikedSongs", "getCloudTracks", "getUserPlaylists" -> if (offset == 0) read() else read(size, offset)
            else -> { require(member in sections); read() }
        }
        val title = sections[member].orEmpty()
        if (member == "suggestions") return Page(description = response.array().texts().joinToString("\n"))
        if (member == "getProfileStatistics") {
            val stats = response as JSONObject
            return Page(title, mapOf("level" to "等级", "listenSongs" to "听歌数", "follows" to "关注",
                "followeds" to "粉丝", "playlistCount" to "歌单").mapNotNull { (k,v) ->
                stats.text(k)?.let { "$v  $it" }
            }.joinToString("    "))
        }
        if (member == "getHighQualityPlaylists") (response as JSONObject).text("before")?.let { cursors[key] = it }
        val category = when (member) {
            "getTopArtists", "getFollowedArtists" -> Category.ARTIST
            "getUserAlbums", "getNewAlbums" -> Category.ALBUM
            "getToplists", "getCategoryPlaylists", "getUserPlaylists", "getRecommendedCollections",
            "getHighQualityPlaylists", "getDailyCollections", "getRadarPlaylists" -> Category.PLAYLIST
            "getShelves" -> Category.SHELF
            "getListeningScenes" -> Category.SCENE
            else -> Category.SONG
        }
        if (member != "getCloudTracks") return page(record.installation, source, account, category, response, offset, title,
            paged = member in setOf("getNewAlbums", "getCategoryPlaylists"))
        val rows = response.array().rows()
        val (matched,unmatched) = rows.partition { row ->
            row.optJSONObject("song")?.text("id") != null || !row.has("song") && row.text("id") != null
        }
        val files = unmatched.mapNotNull { row ->
            val name = row.text("fileName") ?: return@mapNotNull null
            val driveId = row.opt("cloudId").takeIf(::validCloudId)?.let { JSONArray().put(it).toString() }
            CloudFile(source,account,name,driveId,record.installation)
        }
        val songs = matched.map { it.song(source,account,record.installation).copy(kind = "cloud") }
        if (response !is JSONObject) return Page(title,songs = songs,files = files)
        val capacity = if (response.optLong("maxSize") > 0 && response.optLong("size",-1) >= 0) {
            "已使用 %.2f GiB / %.2f GiB".format(response.optLong("size") / 1073741824.0, response.optLong("maxSize") / 1073741824.0)
        } else ""
        val next = offset + rows.size
        val more = rows.isNotEmpty() && (response.opt("hasMore") as? Boolean
            ?: (response.opt("total") as? Number)?.let { next < it.toLong() } ?: false)
        return Page(title,capacity,songs,files = files, more = more, nextOffset = next)
    }

    override suspend fun detail(entry: Entry, offset: Int, member: String): Page {
        val source = entry.sourceId
        val account = entry.accountId
        val record = gate.owner(source)
        require(entry.installation == record.installation && account == record.active(source).orEmpty()) { "来源或账号已更换" }
        val members = gate.source(source).members
        val item = entry.wire()
        val action = member.ifBlank {
            when (entry.category) {
                Category.ARTIST -> if ("getArtistDetail" in members && offset == 0) "getArtistDetail" else "getArtistTracks"
                Category.ALBUM -> "getAlbumDetail"
                Category.SHELF -> "getSectionItems"
                Category.SCENE -> "getSceneFeed"
                Category.PLAYLIST -> entry.playlistReader(members) ?: error("该来源未提供此歌单详情")
                else -> error("不支持此详情页")
            }
        }
        val key = "detail:${record.installation}:${record.revision}:$source:${entry.id}"
        suspend fun read(vararg args: Any?) = gate.call(source, action, *args, account = account, expected = record)
        val result = when (action) {
            "getArtistTracks", "getArtistAlbums" -> read(item, size, offset)
            "getSectionItems" -> read(entry.id, offset, size)
            "getSceneFeed" -> {
                val cursors = pageCursors()
                val session = currentCoroutineContext()[SceneContinuation]
                val cursor = if (session == null) cursors[key] else session.state
                val previous = cursor?.takeIf { offset > 0 }?.let(::JSONObject)
                    ?: JSONObject().put("startedAt", System.currentTimeMillis()).put("requestCount", 0)
                        .put("cursor","").put("hasMore", true)
                val feed = read(JSONObject().put("kind","scene").put("scene", item).put("state", previous)
                    .put("excluding", JSONArray(session?.excluded.orEmpty())).put("played", JSONArray())) as JSONObject
                val state = feed.getJSONObject("state")
                val result = page(record.installation, source, account, Category.SONG, feed.getJSONArray("songs"), title = entry.title)
                    .copy(more = state.optBoolean("hasMore"))
                currentCoroutineContext().ensureActive()
                if (session == null) cursors[key] = state.toString() else {
                    session.state = state.toString()
                    result.songs.mapTo(session.excluded) { it.id }
                }
                return result
            }
            "getLikedSongs" -> if (offset == 0) read() else read(size, offset)
            "getArtistDetail", "getAlbumDetail", "getPlaylistDetail" -> if (offset == 0) read(item) else read(item, size, offset)
            "getSimilarArtists", "getToplistPreview" -> read(item)
            else -> error("不支持此详情请求")
        }
        val category = when (action) {
            "getArtistAlbums" -> Category.ALBUM
            "getSimilarArtists" -> Category.ARTIST
            "getSectionItems" -> Category.PLAYLIST
            else -> Category.SONG
        }
        val info = result as? JSONObject
        val meta = info?.optJSONObject(entry.category.name.lowercase()) ?: item
        val songs = info?.opt("songs")
        val body = if (songs is JSONArray) {
            // Format 1 returns a complete playlist. A stale trackCount or an unavailable
            // recording is not a cursor. Only page again when the plugin advertises it.
            val total = if (action == "getPlaylistDetail") info.opt("total") else meta.opt("trackCount")
            JSONObject().put("items", songs).put("hasMore",info.opt("hasMore")).put("total",total)
        } else songs ?: result
        val aliases = if (action == "getArtistDetail" && "getArtistAliases" in members) {
            try { gate.call(source,"getArtistAliases",item,account = account,expected = record).array().texts().joinToString(" / ") }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { "" }
        } else ""
        return page(record.installation, source, account, category, body, offset, meta.text("title","name") ?: entry.title, paged = action in setOf("getArtistAlbums", "getArtistTracks", "getSectionItems"))
            .copy(detail = when {
                info == null -> entry
                action == "getPlaylistDetail" -> entry.resolvedPlaylist(info)
                action == "getArtistDetail" || action == "getAlbumDetail" -> entry.resolvedHeader(info)
                else -> entry
            },
                description = listOfNotNull(aliases.takeIf(String::isNotEmpty),meta.text("description","copywriter")).joinToString("\n"))
    }
    override suspend fun related(song: Song): Page {
        val record = gate.owner(song.sourceId)
        return page(record.installation, song.sourceId, song.accountId, Category.SONG,
            gate.call(song.sourceId, "getSimilarSongs", song.wire(), size, account = song.accountId, expected = record),
            title = "相似歌曲")
    }

    override suspend fun comments(song: Song, offset: Int, sort: String): Page {
        val cursors = pageCursors()
        val cursor = "comments:${song.installation}:${song.key}:$sort"
        val result = gate.call(song.sourceId, "getComments", song.wire(), sort, offset, 20,
            if (offset >= 5000) cursors[cursor]?.toLongOrNull() ?: 0L else 0L, account = song.accountId) as JSONObject
        val rows = result.optJSONArray("hotComments")?.takeIf { sort == "hot" && it.length() > 0 }
            ?: result.getJSONArray("comments")
        rows.optJSONObject(rows.length() - 1)?.text("time")?.let { cursors[cursor] = it }
        val comments = rows.rows().map { row ->
            Comment(row.get("id").toString(), row.obj("user").text("nickname").orEmpty(),
                row.text("content").orEmpty(), row.optInt("likedCount",0), row.optBoolean("liked"),
                row.obj("user").text("id"), row.optJSONObject("replyTo")?.let {
                    listOfNotNull(it.text("nickname"),it.text("content")).joinToString(" · ")
                }, row.optLong("time",0), artworkUrl(row.obj("user").text("avatarUrl"))?.toString())
        }
        return Page("评论", comments = comments, more = comments.isNotEmpty() && result.optBoolean("hasMore", comments.size >= 20))
    }
    override suspend fun comment(song: Song, member: String, id: String?, text: String, like: Boolean) {
        require(song.accountId.isNotBlank()) { "请登录后重新打开歌曲" }
        val args = when (member) {
            "postComment" -> arrayOf(text, id)
            "likeComment" -> arrayOf<Any?>(requireNotNull(id), like)
            "deleteComment" -> arrayOf(requireNotNull(id))
            else -> error("不支持的评论操作")
        }
        gate.call(song.sourceId, member, song.wire(), *args, account = song.accountId).checkedWrite()
    }
    override suspend fun mutate(source: String, member: String, entry: Entry?, songs: List<Song>, name: String, enabled: Boolean) {
        val record = gate.owner(source)
        val account = record.active(source).orEmpty()
        require(account.isNotBlank()) { "请先登录" }
        require(songs.all { it.sourceId == source && it.accountId == account }) { "请使用当前平台及账户中的歌曲" }
        require(entry == null || entry.sourceId == source && entry.accountId == account)
        if (member in setOf("updatePlaylistTracks","deletePlaylist","renamePlaylist")) {
            require(entry?.editablePlaylist() == true) { "只能编辑本人创建的普通歌单" }
        }
        fun item() = requireNotNull(entry).wire()
        suspend fun write(vararg args: Any?) = gate.call(source, member, *args, account = account, expected = record).checkedWrite()
        when (member) {
            "likeSong" -> write(songs.single().wire(), enabled)
            "createPlaylist" -> write(name, enabled)
            "deletePlaylist" -> write(item())
            "renamePlaylist" -> write(item(), name)
            "subscribePlaylist", "subscribeAlbum", "followArtist" -> write(item(), enabled)
            "updatePlaylistTracks" -> write(item(), JSONArray(songs.map(Song::wire)), enabled)
            "deleteCloudTrack" -> {
                val song = songs.single()
                val driveId = song.raw?.let { JSONObject(it).opt("_drive") }
                require(song.kind == "cloud" && validCloudId(driveId))
                write(song.wire(),driveId)
            }
            else -> error("该来源不支持此修改")
        }
    }

    override suspend fun tiers(song: Song) = gate.tiers(song)
}
