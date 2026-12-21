// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.plugins.PluginHealth
import coda.ui.LogFilter
import coda.ui.LogView
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipFile
import kotlin.test.*

class DiagnosticPolicyTest {
    private val folder = Files.createTempDirectory("diagnostics-test").toFile()
    private var time = System.currentTimeMillis()
    private fun open() = Diagnostics(folder) { time }
    @AfterTest fun clean() { folder.deleteRecursively() }

    @Test fun detailedModeHonorsThePreviousModeAndDeadlineAcrossRestarts() {
        open().use { log ->
            assertEquals(LogConfig(), log.config)
            log.record("plugins.dispatch", debug = true)
            log.setMode(LogMode.ERRORS)
            log.event("startup")
            log.event("plugins.timeout")
            log.setMode(LogMode.DETAILED)
            assertEquals(time + 900_000, log.config.untilMs)
            log.record("plugins.dispatch", debug = true)
            log.setMode(LogMode.DETAILED, 5)
            assertEquals(LogMode.ERRORS, log.config.previous)
        }
        time += 299_999
        open().use { log ->
            assertTrue(log.detailed)
            time++
            assertFalse(log.observing)
            log.event("playback.started")
            log.record("plugins.session", debug = true)
            log.event("playback.error")
            assertEquals(listOf(LogLevel.ERROR, LogLevel.DEBUG, LogLevel.ERROR), log.snapshot().entries.map { it.level })
        }
        open().use { log ->
            assertEquals(LogMode.ERRORS, log.config.mode)
            log.setMode(LogMode.DETAILED, 0)
            time += 3_600_000
            assertTrue(log.detailed)
        }
    }

    @Test fun offPreservesHistoryAndPreventsNewEventsEnvironmentAndExitMarkers() {
        open().use { log ->
            log.beginSession()
            log.event("startup")
            val before = log.snapshot()
            log.setMode(LogMode.OFF)
            assertFalse(before.valid())
            assertFalse(folder.resolve("log-session.active").exists())
            assertEquals(42, log.measure("library.scan") { 42 })
            log.event("uncaught", Exception("private"))
            assertEquals(listOf("startup"), log.snapshot().entries.map { it.name })
            val zip = folder.resolve("history.zip")
            log.export(zip)
            ZipFile(zip).use { reader ->
                val text = reader.getInputStream(reader.getEntry("environment.txt")).reader().readText()
                assertFalse("os.name" in text)
            }
        }
        open().use { log ->
            assertFalse(log.observing)
            log.beginSession()
            log.setMode(LogMode.DETAILED, 5)
            time += 300_000
            log.event("plugins.call.failed")
            assertEquals(LogMode.OFF, log.config.mode)
            assertEquals(1, log.snapshot().entries.size)
            assertFailsWith<IllegalArgumentException> { log.export(folder.resolve("log-settings.json")) }
        }
    }

    @Test fun readsLegacyEventsWithRetentionAndOnlyExportsMatchingPages() {
        val file = folder.resolve("logs/coda.log")
        file.parentFile.mkdirs()
        file.writeText(listOf(-8, -7, -4, -3, -1).joinToString("") { days ->
            "${Instant.ofEpochMilli(time + days * 86_400_000L)}  library.scan\n"
        })
        open().use { log ->
            assertEquals(4, log.snapshot().entries.size)
            log.record("plugins.call.completed", operation = 42, span = 1, pluginId = "qq", member = "searchSongs")
            log.record("plugins.dispatch.failed", operation = 42, span = 2, parent = 1, pluginId = "qq", member = "searchSongs")
            val predicate = LogFilter(pluginId = "qq").predicate(log.session, Instant.now())
            val page = log.snapshot(0, 1, predicate)
            assertTrue(page.more)
            val event = page.entries.single()
            assertEquals(2, event.span)
            assertEquals(1, event.parent)
            assertEquals("searchSongs", event.member)
            assertEquals(listOf(event), LogFilter(view = LogView.ERRORS).select(log.snapshot().entries, log.session, Instant.now()))
            assertFalse(log.snapshot(1, 1, predicate).more)
            val file = folder.resolve("filtered.txt")
            log.export(file, format = LogFormat.TXT, matches = predicate)
            assertFalse(file.readText().contains("library.scan"))
            assertEquals(2, file.readLines().count { "plugin=qq" in it })
            log.setLimits(1, 1, 64)
            assertEquals(3, log.snapshot().entries.size)
            log.clear()
            assertFalse(page.valid())
            assertTrue(log.snapshot().entries.isEmpty())
        }
    }

    @Test fun metadataAndAbnormalExitAreBoundedAndSafe() {
        folder.resolve("log-session.active").createNewFile()
        time = System.currentTimeMillis()
        open().use { log ->
            log.beginSession()
            log.beginSession()
            log.record("login.sms", pluginId = "token-private", member = "https://example.test")
            val rows = log.snapshot().entries
            assertEquals(2, rows.size)
            assertEquals("application.previous.unclean", rows.last().name)
            assertEquals(LogLevel.ERROR, rows.last().level)
            assertNull(rows.first().pluginId)
            assertNull(rows.first().member)
            assertFalse(log.read().any { "private" in it || "https" in it })
        }
        assertFalse(folder.resolve("log-session.active").exists())
    }

    @Test fun disablingLogsDoesNotDisablePluginFailureHandling() {
        open().use { log ->
            val health = PluginHealth()
            health.diagnostics = log
            log.setMode(LogMode.OFF)
            repeat(3) { health.terminal("qq", "runtime_lost") }
            assertTrue(health.paused("qq"))
            assertTrue(health.entries("qq").isEmpty())
        }
    }

    @Test fun damagedSettingsRestoreStandardLoggingInsteadOfDisablingIt() {
        val file = folder.resolve("log-settings.json")
        file.writeText("{corrupt")
        open().use { log ->
            assertEquals(LogMode.STANDARD, log.config.mode)
            assertEquals(LogMode.STANDARD, log.config.previous)
            assertTrue(log.observing)
        }
    }
}
