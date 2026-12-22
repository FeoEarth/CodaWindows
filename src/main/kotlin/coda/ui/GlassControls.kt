// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform

// Small moving controls already have a transparent track under them. Model
// the rim and caustic locally instead of capturing a window per slider.
@Composable
internal fun Modifier.glassKnob(active: Boolean): Modifier {
    val glass = LocalGlassTier.current
    if (glass == GlassTier.Off) return background(Color.White, CircleShape)
    val translucent = active && glass != GlassTier.Still && LocalInputSession.current?.graphics?.glass?.reduceTransparency != true
    return background(Color.White.copy(if (translucent) .64f else .92f), CircleShape)
        .glassEdge(CircleShape, dark = false, raised = true)
}

internal class RailLens {
    private val tint = Brush.verticalGradient(
        0f to Color.White, .25f to Color.White.copy(.87f), .62f to Color.White.copy(.52f),
        .9f to Color.White.copy(.78f), 1f to Color.White,
        startY = -1f, endY = 1f)
    private val edge = Stroke(.13f)

    fun draw(scope: DrawScope, point: Offset, radius: Float, pull: Float, vertical: Boolean) = with(scope) {
        val length = radius * (1.28f + .38f * pull)
        val height = radius * (1f - .08f * pull)
        withTransform({
            translate(point.x, point.y)
            if (vertical) rotate(-90f, Offset.Zero)
            scale(length, height, Offset.Zero)
        }) {
            drawCircle(Color.Black.copy(.19f), 1.1f, Offset(0f, .14f))
            drawCircle(tint, 1f, Offset.Zero)
            drawCircle(Color.White.copy(.86f), .94f, Offset.Zero, style = edge)
        }
    }
}
