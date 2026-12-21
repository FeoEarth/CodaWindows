// SPDX-License-Identifier: AGPL-3.0-or-later
// Swift path reader adapted from FeoEarth/CodaAndroid PlatformGlyph.kt.
package coda.ui

import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.*
import androidx.compose.ui.unit.dp
import coda.lyrics.FastLruCache
import coda.plugins.MAX_PLATFORM_GLYPH_LENGTH
import org.jetbrains.skia.Region

internal object PluginDrawing {
    private const val MaxCommands = 512
    private const val MaxContours = 64
    private class Parsed(val vector: ImageVector?)
    private val drawings = FastLruCache<String,Parsed>(64)

    fun parse(glyph: String): ImageVector? {
        if (glyph.length !in 1..MAX_PLATFORM_GLYPH_LENGTH || glyph.none(Char::isWhitespace)) return null
        val text = glyph.trim()
        return drawings.getOrPut(text) { Parsed(draw(text)) }.vector
    }

    private fun draw(text: String): ImageVector? {
        val nodes = swiftPath(text) ?: return null
        // A diagonal or a contour surrounding the viewport may have valid
        // bounds but no ink. Check the actual nonzero fill on a 4x grid.
        val path = nodes.toPath().apply { transform(Matrix().apply { scale(4f,4f) }) }
        Region().use { clip ->
            clip.setRect(0,0,96,96)
            Region().use { ink -> if (!ink.setPath(path.asSkiaPath(),clip)) return null }
        }
        return ImageVector.Builder("Plugin",24.dp,24.dp,24f,24f).apply {
            addPath(nodes,fill = SolidColor(Color.Black))
        }.build()
    }
    private val whitespace = Regex("\\s+")
    private val number = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?""")

    // Absolute coordinates precede each command. Never feed untrusted text into an SVG parser.
    private fun swiftPath(glyph: String): List<PathNode>? {
        val points = FloatArray(6)
        val nodes = ArrayList<PathNode>()
        var count = 0
        var contours = 0
        for (token in glyph.splitToSequence(whitespace)) {
            if (nodes.size >= MaxCommands || token.length > 24) return null
            if (number.matches(token)) {
                val value = token.toFloatOrNull() ?: return null
                if (count == points.size || !value.isFinite() || value !in -96f..96f) return null
                points[count++] = value
                continue
            }
            if (token != "m" && (nodes.isEmpty() || nodes.last() == PathNode.Close)) return null
            nodes += when {
                token == "m" && count == 2 && ++contours <= MaxContours -> PathNode.MoveTo(points[0], points[1])
                token == "l" && count == 2 -> PathNode.LineTo(points[0], points[1])
                token == "q" && count == 4 -> PathNode.QuadTo(points[0], points[1], points[2], points[3])
                token == "c" && count == 6 -> PathNode.CurveTo(points[0], points[1], points[2], points[3], points[4], points[5])
                token == "h" && count == 0 && nodes.last() !is PathNode.MoveTo -> PathNode.Close
                else -> return null
            }
            count = 0
        }
        if (count != 0 || nodes.lastOrNull() is PathNode.MoveTo) return null
        return nodes
    }
}
