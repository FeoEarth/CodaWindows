// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Song
import coda.core.Source
import kotlin.test.*

class PlayerCommentsTest {
    private val source = Source("target","目标","plugin",setOf("searchSongs","getComments"),"account")
    private val original = Song("origin","1","离岸","甲 / 乙","海",120000,accountId = "me")
    private val matched = original.copy(sourceId = "target",id = "other",accountId = "account")

    @Test fun composingAndChangingSelectionNeverAuthorizeSending() {
        val draft = CommentDraft()
        draft.edit(androidx.compose.ui.text.input.TextFieldValue("hao", composition = androidx.compose.ui.text.TextRange(0, 3)))
        assertFalse(draft.canPost)
        draft.edit("好")
        assertTrue(draft.canPost)
        draft.edit("Cookie: sample=test")
        draft.edit(draft.value.copy(selection = androidx.compose.ui.text.TextRange(1)))
        assertFalse(draft.canPost)
        assertEquals("好", draft.text)
    }

    @Test fun rejectingAPasteNeitherStoresLoginDataNorPublishesAnOldDraft() {
        val draft = CommentDraft()
        assertFalse(draft.canPost)
        draft.edit("好听")
        assertTrue(draft.canPost)
        for (paste in listOf("Cookie: sample=example", "MUSIC_U=demo", """{"format":"coda-login"}""",
            "Authorization: Bearer demo", """{"credentials":{}}""")) {
            draft.edit(draft.text + paste)
            assertTrue(draft.blocked)
            assertFalse(draft.canPost)
            assertEquals("好听", draft.text)
        }
        draft.edit("好听！")
        assertTrue(draft.canPost)
        assertFalse(draft.blocked)
    }

    @Test fun onlyAnExhaustedEmptySearchMarksAPlatformAsMissing() {
        val result = coda.core.Page()
        assertTrue(result.missingRecording())
        assertFalse(result.copy(more = true).missingRecording())
        assertFalse(result.copy(songs = listOf(matched.copy(accountId = "stale"))).missingRecording())
        assertFalse(result.copy(songs = listOf(matched, matched.copy(id = "other"))).missingRecording())
    }

    @Test fun strongerRecordingIdentifierBeatsMetadataButEqualScoresRequireReview() {
        val first = original.copy(raw = """{"isrc":"US-A12-26-12345"}""")
        val exact = matched.copy(id = "exact", raw = """{"data":{"isrc":"USA122612345"}}""")
        assertEquals(exact, commentRecording(first, source, listOf(matched, exact)))
        assertNull(commentRecording(first, source, listOf(exact, exact.copy(id = "equal"))))
        assertEquals(matched, commentRecording(first, source, listOf(matched, exact.copy(installation = "old"))))
    }

    @Test fun onlyUniqueTargetRecordingInCurrentAccountIsUsable() {
        val stale = matched.copy(accountId = "stale")
        assertNull(commentRecording(original,source,listOf(original,stale)))
        assertEquals(matched,commentRecording(original,source,listOf(original,stale,matched)))
        assertNull(commentRecording(original,source,listOf(matched,matched.copy(id = "second"))))
        assertNull(commentRecording(original,source,listOf(matched.copy(title = "离岸 (Live)"))))
    }

    @Test fun directCommentsUseTheOriginalOnlyForTheSameAccount() {
        assertSame(matched,commentRecording(matched,source,emptyList()))
        assertNull(commentRecording(matched,source.copy(account = null),listOf(matched)))
        assertNull(commentRecording(original.copy(kind = "cloud"),source,listOf(matched)))
        assertNull(commentRecording(original.copy(path = "private.flac"),source,listOf(matched)))
    }
}
