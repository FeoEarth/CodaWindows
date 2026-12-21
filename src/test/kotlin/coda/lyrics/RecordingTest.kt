// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Android LyricRecordingTest.
package coda.lyrics

import org.junit.Assert.*
import org.junit.Test

class RecordingTest {
    private val track = Track("a", "一首歌", "歌手", "专辑", duration = 30_000)
    private val qq = track.copy(id = "other")

    @Test fun exactCreditStillRequiresARecognizableNameAndPreservesAliasAndGuestRules() {
        val original = track.copy(artists = listOf(TrackArtist("歌手", 123, listOf("Singer"))))
        val same = qq.copy(artists = listOf(TrackArtist("歌手", 456, listOf("Artist"))))
        assertEquals(LyricMatching.playback(track, qq), LyricMatching.playback(original, same))
        assertEquals(LyricMatching.automatic(track, qq), LyricMatching.automatic(original, same, mapOf(123L to listOf("Singer"))))
        val missing = track.copy(artists = listOf(TrackArtist("？")))
        assertNull(LyricMatching.playback(missing, missing))
        assertNull(LyricMatching.automatic(missing, missing, instrumental = false))
        val aliased = missing.copy(artists = listOf(TrackArtist("？", aliases = listOf("Singer"))))
        assertNotNull(LyricMatching.playback(original, aliased))
        val duet = original.copy(artists = original.artists + TrackArtist("甲"))
        assertNull(LyricMatching.playback(duet, same.copy(artists = same.artists + TrackArtist("乙"))))
    }

    @Test fun recordingGateRejectsEditionsAndVenuesEvenWhenTheBaseNameMatches() {
        val live = track.copy(title = "一首歌 (上海 Live)")
        assertNull(LyricMatching.automatic(live, qq))
        assertNull(LyricMatching.automatic(live, qq.copy(title = "一首歌 (北京 Live)")))
        assertNull(LyricMatching.automatic(track, qq.copy(title = "一首歌 (2024 Remastered)")))
        assertNull(LyricMatching.automatic(track.copy(title = "一首歌 (2022 Remastered)"),
            qq.copy(title = "一首歌 (2024 Remastered)")))
        assertNotNull(LyricMatching.automatic(track, qq))
        assertNull(LyricMatching.automatic(track.copy(isrc = "USRC17607839"),qq.copy(isrc = "USRC17607840")))
    }
}
