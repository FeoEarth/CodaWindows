// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.*
import coda.plugins.*
import java.nio.file.Files
import kotlin.test.*

class LxRegistryUpdateTest {
    private val folder = Files.createTempDirectory("lx-原址").toFile()
    private val address = "https://example.org/source.js"
    private val song = Song("kw","one","测试曲")
    private fun script(version:Int) = """
        // @name Offline
        // @version $version
        lx.on('request', async () => 'https://example.org/$version');
        lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}});
    """.trimIndent()
    @AfterTest fun clean() { folder.deleteRecursively() }

    @Test fun fullRegistryCanReviewReloadAndUpgradeWithoutDroppingThePreviousSource() {
        val store = folder.resolve("full")
        val slots = CustomSourceScript.MAX_SAVED
        val selection = LxRegistry(store) { LxChoice(setOf("example.org"),true) }.use { lx ->
            for (i in 1..slots) lx.install(script(i),address)
            val id = lx.list().single { it.version == "1" }.id
            val selected = Selection("128k",id)
            val extra = assertFailsWith<LxInstallFailure> { lx.install(script(100)) }
            assertEquals(LxIssue.Full,extra.issue)
            for (i in 1..slots) lx.install(script(i),address)
            lx.review(id)
            val original = lx.binding(id)
            assertFails { lx.update(id) { "throw Error('invalid')" } }
            assertEquals(original,lx.binding(id))
            assertEquals("https://example.org/1",lx.resolve(song,selected))
            assertTrue(lx.update(id) { script(100) })
            assertEquals("https://example.org/100",lx.resolve(song,selected))
            assertEquals(slots,store.listFiles()!!.size)
            selected
        }
        LxRegistry(store) { error("no fresh approval") }.use { lx ->
            lx.restore()
            assertEquals(slots,lx.list().count { it.enabled && it.error == null })
            assertEquals("https://example.org/100",lx.resolve(song,selection))
        }
    }

    @Test fun replacementMustPassReviewAndActivationBeforeReplacingOldSlot() {
        var consenting = true
        val store = folder.resolve("scripts")
        val id = LxRegistry(store) { review ->
            assertEquals("https://example.org",review.origin)
            check(consenting)
            LxChoice(setOf("example.org"), true)
        }.use { lx ->
            lx.install(script(1),address)
            val row = lx.list().single()
            val key = row.id
            val selection = Selection("128k",key)
            assertTrue(row.updateable)
            val initial = lx.binding(key)
            assertEquals("https://example.org/1",lx.resolve(song,selection))
            consenting = false
            assertFails { lx.update(key) { script(2) } }
            consenting = true
            assertFails { lx.update(key) { "throw Error('invalid')" } }
            assertFalse(lx.update(key) { script(1) })
            assertEquals(initial,lx.binding(key))
            assertEquals("https://example.org/1",lx.resolve(song,selection))
            assertTrue(lx.update(key) { assertEquals(address,it); script(2) })
            assertNotEquals(initial,lx.binding(key))
            assertEquals("https://example.org/2",lx.resolve(song,selection))
            assertEquals(1,store.listFiles()!!.size)
            key
        }
        LxRegistry(store) { LxChoice(setOf("example.org"), true) }.use { lx ->
            lx.restore()
            assertTrue(lx.list().single().updateable)
            assertEquals("https://example.org/2",lx.resolve(song,Selection("128k",id)))
            lx.enable(id,false)
            lx.update(id) { script(3) }
            assertFalse(lx.list().single().enabled)
            assertFails { lx.binding(id) }
            lx.enable(id,true)
            assertEquals("https://example.org/3",lx.resolve(song,Selection("128k",id)))
            lx.revoke(id)
            assertFalse(lx.list().single().updateable)
            assertFails { lx.update(id) { script(4) } }
        }
    }

    @Test fun automaticMatchingRequiresConsentBoundToTheReviewedScript() {
        val store = folder.resolve("opt-in")
        var grant = false
        val selection = LxRegistry(store) { review ->
            assertFalse(review.automatic)
            LxChoice(setOf("example.org"), true, grant)
        }.use { lx ->
            lx.install(script(1), address)
            val selected = lx.tiers(song).single().selection
            assertTrue(lx.automaticTiers(song).isEmpty())
            assertFails { lx.resolve(song, selected, automatic = true) }
            assertEquals("https://example.org/1", lx.resolve(song, selected))
            grant = true
            lx.review(selected.provider)
            assertEquals(selected, lx.automaticTiers(song).single().selection)
            assertTrue(lx.automaticTiers(song.copy(kind = "cloud")).isEmpty())
            selected
        }
        LxRegistry(store) { review ->
            assertFalse(review.automatic)
            LxChoice(setOf("example.org"), true)
        }.use { lx ->
            lx.restore()
            assertEquals("https://example.org/1", lx.resolve(song, selection, automatic = true))
            lx.update(selection.provider) { script(2) }
            assertTrue(lx.automaticTiers(song).isEmpty())
            assertFails { lx.resolve(song, selection, automatic = true) }
            lx.revoke(selection.provider)
            assertTrue(lx.tiers(song).isEmpty())
            assertFalse(lx.list().single().lxAutomatic)
        }
    }

    @Test fun onlyReviewedCanonicalPublicScriptOriginsCanBeReused() {
        var response = script(1)
        val packages = PluginPackages(folder,cipher=PluginCipher(ByteArray(32))) { _,_ -> response.byteInputStream() }
        assertEquals(address,(packages.inspectUrl(address) as PluginImport.Lx).origin)
        assertNull((packages.inspectUrl("$address?token=secret") as PluginImport.Lx).origin)
        assertNull((packages.inspectUrl("$address#private") as PluginImport.Lx).origin)
        assertNull((packages.inspect(response.byteInputStream(),address) as PluginImport.Lx).origin)
        assertEquals(response,packages.refreshLx(address))
        assertFails { packages.refreshLx("$address?token=secret") }
        assertFails { packages.refreshLx("https://192.168.1.2/") }
        response = """{"plugins":[]}"""
        assertFails { packages.refreshLx(address) }
        LxRegistry(folder.resolve("local")) { LxChoice(setOf("example.org"), false) }.use { lx ->
            lx.install(script(1),address)
            assertFalse(lx.list().single().updateable)
        }
    }
}
