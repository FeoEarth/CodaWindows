// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import kotlin.test.*

class SystemMediaTest {
    private data class Packet(val op: String, val title: String, val artist: String, val album: String,
                              val path: String, val position: Long, val duration: Long, val playing: Long)
    private val packets = mutableListOf<Packet>()
    private var accepted = true
    private val media = SystemMedia { op, title, artist, album, path, pos, length, playing ->
        packets.add(Packet(op, title, artist, album, path, pos, length, playing))
        accepted
    }
    private val file = """D:\Coda 音乐\封面 #1 100%.JPG"""

    private fun send(path: String?, pos: Long = 0L, playing: Boolean = true, version: Long = 1L) =
        media.update("示例", "歌手", "专辑", playing, pos, 30000, path, version)

    @Test fun lateArtworkRefreshesPausedTrackWithoutReadingItOnEveryTick() {
        send(null, playing = false)
        send(file, playing = false)
        send(file, playing = false)
        send(file)
        send(file, 1000)
        send(file, 1000, version = 2)
        assertEquals(listOf("media", "media", "timeline", "timeline", "media"), packets.map { it.op })
        assertEquals(listOf("", file, "", "", file), packets.map { it.path })
        assertEquals(Packet("media", "示例", "歌手", "专辑", file, 0, 30000, 0), packets[1])
        assertEquals(Packet("timeline", "", "", "", "", 1000, 30000, 1), packets[3])
    }

    @Test fun clearingArtworkAndChangingTracksAlwaysReplaceMetadata() {
        send(file)
        send(null)
        send(file)
        media.update("新歌", "歌手", "专辑", true, 0, 30000, null, 1)
        media.update("", "", "", false, 0, 0, file, 1)
        assertEquals(List(5) { "media" }, packets.map { it.op })
        assertEquals(listOf(file, "", file, "", ""), packets.map { it.path })
        assertEquals("新歌", packets[3].title)
        assertEquals("", packets.last().title)
    }

    @Test fun onlyLocalImagePathsCrossTheNativeBoundary() {
        for (path in listOf("https://example.org/art.jpg?token=secret", "http://example.org/art.png",
            """\\nas\share\photo.jpg""", """\\?\C:\photo.jpg""", "file:///D:/art.jpg", "photo.jpg",
            "C:/track.mp3:cover.jpg", "D:/x.jpg\u0000.png", "D:/art.exe")) {
            send(file)
            send(path)
            assertEquals("", packets.last().path)
        }
        for (path in listOf("C:/cover.png", """D:\1.jpeg""", "E:/art.WEBP")) {
            send(path)
            assertEquals(path, packets.last().path)
        }
    }

    @Test fun rejectedPacketsAreRetriedAndTimesStayInWinRtRange() {
        accepted = false
        send(file)
        accepted = true
        send(file)
        assertEquals(packets.first(), packets.last())
        accepted = false
        send(file, 1000)
        accepted = true
        send(file, 1000)
        assertEquals(4, packets.size)
        assertEquals(packets[2], packets[3])
        media.update("A".repeat(520), "", "", true, Long.MAX_VALUE, Long.MAX_VALUE, file, 0)
        assertEquals(512, packets.last().title.length)
        assertEquals(Long.MAX_VALUE / 10000, packets.last().position)
        assertEquals(packets.last().position, packets.last().duration)
    }
}
