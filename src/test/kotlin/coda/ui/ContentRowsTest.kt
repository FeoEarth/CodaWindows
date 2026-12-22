// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Category
import coda.core.Entry
import coda.core.Song
import kotlin.math.roundToInt
import kotlin.test.*

class ContentRowsTest {
    @Test fun physicalSongColumnsNeverClipTheFinalDurationOrCreateAPhantomScrollbar() {
        assertEquals(351, songRailWidthPx(1102, 3, 1f))
        assertEquals(357, songRailWidthPx(1102, 1, 1f))
        for (scale in listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.25f, 2.75f)) {
            val gap = (24 * scale).roundToInt()
            for (width in (320 * scale).roundToInt()..(1440 * scale).roundToInt()) {
                val side = songRailWidthPx(width, 12, scale)
                assertTrue(side / scale >= 260f)
                val columns = ((width + gap) / (357 * scale + gap)).roundToInt().coerceAtLeast(1)
                val remainder = width - columns * side - (columns - 1) * gap
                assertTrue(remainder in 0 until columns, "scale=$scale width=$width remainder=$remainder")
            }
        }
    }

    @Test fun wholeSongColumnsFitSmallWindowsAndWideLayouts() {
        for (width in 528..1392) {
            val side = shelfWidth(width.toFloat(), 8, 360f, 620f, 14f)
            assertTrue(side in 260f..620f, "width=$width, side=$side")
            val columns = ((width + 14f) / (side + 14f)).roundToInt()
            assertEquals(width.toFloat(), columns * side + (columns - 1) * 14f, .01f)
        }
    }

    @Test fun sparseShelvesCapCoverSizeAndDenseShelvesKeepAspectRoom() {
        assertEquals(480f, shelfWidth(1392f, 1, 235f, 480f, 12f))
        assertEquals(168f, shelfWidth(528f, 5, 185f, 480f, 12f))
        assertEquals(258f, shelfWidth(528f, 2, 185f, 480f, 12f))
        assertTrue(shelfWidth(0f, 0, 185f, 480f, 12f) > 0)
    }

    @Test fun artworkKeepsProviderAndAccountContext() {
        val entry = Entry("src", Category.ARTIST, "a", "名字", cover = "picture", accountId = "user")
        val song = entry.artwork()
        assertEquals(entry.sourceId, song.sourceId)
        assertEquals(entry.accountId, song.accountId)
        assertEquals(entry.cover, song.cover)
        assertEquals("ARTIST", song.kind)
    }

    @Test fun pagingUsesTheMeasuredLastColumnAndAlsoFillsShortShelves() {
        assertTrue(nearShelfEnd(1, 0, 178, 760, 80))
        assertTrue(nearShelfEnd(6, 5, 840, 760, 80))
        assertFalse(nearShelfEnd(6, 5, 841, 760, 80))
        assertFalse(nearShelfEnd(6, 4, 670, 760, 80))
        assertFalse(nearShelfEnd(0, -1, 0, 760, 80))
        assertFalse(nearShelfEnd(1, 0, 0, 0, 80))
    }

    @Test fun catalogGridReservesBothFeedInsetsAndTheGapsBetweenCards() {
        for (width in 320..5120) for (side in listOf(128, 178)) {
            val columns = catalogColumns(width.toFloat(), side)
            val available = minOf(width, 1440) - if (width < 760) 32 else 48
            assertTrue(columns * (side + 16) - 16 <= available)
            assertTrue((columns + 1) * (side + 16) - 16 > available)
        }
        assertEquals(1, catalogColumns(0f))
    }

    @Test fun duplicateTrackKeysStayUniqueWhenARealKeyContainsTheOldSuffix() {
        val first = Song("local", "track", "曲")
        val copies = listOf(
            first,
            first,
            Song("local", "track#2", "另一首"),
            Song("local", "track", "账户", accountId = "#2"),
            Song(first.key + "#2", "x", "撞车"),
            Song("local", first.key + "#2", "编码"),
        )
        val keys = stableTrackKeys(copies)
        assertEquals(copies.size, keys.toSet().size)
        assertEquals(first.key, keys[0])
        assertEquals(duplicateTrackKey(first.key, 2), keys[1])
        assertTrue(keys[1].startsWith("#"))
        assertTrue(copies.drop(2).none { it.key.startsWith("#") })
    }

    @Test fun collectionRowKeysStayUniqueWhenSongKeysContainSeparators() {
        val songs = listOf(
            Song("a|b", "1", "左"),
            Song("c", "2", "右"),
            Song("a", "1", "左"),
            Song("b|c", "2", "右"),
        )
        val identities = stableTrackKeys(songs)
        val rows = (0 until 2).map { trackRowKey(identities, it, 2) }
        assertEquals(2, rows.toSet().size)
        assertEquals(trackRowKey(identities, 0, 1), identities[0])
    }

    @Test fun resizingReusesTheIndexAndKeepsDuplicateRowsDistinct() {
        val song = Song("local", "a", "曲")
        val rows = TrackRows(List(5) { song })
        val keys = rows.identities
        val wide = List(3) { trackRowKey(keys, it, 2) }
        assertEquals(3, wide.toSet().size)
        assertEquals(keys.last(), wide.last())
        assertSame(keys, rows.identities)
        assertEquals(keys, List(5) { trackRowKey(rows.identities, it, 1) })
        val changed = TrackRows(listOf(song, song.copy(id = "b")))
        assertNotEquals(wide.first(), trackRowKey(changed.identities, 0, 2))
    }

    @Test fun columnChangesPreserveTheSongAndAccountForHeaders() {
        val wide = CollectionLayout(1200f, split = true, compact = false)
        val small = CollectionLayout(550f, split = true, compact = true)
        val medium = CollectionLayout(940f, split = true, compact = false)
        assertEquals(7001, resizedTrackIndex(3500, 7000, wide, small))
        assertEquals(3500, resizedTrackIndex(7002, 7001, small, wide))
        assertEquals(7000, resizedTrackIndex(3500, 7000, wide, medium))
        // Preserve additional non-track rows such as the cloud drive controls.
        assertEquals(7004, resizedTrackIndex(3503, 7000, wide, small))
    }
}
