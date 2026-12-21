// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Song
import coda.core.Source
import kotlin.test.*

class CloudLibraryTest {
    private val source = Source("test", "Test", "plugin", setOf("getCloudTracks","deleteCloudTrack"),
        account = "alice", installation = "original")
    private val item = Song("test","1","Song", accountId = "alice", installation = "original",
        kind = "cloud",raw = """{"_drive":"file-1"}""")

    @Test fun deletionIsAvailableOnlyInTheMatchingDriveAndItsOwnDetailPage() {
        val all = Route(Page.Cloud)
        assertTrue(all.canDeleteCloudSong(source,item))
        assertTrue(all.canDeleteCloudSong(source,item.copy(raw = """{"_drive":123}""")))
        all.filter = "other"
        assertFalse(all.canDeleteCloudSong(source,item))
        all.filter = "test"
        assertTrue(all.canDeleteCloudSong(source,item))
        assertTrue(Route(Page.Detail,"test",member = "getCloudTracks").canDeleteCloudSong(source,item))
        assertFalse(Route(Page.Detail,"other",member = "getCloudTracks").canDeleteCloudSong(source,item))
        assertFalse(Route(Page.Detail,"test",member = "getLikedSongs").canDeleteCloudSong(source,item))
        assertFalse(Route(Page.History).canDeleteCloudSong(source,item))
    }

    @Test fun deletionNeedsTheDriveHandleAndTheSameAccountAndInstallation() {
        val drive = Route(Page.Cloud)
        for (raw in listOf(null,"{}","broken","""{"_drive":null}""","""{"_drive":[]}""",
            """{"_drive":" "}""","""{"_drive":false}""")) {
            assertFalse(drive.canDeleteCloudSong(source,item.copy(raw = raw)))
        }
        assertFalse(drive.canDeleteCloudSong(source,item.copy(kind = "song")))
        assertFalse(drive.canDeleteCloudSong(source,item.copy(sourceId = "other")))
        assertFalse(drive.canDeleteCloudSong(source.copy(installation = "new"),item))
        assertFalse(drive.canDeleteCloudSong(source.copy(account = "bob"),item))
        assertFalse(drive.canDeleteCloudSong(source.copy(members = setOf("getCloudTracks")),item))
        assertFalse(drive.canDeleteCloudSong(source.copy(problem = "disabled"),item))
    }
}
