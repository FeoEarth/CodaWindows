// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class SurfaceDetailTest {
    @Test fun expandingAtTheBottomRevealsActionsWithoutScrollingPastThePlatformName() {
        assertEquals(0,expandedScrollDistance(24,100,250))
        assertEquals(70,expandedScrollDistance(180,140,250))
        assertEquals(180,expandedScrollDistance(180,380,250))
        assertEquals(0,expandedScrollDistance(-4,380,250))
    }

    @Test fun manualVersionSearchUsesTheChosenPlatformWithoutSelectingOrSearchingForTheListener() {
        val song = Song("migu","id","有点甜(电视剧《微微一笑很倾城》插曲)","汪苏泷、BY2",durationMs = 235000)
        val model = MatchState(song,"qq")
        assertEquals("有点甜 汪苏泷",model.query)
        assertEquals("qq",model.target)
        assertNull(model.request)
        assertNull(model.initialSong(song,"qq",""))
        val direct = Route(Page.Matching,song = song).matching
        assertEquals(song,direct.initialSong(song,"migu",""))
        assertNull(direct.initialSong(song,"migu","changed"))
    }

    @Test fun onlyCatalogMissesOfferManualVersionSearch() {
        val matches = listOf(Song("qq","1","歌"),Song("qq","2","歌"))
        assertEquals(QualityFailure.Ambiguous,qualityFailure(RecordingUnavailable(matches)))
        assertEquals(QualityFailure.NoMatch,qualityFailure(RecordingUnavailable()))
        assertTrue(QualityFailure.Ambiguous.canSearch)
        assertTrue(QualityFailure.NoMatch.canSearch)
        assertFalse(qualityFailure(IllegalArgumentException("音频时长不符")).canSearch)
        assertFalse(qualityFailure(IllegalStateException("没有唯一匹配的录音")).canSearch)
    }

    @Test fun manualPlaybackChoicesKeepCoversBelowTheBestTakesAndWaitForAUserChoice() {
        val song = Song("kugou","id","有点甜","汪苏泷、BY2","万有引力",235000,raw = """{"isrc":"CNABC2400001"}""")
        val model = MatchState(song,"qq")
        val hit = song.copy(sourceId = "qq",id = "hit",artist = "BY2 / 汪苏泷", raw = null)
        val other = hit.copy(id = "other",durationMs = 237000)
        val confirmed = other.copy(id = "confirmed",raw = song.raw)
        val backing = hit.copy(id = "backing",title = "有点甜 (伴奏)")
        val cover = hit.copy(id = "cover",artist = "别人")
        val options = model.choices(listOf(cover,backing,other,hit,confirmed,hit.copy(kind = "cloud"),hit))
        assertEquals(listOf(confirmed,hit,other,cover,backing),options.map { it.first })
        assertEquals(listOf(VersionHint.Code,VersionHint.Similar,VersionHint.Similar,VersionHint.Manual,VersionHint.Manual),
            options.map { it.second })
        assertNull(model.initialChoice(options.take(1)))
        val normal = Route(Page.Matching,song = song).matching
        val direct = song.copy(sourceId = "qq")
        assertEquals(direct,normal.initialChoice(normal.choices(listOf(direct,cover))))
    }

    @Test fun versionReviewLimitsTierChoicesAndSearchRowsToTheSameOwnerAndAccount() {
        val revision = Triple("install",4L,"account")
        val row = QualityOption(QualityGroup.Platform,"平台",Selection("standard","p"),revision = revision)
        val better = row.copy(selection = Selection("exhigh","p"))
        val unavailable = row.copy(selection = Selection("lossless","p"),issue = "受限")
        val other = better.copy(selection = Selection("higher","other"))
        val review = VersionReview(row,emptyList(),listOf(row,better,unavailable,other,better.copy(revision = null)))
        assertEquals(listOf(row,better),review.tiers)
        val song = Song("p","1","title",accountId = "account", installation = "install")
        assertTrue(review.accepts(song))
        assertFalse(review.accepts(song.copy(accountId = "new")))
        assertFalse(review.accepts(song.copy(sourceId = "other")))
        assertFalse(review.accepts(song.copy(installation = "old")))
        assertEquals("时长相同",lengthComparison(100000,100000))
        assertEquals("长 0.6 秒",lengthComparison(100000,100569))
        assertEquals("短 2 秒",lengthComparison(100000,98000))
        assertEquals("",lengthComparison(100000,0))
    }

    @Test fun customSearchStopsAtFirstVerifiedTierPerProvider() = runBlocking {
        fun row(id: String, tier: String, group: QualityGroup = QualityGroup.Custom) =
            QualityOption(group,id,Selection(tier,id))
        val requests = mutableListOf<String>()
        queryTiers(listOf(row("a","128k"),row("a","320k"),row("b","320k"),row("b","128k"),
            row("b","flac"),row("c","exhigh",QualityGroup.Original),row("c","lossless",QualityGroup.Original))) { option ->
            requests += option.selection.provider + "-" + option.selection.quality
            requests.last() != "b-flac"
        }
        assertEquals(listOf("a-320k","b-flac","b-320k","c-exhigh","c-lossless"),requests)
    }

    @Test fun preferenceCommitIsBoundToNetworkAndQueueItem() {
        val song = Song("source","id","name")
        val a = QueueItem(song)
        val b = QueueItem(song)
        val p = Playback(listOf(a,b),a.id)
        assertTrue(p.canRetune(a.id,true))
        assertFalse(p.canRetune(b.id,true))
        assertFalse(p.canRetune(a.id,false))
        assertFalse(p.copy(mixPercent = 0).canRetune(a.id,true))
        assertFalse(p.copy(switching = true).canRetune(a.id,true))
        assertFalse(p.copy(resolvedProvider = "local").canRetune(a.id,true))
        assertFalse(p.copy(selection = downloadChoice("alternate"),loading = true).canRetune(a.id,true))
        assertFalse(p.copy(queue = emptyList()).canRetune(a.id,true))
    }

    @Test fun noticesExtendPerLineUpToNineSeconds() {
        assertEquals(3000,Notice("保存成功").durationMs)
        assertEquals(4500,Notice("不可用\n\n请检查网络").durationMs)
        assertEquals(9000,Notice("一行\n".repeat(10)).durationMs)
    }
}
