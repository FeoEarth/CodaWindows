// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid PlatformMarks.kt and PlatformStyle.kt.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coda.core.*
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

internal class PlatformSymbol(val vector: ImageVector?, val letter: String?, val brand: Color)

internal object PlatformMarks {
    // One visible grapheme, including a combining accent or a supplementary
    // character. Don't render a lone surrogate, invisible control or bidi mark.
    private fun initial(text: String): String? {
        val name = text.trimStart().take(17)
        if (name.isEmpty()) return null
        val first = name.codePointAt(0)
        if (Character.isISOControl(first) || Character.getType(first) in invisible) return null
        val end = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(name) }.next()
        if (end !in 1..16) return null
        return Normalizer.normalize(name.substring(0,end),Normalizer.Form.NFC)
    }

    private val invisible = setOf(Character.FORMAT.toInt(),Character.SURROGATE.toInt(),
        Character.NON_SPACING_MARK.toInt(),Character.UNASSIGNED.toInt())

    fun resolve(id: String, source: ExtensionSource?, name: String): PlatformSymbol {
        if (id == "local" || id == "unknown") return PlatformSymbol(R.MusicNote,null,Color.Unspecified)
        val label = source?.shortName?.ifBlank { null } ?: name
        val preset = PlatformPresets.resolve(id,source?.singleSourcePlugin,
            source?.names.orEmpty().ifEmpty { setOf(name,label) })
        val glyph = source?.glyph?.trim()
        val vector = glyph?.let(PluginDrawing::parse) ?: preset?.vector
        val letter = if (vector != null) null else glyph?.takeIf { it.length in 1..16 }
            ?.let { initial(it)?.takeIf { first -> first == Normalizer.normalize(it,Normalizer.Form.NFC) } }
            ?: initial(label) ?: "?"
        val brand = source.paletteColor(0,preset?.brand ?: Color.Unspecified)
        return PlatformSymbol(vector,letter,brand)
    }
}

internal fun ExtensionSource?.paletteColor(index: Int, fallback: Color): Color =
    this?.palette?.getOrNull(index)?.removePrefix("#")?.toIntOrNull(16)?.let {
        Color(it or 0xff000000.toInt())
    } ?: fallback

// Adjust only as far as necessary to reach 3:1 against the actual tile.
internal fun readablePlatformTint(brand: Color, background: Color): Color {
    val surface = background.luminance() + .05f
    fun readable(color: Color): Boolean {
        val ink = color.luminance() + .05f
        return maxOf(ink,surface) >= 3f * minOf(ink,surface)
    }
    if (readable(brand)) return brand
    val target = if (surface / .05f > 1.05f / surface) Color.Black else Color.White
    var low = 0f
    var high = 1f
    repeat(7) {
        val fraction = (low + high) / 2
        if (readable(lerp(brand,target,fraction))) high = fraction else low = fraction
    }
    return lerp(brand,target,high)
}

@Composable
internal fun PluginIcon(plugin: Extension, size: Int = 32) {
    val source = plugin.details?.sources?.values?.singleOrNull()
    Mark(source?.id.orEmpty(),source,source?.name ?: plugin.name,size,Color.Unspecified,tile = true,lx = plugin.lx)
}

// An index entry has no approved package assets. Use only built-in art
// and the public label until the user has installed a package.
@Composable
internal fun OfferMark(offer: Offer) {
    Mark(offer.id,null,reviewLabel(offer.title),30,Color.Unspecified,tile = true)
}

@Composable
internal fun SourceMark(source: ExtensionSource?, fallback: String, size: Int) {
    Mark(source?.id.orEmpty(),source,source?.name ?: fallback,size,Color.Unspecified,tile = true)
}

// Keep only the current owner per source. A stale page can outlive a
// reinstall, and disabled packages can still declare the same source ID.
internal data class ActiveMark(val plugin: String, val installation: String, val source: ExtensionSource)

internal fun PlatformState.activeMarks(): Map<String, ActiveMark> {
    val owners = plugins.associateBy { it.id }
    return buildMap {
        for (provider in sources) {
            val plugin = owners[provider.pluginId] ?: continue
            if (!plugin.enabled || plugin.modes[provider.id] == "Disabled") continue
            val details = plugin.details?.takeIf { it.approved } ?: continue
            val mark = details.sources[provider.id] ?: continue
            put(provider.id,ActiveMark(plugin.id,provider.installation,mark))
        }
    }
}

internal fun Map<String, ActiveMark>.declaration(provider: Source): ExtensionSource? =
    get(provider.id)?.takeIf { it.plugin == provider.pluginId && it.installation == provider.installation }?.source

@Composable
internal fun Session.PlatformMark(provider: Source, size: Int, tint: Color = Color.Unspecified) {
    Mark(provider.id,platformMarks.declaration(provider),provider.name,size,tint,tile = false)
}

@Composable
internal fun Session.ChoiceMark(provider: Source, background: Color = colors.surface) {
    Mark(provider.id,platformMarks.declaration(provider),provider.name,17,Color.Unspecified,tile = false,
        surface = background,decorative = true)
}

@Composable
private fun Mark(id: String, source: ExtensionSource?, label: String, size: Int, tint: Color, tile: Boolean,
                 lx: Boolean = false, surface: Color = colors.surface, decorative: Boolean = tile) {
    val image = source?.asset?.let { PlatformMarkImages.rememberImage(it) }
    val symbol = remember(id,source,label,lx) {
        if (lx) PlatformSymbol(R.AudioFile,null,Color.Unspecified) else PlatformMarks.resolve(id,source,label)
    }
    val brand = symbol.brand.takeOrElse { if (tile) colors.primary else LocalContentColor.current }
    val background = if (tile) brand.copy(alpha = .1f).compositeOver(surface) else surface
    val ink = remember(tint,brand,background) { tint.takeOrElse { readablePlatformTint(brand,background) } }
    val frame = Modifier.size(size.dp).clearAndSetSemantics { if (!decorative) contentDescription = label }
        .then(if (tile) Modifier.clip(small).background(background) else Modifier)
    val side = when {
        lx -> size * .66f
        tile && size > 20 -> size * .82f
        else -> size.toFloat()
    }
    Box(frame,Alignment.Center) {
        when {
            image != null -> Image(image.bitmap,null,Modifier.fillMaxSize(),filterQuality = FilterQuality.Medium,
                colorFilter = if (image.tintable) ColorFilter.tint(ink) else null,
                alpha = if (image.tintable) 1f else ink.alpha)
            symbol.vector != null -> Icon(symbol.vector,null,Modifier.size(side.dp),ink)
            else -> Box(Modifier.size(side.dp).padding((side * .06f).dp)
                .border((side * .075f).dp,ink,CircleShape),Alignment.Center) {
                Line(symbol.letter.orEmpty(),size = (side / 2).toInt(),color = ink,weight = FontWeight.Bold)
            }
        }
    }
}
