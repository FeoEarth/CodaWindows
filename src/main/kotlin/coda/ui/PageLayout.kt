// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Measured in the client area after the system's per-monitor scaling. Keep a
// form narrower than the directory so labels and switches stay within reach.
internal enum class PageLayout(
    private val bodySize: Int, val formWidth: Dp, val directoryWidth: Dp, val inset: Int,
) {
    Standard(13, 808.dp, 808.dp, 20),
    Wide(14, 944.dp, 1280.dp, 24),
    Large(15, 1040.dp, 1408.dp, 24);

    val wide get() = this != Standard

    // Only the directory needs two short columns. Keep forms and the
    // type size at the current page layout, including at the default width.
    fun settingsWidth(available: Dp, fontScale: Float): Dp {
        val limit = if (wide) directoryWidth else Wide.directoryWidth
        val column = maxOf(560.dp, 440.dp * fontScale)
        return if (minOf(limit, available) >= (column + inset.dp) * 2 + columnGap) limit else formWidth
    }

    // A low-height, wide window still has room for two columns. Use the
    // original row height when the playback bar would cover the final links.
    fun spaciousDirectory(available: Dp) = wide && available >= 700.dp

    // Scale text at layout time. Keep dp, pointer positions and image density
    // unchanged, and respect an already larger accessibility text scale.
    fun textDensity(system: Density, fontPercent: Int = 100): Density {
        val scale = bodySize / 13f * (fontPercent / 100f)
        return if (this == Standard || system.fontScale >= scale) system else Density(system.density, scale)
    }

    companion object {
        val columnGap = 24.dp

        fun forWidth(width: Dp) = when {
            width >= 1600.dp -> Large
            width >= 1240.dp -> Wide
            else -> Standard
        }
    }
}

internal val LocalPageLayout = staticCompositionLocalOf { PageLayout.Standard }

// Scope the change to browsing. Window chrome, now playing, lyrics and
// independent popups keep their own sizing and coordinate systems.
@Composable
internal fun PageContent(width: Dp, content: @Composable () -> Unit) {
    val layout = PageLayout.forWidth(width)
    // Reflow at the zoomed width, but choose the default type size at the
    // original width. Zooming in across a breakpoint must never shrink text.
    val scale = LocalDisplayScale.current
    val type = LocalPageType.current ?: layout
    val system = LocalDensity.current
    val text = remember(type, system, scale.font) { type.textDensity(system, scale.font) }
    CompositionLocalProvider(LocalPageLayout provides layout, LocalDensity provides text, content = content)
}
