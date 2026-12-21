// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.QueueItem
import coda.core.Song
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import org.json.JSONObject

class PlaybackFileTest {
    private val home = createTempDirectory("coda-queue").toFile()
    private val file = PlaybackFile(home)
    private val main: File = home.resolve("playback.json")
    private val same = Song("platform", "song", "含换行\n和引号\"的歌曲 🎼", raw = """{"data":{"nested":[{},["],}"]]}}""")
    private val slots = listOf(QueueItem(same, "a\""), QueueItem(same, "二"), QueueItem(same, "three"))

    @AfterTest fun cleanup() { home.deleteRecursively() }

    @Test fun versionOneFilesCanPutTheOrderBeforeTheTracksAndIncludeUnknownFields() {
        val saved = Saved(Playback(slots.reversed(), slots[1].id, positionMs = 2300, shuffle = true), slots)
        file.save(saved)
        val json = JSONObject(main.readText())
        val tracks = json.remove("tracks")
        val order = json.remove("order")
        val rest = json.toString(2).drop(1)
        main.writeText("""{ "order": $order, "future": [12,{"text":",}]"}], "tracks": $tracks, $rest""")
        val restored = file.load { throw it }
        assertEquals(saved, restored)
        assertSame(restored.ordered[0].song, restored.ordered[1].song)
    }

    @Test fun invalidPermutationsAndDuplicateFieldsAreQuarantinedWithoutUsingPartialRows() {
        file.save(Saved(Playback(slots, slots[0].id)))
        val valid = main.readText()
        val corrupt = listOf(
            valid.replaceFirst("{", """{"order":[],"""),
            valid.replaceFirst("{", """{"tracks":[],"""),
            valid.replaceFirst("{", """{"volume":0,"""),
            valid.replaceFirst("{", """{"outputMode":"Direct","""),
            valid.replaceFirst("{", """{"future":""" + "[".repeat(4096) + "0" + "]".repeat(4096) + ","),
            valid.substringBefore("\"order\"") + "\"order\":[",
            JSONObject(valid).apply { getJSONArray("order").put(1, "three") }.toString(),
            JSONObject(valid).apply { getJSONArray("tracks").getJSONObject(0).put("slot", "二") }.toString(),
            JSONObject(valid).apply { getJSONArray("order").put(2, "unknown") }.toString(),
            JSONObject(valid).apply { getJSONArray("order").remove(2) }.toString(),
        )
        for ((index, contents) in corrupt.withIndex()) {
            main.writeText(contents)
            var failed = false
            val restored = file.load { failed = true }
            assertTrue(failed, "Accepted malformed queue at index $index")
            assertTrue(restored.player.queue.isEmpty())
            assertNotNull(restored.player.error)
            assertFalse(main.exists())
            val backups = home.listFiles().orEmpty().filter { it.extension == "bak" }
            assertEquals(index + 1, backups.size)
            assertTrue(backups.any { it.readText() == contents })
        }
    }
}
