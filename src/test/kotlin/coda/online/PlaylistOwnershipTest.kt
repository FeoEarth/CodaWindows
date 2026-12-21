// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.Category
import coda.core.Entry
import org.json.JSONObject
import kotlin.test.*

class PlaylistOwnershipTest {
    @Test fun dedicatedAndForeignListsAreNeverWriteTargets() {
        val list = Entry("one",Category.PLAYLIST,"42","list",accountId = "007")
        assertFalse(list.editablePlaylist())
        val own = list.resolvedPlaylist(JSONObject("""{"playlist":{"id":"42","ownerId":"007"},"isOwned":true}"""))
        assertTrue(own.editablePlaylist())
        assertFalse(own.resolvedPlaylist(JSONObject().put("isOwned",false)).editablePlaylist())
        assertFalse(own.resolvedPlaylist(JSONObject("""{"playlist":{"isOwned":false}}""")).editablePlaylist())
        assertFalse(own.copy(accountId = "008").editablePlaylist())
        for (flag in listOf("isLiked","isSubscribed","isDaily"))
            assertFalse(own.resolvedPlaylist(JSONObject().put("playlist",JSONObject().put(flag,true))).editablePlaylist())
        assertFalse(own.resolvedPlaylist(JSONObject().put("isSubscribed",true)).editablePlaylist())
        assertFails { own.resolvedPlaylist(JSONObject("""{"playlist":{"id":"43"}}""")) }
    }
}
