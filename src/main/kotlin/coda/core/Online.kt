// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

import kotlinx.coroutines.flow.StateFlow

data class ExploreShelf(val id: String, val title: String, val tier: String)
data class Source(
    val id: String, val name: String, val pluginId: String,
    val members: Set<String>, val account: String? = null, val problem: String? = null,
    val channels: Map<String,String> = emptyMap(), val matchOnly: Boolean = false,
    val installation: String = "",
    // Key cached browse/search pages by the owning signer's revision, never its token.
    val serviceRevision: Long? = null,
    val shelves: List<ExploreShelf> = emptyList(),
    val signingIssue: AccessIssue? = null,
    val foreignAudio: Boolean = false,
) {
    val canBrowseShelves get() = "getSectionItems" in members && ("getShelves" in members || shelves.isNotEmpty())
}
data class Account(val sourceId: String, val id: String, val name: String, val avatar: String?, val expired: Boolean = false)
data class Extension(
    val id: String, val name: String, val version: String, val enabled: Boolean,
    val permissions: Set<String>, val hosts: Set<String>, val sources: List<String>,
    val updateable: Boolean, val rollback: Boolean, val lx: Boolean = false,
    val services: Map<String,String> = emptyMap(), val error: String? = null,
    val modes: Map<String,String> = emptyMap(),
    val lxNotice: String = "", val lxLatencyMs: Long? = null,
    val details: ExtensionDetails? = null,
    val lxAutomatic: Boolean = false,
)
data class Offer(val id: String, val title: String, val version: String, val note: String = "")
data class PlatformState(
    val sources: List<Source> = emptyList(), val plugins: List<Extension> = emptyList(),
    val accounts: List<Account> = emptyList(), val subscriptions: List<String> = emptyList(),
    val indexes: Map<String, ExtensionIndex> = emptyMap(),
)
// Classify the audio provider, not a catalog used by an LX script to look up a track ID.
internal fun PlatformState.allowsAudio(mode: String, song: Song, provider: String): Boolean {
    if (provider.isBlank() || provider == "local" || mode !in setOf("custom","official")) return true
    val custom = provider.startsWith("lx:") ||
        provider != song.sourceId && sources.any { it.id == provider && it.foreignAudio }
    return custom == (mode == "custom")
}

enum class Category { SONG, PLAYLIST, ARTIST, ALBUM, SCENE, SHELF }
data class Entry(
    val sourceId: String, val category: Category, val id: String, val title: String,
    val subtitle: String = "", val cover: String? = null, val raw: String = "{}",
    val accountId: String = "",
    val installation: String = "",
)
data class Comment(val id: String, val author: String, val text: String, val likes: Int, val liked: Boolean,
    val authorId: String? = null, val reply: String? = null, val timestamp: Long = 0, val avatar: String? = null)
data class CloudFile(val sourceId: String, val account: String, val name: String, val cloudId: String?, val installation: String = "")
data class HomeBlock(val slot: String, val title: String, val songs: List<Song>, val entries: List<Entry>)

data class Page(
    val title: String = "", val description: String = "",
    val songs: List<Song> = emptyList(), val entries: List<Entry> = emptyList(),
    val comments: List<Comment> = emptyList(), val more: Boolean = false, val files: List<CloudFile> = emptyList(), val detail: Entry? = null,
    val homeBlocks: List<HomeBlock> = emptyList(),
    val nextOffset: Int? = null, // Raw provider rows, including unmatched cloud files.
)
data class Tier(val selection: Selection, val label: String, val restriction: String? = null)
data class Qr(val key: String, val png: ByteArray, val prompt: String)
interface Online : Catalog, Extensions, SignIn {
    suspend fun rejectRecommendation(song: Song,daily: Boolean): Song?
    suspend fun uploadCloudFile(source: String, path: String, identity: Triple<String, Long, String>)
    suspend fun removeCloudFile(file: CloudFile)
    suspend fun status(entry: Entry): Boolean?
    suspend fun membership(source: String): String
    suspend fun heartbeat(song: Song, playlist: Entry?): List<Song>
    val state: StateFlow<PlatformState>
    suspend fun refresh()
}
interface Catalog {
    suspend fun createFavoriteTarget(source: String, name: String, privateList: Boolean, expectedAccount: String): Entry =
        throw UnsupportedOperationException("未提供创建歌单能力")
    suspend fun createTarget(source: String, name: String): Entry
    suspend fun search(source: String, query: String, category: Category = Category.SONG, offset: Int = 0): Page
    /** Member names come from Source.members. See online/Sections.kt for Chinese labels. */
    suspend fun browse(source: String, member: String, offset: Int = 0, query: String = ""): Page
    suspend fun detail(entry: Entry, offset: Int = 0, member: String = ""): Page
    suspend fun related(song: Song): Page
    suspend fun comments(song: Song, offset: Int = 0, sort: String = "hot"): Page
    suspend fun comment(song: Song, member: String, id: String? = null, text: String = "", like: Boolean = true)
    suspend fun mutate(source: String, member: String, entry: Entry? = null, songs: List<Song> = emptyList(), name: String = "", enabled: Boolean = true)
    suspend fun tiers(song: Song): List<Tier>
}
interface Extensions {
    suspend fun installBatch(paths: List<String>)
    suspend fun importLxClipboard(text: String)
    suspend fun installOffers(url: String, ids: List<String>)
    suspend fun restart(id: String)
    suspend fun clearData(id: String)
    fun pluginLog(id: String): List<String>
    fun clearPluginLog(id: String)
    /** Returns false when no newer version was offered. Errors still propagate. */
    suspend fun updateAll(): Boolean
    suspend fun install(pathOrUrl: String)
    suspend fun offers(url: String): List<Offer>
    suspend fun installOffer(url: String, id: String)
    suspend fun unsubscribe(url: String)
    suspend fun enable(id: String, enabled: Boolean)
    suspend fun mode(id: String, source: String, mode: String)
    suspend fun uninstall(id: String)
    suspend fun update(id: String): Boolean
    suspend fun rollback(id: String)
    suspend fun revoke(id: String)
    suspend fun permissions(id: String, guide: AccessIssue? = null)
    suspend fun permissionsBatch(ids: List<String>): Int
    suspend fun service(id: String, key: String, endpoint: String, token: String)
}
// Never serialize or log this in-memory receipt. It never contains the code.
class SmsReceipt(val phone: String, val country: String, internal val until: Long)

interface SignIn {
    fun pendingSms(source: String): SmsReceipt?
    suspend fun select(source: String, account: String?)
    suspend fun logout(source: String, account: String, revoke: Boolean)
    suspend fun webLogin(source: String)
    fun smsRetrySeconds(source: String): Int
    suspend fun sendSms(source: String, phone: String, country: String)
    suspend fun smsLogin(source: String, phone: String, country: String, code: String)
    suspend fun qr(source: String, channel: String? = null): Qr
    suspend fun poll(source: String, key: String): String
    suspend fun cancelLogin(source: String, key: String? = null)
}
