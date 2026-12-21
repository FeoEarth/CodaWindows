// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Comment
import coda.core.Page as CommentPage
import coda.core.Song
import coda.core.Source
import kotlin.test.*

class PlayerColumnStateTest {
    private fun page(vararg ids: String) = CommentPage(
        comments = ids.map { Comment(it,"听众","内容",0,false) }, more = true
    )

    @Test fun pageOverlapDoesNotDuplicateRowsOrShiftTheServerOffset() {
        val first = CommentThread().append(page("a","a","b"))
        val next = first.append(page("b","c"))
        assertEquals(listOf("a","b","c"),next.rows.map { it.id })
        assertEquals(5,next.offset)
        assertTrue(next.more)
        assertFalse(next.append(page("b","c")).more)
        assertFalse(next.append(page()).more)
        assertFalse(next.append(page("d").copy(more = false)).more)
    }

    @Test fun likeOnSecondPagePreservesPositionAndSubsequentPagesKeepTheNewState() {
        val first = page(*(1..20).map { it.toString() }.toTypedArray())
        val second = page(*(21..40).map { it.toString() }.toTypedArray())
        val loaded = CommentThread().append(first).append(second)
        val liked = loaded.setLiked("31",true)
        assertEquals(loaded.rows.map { it.id },liked.rows.map { it.id })
        assertEquals(40,liked.offset)
        assertTrue(liked.more)
        assertTrue(liked.rows[30].liked)
        assertEquals(1,liked.rows[30].likes)
        assertSame(liked,liked.setLiked("31",true))
        assertEquals(loaded,liked.setLiked("31",false))
        val next = liked.append(page("31","41"))
        assertEquals(liked.rows[30],next.rows[30])
        assertEquals(42,next.offset)
    }

    @Test fun deletionOnlyDecrementsRawOffsetOnceEvenWithOverlap() {
        val thread = CommentThread().append(page("a","b")).append(page("b","c","d"))
        val remaining = thread.remove("c")
        assertEquals(listOf("a","b","d"),remaining.rows.map { it.id })
        assertEquals(4,remaining.offset)
        assertTrue(remaining.more)
        assertSame(remaining,remaining.remove("c"))
        assertSame(remaining,remaining.setLiked("c",true))
        assertEquals(5,remaining.append(page("e")).offset)
    }

    @Test fun unlikeCannotUnderflowInconsistentProviderCount() {
        val row = Comment("a","听众","评论",0,true)
        val result = CommentThread(listOf(row),1).setLiked("a",false)
        assertEquals(row.copy(liked = false),result.rows.single())
    }

    @Test fun reinstalledPluginCannotReuseAnOldThreadOrFavoriteTarget() {
        val provider = Source("source","平台","plugin",setOf("getComments"),"me",installation = "fresh")
        val stale = Song("source","1","曲目","歌手",accountId = "me",installation = "old")
        val current = stale.copy(installation = "fresh")
        assertFalse(stale.belongsTo(provider))
        assertNull(commentRecording(stale,provider,listOf(stale)))
        assertTrue(current.belongsTo(provider))
        assertFalse(current.copy(accountId = "other").belongsTo(provider))
        assertSame(current,commentRecording(current,provider,emptyList()))
    }
}
