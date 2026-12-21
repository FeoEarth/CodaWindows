// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.clearSkikoComposeImplementation
import androidx.compose.ui.platform.registerSkikoComposeImplementation

// Normally Compose installs its graphics backend when the window opens.
@OptIn(InternalComposeUiApi::class)
internal fun withHeadlessGraphics(draw: () -> Unit) {
    registerSkikoComposeImplementation()
    try { draw() } finally { clearSkikoComposeImplementation() }
}
