// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.StringReader
import java.nio.charset.MalformedInputException
import java.nio.file.Files
import kotlin.test.*

class CatalogStorageTest {
    private val dir = Files.createTempDirectory("coda-catalog-stream")
    private val file = dir.resolve("catalog.json")
    private val local = Song("local", "1", "📀 雨\n] } \" /", "乐团", "现场", 123456, "cover.jpg",
        "D:\\音乐\\1.flac", albumArtist = "表演者")
    private val online = Song("service", "1", "🎵", cover = "https://example.com/art?token=private-marker",
        path = "never-persist", raw = """{"data":[{"text":"[],{}","token":"private-marker"}]}""",
        accountId = "user", installation = "source-A")

    @AfterTest fun tearDown() { dir.toFile().deleteRecursively() }

    private fun sample(): Catalog {
        val songs = listOf(local, online)
        val view = CollectionState(favorites = songs, history = songs.reversed(),
            playlists = listOf(Playlist(uuid(), "\"歌单\" 🎻\n\n[,]", songs), Playlist(uuid(), "空", emptyList())),
            folders = listOf("D:\\音乐", "E:\\音乐"), downloadDir = dir.toString(), syncDir = "C:\\sync")
        val job = Download(uuid(), online, DownloadStatus.PAUSED, 20, 60, error = "超时",
            waitForUnmetered = true, quality = "HQ")
        val event = ListeningEvent("event", online, 1, 2000, 10000, "device", "系统")
        return Catalog(view, listOf(Entry(local, "a".repeat(64), 10, 100, false, true, true, true)),
            listOf(Task(job, Selection("lossless", "provider"), dir.toString(), "digest", exportable = true)),
            listOf(event), JSONObject("""{"users":{"123":{"list":[{"name":"名字"}]}}}"""),
            listOf(event.copy(id = "remote", track = local)), 50, setOf("settings"), mapOf(local.key to "b".repeat(64)), uuid())
    }

    @Test fun everyFieldAndSanitizerMatchesTheExistingObjectFormat() {
        for (catalog in listOf(Catalog(CollectionState()), sample())) {
            file.writeCatalog(catalog)
            val text = Files.readString(file)
            assertFalse("private-marker" in text || "never-persist" in text)
            val expected = JSONObject(catalog.json().toString())
            assertTrue(expected.similar(JSONObject(text)))
            val restored = readCatalog(file)
            assertTrue(expected.similar(JSONObject(restored.json().toString())))
            if (catalog.entries.isNotEmpty()) {
                assertSame(restored.entries.single().song, restored.view.playlists.first().songs.first())
                assertSame(restored.view.favorites[1], restored.events.single().track)
                assertSame(restored.events.single().track, restored.tasks.single().job.song)
                assertEquals(online.installation, restored.tasks.single().job.song.installation)
            }
        }
    }

    @Test fun streamingMatchesTheDiskSchemaWithoutCopyingUntrustedFields() {
        val track = online.copy(
            title = "line\n\t\\\"</song>\u0001\u2002 🎧",
            albumArtist = "",
            raw = """{"data":{"privateCloud":true,"id":"a","token":"private-marker","nested":[{"url":"https://private-marker"}]}}""",
            durationMs = Long.MAX_VALUE,
        )
        fun row(song: Song): JSONObject {
            val writer = java.io.StringWriter()
            writer.songRow(song)
            val text = writer.toString()
            assertFalse("private-marker" in text || "never-persist" in text)
            val result = JSONObject(text)
            assertTrue(result.similar(song.toDisk()))
            assertTrue(result.similar(JSONObject(song.toDiskForJson().toString())))
            return result
        }
        val result = row(track)
        assertEquals(track.title, result.getString("title"))
        assertEquals(Long.MAX_VALUE, result.getLong("duration"))
        assertEquals("cloud", result.getString("kind"))
        assertEquals("source-A", result.getString("installation"))
        assertEquals("user", result.getString("account"))
        assertEquals("", result.getString("albumArtist"))
        assertFalse(result.has("path") || result.has("cover"))
        assertEquals("a", result.getJSONObject("raw").getJSONObject("data").getString("id"))
        val simple = row(track.copy(installation = "", albumArtist = null, raw = null, cover = "https://example.org/art"))
        assertFalse(simple.has("raw") || simple.has("installation") || simple.has("albumArtist"))
        assertEquals("https://example.org/art", simple.getString("cover"))
        for (invalid in listOf("{", "private-marker".repeat(12_000))) {
            val unsafe = row(track.copy(raw = invalid))
            assertFalse(unsafe.has("raw"))
            assertEquals("cloud", unsafe.getString("kind"))
        }
        val localRow = row(local)
        assertEquals(local.path, localRow.getString("path"))
        assertEquals(local.cover, localRow.getString("cover"))
    }

    @Test fun legacyOrderAdditionalFieldsDuplicatesAndHistoryArePreserved() {
        val catalog = sample()
        val list = catalog.view.playlists.first()
        val songs = List(1_020) { local.copy(id = "$it") }
        val data = catalog.copy(view = catalog.view.copy(
            favorites = listOf(local, local.copy(title = "later")),
            history = listOf(songs[0]) + songs,
            playlists = listOf(list.copy(songs = songs + songs.take(2))))).json()
        data.put("future", JSONObject("""{"missing":true,"notes":["[","]"]}"""))
        data.remove("generation")
        data.remove("disabled")
        data.remove("pendingDigests")
        val row = data.getJSONArray("playlists").getJSONObject(0)
        val tracks = row.remove("songs") as JSONArray
        val custom = """{"songs":$tracks,"future":{"another":1},"name":"special","id":"${list.id}"}"""
        // Author the record directly so the songs precede the playlist identity.
        data.remove("playlists")
        Files.writeString(file, """{"playlists":[$custom],""" + data.toString().drop(1))
        val loaded = readCatalog(file)
        assertEquals(listOf(local), loaded.view.favorites)
        assertEquals(songs.take(1_000), loaded.view.history)
        assertEquals(Playlist(list.id, "special", songs), loaded.view.playlists.single())
        assertEquals("", loaded.generation)
        assertEquals(setOf("profiles", "packages"), loaded.disabled)
        assertTrue(loaded.pendingDigests.isEmpty())
    }

    @Test fun malformedOrTruncatedArraysAndDuplicateKeysDoNotProduceAnEmptyLibrary() {
        val data = sample().json()
        val rows = data.getJSONArray("playlists")
        val first = rows.getJSONObject(0)
        val valid = data.toString()
        fun invalid(text: String) {
            Files.writeString(file, text)
            assertFails { readCatalog(file) }
        }
        invalid(valid.dropLast(1))
        invalid("""{"future":""" + "[".repeat(256) + "0" + "]".repeat(256) + "," + valid.drop(1))
        invalid("""{"entries":[],""" + valid.drop(1))
        invalid("""{"format":"CodaWindows/1",""" + valid.drop(1))
        invalid(valid.replace(first.toString(), """{"songs":[],""" + first.toString().drop(1)))
        invalid(JSONObject(valid).put("playlists", JSONArray().put(first).put(first)).toString())
        for (key in listOf("entries", "favorites", "history", "playlists", "downloads", "events", "remote")) {
            invalid(JSONObject(valid).apply { remove(key) }.toString())
            invalid(JSONObject(valid).put(key, JSONObject()).toString())
        }
        first.put("id", "bad")
        invalid(data.toString())
    }

    @Test fun nestingLimitCountsValuesNotSiblingsOrBracketsInStrings() {
        val token = """{"text":"[[[]]]","data":[1,null,2]}"""
        val input = List(512) { token }.joinToString(",", "[", "]")
        assertEquals(512, (DiskJsonTokener(StringReader(input)).nextValue() as JSONArray).length())
        val deep = """{"a":""".repeat(192) + "0" + "}".repeat(192)
        assertFailsWith<JSONException> { DiskJsonTokener(StringReader(deep)).nextValue() }
        val empty = listeningJournal(emptyList()).decodeToString()
        assertNull(parseListeningJournal(("""{"future":$deep,""" + empty.drop(1)).encodeToByteArray()))
    }

    @Test fun utf8LimitAppliesBeforeCommitAndPartialWritesLeaveNoStagingFile() {
        val old = sample()
        file.writeCatalog(old)
        val original = Files.readAllBytes(file)
        val playlist = Playlist(uuid(), "极限", List(100) { local.copy(id = "$it", title = "音乐🎶".repeat(60)) })
        val large = old.copy(view = old.view.copy(playlists = listOf(playlist)))
        val size = large.json().toString().toByteArray().size.toLong()
        assertTrue(size > 32_768)
        assertFails { file.writeCatalog(large, size - 1) }
        assertContentEquals(original, Files.readAllBytes(file))
        assertEquals(old.generation, readCatalog(file).generation)
        Files.list(dir).use { assertEquals(listOf(file), it.toList()) }
        file.writeCatalog(large, size)
        assertEquals(size, Files.size(file))
        assertEquals(playlist, readCatalog(file).view.playlists.single())
    }

    @Test fun chunkedReadsSupportLookaheadRewindAndSplitSurrogates() {
        val prefix = "声".repeat(DEFAULT_BUFFER_SIZE - 1)
        val tail = "🎧" + "目录".repeat(DEFAULT_BUFFER_SIZE * 2) + "尾"
        val data = prefix + tail
        val source = object : StringReader(data) {
            var reads = 0
            override fun read(): Int = error("Unexpected character-by-character access")
            override fun read(chars: CharArray, off: Int, len: Int): Int {
                reads++
                return super.read(chars, off, len)
            }
        }
        val reader = DiskJsonReader(source)
        reader.use {
            assertTrue(it.markSupported())
            assertFailsWith<IOException> { it.reset() }
            assertFailsWith<IllegalArgumentException> { it.mark(-1) }
            repeat(prefix.length) { _ -> assertEquals('声'.code, it.read()) }
            it.mark(tail.length + 1)
            assertEquals(tail[0].code, it.read())
            assertEquals(tail[1].code, it.read())
            it.reset()
            assertEquals(tail, it.readText())
            it.reset()
            assertEquals(tail, it.readText())
            assertEquals(-1, it.read())
            assertEquals(0, it.read(CharArray(0), 0, 0))
            assertTrue(source.reads < 16)
        }
        assertFailsWith<IOException> { reader.read() }
        assertFailsWith<IOException> { reader.reset() }
        assertFailsWith<IOException> { source.read(CharArray(1)) }
    }

    @Test fun tokenizerCanPeekAndRestoreAfterACrossChunkSearch() {
        val text = "声".repeat(DEFAULT_BUFFER_SIZE * 3) + "🎧"
        DiskJsonReader(StringReader(text)).use {
            val tokens = JSONTokener(it)
            assertEquals("声", tokens.next(1))
            assertEquals(0, tokens.skipTo('失').code)
            assertEquals(text.drop(1), it.readText())
        }
        DiskJsonReader(StringReader(text)).use {
            val tokens = JSONTokener(it)
            assertEquals(text.take(DEFAULT_BUFFER_SIZE), tokens.next(DEFAULT_BUFFER_SIZE))
            assertTrue(tokens.more())
            assertEquals(text.drop(DEFAULT_BUFFER_SIZE), tokens.next(text.length - DEFAULT_BUFFER_SIZE))
            assertFalse(tokens.more())
        }
    }

    @Test fun chunkedReadsRetainStrictUtf8DecodingAndTruncationChecks() {
        val prefix = "{\"name\":\"".padEnd(DEFAULT_BUFFER_SIZE - 1, 'x').toByteArray()
        val malformed = prefix + byteArrayOf(0xf0.toByte(), 0x9f.toByte()) + "\"}".toByteArray()
        Files.write(file, malformed)
        val failure = assertFailsWith<JSONException> { file.readJson() }
        assertIs<MalformedInputException>(failure.cause)
        assertContentEquals(malformed, Files.readAllBytes(file))
        Files.write(file, prefix + "🎧".toByteArray())
        assertFailsWith<JSONException> { file.readJson() }
    }

    @Test fun chunkedWriterPreservesSurrogatePairsAcrossArrayStringAndFlushBoundaries() {
        val pair = "🎶"
        val before = "界".repeat(DEFAULT_BUFFER_SIZE - 1)
        val after = "文本🔊".repeat(DEFAULT_BUFFER_SIZE)
        val expected = before + pair + after + pair + before
        val bytes = java.io.ByteArrayOutputStream()
        DiskJsonWriter(bytes).use { out ->
            out.write("<" + before + pair + ">", 1, before.length + pair.length)
            out.write(("#" + after + "$").toCharArray(), 1, after.length)
            out.write(pair[0].code)
            out.flush()
            out.write(pair[1].code)
            out.write(before)
        }
        assertContentEquals(expected.toByteArray(), bytes.toByteArray())
    }
}
