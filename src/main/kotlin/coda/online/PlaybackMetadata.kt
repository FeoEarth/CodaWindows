// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.lyrics.LyricMatch
import coda.lyrics.LyricMatching
import coda.lyrics.LyricTextIdentity
import coda.lyrics.LyricTitle
import coda.lyrics.Track
import coda.lyrics.TrackArtist
import kotlin.math.abs

// Coda 1e8deb6 RecordingMatcher.targetCredits. Even a single structured
// artist can contain an entire duet. Apply the same rules in both directions.
private val creditSeparator = Regex("""[/／、,，;；&＆]|\s+(?:feat(?:uring)?|ft)\.?\s+""", RegexOption.IGNORE_CASE)
private val joinedCredit = Regex("""\S[/／&＆]\S""")
private val featured = Regex("""(?:[（(【\[]\s*|\s)(?:feat(?:uring)?|ft)\.?\s+([^）)】\]]{1,160})""", RegexOption.IGNORE_CASE)
private val soundtrack = Regex("""电视剧|电影|片[头尾]曲|主题曲|插曲|原声带|剧集|电视原声""")
private val edition = Regex("""版$|纯音乐|原唱|原曲|翻弹|环绕|重编|改编|remake|rerecorded|^(?:clean|explicit|instrumental|spedup)$""")
private val showEpisode = Regex("""第\s*[0-9一二三四五六七八九十]+\s*期""")
private val unknownArtists = setOf("未知歌手", "未知艺术家", "本地文件", "unknownartist", "variousartists")
private val inlineAlias = Regex("""[（(]([^（）()]+)[）)]""")
private val mixedEdition = Regex("""[+＋&＆、]""")
private val stageName = Regex("""([\p{IsHan}]{2,12})\s*[（(]([\p{IsHan}]{2,24})[）)]""")
private val role = Regex("""主唱|原唱|伴唱|翻唱|合唱|歌手|乐队|组合|作词|作曲|编曲|吉他|键盘|鼓手|贝斯""")

private fun String.searchable(): Boolean {
    if (length !in 1..220 || isBlank() || any(Char::isISOControl) || "://" in this) return false
    val text = trimStart()
    return !text.startsWith('{') && !text.startsWith("//") &&
        !text.startsWith("data:",ignoreCase = true) && !text.startsWith("Bearer ",ignoreCase = true)
}

private fun TrackArtist.stageNames(): List<String> {
    val parts = stageName.matchEntire(name)?.groupValues ?: return emptyList()
    if (role.containsMatchIn(LyricTextIdentity.simplified(parts[2]))) return emptyList()
    return listOf(parts[2],parts[1])
}

private fun Track.withStageNames() = copy(artists = artists.map { person ->
    person.copy(aliases = person.aliases + person.stageNames())
})

private fun credits(named: List<TrackArtist>, title: String): List<TrackArtist> {
    if (named.isEmpty() || named.size > 64 || named.any { !it.name.searchable() }) return emptyList()
    val guests = featured.find(title)?.groupValues?.get(1)?.let { listOf(TrackArtist(it)) }.orEmpty()
    return (named + guests).flatMap { person ->
        val parts = creditSeparator.split(person.name).map(String::trim).filter(String::isNotEmpty)
        // A group alias does not belong to each of its individual performers.
        if (parts.size < 2) listOf(person) else parts.map(::TrackArtist)
    }.distinctBy { LyricTextIdentity.artist(it.name) }.takeIf { people ->
        people.size <= 64 && people.none { LyricTextIdentity.artist(it.name).let { key -> key.isEmpty() || key in unknownArtists } }
    }.orEmpty()
}

private fun Track.versionedTitle(): String {
    // Some catalogs put "Acoustic" or "Instrumental" only on the single.
    // Never infer this for a different album or a combined release.
    val song = LyricTitle.of(title)
    if (album.isBlank() || song.versions.isNotEmpty()) return title
    val release = LyricTitle.of(album)
    return if (release.base == song.base && release.versions.isNotEmpty() && !mixedEdition.containsMatchIn(album)) album else title
}

/** Playback-only preparation. Library writes and lyric timing have different acceptance rules. */
internal class PlaybackMetadata(raw: Track) {
    private val named = LyricMatching.artists(raw)
    private val track = raw.copy(artists = credits(named,raw.title), title = raw.versionedTitle())
    private val title = LyricTitle.of(track.title)
    private val editions = title.annotations.filterTo(mutableSetOf(),edition::containsMatchIn)
    private val combined = named.any { joinedCredit.containsMatchIn(it.name) }

    fun queries(): List<String> {
        val lead = track.artists.firstOrNull() ?: return emptyList()
        if (track.duration <= 0 || title.base.isEmpty() || !track.title.searchable()) return emptyList()
        val plain = title.searchTitle
        val name = if (soundtrack.containsMatchIn(LyricTextIdentity.simplified(track.title)) ||
            featured.containsMatchIn(track.title)) plain else track.title
        val bilingual = LyricMatching.artistForms(lead.name).size > 1
        val artist = when {
            bilingual -> LyricTitle.of(lead.name).searchTitle
            combined && named.first().name.all { it.code < 128 } -> named.first().name
            else -> lead.name
        }
        fun query(t: String, a: String) = (t.trim() + " " + a.trim()).take(220)
        val primary = query(name, artist)
        // Only public title / performer fields. No provider data or IDs.
        val alternative = sequence {
            if (name != plain) yield(query(plain,artist))
            if (bilingual) inlineAlias.find(lead.name)?.let { yield(query(plain,it.groupValues[1])) }
            lead.stageNames().firstOrNull()?.let { yield(query(plain,it)) }
            for (alias in track.aliases.take(8)) if (alias.searchable()) yield(query(LyricTitle.of(alias).searchTitle,artist))
            for (alias in lead.aliases.take(8)) if (alias.searchable()) yield(query(plain,alias))
            yield(query(LyricTextIdentity.simplified(plain),LyricTextIdentity.chineseArtist(artist)))
            // Android PlaybackIdentity.queries. Some catalogs
            // search titles literally. Credits are still required by match().
            yield(plain)
        }.firstOrNull { !it.equals(primary,ignoreCase = true) && it.searchable() }
        return listOfNotNull(primary,alternative)
    }

    fun canComplete(hit: Track): Boolean {
        val isrc = LyricMatching.validIsrc(hit.isrc)
        if (isrc != null && LyricMatching.validIsrc(track.isrc)?.let { it != isrc } == true) return false
        return hit.title.isBlank() || LyricMatching.titleMatches(track,hit)
    }

    fun match(other: PlaybackMetadata): LyricMatch? {
        val hit = other.track
        if (track.artists.isEmpty() || hit.artists.isEmpty()) return null
        // An annotation shared by two unrelated songs ("2024", "OST", etc.)
        // isn't a translation. At least one actual name must be accounted for.
        if (title.base != other.title.base && title.base !in other.title.names(hit.aliases) &&
            other.title.base !in title.names(track.aliases)) return null
        if (editions != other.editions && !omittedEdition(other)) return null
        val unlabelledLive = "live" in title.versions && (track.album.isBlank() || hit.album.isBlank())
        if (!unlabelledLive && (showEpisode.containsMatchIn(track.album) || showEpisode.containsMatchIn(hit.album)) &&
            LyricTextIdentity.key(track.album) != LyricTextIdentity.key(hit.album)) return null
        // A slash or ampersand can also be part of a band name (AC/DC).
        // Don't substitute one half of an ambiguous credit.
        if ((combined || other.combined) && track.artists.size != hit.artists.size) return null
        LyricMatching.playback(track,hit)?.let { return it }
        // e.g. 冯沁苑(买辣椒也用券). Same-script parentheses can also
        // indicate a role. Only consider them with corroborating evidence.
        if (title.base != other.title.base || abs(track.duration - hit.duration) > 1_500 ||
            track.album.isBlank() || LyricTextIdentity.key(track.album) != LyricTextIdentity.key(hit.album) ||
            (track.artists + hit.artists).none { stageName.matches(it.name) }) return null
        return LyricMatching.playback(track.withStageNames(),hit.withStageNames())
    }

    private fun omittedEdition(other: PlaybackMetadata): Boolean {
        // Some catalogs omit a re-recording label but identify the exact
        // re-release album. A close duration by itself is not sufficient.
        val only = (editions + other.editions).singleOrNull() ?: return false
        if (!only.endsWith("重生版") && !only.endsWith("重录版")) return false
        val album = LyricTextIdentity.key(track.album)
        return album.isNotEmpty() && album != title.base && album == LyricTextIdentity.key(other.track.album) &&
            abs(track.duration - other.track.duration) <= 2_000
    }
}
