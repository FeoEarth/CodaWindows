// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.*
import coda.accessHelp
import coda.ui.matchTargets
import coda.plugins.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class QishuiMatchingTest {
    private val root = createTempDirectory("qishui-matching").toFile()
    private val trackId = "7234567890123456789"
    private val media = "https://media.example.org/audio"
    private val original = Song("netease","123","离岸","甲","原专辑",180000)
    private val grants = PluginGrants(setOf("net"),setOf("media.example.org"),
        deniedFeatures = PluginGrants().deniedFeatures - "automatic" - "probe")

    @AfterTest fun clean() { root.deleteRecursively() }

    private fun PluginHost.catalog(id: String, hits: String, maxSearches: Int, queries: List<String>,
                                   details: String, audioDuration: String) {
        val manifest = """{"id":"$id","coda":1,"name":"曲库","version":"1.0.0","main":"index.js",
          "permissions":["net"],"hosts":["media.example.org"],
          "sources":[{"id":"$id","name":"测试源","requires":["search@1","songs@1","playback.audio@1"]}]}"""
        val script = """
          module.exports.activate = c => {
            const song = {id:'$trackId',title:'离岸',artists:[{name:'甲'}],album:'',durationMs:180300,data:{}}
            const queries = ${org.json.JSONArray(queries)}
            let searches = 0
            c.sources.register({id:'$id',capabilities:{
              'search@1':{searchSongs: async (q,n,off) => {
                if (q !== queries[searches % queries.length] || off !== 0 || n !== 10 || ++searches > $maxSearches) throw Error('unexpected query')
                return {items:[$hits]}
              }},
              'songs@1':{getSongs: async (items) => { $details }},
              'playback.audio@1':{getAudioSource:async (s,q)=>{
                  if (s.id !== song.id) throw Error('wrong id')
                  return {url:'$media',quality:q,durationMs:$audioDuration}
              }}
            }})
          }
        """.trimIndent()
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name,text) in mapOf("plugin.json" to manifest,"index.js" to script)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        val bundle = packages.inspect(bytes.toByteArray().inputStream(),"$id.codaplugin") as PluginImport.Bundle
        install(bundle.staged,grants)
    }

    private fun fixture(
        platform: String = "qishui", token: String = "qsvip", automatic: Boolean = true,
        maxSearches: Int = 10, direct: String? = null, targetQuality: String = "320k",
        hits: String = "{...song,id:'cover',artists:[{name:'乙'}]},song",
        queries: List<String> = listOf("离岸 甲"),
        details: String = "throw Error('unexpected details')", audioDuration: String = "s.durationMs", script: String? = null,
        log: coda.Diagnostics? = null,
        block: suspend (Gateway,Streams,MediaCache) -> Unit,
    ) = runBlocking {
        PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
            host.catalog(platform,hits,maxSearches,queries,details,audioDuration)
            LxRegistry(root.resolve("lx"),reviewAddress = { AddressChoice.Deny }) {
                LxChoice(setOf("media.example.org"),false,automatic)
            }.use { lx ->
                lx.install(script ?: """
                    const music = {type:'music',actions:['musicUrl'],qualitys:['320k']}
                    const sources = {$token:{...music,qualitys:['$targetQuality']}}
                    if (${direct != null}) sources.wy = music
                    lx.send('inited',{sources})
                    lx.on('request',async ({source,info}) => {
                        const m = info.musicInfo
                        if (source === 'wy' && ${direct != null}) { ${direct.orEmpty()} }
                        if (source !== '$token' || info.type !== '$targetQuality' || m.songmid !== '$trackId' ||
                            (source === 'qsvip' && (m.source !== 'qs' || m.id !== m.songmid))) throw Error('wrong id')
                        return '$media'
                    })
                """.trimIndent())
                val gate = Gateway(host,lx,log)
                gate.refresh()
                MediaCache(root.resolve("cache")).use { cache ->
                    Streams(gate,cache) { "exhigh" }.use { streams ->
                        streams.mode = { "custom" }
                        streams.inspect = { QualityFacts("exhigh","MP3",180300) }
                        block(gate,streams,cache)
                    }
                }
            }
        }
    }

    @Test fun translatedTitleFallsBackToArtistForBothLxAndPlatform() =
        fixture(maxSearches = 3, queries = listOf("Unknown Planet IU","Unknown Planet","IU"),
            hits = "...(searches < 3 ? [] : [{...song,title:'이 별로부터',artists:['IU'],album:'Unknown Planet'}])") { _,streams,_ ->
            val song = original.copy(title = "Unknown Planet",artist = "IU",album = "Unknown Planet")
            assertTrue(streams.resolve(song,Selection(),false).provider.startsWith("lx:"))
            streams.mode = { "official" }
            assertEquals("qishui",streams.resolve(song,Selection("standard","qishui"),false).provider)
        }

    @Test fun changedModeIgnoresThePreviousVerifiedSourceAndRejectsItsProbes() =
        fixture(maxSearches = 1) { gate,streams,_ ->
            streams.mode = { "official" }
            val row = streams.inventory(original).single { it.group == QualityGroup.Platform }
            val pinned = streams.query(original,row).selection
            assertTrue(pinned.pin.isNotEmpty())
            streams.mode = { "custom" }
            assertFailsWith<IllegalArgumentException> { streams.query(original,row) }
            val lx = streams.resolve(original,pinned,false)
            assertEquals(gate.lx.list().single().id,lx.provider)
            assertEquals(lx.provider,streams.resolve(original,pinned.copy(pin = "expired"),true).provider)
            streams.mode = { "official" }
            assertEquals("qishui",streams.resolve(original,Selection("320k",lx.provider,lx.pin),false).provider)
        }

    @Test fun missingAlbumCanStillMatchTheOnlyStudioRecordingForPlayback() = fixture { _,streams,_ ->
        streams.mode = { "auto" }
        val stream = streams.resolve(original,Selection("standard","qishui"),false)
        assertEquals("qishui",stream.provider)
        assertEquals(180300L,stream.durationMs)
    }

    @Test fun onlyQishuiIsInstalledAndTheSavedQqSongStillHasItsOldAccountAndInstallation() =
        fixture(maxSearches = 1) { gate,streams,cache ->
            val song = original.copy(sourceId = "qq",accountId = "former",installation = "removed",
                raw = """{"id":"123","data":{"opaque":"owner-only","qqSongId":123}}""")
            val row = streams.inventory(song).single { it.group == QualityGroup.Custom }
            assertTrue(gate.tiers(song).any { it.selection == row.selection })
            val stream = streams.resolve(song,Selection(),false)
            assertEquals(row.selection.provider,stream.provider)
            assertFalse(stream.exportable)
            val choice = streams.query(song,row)
            assertNotNull(choice.verified)
            assertEquals(choice.selection.pin,streams.resolve(song,choice.selection,false).pin)
            assertTrue(streams.downloadTiers(song).isEmpty())
            assertFails { streams.downloads.resolve(song,Selection(),false) }
            assertFalse(streams.canPreload(song,Selection()))
            gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("automatic")))
            assertFalse(cache.valid(stream.url))
            assertFails { streams.resolve(song,choice.selection,false) }
        }

    @Test fun disablingTheOriginalDoesNotDisableMatchingAndReEnablingRechecksTheAccount() =
        fixture(maxSearches = 1) { gate,streams,cache ->
            gate.host.catalog("netease","",0,emptyList(),"throw Error('unexpected lookup')","0")
            gate.refresh()
            val song = original.copy(installation = gate.snapshot("netease").first,accountId = "previous")
            assertFails { streams.resolve(song,Selection(),false) }
            gate.host.enable("netease",false)
            gate.refresh()
            val stream = streams.resolve(song,Selection(),false)
            assertEquals(gate.lx.list().single().id,stream.provider)
            streams.mode = { "auto" }
            assertEquals("qishui",streams.resolve(song,Selection("standard","qishui"),false).provider)
            assertFails { streams.resolve(song,Selection("standard","netease"),false) }
            gate.host.enable("netease",true)
            gate.refresh()
            assertFalse(cache.valid(stream.url))
            assertFails { streams.resolve(song,Selection(),false) }
            assertFails { streams.resolve(song.copy(accountId = "",installation = "another"),Selection(),false) }
        }

    @Test fun missingPluginDoesNotMakePrivateOrLocalMetadataMatchable() =
        fixture(maxSearches = 0) { gate,streams,_ ->
            val saved = original.copy(installation = "removed",accountId = "former")
            for (song in listOf(saved.copy(kind = "cloud"), saved.copy(path = "local"),
                saved.copy(raw = """{"data":{"privateCloud":true}}"""),saved.copy(raw = "{"))) {
                assertTrue(streams.inventory(song).isEmpty())
                assertTrue(gate.tiers(song).isEmpty())
                assertFails { streams.resolve(song,Selection(),false) }
            }
        }

    @Test fun anOpaqueOriginalIdCannotBeSentToLxButTheMatchedIdCan() =
        fixture(maxSearches = 1,direct = "throw Error('unexpected original id')") { _,streams,_ ->
            val saved = original.copy(id = "catalog:123", installation = "removed")
            assertTrue(streams.resolve(saved,Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun aQishuiTrackCanUseASavedQqRecordingWithoutTheQqPlugin() =
        fixture(maxSearches = 0,script = """
            lx.send('inited',{sources:{tx:{type:'music',actions:['musicUrl'],qualitys:['320k']}}})
            lx.on('request',async ({source,info}) => {
                const m = info.musicInfo
                if (source !== 'tx' || m.songmid !== 'qqmid' || m.songId !== 456 ||
                    JSON.stringify(m).includes('private')) throw Error('wrong recording')
                return '$media'
            })
        """) { gate,streams,cache ->
            val song = original.copy(sourceId = "qishui",id = trackId,installation = gate.snapshot("qishui").first)
            val saved = original.copy(sourceId = "qq",id = "456",accountId = "private",installation = "removed",
                raw = """{"data":{"qqMid":"qqmid","session":"private"}}""")
            val library = MutableStateFlow(CollectionState())
            gate.savedLxMatches = SavedLxMatches(library)
            assertFailsWith<LxCatalogRequired> { streams.resolve(song,Selection(),false) }
            library.value = CollectionState(favorites = listOf(saved,saved.copy(id = "789")))
            assertTrue(streams.inventory(song).none { it.group == QualityGroup.Custom })
            library.value = CollectionState(playlists = listOf(Playlist("saved","歌单",listOf(
                saved.copy(artist = "乙",id = "cover"),saved.copy(kind = "cloud",id = "cloud"),
                saved.copy(id = "bad",raw = """{"privateCloud":true}""")))))
            assertFailsWith<LxCatalogRequired> { streams.resolve(song,Selection(),false) }
            library.value = library.value.copy(favorites = listOf(saved))
            val row = streams.inventory(song).single { it.group == QualityGroup.Custom }
            val result = streams.resolve(song,Selection(),false)
            assertEquals(row.selection.provider,result.provider)
            assertFalse(result.exportable)
            gate.host.catalog("qq","",0,emptyList(),"throw Error('unexpected lookup')","0")
            gate.host.grants("qq",grants.copy(deniedFeatures = setOf("automatic")))
            gate.refresh()
            assertFalse(cache.valid(result.url))
            assertFailsWith<LxCatalogRequired> { streams.resolve(song,Selection(),false) }
        }

    @Test fun freshManualLxAndARestrictedQishuiCatalogOfferBothPermissionSteps() =
        fixture(automatic = false,maxSearches = 0) { gate,streams,_ ->
            gate.host.grants("qishui",grants.copy(deniedFeatures = PluginGrants().deniedFeatures))
            gate.refresh()
            for (mode in listOf("custom","auto")) {
                streams.mode = { mode }
                for (song in listOf(original,original.copy(sourceId = "qq"))) {
                    val missing = assertFailsWith<LxCatalogRequired> { streams.resolve(song,Selection(),false) }
                    assertEquals(AccessHelp(AccessIssue.Catalog,song.sourceId),missing.accessHelp(song.sourceId))
                    assertEquals(listOf("qishui"),gate.state.value.matchTargets(song.sourceId).map { it.second })
                }
            }
            assertFalse(gate.lx.list().single().lxAutomatic)
            assertFalse(gate.allowed("qishui","automatic"))
            streams.mode = { "official" }
            assertEquals("no-stream",assertFailsWith<PluginFailure> { streams.resolve(original,Selection(),false) }.code)
        }

    @Test fun savedCatalogIdsNeverOverrideARestrictedActiveTarget() =
        fixture(maxSearches = 0) { gate,streams,_ ->
            val saved = original.copy(sourceId = "qishui",id = trackId)
            gate.savedLxMatches = SavedLxMatches(MutableStateFlow(CollectionState(favorites = listOf(saved))))
            gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("automatic")))
            gate.refresh()
            assertFailsWith<LxCatalogRequired> { streams.resolve(original,Selection(),false) }
            assertTrue(streams.inventory(original).none { it.group == QualityGroup.Custom })
        }

    @Test fun automaticLxRacesByDefaultAndCanReturnToSerialWithoutRepeatingTheCatalogSearch() =
        fixture(maxSearches = 2) { gate,streams,_ ->
            val first = gate.lx.list().single().id
            gate.lx.install("""
                lx.send('inited',{sources:{qs:{type:'music',actions:['musicUrl'],qualitys:['320k']}}})
                lx.on('request',async ({info}) => info.musicInfo.id === '$trackId' ? '$media' : null)
            """.trimIndent())
            gate.refresh()
            val second = gate.lx.list().single { it.id != first }.id
            streams.sourceOrder = { listOf(first,second) }
            val cancelled = CompletableDeferred<Unit>()
            val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val facts = QualityFacts("exhigh","MP3",180300)
            streams.inspect = { stream ->
                calls.add(stream.provider)
                if (stream.provider == first) try { awaitCancellation() } finally { cancelled.complete(Unit) }
                facts
            }
            val result = withTimeout(6000) { streams.resolve(original,Selection(),false) }
            assertEquals(second,result.provider)
            withTimeout(2000) { cancelled.await() }
            assertEquals(listOf(first,second),calls.toList())

            calls.clear()
            streams.raceLx = { false }
            streams.inspect = { stream ->
                calls.add(stream.provider)
                if (stream.provider == first) delay(1800)
                facts
            }
            val serial = streams.resolve(original.copy(id = "another"),Selection(),false)
            assertEquals(first,serial.provider)
            assertEquals(listOf(first),calls.toList())
        }

    @Test fun soundtrackSubtitleAndCombinedArtistAreNotSentAsSearchTerms() =
        fixture(maxSearches = 1, hits = "{...song,artists:[{name:'乙'},{name:'甲'}]}") { _,streams,_ ->
            val song = original.copy(title = "离岸（电视剧《海》片尾曲）", artist = "甲&乙",
                raw = """{"artists":[{"name":"甲&乙"}],"data":{"private":"not a search term"}}""")
            streams.mode = { "auto" }
            assertEquals("qishui",streams.resolve(song,Selection("standard","qishui"),false).provider)
            streams.mode = { "custom" }
            assertTrue(streams.resolve(song,Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun titleAliasRetriesOnceAfterAMissAndUsesTheTargetCatalogId() =
        fixture(maxSearches = 2, queries = listOf("Offshore 甲","离岸 甲"),
            hits = "...(searches === 1 ? [{...song,title:'Offshore (Live)'}] : [song])") { _,streams,_ ->
            val song = original.copy(title = "Offshore", raw = """{"aliases":["离岸","第三个名字"]}""")
            assertTrue(streams.resolve(song,Selection(),false).provider.startsWith("lx:"))
            streams.mode = { "auto" }
            assertEquals("qishui",streams.resolve(song,Selection("standard","qishui"),false).provider)
        }

    @Test fun artistAliasRetriesOnlyAfterAnEmptySearch() =
        fixture(maxSearches = 2, queries = listOf("离岸 Alpha","离岸 甲"),
            hits = "...(searches === 1 ? [] : [song])") { _,streams,_ ->
            val song = original.copy(artist = "Alpha", raw = """{"artists":[{"name":"Alpha","aliases":["甲"]}]}""")
            streams.mode = { "auto" }
            assertEquals("qishui",streams.resolve(song,Selection("standard","qishui"),false).provider)
        }

    @Test fun qishuiCanFindAnOriginalWhenTheCombinedQueryReturnsOnlyCovers() =
        fixture(platform = "netease",token = "wy",maxSearches = 2, queries = listOf("离岸 甲","离岸"),
            hits = "...(searches === 1 ? [{...song,artists:['乙']}] : [{...song,id:'live',title:'离岸 (Live)'},song])") { _,streams,_ ->
            val song = original.copy(sourceId = "qishui")
            assertTrue(streams.resolve(song,Selection(),false).provider.startsWith("lx:"))
            streams.mode = { "auto" }
            assertEquals("netease",streams.resolve(song,Selection("standard","netease"),false).provider)
        }

    @Test fun aTitleOnlySearchStillRejectsOtherSingersAndVersions() =
        fixture(maxSearches = 3, queries = listOf("离岸 甲","离岸","甲 原专辑"),
            hits = "...(searches === 1 ? [] : [{...song,artists:['乙']},{...song,title:'离岸 (伴奏)'}])") { _,streams,_ ->
            streams.mode = { "auto" }
            assertFailsWith<RecordingUnavailable> { streams.resolve(original,Selection("standard","qishui"),false) }
        }

    @Test fun tiedSearchCannotBeBypassedWithAnAliasOrAnotherTier() =
        fixture(maxSearches = 1, hits = "song,{...song,id:'other'}") { _,streams,_ ->
            streams.mode = { "auto" }
            val song = original.copy(raw = """{"aliases":["Offshore"]}""")
            for (quality in listOf("standard","exhigh")) {
                val failure = assertFailsWith<RecordingUnavailable> {
                    streams.resolve(song,Selection(quality,"qishui"),false)
                }
                assertTrue(failure.ambiguous)
                assertEquals("没有唯一匹配的录音",failure.message)
            }
        }

    @Test fun explicitlyChosenRecordingUsesItsOwnVerifiedPinWithoutResolvingTheTieForLaterPlays() =
        fixture(maxSearches = 1, hits = "{...song,id:'cover',artists:['乙']},song,{...song,id:'other'},song") { gate,streams,cache ->
            streams.mode = { "auto" }
            val row = streams.inventory(original).single { it.group == QualityGroup.Platform }
            val failed = assertFailsWith<RecordingUnavailable> { streams.query(original,row) }
            assertTrue(failed.ambiguous)
            assertEquals(listOf(trackId,"other"),failed.alternatives.map { it.id })
            val hit = failed.alternatives.first()
            val selected = streams.query(original,row,hit)
            assertNotNull(selected.verified)
            assertTrue(selected.selection.pin.isNotEmpty())
            val stream = streams.resolve(original,selected.selection,false)
            assertEquals(selected.selection.pin,stream.pin)
            assertFalse(stream.exportable)
            assertEquals(selected,streams.resources(original,listOf(selected)).single { it.group == QualityGroup.Platform })
            assertTrue(assertFailsWith<RecordingUnavailable> { streams.query(original,row) }.ambiguous)
            assertFailsWith<RecordingUnavailable> { streams.resolve(original,row.selection,false) }
            gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("search")))
            assertFalse(cache.valid(stream.url))
            assertFails { streams.resolve(original,selected.selection,false) }
        }

    @Test fun manualSelectionRejectsMismatchesChangedBindingsAndPrivateTracksBeforeAudioLookup() =
        fixture(maxSearches = 0) { gate,streams,_ ->
            streams.mode = { "auto" }
            val row = streams.inventory(original).single { it.group == QualityGroup.Platform }
            val hit = original.copy(sourceId = "qishui", id = trackId, installation = gate.snapshot("qishui").first)
            for (bad in listOf(hit.copy(title = "离岸 (伴奏)"),hit.copy(artist = "乙"),hit.copy(durationMs = 250000),
                hit.copy(sourceId = "unrelated"),hit.copy(installation = "stale"),hit.copy(accountId = "other"),
                hit.copy(raw = """{"privateCloud":true}"""),hit.copy(kind = "cloud"))) {
                assertFailsWith<IllegalArgumentException> { streams.query(original,row,bad) }
            }
            streams.inspect = { QualityFacts("exhigh","MP3",120000) }
            assertFailsWith<IllegalArgumentException> { streams.query(original,row,hit) }
            assertNull(streams.inventory(original).single { it.group == QualityGroup.Platform }.verified)
        }

    @Test fun missingDurationAndCreditsAreFilledByIdFromTheSameCatalog() =
        fixture(maxSearches = 1,hits = "{id:song.id,title:song.title},{...song,id:'wrong',title:'另一首',durationMs:0}",
            details = """
                if (items.length !== 1 || items[0].id !== song.id) throw Error('wrong lookup')
                return [{...song,id:'wrong',title:'另一首'},song]
            """) { _,streams,_ ->
            streams.mode = { "auto" }
            assertEquals("qishui",streams.resolve(original,Selection("standard","qishui"),false).provider)
            streams.mode = { "custom" }
            assertTrue(streams.resolve(original,Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun supplementalMetadataCannotOverwriteAnExplicitVersionOrReturnAPrivateTrack() =
        fixture(hits = "{...song,title:'离岸 (Live)',durationMs:0},{id:'cloud',title:'离岸'}",
            queries = listOf("离岸 甲","离岸","甲 原专辑"), maxSearches = 3,
            details = "return [song,{...song,id:'cloud',privateCloud:true}]") { _,streams,_ ->
            streams.mode = { "auto" }
            val failure = assertFailsWith<RecordingUnavailable> {
                streams.resolve(original,Selection("standard","qishui"),false)
            }
            assertFalse(failure.ambiguous)
        }

    @Test fun supplementalMetadataCannotEraseAConflictingRecordingCode() =
        fixture(hits = "{...song,durationMs:0,isrc:'CNABC2400002'}",queries = listOf("离岸 甲","离岸","甲 原专辑"),maxSearches = 3) { _,streams,_ ->
            streams.mode = { "auto" }
            val song = original.copy(raw = """{"isrc":"CNABC2400001"}""")
            assertFailsWith<RecordingUnavailable> { streams.resolve(song,Selection("standard","qishui"),false) }
        }

    @Test fun detailLookupCannotChangeAnIdentifiedRecordingEvenWhenTheOriginalHasNoCode() =
        fixture(hits = "{id:song.id,isrc:'CNABC2400002'}",
            queries = listOf("离岸 甲","离岸","甲 原专辑"), maxSearches = 3,
            details = "return [{...song,data:{isrc:'CNABC2400001'}}]") { _,streams,_ ->
            streams.mode = { "auto" }
            assertFailsWith<RecordingUnavailable> { streams.resolve(original,Selection("standard","qishui"),false) }
        }

    @Test fun temporaryLookupFailureDoesNotPoisonTheNextSearch() =
        fixture(hits = "{id:song.id}",maxSearches = 2,
            details = "if (searches === 1) throw Error('temporary failure'); return [song]") { _,streams,_ ->
            streams.mode = { "auto" }
            val selection = Selection("standard","qishui")
            assertFailsWith<PluginFailure> { streams.resolve(original,selection,false) }
            assertEquals("qishui",streams.resolve(original,selection,false).provider)
        }

    @Test fun deniedSearchIsNotOfferedAndInvalidatesThePreviouslyMatchedCatalog() =
        fixture { gate,streams,_ ->
            streams.mode = { "auto" }
            assertEquals("qishui",streams.resolve(original,Selection("standard","qishui"),false).provider)
            gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("search")))
            gate.refresh()
            val row = streams.inventory(original).first { it.selection.provider == "qishui" }
            assertEquals("未授权搜索",row.issue)
            assertFails { streams.resolve(original,Selection("standard","qishui"),false) }
        }

    @Test fun contradictoryAudioDurationCannotPlayACompletelyDifferentRecording() =
        fixture(audioDuration = "246000") { _,streams,_ ->
            streams.mode = { "auto" }
            val failure = assertFailsWith<IllegalArgumentException> {
                streams.resolve(original,Selection("standard","qishui"),false)
            }
            assertEquals("音频时长不符",failure.message)
        }

    @Test fun reviewedPreviewDoesNotPassAsAFullSong() =
        fixture(hits = "song,{...song,id:'other'}",audioDuration = "30000") { _,streams,_ ->
            streams.mode = { "auto" }
            val row = streams.inventory(original).single { it.group == QualityGroup.Platform }
            val hits = assertFailsWith<RecordingUnavailable> { streams.query(original,row) }.alternatives
            val failure = assertFailsWith<IllegalArgumentException> { streams.query(original,row,hits.first()) }
            assertEquals("音频时长不符",failure.message)
            assertNull(streams.inventory(original).single { it.group == QualityGroup.Platform }.verified)
        }

    @Test fun matchOnlyCatalogSharesTheLeadArtistSearchAcrossTiersAndScripts() =
        fixture(platform = "qq",token = "tx",maxSearches = 1) { gate,streams,_ ->
            gate.host.mode("qq","qq",SourceMode.MatchOnly)
            gate.refresh()
            val song = original.copy(artist = "甲 / 乙")
            streams.mode = { "auto" }
            assertEquals("qq",streams.resolve(song,Selection("standard","qq"),false).provider)
            assertEquals("qq",streams.resolve(song,Selection("exhigh","qq"),false).provider)
            streams.mode = { "custom" }
            assertTrue(streams.resolve(song,Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun declaredOriginalIsTriedBeforeAnySearch() = fixture(maxSearches = 0,direct = "return '$media'") { _,streams,_ ->
        assertTrue(streams.resolve(original,Selection(),false).provider.startsWith("lx:"))
    }

    @Test fun qishuiCanUseTheKuwoCatalogForKwScripts() =
        fixture(platform = "kuwo",token = "kw",maxSearches = 1) { _,streams,_ ->
            val song = original.copy(sourceId = "qishui")
            assertTrue(streams.resolve(song,Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun aNewCatalogCanUseItsRegisteredIdAndNativeQualityTokensWithoutAnAdapter() =
        fixture(platform = "new-catalog",maxSearches = 1,script = """
            const music = {type:'music',actions:['musicUrl'],qualitys:['high','192k']}
            lx.send('inited',{sources:{'new-catalog':music,local:music,'bad key':music}})
            let calls = []
            lx.on('request',async ({source,info}) => {
                const m = info.musicInfo
                if (source !== 'new-catalog' || m.source !== source || m.songmid !== '$trackId') throw Error('bad catalog')
                calls.push(info.type)
                if (info.type === 'high') throw {code:'unavailable'}
                if (calls.join() !== 'high,192k') throw Error('wrong quality')
                return '$media'
            })
        """) { gate,streams,_ ->
            val song = original.copy(sourceId = "qishui")
            assertEquals(listOf("new-catalog"),gate.lx.list().single().sources)
            assertEquals(listOf("high","192k"),gate.lxTiers(song,true).map { it.selection.quality })
            streams.inspect = { QualityFacts("higher","MP3",180300) }
            assertEquals("higher",streams.resolve(song,Selection(),false).quality)
        }

    @Test fun exactScriptRegistrationTakesPrecedenceOverTheLegacyCode() =
        fixture(platform = "kuwo",maxSearches = 1,script = """
            const music = {type:'music',actions:['musicUrl'],qualitys:['320k']}
            lx.send('inited',{sources:{kw:music,kuwo:music}})
            lx.on('request',async ({source}) => {
                if (source !== 'kuwo') throw Error('wrong platform')
                return '$media'
            })
        """) { _,streams,_ ->
            assertTrue(streams.resolve(original,Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun oneFailedSearchDoesNotBlockTheNextAuthorizedCatalog() =
        fixture(platform = "qq",hits = "...(() => { throw Error('catalog offline') })()",maxSearches = 1,
            script = """
                const music = {type:'music',actions:['musicUrl'],qualitys:['320k']}
                lx.send('inited',{sources:{tx:music,wy:music}})
                lx.on('request',async ({source,info}) => {
                    if (source !== 'wy' || info.musicInfo.songmid !== '$trackId') throw Error('wrong catalog')
                    return '$media'
                })
            """) { gate,streams,_ ->
            gate.host.catalog("netease","song",1,listOf("离岸 甲"),"throw Error('unexpected')","s.durationMs")
            gate.refresh()
            streams.sourceOrder = { listOf("qq","netease") }
            assertTrue(streams.resolve(original.copy(sourceId = "qishui"),Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun measuredDurationAllowsSmallOffsetsButRejectsTheWrongLength() {
        coda.Diagnostics(root.resolve("diagnostics")).use { log ->
            log.setMode(coda.LogMode.DETAILED)
            fixture(platform = "netease",token = "wy",log = log) { _,streams,_ ->
                val song = original.copy(sourceId = "qishui")
                streams.inspect = { QualityFacts("exhigh","MP3",184500) }
                assertEquals(184500L,streams.resolve(song,Selection(),false).durationMs)
                streams.inspect = { QualityFacts("exhigh","MP3",185001) }
                assertFailsWith<AudioDurationMismatch> { streams.resolve(song.copy(id = "456"),Selection(),false) }
            }
            val entries = log.snapshot().entries
            assertTrue(entries.any { it.name == "resolution.match.found" && it.pluginId == "netease" })
            assertTrue(entries.any { it.name == "lx.duration.rejected" })
            assertTrue(entries.none { trackId in it.raw || original.title in it.raw || media in it.raw })
        }
        assertFalse(original.copy(durationMs = 8000).matchesAudioDuration(5500))
        assertFalse(original.copy(durationMs = 600000).matchesAudioDuration(610000))
    }

    @Test fun miguUsesTheMatchedSongAndCopyrightIdsInsteadOfItsContentId() =
        fixture(platform = "migu",maxSearches = 1,
            hits = "{...song,data:{miguSongId:'5678',miguCopyrightId:'A9012',miguAlbumId:'34',session:'private'}}",
            script = """
                lx.send('inited',{sources:{mg:{type:'music',actions:['musicUrl'],qualitys:['320k']}}})
                lx.on('request',async ({source,info}) => {
                    const m = info.musicInfo
                    if (source !== 'mg' || m.songmid !== '5678' || m.copyrightId !== 'A9012' || m.albumId !== '34' ||
                        JSON.stringify(m).includes('private')) throw Error('wrong metadata')
                    return '$media'
                })
            """) { _,streams,_ ->
            assertTrue(streams.resolve(original.copy(sourceId = "qishui"),Selection(),false).provider.startsWith("lx:"))
        }

    @Test fun crossCatalogLxStepsDownOnlyForAutomaticPlaybackAndCachesTheActualTier() =
        fixture(platform = "netease",maxSearches = 1,script = """
            let calls = []
            lx.send('inited',{sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k','320k','flac']}}})
            lx.on('request',async ({info}) => {
                if (info.musicInfo.songmid !== '$trackId') throw Error('wrong recording')
                calls.push(info.type)
                if (info.type === '320k') return null
                if (calls.join() !== '320k,320k,128k') throw Error('unexpected request')
                return '$media'
            })
        """) { gate,streams,_ ->
            val song = original.copy(sourceId = "qishui")
            val id = gate.lx.list().single().id
            assertFailsWith<PluginFailure> { streams.resolve(song,Selection("320k",id),false) }
            streams.inspect = { QualityFacts("standard","MP3",180300) }
            val result = streams.resolve(song,Selection(),false)
            assertEquals("standard",result.quality)
            assertEquals(result.pin,streams.resolve(song,Selection("128k",id),false).pin)
            assertFailsWith<PluginFailure> { streams.resolve(song,Selection("320k",id),false) }
        }

    @Test fun guideDistinguishesPluginPlaybackDownloadAndQueryPermissions() =
        fixture { gate,streams,_ ->
            val song = original.copy(sourceId = "qishui",id = trackId)
            streams.mode = { "official" }
            gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("playback")))
            gate.refresh()
            val access = assertFailsWith<PluginFailure> { streams.resolve(song,Selection(),false) }
            assertEquals(AccessHelp(AccessIssue.Playback,"qishui"),access.accessHelp(song.sourceId))
            gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("probe","download")))
            gate.refresh()
            val row = streams.inventory(song).first { it.group == QualityGroup.Original }
            assertEquals(AccessIssue.Probe,row.accessIssue)
            val storage = assertFailsWith<PluginFailure> { streams.downloads.resolve(song,Selection(),false) }
            assertEquals(AccessIssue.Download,storage.accessHelp(song.sourceId)?.issue)
            assertEquals(listOf("qishui"),gate.state.value.matchTargets("qq").map { it.second })
            assertTrue(gate.state.value.matchTargets("qishui").isEmpty())
        }

    @Test fun aBlockedLxUrlNeverTriggersALowerTierRequest() =
        fixture(maxSearches = 0,script = """
            lx.send('inited',{sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['320k','128k']}}})
            lx.on('request',async ({info}) => info.type === '320k' ? 'https://blocked.example.org/audio' : '$media')
        """) { gate,streams,_ ->
            val denied = assertFailsWith<PluginFailure> { streams.resolve(original,Selection(),false) }
            assertEquals("permission-denied",denied.code)
            val id = gate.state.value.plugins.single { it.lx }.id
            assertEquals(AccessHelp(AccessIssue.Plugin,id),denied.accessHelp(original.sourceId))
        }

    @Test fun aScriptErrorIsNotEvidenceOfAnUnavailableTier() =
        fixture(maxSearches = 0,script = """
            lx.send('inited',{sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['320k','128k']}}})
            lx.on('request',async ({info}) => {
                if (info.type === '320k') throw Error('no-stream')
                return '$media'
            })
        """) { _,streams,_ ->
            val error = assertFailsWith<PluginFailure> { streams.resolve(original,Selection(),false) }
            assertEquals("script",error.code)
        }

    @Test fun onlyNoStreamFallsBackAndAddressDenialsStayFinal() =
        fixture(direct = "return info.musicInfo.songmid === '123' ? null : 'https://blocked.example.org/audio'") { _,streams,_ ->
            assertTrue(streams.resolve(original,Selection(),false).provider.startsWith("lx:"))
            val denied = assertFailsWith<PluginFailure> { streams.resolve(original.copy(id = "456"),Selection(),false) }
            assertEquals("permission-denied",denied.code)
        }

    @Test fun automaticFallbackUsesDeclaredTiersWithoutChangingTheManualSelection() =
        fixture(direct = "return null",targetQuality = "128k") { gate,streams,_ ->
            val script = gate.lx.list().single().id
            val fallback = streams.resolve(original,Selection(),false)
            assertEquals(script,fallback.provider)
            assertFailsWith<PluginFailure> { streams.resolve(original,Selection("320k",script),false) }
            assertEquals(fallback.url,streams.resolve(original,Selection("128k",script),false).url)
        }

    @Test fun qsvipUsesTheMatchedCatalogIdAndLosesTheLeaseOnRevocation() = fixture { gate,streams,cache ->
        val row = streams.inventory(original).single { it.group == QualityGroup.Custom }
        assertTrue(row.automatic)
        val stream = streams.resolve(original,Selection(),false)
        assertEquals(row.selection.provider,stream.provider)
        assertTrue(cache.valid(stream.url))
        assertFalse(stream.exportable)
        assertTrue(streams.inventory(original.copy(kind = "cloud")).none { it.group == QualityGroup.Custom })
        gate.host.grants("qishui",grants.copy(deniedFeatures = setOf("automatic")))
        assertFalse(cache.valid(stream.url))
        assertFails { streams.resolve(original,row.selection,false) }
        assertTrue(streams.inventory(original).none { it.group == QualityGroup.Custom })
    }

    @Test fun qishuiPlaylistCanUseAnAuthorizedNeteaseMatchWithoutGrantingAutomaticLx() =
        fixture(platform = "netease",token = "wy",automatic = false) { gate,streams,_ ->
            val song = original.copy(sourceId = "qishui")
            val row = streams.inventory(song).single { it.group == QualityGroup.Custom }
            assertFalse(row.automatic)
            val blocked = assertFailsWith<PluginFailure> { streams.resolve(song,Selection(),false) }
            assertEquals(AccessHelp(AccessIssue.LxAutomatic,row.selection.provider),blocked.accessHelp(song.sourceId))
            assertEquals(row.selection.provider,streams.resolve(song,row.selection,false).provider)
            gate.host.grants("netease",grants.copy(deniedFeatures = setOf("search")))
            assertFails { streams.resolve(song,row.selection,false) }
        }

    @Test fun alternateVersionsAndAmbiguousRecordingsAreNeverSentToTheScript() =
        fixture(hits = "song,{...song,id:'2'},{...song,id:'3',title:'离岸 (Live)'}") { _,streams,_ ->
            streams.mode = { "auto" }
            assertFails { streams.resolve(original,Selection("standard","qishui"),false) }
            streams.mode = { "custom" }
            assertFails { streams.resolve(original,Selection(),false) }
        }

    @Test fun legacyTrackIdIsPreferredAndNeverRoundedOrCopiedFromAnotherSource() {
        val song = original.copy(sourceId = "qishui",raw = """{"data":{"qishui":{"trackID":"$trackId","session":"private"}}}""")
        val info = lxMusicInfo(song,"qs")
        assertEquals(trackId,info.getString("id"))
        assertEquals(trackId,info.getString("songmid"))
        assertFalse("private" in info.toString())
        assertEquals("123",lxMusicInfo(song.copy(sourceId = "netease"),"wy").getString("songmid"))
        val foreign = song.copy(id = trackId).foreign()
        assertEquals(trackId,foreign.getString("id"))
        assertFalse(foreign.has("songId"))
        assertFalse("private" in foreign.toString())
    }

    @Test fun structuredRepliesStillRequireAnAuthorizedHttpsUrl() {
        LxHost(setOf("media.example.org")).use { lx ->
            lx.load("""
              lx.on('request', async ({info}) => info.result)
              lx.send('inited',{sources:{qs:{type:'music',actions:['musicUrl'],qualitys:['320k']}}})
            """.trimIndent())
            fun read(result: JSONObject) = lx.request("qs","musicUrl",JSONObject().put("result",result))
            for (key in listOf("url","playUrl","music_url")) {
                val reply = JSONObject().put(key,media)
                assertEquals(media,read(reply))
                assertEquals(media,read(JSONObject().put("data",reply)))
            }
            for (key in listOf("spade_a","spadeA","play_auth")) {
                val result = JSONObject().put("url",media).put(key,"fixture")
                val reply = lx.requestAudio("qs","musicUrl",JSONObject().put("result",JSONObject().put("data",result)))
                assertEquals(media,reply.url)
                assertEquals("fixture",reply.qishuiAuth?.value)
                assertFalse("fixture" in reply.qishuiAuth.toString())
                assertFails { read(result.put(key,JSONObject())) }
            }
            for (url in listOf("http://media.example.org/audio","https://other.example.org/audio","https://127.0.0.1/audio",media + "x".repeat(4096)))
                assertFails { read(JSONObject().put("data",JSONObject().put("url",url))) }
        }
    }
}
