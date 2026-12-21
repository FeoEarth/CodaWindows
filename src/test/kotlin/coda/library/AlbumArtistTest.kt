// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Song
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class AlbumArtistTest {
    @Test fun distinguishesUnprobedRecordsFromMissingTags() {
        val track = Song("local", "id", "title")
        assertNull(track.toDisk().fromDisk().albumArtist)
        for (credit in listOf("", "合辑")) {
            val tagged = track.copy(albumArtist = credit)
            assertEquals(tagged, tagged.toDisk().fromDisk())
            assertEquals(track.key, tagged.key)
        }
    }

    @Test fun unchangedLegacyFilesRecoverAlbumArtistWithoutLosingEdits() = runBlocking<Unit> {
        val bin = Path.of("/usr/bin")
        if (!Files.isExecutable(bin.resolve("ffmpeg"))) return@runBlocking
        val root = Files.createTempDirectory("CodaAlbumArtist")
        fun library() = DesktopLibrary(root, bin) { _, _, _ -> error("offline") }
        try {
            val file = root.resolve("track.flac")
            val process = ProcessBuilder(bin.resolve("ffmpeg").toString(), "-v", "error", "-f", "lavfi",
                "-i", "sine=duration=0.1", "-metadata", "artist=Solo", "-metadata", "album_artist=Band",
                "-metadata", "album=Hits", file.toString()).start()
            assertEquals(0, process.waitFor())
            val original = library().use { library ->
                val song = library.scan(listOf(file.toString())).single()
                assertEquals("Solo", song.artist)
                assertEquals("Band", song.albumArtist)
                library.updateLocal(song, title = "Edited")
                song
            }
            val path = root.resolve("catalog.json")
            val catalog = JSONObject(Files.readString(path))
            catalog.getJSONArray("entries").getJSONObject(0).remove("albumArtist")
            Files.writeString(path, catalog.toString())
            library().use { library ->
                assertNull(library.state.value.local.single().albumArtist)
                assertEquals(original.copy(title = "Edited"), library.scan().single())
            }
            library().use { assertEquals("Band", it.state.value.local.single().albumArtist) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
