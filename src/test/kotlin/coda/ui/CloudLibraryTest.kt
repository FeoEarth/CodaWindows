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

    @Test fun cloudPagesCanContainOnlyFilesAndRepeatedFirstPageCannotDuplicateRows() = kotlinx.coroutines.runBlocking<Unit> {
        val request = Request()
        val file = coda.core.CloudFile("test","alice","offline","one","original")
        val first = coda.core.Page(files = listOf(file), more = true, nextOffset = 2)
        request.loadPage { first }
        assertTrue(request.page.more)
        assertFailsWith<IllegalStateException> { request.loadPage { first } }
        request.loadPage { offset ->
            assertEquals(2,offset)
            coda.core.Page(songs = listOf(item),nextOffset = 3)
        }
        assertEquals(listOf(file),request.page.files)
        assertEquals(listOf(item),request.page.songs)
    }

    @Test fun iCloudRequiresAnAbsoluteRemoteFolder() {
        for (path in listOf("/", "/Documents", "/目录/子目录")) assertTrue(coda.cloud.validDrivePath(path))
        for (path in listOf("", "Documents", "\\Documents", "/a/../b", "/a//b")) assertFalse(coda.cloud.validDrivePath(path))
    }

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
