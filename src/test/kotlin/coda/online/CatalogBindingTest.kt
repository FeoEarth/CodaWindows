// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.*
import coda.plugins.PluginFailure
import kotlinx.coroutines.runBlocking
import coda.library.fromDisk
import coda.library.toDisk
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.*

class CatalogBindingTest {
    private val response = JSONObject("""{"id":"track","title":"Song","installation":"pretend","_installation":"pretend",
        "data":{"opaque":"owner-only"},"coverUrl":"https://cdn.example.org/owner.jpg"}""")
    private val song = response.song("radio","alice","original")

    @Test fun staticShelvesRequireCallableSectionItemsAndFilterGuestCatalogs() {
        val fields = JSONObject("""{"explore@1":{"shelves":[{"id":"mix","title":"推荐歌单","tier":"recommended"},
            {"id":"mix","title":"duplicate"},{"id":"private","title":"For you","requiresLogin":true},
            {"title":"missing id"},{"id":"","title":"blank"},{"id":"x"},false]}}""")
        assertEquals(listOf("mix"),fields.exploreShelves().map { it.id })
        assertEquals(listOf("mix","private"),fields.exploreShelves(true).map { it.id })
        val source = Source("radio","Radio","radio", emptySet(),shelves = fields.exploreShelves())
        assertFalse(source.canBrowseShelves)
        assertTrue(source.copy(members = setOf("getSectionItems")).canBrowseShelves)
        assertTrue(source.copy(members = setOf("getShelves","getSectionItems"),shelves = emptyList()).canBrowseShelves)
    }

    @Test fun publicShelfPreviewOnlyRecoversFromAnActualBusinessRefusal() = runBlocking {
        val shelf = ExploreShelf("mix","推荐歌单","recommended")
        val source = Source("radio","Radio","radio",setOf("getSectionItems"),shelves = listOf(shelf))
        val refused = PluginFailure("rejected","private",responseStatus = 200)
        val item = response.entry("radio","alice",Category.PLAYLIST,"original")
        val preview = source.recommendedPreview(refused) {
            assertEquals("mix",it)
            Page(entries = listOf(item),more = true)
        }
        assertFalse(preview.more)
        assertContains(preview.description,"探索")
        assertFalse(preview.description.contains("private"))
        assertEquals(item,preview.entries.single())
        assertSame(refused,assertFails { source.recommendedPreview(refused) { Page() } })
        for (failure in listOf(PluginFailure("rejected","",responseStatus = 403),
            PluginFailure("rejected","",JSONObject().put("status",200)),
            PluginFailure("auth-required","",responseStatus = 200),PluginFailure("rate-limited","",responseStatus = 200),
            PluginFailure("permission-denied","",responseStatus = 200))) {
            assertSame(failure,assertFails { source.recommendedPreview(failure) { error("unexpected retry") } })
        }
        for (unavailable in listOf(source.copy(matchOnly = true),source.copy(shelves = emptyList()),
            source.copy(members = emptySet()),source.copy(shelves = listOf(shelf.copy(tier = "curated"))))) {
            assertSame(refused,assertFails { unavailable.recommendedPreview(refused) { error("unavailable shelf") } })
        }
    }

    @Test fun metadataCannotClaimAnotherHostInstallation() {
        assertEquals("original",song.installation)
        val request = song.wire()
        assertFalse("pretend" in request.toString())
        assertFalse(song.installation in request.toString())
        assertFails { validateCatalogPayload(request,"radio","alice","pretend") }
        assertFails { validateCatalogPayload(request,"different","alice","original") }
        assertFails { validateCatalogPayload(request,"radio","bob","original") }
        validateCatalogPayload(request,"radio","alice","original")
        assertEquals("owner-only",request.getJSONObject("data").getString("opaque"))
        val restored = song.toDisk().fromDisk()
        assertEquals("original",restored.installation)
        assertFails { validateCatalogPayload(restored.wire(),"radio","alice","replacement") }
    }

    @Test fun arraysReportsAndNestedSceneRequestsKeepTheBinding() {
        val playlist = response.entry("radio","alice",Category.PLAYLIST,"original")
        val nested = listOf(JSONArray(listOf(song.wire())),JSONObject().put("song",song.wire()),
            JSONObject().put("scene",playlist.wire()),JSONArray().put(playlist.wire()))
        for (item in nested) {
            val args = JSONArray().put(item)
            assertFails { validateCatalogPayload(args,"radio","alice","replacement") }
            validateCatalogPayload(args,"radio","alice","original")
        }
        val page = homeFeedPage("radio","alice",emptyList(),
            JSONObject().put("playlists",JSONArray().put(response)).put("songs",JSONArray().put(response)),
            installation = "original")
        assertEquals("original",page.entries.single().installation)
        assertEquals("original",page.songs.single().installation)
    }

    @Test fun unboundLibraryItemsNeverReturnOpaqueFieldsOrAddresses() {
        val old = song.copy(installation = "")
        val request = old.wire()
        validateCatalogPayload(request,"radio","alice","replacement")
        assertEquals(old.id, request.getString("id"))
        assertFalse("owner-only" in request.toString())
        assertFalse("https:" in request.toString())
        assertFails { validateCatalogPayload(old.copy(kind = "cloud").wire(),"radio","alice","replacement") }
        assertFails { validateCatalogPayload(old.copy(raw = """{"_drive":42}""").wire(),"radio","alice","replacement") }
        val local = Song("local","song","Local",cover = "C:/cover.jpg",path = "C:/song.flac")
        assertEquals(local,local.toDisk().fromDisk())
    }
}
