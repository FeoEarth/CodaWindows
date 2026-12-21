// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.RecordingArtist
import coda.core.RecordingCredits
import coda.core.Song
import kotlin.test.*

class RawAnalysisCacheTest {
    @Test fun creditsAndPrivacyDecisionsShareOneEntryLimitEvenOnReplacement() {
        val plain = AnalyzedRaw(false, "abc")
        val empty = AnalyzedRaw(false, "abc", RecordingCredits.Empty)
        val full = AnalyzedRaw(false, "abc", RecordingCredits(null, listOf("title"), emptyList()))
        val cache = RawAnalysisCache(maxEntries = 3)
        cache["a"] = plain
        cache["b"] = empty
        cache["c"] = plain
        assertSame(plain, cache["a"])
        repeat(8) { cache["a"] = full }
        assertNull(cache["b"])
        assertSame(plain, cache["c"])
        assertSame(full, cache["a"])
        cache["a"] = plain
        cache["b"] = plain
        assertSame(plain, cache["c"])
        cache.clear()
        cache["b"] = full
        cache["c"] = plain
        assertSame(full, cache["b"])
    }

    @Test fun creditStringsAndRepeatedSmallAliasesCountTowardTheSameBudget() {
        val credits = RecordingCredits("AAA111234567", listOf("album name"),
            listOf(RecordingArtist("performer", 23, List(20) { "" })))
        val full = AnalyzedRaw(false, "abc", credits)
        val plain = AnalyzedRaw(false, "abc")
        assertTrue(full.chars >= plain.chars + 20 + "AAA111234567".length + "album name".length + "performer".length)
        val cache = RawAnalysisCache(maxChars = full.chars + 2)
        cache["a"] = plain
        cache["b"] = full
        assertNull(cache["a"])
        assertSame(full, cache["b"])
        cache["b"] = plain
        cache["a"] = plain
        assertSame(plain, cache["a"])
        assertSame(plain, cache["b"])
    }

    @Test fun metadataOnlyReachesTheCreditReaderAfterEveryPrivacyCheck() {
        val row = Song("online", "credits", "title", raw = """{"data":{"id":"credits-test"}}""")
        val parse: (org.json.JSONObject) -> RecordingCredits = { error("must not read") }
        for (hidden in listOf(row.copy(kind = "cloud"), row.copy(path = "other"), row.copy(sourceId = "local"),
            row.copy(id = ""), row.copy(title = " "), row.copy(raw = "invalid"), row.copy(raw = "x".repeat(131_073)),
            row.copy(raw = """{"_drive":true}"""), row.copy(raw = """{"data":{"pc":false}}"""),
            row.copy(raw = """{"pluginData":{"privateCloud":true}}"""))) {
            assertNull(hidden.publicCredits(parse))
            assertFalse(hidden.publicRecording())
        }
        assertSame(RecordingCredits.Empty, row.copy(raw = null).publicCredits(parse))
        val clean = row.toDisk().getJSONObject("raw").toString()
        assertFailsWith<IllegalStateException> { row.publicCredits(parse) }
        assertEquals(clean, row.toDisk().getJSONObject("raw").toString())
        assertTrue(row.publicRecording())
    }

    @Test fun clearingDropsBothReferencesAndCharacterCost() {
        val cache = RawAnalysisCache(maxChars = 6)
        val record = AnalyzedRaw(false, "abc")
        cache["old"] = record
        cache.clear()
        cache["new"] = record
        assertNull(cache["old"])
        assertSame(record, cache["new"])
    }

    @Test fun originalAndCleanedTextShareTheBudgetInAccessOrder() {
        val cache = RawAnalysisCache(maxChars = 10)
        val record = AnalyzedRaw(false, "123")
        cache["aa"] = record
        cache["bb"] = record
        assertSame(record, cache["aa"])
        cache["cc"] = record
        assertNull(cache["bb"])
        assertSame(record, cache["aa"])
        assertSame(record, cache["cc"])
        cache["large"] = AnalyzedRaw(false, "12345")
        assertNull(cache["aa"])
        assertNull(cache["cc"])
    }

    @Test fun repeatedAnalysisDoesNotDoubleCountAndTinyEntriesStillHaveALimit() {
        val cache = RawAnalysisCache(maxChars = 8, maxEntries = 2)
        val record = AnalyzedRaw(true, null)
        cache["a"] = record
        repeat(10) { cache["b"] = AnalyzedRaw(false, "123456") }
        assertSame(record, cache["a"])
        cache["b"] = record
        cache["c"] = record
        assertNull(cache["a"])
        assertSame(record, cache["b"])
        assertSame(record, cache["c"])
    }
}
