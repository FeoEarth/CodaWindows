// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.awt.AWTEvent
import java.awt.Component
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.WindowEvent
import java.util.prefs.Preferences
import javax.swing.SwingUtilities

private const val DETECT = "ui.idleDetection"
private const val MINUTES = "ui.idleMinutes"
private const val DEFAULT_MINUTES = 5

internal fun idleMinutes(text: String) = text.trim().toIntOrNull()?.takeIf { it in 1..1440 }

// Observe only this session's windows and popups. Store no event contents.
// Neither a pointer move nor a playback tick should start a new idle timer.
internal class WindowActivity(private val prefs: Preferences) {
    private var lastInput = 0L
    private val companionWindows = mutableSetOf<Window>()
    var enabled by mutableStateOf(prefs.getBoolean(DETECT, false))
        private set
    var minutes by mutableIntStateOf(idleMinutes(prefs.get(MINUTES, "")) ?: DEFAULT_MINUTES)
        private set
    var quiet by mutableStateOf(false)
        private set

    fun detect(value: Boolean) {
        prefs.putBoolean(DETECT, value)
        enabled = value
        interact()
    }

    fun waitMinutes(value: Int) {
        require(value in 1..1440)
        prefs.putInt(MINUTES, value)
        minutes = value
        interact()
    }

    fun interact(now: Long = System.nanoTime()) {
        lastInput = if (enabled) now else 0L
        if (quiet) quiet = false
    }

    // Recheck the deadline on wake. Rapid mouse input only changes a long,
    // without allocating a timer or triggering recomposition for every event.
    fun remainingMillis(now: Long): Long {
        if (!enabled || quiet) return 0
        val left = minutes * 60_000_000_000L - (now - lastInput)
        if (left <= 0) quiet = true
        return (left.coerceAtLeast(0) + 999_999) / 1_000_000
    }

    // Mini player and desktop lyrics are independent top-level frames.
    @Composable
    fun CompanionWindow(window: Window) {
        if (!enabled) return
        DisposableEffect(this,window) {
            companionWindows.add(window)
            onDispose { companionWindows.remove(window) }
        }
    }

    fun watch(window: Window): AutoCloseable {
        check(enabled)
        interact()
        val listener = AWTEventListener { event ->
            if (event is WindowEvent && event.id != WindowEvent.WINDOW_GAINED_FOCUS) return@AWTEventListener
            val component = event.source as? Component ?: return@AWTEventListener
            var owner = component as? Window ?: SwingUtilities.getWindowAncestor(component)
            while (owner != null) {
                if (owner === window || owner in companionWindows) {
                    interact()
                    break
                }
                owner = owner.owner
            }
        }
        val toolkit = window.toolkit
        toolkit.addAWTEventListener(listener, AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or
            AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK or AWTEvent.WINDOW_FOCUS_EVENT_MASK)
        return AutoCloseable {
            toolkit.removeAWTEventListener(listener)
            interact()
        }
    }
}

@Composable
internal fun Session.ObserveWindowActivity() {
    if (!activity.enabled) return
    DisposableEffect(activity) {
        val listener = activity.watch(window)
        onDispose { listener.close() }
    }
    LaunchedEffect(activity, activity.minutes) {
        while (activity.enabled) {
            val remaining = activity.remainingMillis(System.nanoTime())
            if (remaining > 0L) delay(remaining)
            else snapshotFlow { activity.quiet }.first { !it }
        }
    }
}
