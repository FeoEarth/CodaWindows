// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.Song
import coda.lyrics.recording
import coda.transfer.matchedRecording
import kotlin.test.*

class PlaybackMatchingTest {
    private val original = Song("first","source","离岸","甲 / 乙","海",180000)
    private val result = original.copy(sourceId = "second",id = "result")
    private fun choose(vararg candidates: Song, song: Song = original) =
        playbackRecording(song.recording(),candidates.toList())

    @Test fun recordingEvidenceOutranksSearchOrderAndTiesStayUnresolved() {
        val missing = result.copy(id = "1",album = "")
        val compilation = result.copy(id = "2",album = "精选")
        val longer = result.copy(id = "3",durationMs = 182000)
        val guests = result.copy(id = "4",artist = "甲 / 丙")
        val sameAlbum = result.copy(album = "海 (专辑版)",durationMs = 181000)
        assertEquals(sameAlbum,choose(missing,compilation,longer,guests,sameAlbum))
        assertEquals(sameAlbum,choose(sameAlbum,guests,longer,compilation,missing))
        assertEquals(missing,choose(missing,missing))
        assertNull(choose(missing,missing.copy(id = "5")))
        assertNull(matchedRecording(original,listOf(missing)))
    }

    @Test fun aliasesTranslationsAndCreditOrderAreComparedWithoutDroppingTheLeadArtist() {
        val song = original.copy(raw = """{"aliases":["Offshore"],"artists":[{"name":"甲","aliases":["Alpha"]},{"name":"乙"}]}""")
        val translated = result.copy(title = "Offshore",artist = "乙 / Alpha")
        assertEquals(translated,choose(translated,song = song))
        val annotated = result.copy(title = "離岸（电视剧插曲）")
        assertEquals(annotated,choose(annotated))
        assertNull(choose(result.copy(artist = "乙"),result.copy(artist = "丙 / 乙")))
        assertEquals(result,choose(annotated,result))
    }

    @Test fun translationRequiresAUniqueCompatibleRecordingAndPrefersNamedHits() {
        val song = original.copy(title = "Unknown Planet",artist = "IU",album = "Unknown Planet")
        val korean = song.copy(sourceId = "second",id = "456",title = "이 별로부터",durationMs = 180800)
        assertEquals(korean,choose(korean,song = song))
        assertNull(choose(korean,korean.copy(id = "457",durationMs = 180000),song = song))
        val named = korean.copy(id = "named",title = song.title)
        assertEquals(named,choose(korean,named,song = song))
        for (hit in listOf(korean.copy(title = "Different"), korean.copy(album = ""), korean.copy(album = "Unknown Planet (Live)"),
            korean.copy(title = "이 별로부터 (Live)"), korean.copy(durationMs = 182001), korean.copy(artist = "Other"),
            korean.copy(kind = "cloud"))) assertNull(choose(hit,song = song))
        assertNull(choose(korean.copy(title = "이 별로부터 (2020 Remaster)"),song = song.copy(title = "Unknown Planet (2011 Remaster)")))
        assertNull(choose(korean.copy(artist = "IU / C"),song = song.copy(artist = "IU / B")))
        assertNull(choose(korean.copy(raw = """{"isrc":"CNABC2400002"}"""),song = song.copy(raw = """{"isrc":"CNABC2400001"}""")))
        for (album in listOf("", "https://example.org", "Bearer token")) {
            val metadata = PlaybackMetadata(song.copy(album = album).recording())
            assertNull(metadata.fallbackQuery(metadata.queries()))
        }
    }

    @Test fun groupedCreditsMatchStructuredCreditsInBothDirections() {
        val duet = original.copy(title = "有点甜", artist = "汪苏泷 / By2", album = "万有引力", durationMs = 235200)
        val reversed = duet.copy(title = "有点甜(电视剧《微微一笑很倾城》插曲)", artist = "BY2 / 汪苏泷",
            raw = """{"artists":[{"name":"BY2"},{"name":"汪苏泷"}]}""")
        for (credit in listOf("汪苏泷、BY2", "汪蘇瀧&By2", "汪苏泷/BY2", "汪苏泷 feat. By2", "汪苏泷；BY2")) {
            val grouped = duet.copy(sourceId = "other", artist = credit, durationMs = 235000,
                raw = """{"artists":[{"name":"$credit"}]}""")
            assertEquals(reversed, choose(reversed, song = grouped), credit)
            assertEquals(grouped, choose(grouped, song = reversed), credit)
        }
        val band = original.copy(artist = "AC/DC")
        assertEquals(result.copy(artist = "AC/DC"), choose(result.copy(artist = "AC/DC"), song = band))
        assertNull(choose(result.copy(artist = "AC"), song = band))
        assertNull(choose(result.copy(artist = "AC/DC"), song = band.copy(artist = "DC")))
    }

    @Test fun conflictingGuestsCannotWinOnAlbumOrTiming() {
        val wrong = result.copy(artist = "甲 / 丙")
        assertNull(choose(wrong))
        val exact = result.copy(id = "duet", artist = "乙 / 甲", album = "", durationMs = 181000)
        assertEquals(exact, choose(wrong, exact))
        val solo = original.copy(artist = "甲", title = "离岸 (feat. 乙)")
        assertNull(choose(result.copy(artist = "甲", title = "离岸 (feat. 丙)"), song = solo))
        assertEquals(result, choose(result, song = solo))
    }

    @Test fun mixedArtistRowsPreserveGuestNamesAndAliases() {
        val song = original.copy(raw = """{"artists":[{"name":"甲","aliases":["Alpha"]},"乙"]}""")
        assertNull(choose(result.copy(artist = "甲 / 丙"), song = song))
        assertNull(choose(result.copy(artist = "甲 / 丙", raw = """{"artists":["甲",{"name":"丙"}]}""")))
        val duo = result.copy(artist = "乙 / Alpha")
        assertEquals(duo, choose(duo, song = song))
        val spaced = original.copy(raw = """{"artists":[{"name":"甲 / 乙"}]}""")
        val omitted = result.copy(artist = "甲", album = "")
        assertEquals(omitted, choose(omitted, song = spaced))
    }

    @Test fun sharedAnnotationsDoNotTurnUnrelatedSongsIntoAliases() {
        val song = original.copy(title = "离岸 (Original Soundtrack)")
        assertNull(choose(result.copy(title = "远方 (Original Soundtrack)"), song = song))
        assertNull(choose(result.copy(title = "远方 (2024)"), song = original.copy(title = "离岸 (2024)")))
        assertEquals(result, choose(result, song = original.copy(title = "Offshore (离岸)")))
    }

    @Test fun closeDurationDoesNotOverrideRecordingEdition() {
        val gem = original.copy(title = "光年之外", artist = "G.E.M.邓紫棋", album = "光年之外", durationMs = 235566)
        val new = gem.copy(sourceId = "other", title = "光年之外 (G.E.M.重生版)", album = "I AM GLORIA", durationMs = 234951)
        assertNull(choose(new, song = gem))
        assertNull(choose(gem, song = new))
        val untagged = new.copy(title = "光年之外", durationMs = 234000)
        assertEquals(untagged, choose(untagged, song = new))
        assertEquals(new, choose(new, song = untagged))
        for (edition in listOf("3D环绕版", "Live版", "纯音乐", "重录版", "加速", "原唱：甲", "翻唱", "DJ版")) {
            assertNull(choose(result.copy(title = "离岸（$edition）")), edition)
        }
        assertNull(choose(result.copy(album = "音乐现场 第2期"), song = original.copy(album = "")))
        assertEquals(result,choose(result,song = original.copy(title = "离岸（电视剧《海》片尾曲）")))
    }

    @Test fun albumOnlyVersionTagsDisambiguateOtherwiseIdenticalSearchRows() {
        val duet = original.copy(title = "Die With A Smile", artist = "Lady Gaga / Bruno Mars",
            album = "Die With A Smile", durationMs = 251667)
        val single = duet.copy(sourceId = "qq",id = "1",durationMs = 251000)
        val backing = single.copy(id = "2",album = "Die With A Smile (Instrumental)")
        val acoustic = single.copy(id = "3",album = "Die With A Smile (Acoustic)")
        assertEquals(single,choose(acoustic,single,backing,song = duet))
        assertNull(choose(acoustic,backing,song = duet))
        assertEquals(backing,choose(single,backing,acoustic,song = duet.copy(title = "Die With A Smile (伴奏)")))
        assertEquals(single,choose(single,song = duet.copy(album = "Die With A Smile (Main + Instrumental)")))
        assertNull(choose(result.copy(album = "海 (Live)"),song = original.copy(album = "")))
        // The exact album matters even when several editions have the same base name.
        val album = original.copy(album = "世界 (Deluxe Version)")
        val deluxe = result.copy(album = album.album)
        assertEquals(deluxe,choose(result.copy(id = "2",album = "世界 (Celebration Version)"),deluxe,song = album))
    }

    @Test fun leadCreditAndAliasesMustNotExposePrivateOrUnusableSearchTerms() {
        fun queries(song: Song) = PlaybackMetadata(song.recording()).queries()
        assertEquals(listOf("离岸 甲","离岸"), queries(original))
        val unsafe = original.copy(raw = """{"aliases":["","https://example.com/?t=private","离岸","Offshore"]}""")
        assertEquals(listOf("离岸 甲","Offshore 甲"),queries(unsafe))
        val malformed = original.copy(raw = """{"aliases":[" //example.org/test","Bearer hidden","data:text/plain,test","Offshore"]}""")
        assertEquals(listOf("离岸 甲","Offshore 甲"),queries(malformed))
        val band = original.copy(artist = "AC/DC")
        assertEquals("离岸 AC/DC",queries(band).first())
        val unknown = original.copy(artist = "未知歌手", raw = """{"artists":[{"name":"未知歌手"}]}""")
        assertTrue(queries(unknown).isEmpty())
        assertNull(choose(result.copy(artist = "未知歌手",raw = unknown.raw),song = unknown))
        val bilingual = original.copy(artist = "久石譲 (Joe Hisaishi)")
        assertEquals(listOf("离岸 久石譲","离岸 Joe Hisaishi"),queries(bilingual))
    }

    // Cases from Coda v0.1.7 AudioSourceTrackMatcherTests, plus conflicting venues.
    @Test fun livePunctuationAndAnOmittedLiveTagStillRequireTheSameTake() {
        val live = original.copy(title = "Blue Moon (Live)", artist = "Example Artist")
        val alternate = result.copy(title = "Blue Moon - Live", artist = "Example Artist / Guest", album = "", durationMs = 183000)
        assertEquals(alternate,choose(alternate,song = live))
        assertNull(choose(alternate.copy(title = "Blue Moon - Live in Paris"),
            song = live.copy(title = "Blue Moon - Live in Berlin")))
        val show = original.copy(title = "烟火里的尘埃 (Live)",artist = "华晨宇 / 宿涵",album = "我想和你唱第二季 第8期",durationMs = 198000)
        val missing = show.copy(title = "烟火里的尘埃",album = "",durationMs = 198659,sourceId = "second")
        assertEquals(missing,choose(missing,song = show))
        assertNull(choose(missing.copy(album = "我想和你唱第二季 第9期"),song = show))
        assertNull(choose(missing.copy(durationMs = 201000),song = show))
    }

    @Test fun abbreviatedLanguageAndSoloLabelsStillIdentifyDistinctEditions() {
        val song = original.copy(title = "小酒窝",artist = "林俊杰 / 蔡卓妍",album = "JJ陆",durationMs = 218000)
        val other = song.copy(sourceId = "qq",durationMs = 217911)
        assertNull(choose(other.copy(title = "小酒窝(粤)"),song = song))
        assertNull(choose(other.copy(title = "小酒窝(独唱)"),song = song))
        assertNull(choose(other.copy(artist = "林俊杰",album = "他是…JJ林俊杰"),song = song))
        val cantonese = other.copy(title = "小酒窝 (粤语版)")
        assertEquals(cantonese,choose(cantonese,song = song.copy(title = "小酒窝（粵）")))
    }

    @Test fun parenthesizedStageNameNeedsIndependentEvidence() {
        val first = original.copy(title = "起风了",artist = "冯沁苑(买辣椒也用券)",album = "起风了",durationMs = 325868)
        val second = first.copy(sourceId = "qq",artist = "买辣椒也用券",durationMs = 325000)
        assertEquals(second,choose(second,song = first))
        assertEquals(first,choose(first,song = second))
        assertNull(choose(second.copy(album = "",durationMs = 322000),song = first))
        assertNull(choose(second.copy(artist = "主唱"),song = first.copy(artist = "冯沁苑(主唱)")))
    }

    @Test fun durationIsRequiredAndToleranceScalesWithTrackLength() {
        assertNull(choose(result.copy(durationMs = 0)))
        assertNull(choose(result,song = original.copy(durationMs = 0)))
        for ((length,limit) in listOf(60000L to 3000L,100000L to 4000L,180000L to 5000L)) {
            val song = original.copy(durationMs = length)
            val within = result.copy(durationMs = length + limit)
            assertEquals(within,choose(within,song = song))
            assertNull(choose(within.copy(durationMs = length + limit + 1),song = song))
        }
    }

    @Test fun privateTracksIncorrectEditionsAndConflictingRecordingCodesAreRejected() {
        for (version in listOf("Live","伴奏","DJ Remix","翻唱","加速版","2020 Remaster"))
            assertNull(choose(result.copy(title = "离岸 ($version)")),version)
        assertNull(choose(result.copy(kind = "cloud"),result.copy(path = "local")))
        val source = original.copy(raw = """{"isrc":"CNABC2400001"}""")
        val confirmed = result.copy(id = "confirmed",album = "",raw = source.raw)
        assertEquals(confirmed,choose(result,confirmed,song = source))
        assertNull(choose(result.copy(raw = """{"isrc":"CNABC2400002"}"""),song = source))
        assertNull(choose(result.copy(artist = "其他",raw = source.raw),song = source))
        val live = original.copy(title = "离岸 (Live)")
        assertEquals(result,choose(result,song = live))
        assertNull(choose(result.copy(durationMs = 182001),song = live))
    }
}
