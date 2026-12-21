// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.transfer

import coda.core.*
import coda.library.toDisk
import coda.lyrics.recording
import coda.plugins.PluginCipher
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*

class TransferTest {
    private val dir = Files.createTempDirectory("coda-transfer").toFile()
    private val key = ByteArray(32) { it.toByte() }
    @AfterTest fun close() { dir.deleteRecursively() }
    private val song = Song("a","1","离岸","甲 / 乙","海",120000,accountId = "me")
    private val hit = song.copy(sourceId = "b",id = "t1")

    @Test fun preparationKeepsCreditsAndIsrcWithoutCopyingTheProviderDocument() {
        val raw = """{"artists":[{"name":"甲","aliases":["A"]},"乙"],"data":{"isrc":"us-a12-26-12345","note":"${"x".repeat(2048)}"}}"""
        val track = song.copy(raw = raw)
        val prepared = PreparedRecording(track)
        assertTrue(prepared.eligible)
        val info = assertNotNull(prepared.track)
        assertNull(info.opaqueData)
        assertEquals("USA122612345", info.isrc)
        assertEquals(listOf("A"), info.artists.first().aliases)
        assertEquals(1.0, recordingScore(prepared, PreparedRecording(hit.copy(raw = raw))))
        assertTrue(track.recording().opaqueData.orEmpty().contains("note"))
        val hidden = PreparedRecording(track.copy(kind = "cloud"))
        assertFalse(hidden.eligible)
        assertNull(recordingScore(prepared, hidden))
    }

    @Test fun cachedCreditsAreIndependentOfTheSongProviderAccountAndOpaquePayload() {
        val raw = """{"artists":[{"name":"甲","id":7,"aliases":["A",null,1]},"乙",false,{}],
            "aliases":["N",42],"data":{"isrc":"us-a12-26-12345","token":"redact","qqSongId":"123"}}"""
        val first = song.copy(raw = raw)
        val second = hit.copy(raw = raw, accountId = "other", installation = "next", title = "另一首歌",
            durationMs = 92_000, artist = "署名更新", album = "另一张专辑")
        assertFalse(first.toDisk().toString().contains("redact"))
        val a = assertNotNull(PreparedRecording(first).track)
        val b = assertNotNull(PreparedRecording(second).track)
        assertSame(a.artists, b.artists)
        assertSame(a.aliases, b.aliases)
        assertEquals(listOf("N"), b.aliases)
        assertEquals(listOf("甲", "乙"), b.artists.map { it.name })
        assertEquals(listOf("A"), b.artists.first().aliases)
        assertEquals(second.recording().copy(isrc = "USA122612345", providerSongID = null, opaqueData = null), b)
        assertEquals("123", first.recording().providerSongID)
        assertNull(PreparedRecording(first.copy(kind = "cloud")).track)
        assertNull(PreparedRecording(first.copy(raw = """{"data":{"cloudId":1}}""")).track)
        assertFalse(second.toDisk().toString().contains("redact"))
    }

    private val from = Entry("a",Category.PLAYLIST,"one","歌单",accountId = "me")
    private val target = Entry("b",Category.PLAYLIST,"two","目标",raw = """{"isOwned":true}""",accountId = "me")
    private var revision = 1L
    private var clock = 50000L
    private var onWriteTimestamp: () -> Unit = {}
    private var sourceSongs = listOf(song)
    private var targetSongs = emptyList<Song>()
    private var writes = 0
    private var failure = ""
    private var append = true
    private var targets = listOf(target)
    private var destinationDetail = target
    private var creates = 0
    private val catalog = object : Catalog {
        override suspend fun browse(source: String, member: String, offset: Int, query: String) =
            Page(entries = if (source == "a") listOf(from) else targets)
        override suspend fun detail(entry: Entry, offset: Int, member: String) =
            Page(songs = if (entry == from) sourceSongs else targetSongs,
                detail = if (entry == from) from.copy(raw = """{"isSubscribed":true}""") else destinationDetail)
        override suspend fun search(source: String, query: String, category: Category, offset: Int) =
            Page(songs = sourceSongs.filter { query.startsWith(it.title + " ") }
                .map { it.copy(sourceId = "b",id = "t" + it.id) })
        override suspend fun mutate(source: String,member: String,entry: Entry?,songs: List<Song>,name: String,enabled: Boolean) {
            assertEquals("updatePlaylistTracks",member)
            assertTrue(enabled)
            assertTrue(songs.size in 1..50 && songs.all { it.sourceId == "b" })
            writes++
            if (failure == "before") throw IOException()
            targetSongs = if (append) targetSongs + songs else songs + targetSongs
            if (failure == "after") throw IOException()
        }
        override suspend fun createTarget(source: String,name: String): Entry = error("unbound create")
        override suspend fun createFavoriteTarget(source: String,name: String,privateList: Boolean,expectedAccount: String): Entry {
            assertEquals("b",source)
            assertTrue(privateList)
            assertEquals("me",expectedAccount)
            creates++
            throw IOException()
        }
        override suspend fun tiers(song: Song) = error("unexpected")
        override suspend fun related(song: Song) = error("unexpected")
        override suspend fun comments(song: Song, offset: Int, sort: String) = error("unexpected")
        override suspend fun comment(song: Song, member: String, id: String?, text: String, like: Boolean) = error("unexpected")
    }
    private fun service(pause: suspend (Long) -> Unit = {}) = TransferEngine(catalog,"a","b",{ Triple(it,revision,"me") },{true},append,
        { TransferJournal(it,dir,PluginCipher(key)) }, { onWriteTimestamp(); clock }, pause)
    private suspend fun TransferEngine.plan() = preview(catalog(),this@TransferTest.from,target) {}
    @Test fun identity() {
        assertEquals(.9,recordingScore(song,hit))
        assertNull(recordingScore(song,hit.copy(artist = "乙 / 甲")))
        assertNull(recordingScore(song,hit.copy(artist = "甲 / 丙")))
        assertNull(recordingScore(song,hit.copy(title = "离岸 (Live)")))
        assertNull(recordingScore(song,hit.copy(durationMs = 124000)))
        assertNull(recordingScore(song,hit.copy(kind = "cloud")))
        assertNull(recordingScore(song,hit.copy(raw = """{"_drive":1}""")))
        val first = song.copy(raw = """{"isrc":"US-A12-26-12345"}""")
        assertEquals(1.0,recordingScore(first,hit.copy(album = "精选",raw = """{"data":{"isrc":"USA122612345"}}""")))
        assertNull(recordingScore(first,hit.copy(raw = """{"isrc":"USA122612346"}""")))
    }
    @Test fun ambiguousDuplicateAndManual() {
        val candidates = rank(song,listOf(hit,hit.copy(id="other")))
        val row = RowMatch(song,candidates)
        assertNull(row.choice)
        val manual = row.copy(manual = hit)
        val plan = Plan(from,target,target.title,Link(),emptyList(),listOf(row,manual))
        assertEquals(listOf(Change.Review,Change.Duplicate),plan.changes)
        assertEquals(listOf(hit),plan.copy(rows = listOf(manual)).additions)
        assertTrue(plan.copy(rows = listOf(manual.copy(skip = true))).additions.isEmpty())
    }
    @Test fun acknowledgedAfterLostResponse() = runBlocking {
        val engine = service()
        val plan = engine.plan()
        assertEquals(listOf(hit),plan.additions)
        assertEquals(0,writes)
        failure = "after"
        assertFailsWith<IOException> { engine.execute(plan) {} }
        assertEquals(listOf(Change.Present),service().plan().changes)
        targetSongs = emptyList()
        assertEquals(listOf(Change.Removed),service().plan().changes)
        assertEquals(1,writes)
    }
    @Test fun targetSwitchKeepsUncertainAndRemovedTracksSeparate() = runBlocking {
        val other = target.copy(id = "other")
        targets = listOf(target, other)
        failure = "before"
        val first = service()
        assertFailsWith<IOException> { first.execute(first.plan()) {} }
        failure = ""
        destinationDetail = other
        val second = service()
        val plan = second.preview(second.catalog(),from,other) {}
        assertEquals(1,second.execute(plan) {})
        targetSongs = emptyList()
        destinationDetail = target
        assertEquals(listOf(Change.Uncertain),service().plan().changes)
        targetSongs = listOf(hit)
        assertEquals(listOf(Change.Present),service().plan().changes)
        destinationDetail = other
        targetSongs = emptyList()
        val again = service()
        assertEquals(listOf(Change.Removed),again.preview(again.catalog(),from,other) {}.changes)
        assertEquals(2,writes)
    }
    @Test fun uncertainRetryRequiresExplicitConsentAndDelay() = runBlocking {
        val engine = service()
        failure = "before"
        assertFailsWith<IOException> { engine.execute(engine.plan()) {} }
        failure = ""
        val pending = service().plan()
        assertEquals(listOf(Change.Uncertain),pending.changes)
        val retry = pending.copy(retry = true)
        assertFailsWith<TransferProblem> { engine.execute(retry) {} }
        clock += 30001
        assertEquals(1,engine.execute(retry) {})
        assertEquals(2,writes)
    }
    @Test fun cancellationBeforeDispatchDoesNotMarkCreated() = runBlocking {
        val engine = service { if (it == 1500L) throw kotlinx.coroutines.CancellationException() }
        val plan = engine.preview(engine.catalog(),from,null) {}
        assertFailsWith<kotlinx.coroutines.CancellationException> { engine.execute(plan) {} }
        assertEquals(0,creates)
        assertEquals(Link(),service().catalog().links[from.id])
    }
    @Test fun cannotRepeatUnknownCreation() = runBlocking {
        val engine = service()
        val plan = engine.preview(engine.catalog(),from,null) {}
        assertFailsWith<IOException> { engine.execute(plan) {} }
        assertFailsWith<TransferProblem> { service().preview(engine.catalog(),from,null) {} }
        assertEquals(1,creates)
    }
    @Test fun recheckBeforeWrite() = runBlocking {
        val engine = service()
        val plan = engine.plan()
        targetSongs = listOf(hit)
        assertFailsWith<TransferProblem> { engine.execute(plan) {} }
        targetSongs = emptyList()
        revision++
        assertFailsWith<TransferProblem> { engine.execute(plan) {} }
        assertEquals(0,writes)
    }
    @Test fun journalRecoversManualAndSkip() = runBlocking {
        val engine = service()
        val plan = engine.plan()
        engine.correct(plan,0,plan.rows.single().copy(manual = hit))
        val persisted = service().plan()
        assertEquals(hit,persisted.rows.single().manual)
        engine.correct(persisted,0,persisted.rows.single().copy(skip = true,manual = null))
        assertEquals(listOf(Change.Skipped),service().plan().changes)
        assertEquals(0,writes)
    }
    @Test fun automaticMatchAfterReopeningSkippedRow() = runBlocking {
        val engine = service()
        val original = engine.plan()
        engine.correct(original,0,original.rows.single().copy(skip = true))
        val reopened = service()
        val skipped = reopened.plan()
        val restored = reopened.correct(skipped,0,skipped.rows.single().copy(skip = false))
        assertEquals(listOf(hit),restored.additions)
        assertEquals(restored.additions,service().plan().additions)
        assertEquals(0,writes)
    }
    @Test fun correctingDuplicatesPreservesSourceFingerprints() = runBlocking {
        sourceSongs = listOf(song,song.copy(album = "精选"))
        val engine = service()
        val original = engine.plan()
        val corrected = engine.correct(original,0,original.rows.first().copy(manual = hit))
        assertEquals(sourceSongs,corrected.rows.map { it.song })
        assertEquals(listOf(Change.Add,Change.Duplicate),corrected.changes)
        assertEquals(1,engine.execute(corrected) {})
        assertEquals(listOf(hit),targetSongs)
    }
    @Test fun accountChangeDuringCreationPreparationStopsDispatch() = runBlocking {
        val engine = service()
        onWriteTimestamp = { revision++ }
        val plan = engine.preview(engine.catalog(),from,null) {}
        assertFailsWith<TransferProblem> { engine.execute(plan) {} }
        assertEquals(0,creates)
        assertEquals(Link(),service().catalog().links[from.id])
    }
    @Test fun accountChangeWhilePreparingBatchDoesNotLeavePendingTracks() = runBlocking {
        val engine = service()
        val plan = engine.plan()
        onWriteTimestamp = { revision++ }
        assertFailsWith<TransferProblem> { engine.execute(plan) {} }
        assertEquals(0,writes)
        assertEquals(listOf(Change.Add),service().plan().changes)
    }
    @Test fun ownershipAndPrivacy() = runBlocking {
        targets = listOf(target.copy(raw = """{"isOwned":true,"ownerId":"other"}"""))
        assertTrue(service().catalog().targets.isEmpty())
        targets = listOf(target)
        val engine = service()
        val plan = engine.plan()
        destinationDetail = target.copy(raw = """{"isOwned":false,"isSubscribed":true}""")
        assertFailsWith<TransferProblem> { engine.execute(plan) {} }
        assertEquals(0,writes)
        destinationDetail = target
        sourceSongs = listOf(song.copy(kind = "cloud"))
        assertFailsWith<TransferProblem> { service().plan() }
        assertEquals(0,writes)
    }
    @Test fun prependPreservesOrderAcrossChunks() = runBlocking {
        sourceSongs = (1..54).map { song.copy(id = it.toString(),title = "歌 $it") }
        append = false
        val engine = service()
        assertEquals(54,engine.execute(engine.plan()) {})
        assertEquals(2,writes)
        assertEquals(sourceSongs.map { "t"+it.id },targetSongs.map { it.id })
    }
    @Test fun journalReloadsAcrossWritesAndDeletion() {
        val first = TransferJournal("a->b", dir, PluginCipher(key))
        val second = TransferJournal("a->b", dir, PluginCipher(key))
        assertEquals(Link(), first.read("one"))

        val initial = Link("two", "", 100L, setOf("p1"), setOf("c1"))
        first.save("one", initial)
        assertEquals(initial, first.read("one"))
        assertEquals(initial, second.read("one"))

        val updated = initial.copy(sent = 200L, pending = emptySet(), confirmed = setOf("c1", "c2", "c3"))
        second.save("one", updated)
        assertEquals(updated, first.read("one"))

        assertTrue(dir.listFiles().orEmpty().all { it.delete() })
        assertEquals(Link(), first.read("one"))
    }
}
