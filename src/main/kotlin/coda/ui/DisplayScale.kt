// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import java.util.prefs.Preferences

/** Percentages relative to the monitor scaling and Coda's default typography. */
internal data class DisplayScale(val zoom: Int = 100, val font: Int = 100) {
    companion object {
        val zoomRange = 80..150
        val fontRange = 85..125

        fun read(prefs: Preferences) = DisplayScale(
            prefs.getInt("ui.zoom", 100).takeIf { it in zoomRange } ?: 100,
            prefs.getInt("ui.fontScale", 100).takeIf { it in fontRange } ?: 100,
        )
    }

    fun store(prefs: Preferences) {
        prefs.putInt("ui.zoom", zoom)
        prefs.putInt("ui.fontScale", font)
    }

    // Preserve a usable compact client, including access to the reset button.
    // The temporary limit is never written back to the user's preferences.
    fun fit(width: Dp, height: Dp): DisplayScale {
        if (zoom <= 100) return this
        val limit = minOf(width.value * 100 / 560, height.value * 100 / 340).toInt().coerceAtLeast(100)
        return if (zoom <= limit) this else copy(zoom = limit)
    }

    fun density(system: Density): Density =
        if (zoom == 100 && font == 100) system
        else Density(system.density * (zoom / 100f), system.fontScale * (font / 100f))
}

internal val LocalDisplayScale = staticCompositionLocalOf { DisplayScale() }
internal val LocalPageType = staticCompositionLocalOf<PageLayout?> { null }

// Measure inside retainSceneSize, before applying the user's zoom. This keeps
// the layout stable when the minimized renderer parks on a one-pixel surface.
@Composable
internal fun ScaledWindow(
    scale: DisplayScale, modifier: Modifier = Modifier, content: @Composable BoxScope.(DpSize) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        // Use the current density even if the pixel bounds did not change.
        // A nested BoxWithConstraints can still report the previous dp width.
        val system = LocalDensity.current
        val window = with(system) { DpSize(constraints.maxWidth.toDp(), constraints.maxHeight.toDp()) }
        val applied = scale.fit(window.width, window.height)
        val density = remember(applied, system) { applied.density(system) }
        val type = PageLayout.forWidth(window.width)
        CompositionLocalProvider(LocalDisplayScale provides applied, LocalPageType provides type, LocalDensity provides density) {
            content(window / (applied.zoom / 100f))
        }
    }
}
