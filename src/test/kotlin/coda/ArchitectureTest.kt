// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.core.Song
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Path
import java.util.spi.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class ArchitectureTest {
    @Test fun compiledFeaturesStayAcyclicAndUiUsesContracts() {
        // Check the emitted references, including signatures, type checks and fully qualified calls.
        val classes =
            Path.of(
                Song::class.java.protectionDomain.codeSource.location
                    .toURI(),
            )
        val jdeps = ToolProvider.findFirst("jdeps").orElseThrow { error("Run tests with a full JDK") }
        val output = StringWriter()
        val errors = StringWriter()
        val status =
            jdeps.run(
                PrintWriter(output),
                PrintWriter(errors),
                "--ignore-missing-deps",
                "-filter:package",
                "-verbose:class",
                "-e",
                """coda\..*""",
                classes.toString(),
            )
        assertEquals(0, status, errors.toString())
        val implementations =
            setOf(
                "coda.Client",
                "coda.library.DesktopLibrary",
                "coda.playback.DesktopPlayer",
                "coda.online.Platforms",
                "coda.lyrics.TranscriptStore",
            )
        val edges = mutableMapOf<String, MutableSet<String>>()
        val reference = Regex("""^\s*(coda\.\S+)\s+->\s+(coda\.\S+)""")
        for (line in output.toString().lineSequence()) {
            val (from, to) = reference.find(line)?.destructured ?: continue
            val source = feature(from)
            val target = feature(to)
            if (source == target) continue
            if (source == "core") fail("Core depends on application code: $from -> $to")
            if (source == "ui" && to.substringBefore('$') in implementations) {
                fail("Use a feature contract in the UI: $from -> $to")
            }
            // Top-level coda classes wire the application and supply shared diagnostics.
            if (source != null && target != null) {
                edges.getOrPut(source) { sortedSetOf() }.add(target)
            }
        }
        assertTrue("core" in edges["ui"].orEmpty(), "Missing UI references in jdeps output for $classes")
        val visited = mutableSetOf<String>()
        val path = mutableListOf<String>()

        fun visit(feature: String) {
            val index = path.indexOf(feature)
            if (index >= 0) fail("Package cycle: " + (path.drop(index) + feature).joinToString(" -> "))
            if (!visited.add(feature)) return
            path.add(feature)
            edges[feature]?.forEach(::visit)
            path.removeLast()
        }
        edges.keys.forEach(::visit)
    }

    private fun feature(name: String): String? =
        name.removePrefix("coda.").substringBefore('.', missingDelimiterValue = "").ifEmpty { null }
}
