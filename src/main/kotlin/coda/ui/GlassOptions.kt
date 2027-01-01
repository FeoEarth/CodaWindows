// SPDX-License-Identifier: AGPL-3.0-or-later
// Desktop counterpart of Coda Android GlassPreferences and GlassPerformance.
package coda.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import java.util.prefs.Preferences
import kotlinx.coroutines.delay

internal enum class GlassMode(val label: String) {
    Auto("自动"), Full("高画质"), Reduced("节能"), Frosted("毛玻璃"), Off("关闭")
}

internal enum class GlassTier {
    Off, Still, Frosted, Reduced, Full;

    val refracts get() = this == Full || this == Reduced
}

internal class GlassOptions(private val prefs: Preferences) {
    // Before the split, ui.blur controlled both surfaces. Leave it intact so
    // the first change to either preference cannot change the other's default.
    private val legacy = prefs.getBoolean("ui.blur", true)
    var mode by mutableStateOf(prefs.get("ui.glass", "").let { name ->
        GlassMode.entries.find { it.name == name } ?: if (legacy) GlassMode.Auto else GlassMode.Off
    })
        private set
    var playerBackground by mutableStateOf(prefs.getBoolean("ui.playerBackground", legacy))
        private set
    var motion by mutableStateOf(prefs.getBoolean("ui.motion", true))
        private set
    var reduceTransparency by mutableStateOf(prefs.getBoolean("ui.reduceTransparency", false))
        private set
    var dispersion by mutableStateOf(prefs.getBoolean("ui.dispersion", true))
        private set
    // A failed shader disables only this session's lens, never the saved preference.
    var shaderFailed by mutableStateOf(false)
        private set

    fun select(next: GlassMode) { mode = next; prefs.put("ui.glass", next.name) }
    fun playerBackground(value: Boolean) { playerBackground = value; prefs.putBoolean("ui.playerBackground", value) }
    fun motion(value: Boolean) { motion = value; prefs.putBoolean("ui.motion", value) }
    fun reduce(value: Boolean) { reduceTransparency = value; prefs.putBoolean("ui.reduceTransparency", value) }
    fun dispersion(value: Boolean) { dispersion = value; prefs.putBoolean("ui.dispersion", value) }
    fun failShader() { shaderFailed = true }
}

internal fun glassTier(
    mode: GlassMode, accelerated: Boolean, large: Boolean, hidden: Boolean, highContrast: Boolean,
    resting: Boolean, shaderFailed: Boolean,
): GlassTier = when {
    hidden || highContrast || mode == GlassMode.Off -> GlassTier.Off
    resting -> GlassTier.Still
    !accelerated || shaderFailed || mode == GlassMode.Frosted -> GlassTier.Frosted
    mode == GlassMode.Reduced || mode == GlassMode.Auto && large -> GlassTier.Reduced
    else -> GlassTier.Full
}

// Keep GPU glass optics constant during scrolling so navigation and player bars
// do not shift color, depth or sharpness. On software rendering, pause CPU
// frosted blur during a fling while preserving the glass rim and light.
internal fun GlassTier.chrome(covered: Boolean, scrolling: Boolean, accelerated: Boolean = true) = when {
    covered -> GlassTier.Off
    scrolling && !accelerated && this == GlassTier.Frosted -> GlassTier.Still
    else -> this
}

internal class GlassRecovery(private var previous: Long) {
    private var lastWarning: Long? = null

    fun protect(warnings: Long, now: Long): Boolean {
        if (warnings != previous) {
            previous = warnings
            lastWarning = now
        }
        return lastWarning?.let { now - it < 15_000_000_000L } == true
    }
}

internal val LocalGlassTier = compositionLocalOf { GlassTier.Off }

@Composable
internal fun Session.windowGlass(): GlassTier {
    val options = graphics.glass
    // Preserve the quiet period across a brief minimize/restore or mode change.
    val recovery = remember(player) { GlassRecovery(player.outputWarnings) }
    if (background || highContrast || options.mode == GlassMode.Off) return GlassTier.Off
    val windowInfo = LocalWindowInfo.current
    val large by remember(windowInfo) {
        derivedStateOf { windowInfo.containerSize.let { it.width.toLong() * it.height > 3_000_000L } }
    }
    // No frame clock or observer on the playhead. Read the existing counters
    // once per second only while playback and the main window are active.
    val playing by remember(this) { derivedStateOf { playerDisplay.playing } }
    val recovering = if (playing && !activity.quiet) {
        val limited by produceState(false, recovery) {
            while (true) {
                value = recovery.protect(player.outputWarnings, System.nanoTime())
                delay(1_000)
            }
        }
        limited
    } else false
    return glassTier(options.mode, graphics.accelerated, large || LocalDensity.current.density >= 1.75f,
        background, highContrast, activity.quiet || recovering, options.shaderFailed)
}
