// SPDX-License-Identifier: AGPL-3.0-or-later
// Optical roles adapted from FeoEarth/CodaAndroid GlassMaterial.kt.
// Desktop surfaces share their source, never a capture containing their own output.
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import dev.chrisbanes.haze.*
import kotlin.math.roundToInt

// All distances in dp. Keep the optical boundary inside the curve even
// when the window is small or the player capsule changes orientation.
internal enum class GlassRole(val blur: Float, val band: Float, val bend: Float, val face: Float) {
    Floating(8f, 21f, 24f, .34f),
    Toolbar(7f, 13f, 16f, .38f),
    Selection(3f, 10f, 14f, .28f),
    Control(2f, 12f, 20f, .12f),
    Menu(15f, 13f, 19f, .66f),
    Panel(18f, 15f, 22f, .73f)
}

internal data class GlassOptics(val blur: Float, val band: Float, val bend: Float, val depth: Boolean, val disperse: Boolean)

internal fun GlassRole.optics(shortSide: Float, tier: GlassTier, dispersion: Boolean): GlassOptics {
    val radius = shortSide.coerceAtLeast(0f) * .5f
    val full = tier == GlassTier.Full
    val height = if (tier.refracts) minOf(band, radius * .9f) else 0f
    val amount = minOf(bend, radius * 1.35f, height * 2f)
    return GlassOptics(minOf(blur, radius) * if (full) 1f else .72f, height,
        amount * if (full) 1f else .80f, full && this != GlassRole.Selection,
        full && dispersion && (this == GlassRole.Selection || this == GlassRole.Control))
}

internal class GlassScene(val tier: GlassTier, val layer: LayerBackdrop? = null, val haze: HazeState? = null)

internal val NoGlass = GlassScene(GlassTier.Off)
internal val LocalChromeGlass = compositionLocalOf { NoGlass }
internal val LocalPanelGlass = compositionLocalOf { NoGlass }

@Composable
internal fun rememberGlassScene(tier: GlassTier): GlassScene {
    if (tier == GlassTier.Off) return NoGlass
    val layer = if (tier.refracts) rememberLayerBackdrop() else null
    val haze = if (tier == GlassTier.Frosted) remember { HazeState() } else null
    return remember(tier, layer, haze) { GlassScene(tier, layer, haze) }
}

// LayerBackdrop draws the page and records the same child for its consumers.
// Reuse one child display list so this does not execute the page's draw code twice.
internal fun Modifier.glassSource(scene: GlassScene, ground: Color): Modifier = when {
    scene.layer != null -> layerBackdrop(scene.layer).graphicsLayer().background(ground)
    scene.haze != null -> hazeSource(scene.haze)
    else -> this
}

// Bound the expensive filter to the control's footprint. On dense displays
// the reduced tier needs roughly one sampled pixel per dp. Never resize text,
// hit areas or strokes. The spacer is measured after its parent, at a fixed size.
internal fun lensScale(tier: GlassTier, density: Float) =
    if (tier == GlassTier.Reduced) (1f / density).coerceIn(.33f, .75f) else 1f

private fun Modifier.sampleSize(factor: Float) = if (factor == 1f) this else layout { measurable, constraints ->
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    val w = (width * factor).roundToInt().coerceAtLeast(1)
    val h = (height * factor).roundToInt().coerceAtLeast(1)
    val child = measurable.measure(Constraints.fixed(w, h))
    layout(width, height) {
        child.placeWithLayer(0, 0) {
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = width.toFloat() / w
            scaleY = height.toFloat() / h
        }
    }
}

@Composable
internal fun GlassFace(modifier: Modifier, scene: GlassScene, role: GlassRole, shape: CornerBasedShape) {
    val factor = lensScale(scene.tier, LocalDensity.current.density)
    val raised = role == GlassRole.Selection || role == GlassRole.Control
    val dark = colors.surface.luminance() < .4f
    val edge = if (scene.tier == GlassTier.Off) Modifier else Modifier.glassEdge(shape, dark, raised)
    // Keep the same Backdrop node and shader cache across scroll start/end.
    if (!scene.tier.refracts) {
        Spacer(modifier.glassFill(scene, role, shape).then(edge))
    } else Box(modifier) {
        Spacer(Modifier.matchParentSize().sampleSize(factor).glassFill(scene, role, shape, factor))
        val center = if (raised) Modifier.glassContrast(dark, role == GlassRole.Selection) else Modifier
        Spacer(Modifier.matchParentSize().then(center).then(edge))
    }
}

// A red album cover can hide the red navigation glyph. Protect just the
// middle of the lens, leaving the refracted perimeter visible. No readback.
@Composable
private fun Modifier.glassContrast(dark: Boolean, selection: Boolean): Modifier {
    val shade = remember(dark, selection) {
        val base = if (dark) Color(0xFF121217) else Color.White
        val tint = base.copy(if (selection) .80f else .65f)
        Brush.radialGradient(0f to tint, .68f to tint, 1f to base.copy(0f), center = Offset.Zero, radius = 1f)
    }
    return drawBehind {
        withTransform({
            translate(center.x, center.y)
            scale(size.width / 2, size.height / 2, Offset.Zero)
        }) { drawCircle(shade, radius = 1f, center = Offset.Zero) }
    }
}

@Composable
internal fun Modifier.glassFill(scene: GlassScene, role: GlassRole, shape: CornerBasedShape, factor: Float = 1f): Modifier {
    val palette = colors
    val dark = palette.surface.luminance() < .4f
    val options = LocalInputSession.current?.graphics?.glass
    val selection = role == GlassRole.Selection
    val control = role == GlassRole.Control
    val base = when {
        selection -> if (dark) Color(0xFF96969F) else Color(0xFFB1B1BA)
        control -> Color.White
        else -> palette.surface
    }
    val fallback = when {
        selection -> palette.onSurface.copy(if (dark) .16f else .095f)
        control -> base.copy(.12f)
        else -> base
    }
    if (scene.tier == GlassTier.Off) return background(fallback, shape)
    val alpha = (role.face + if (dark && !control) .06f else 0f)
    val reduced = options?.reduceTransparency == true
    val face = when {
        !reduced -> base.copy(alpha)
        selection || control -> (if (dark) Color(0xFF414148) else Color(0xFFE3E3E9)).copy(.88f)
        else -> base.copy(maxOf(.86f, alpha))
    }
    val dispersion = options?.dispersion != false
    val backing = if (scene.layer != null && !reduced && (role == GlassRole.Floating || role == GlassRole.Toolbar))
        remember(face, dark) {
            val center = face.copy(if (dark) .60f else .56f)
            Brush.verticalGradient(0f to face, .32f to center, .68f to center, 1f to face)
        } else null
    val material = when {
        scene.layer != null -> Modifier.drawPlainBackdrop(scene.layer, shape = { shape }, effects = {
            // Backdrop also calls this during attach, before the first measure.
            if (!size.isSpecified || size.minDimension <= 0f) return@drawPlainBackdrop
            val px = density * factor
            val optics = role.optics(size.minDimension / px, scene.tier, dispersion)
            try {
                if (optics.depth) vibrancy()
                blur(optics.blur * px)
                lens(optics.band * px, optics.bend * px, optics.depth, optics.disperse)
            } catch (failure: RuntimeException) {
                // Keep the controls legible if the current Skia driver rejects an effect.
                if (options == null) throw failure
                renderEffect = null
                options.failShader()
            }
        }, onDrawBackdrop = { draw ->
            if (factor == 1f) draw() else scale(factor, Offset.Zero) { draw() }
        }, onDrawBehind = { drawRect(palette.background) }, onDrawSurface = {
            when {
                options?.shaderFailed == true -> drawRect(palette.surface)
                backing != null -> drawRect(backing)
                else -> drawRect(face)
            }
        })
        scene.haze != null && !selection && !control -> {
            val material = remember(role, palette, face) {
                val tint = face.copy(maxOf(face.alpha, if (dark) .60f else .56f))
                HazeStyle(palette.background, HazeTint(tint), (role.blur * 2f).coerceIn(16f, 32f).dp,
                    0f, HazeTint(palette.surface))
            }
            // The enclosing capsule or Surface already clips the Haze layer.
            Modifier.glassBackdrop(scene.haze, material)
        }
        else -> Modifier.background(fallback, shape)
    }
    return then(material)
}

// A pair of opposing glints and a soft internal shade remain visible against
// blank pages too. They use gradients, not another offscreen filter.
@Composable
internal fun Modifier.glassEdge(shape: CornerBasedShape, dark: Boolean, raised: Boolean): Modifier {
    val rim = remember(dark, raised) {
        val hot = if (dark) (if (raised) .58f else .42f) else .98f
        Brush.linearGradient(0f to Color.White.copy(hot), .28f to Color.White.copy(if (dark) .12f else .50f),
            .55f to Color.Black.copy(if (dark) .22f else .095f), .79f to Color.White.copy(.14f),
            1f to Color.White.copy(hot * .9f))
    }
    val light = remember(dark, raised) {
        val brightness = if (raised) .24f else if (dark) .105f else .28f
        Brush.verticalGradient(0f to Color.White.copy(brightness), .25f to Color.White.copy(brightness * .14f),
            .65f to Color.Transparent, .94f to Color.Black.copy(if (dark) .09f else .035f),
            1f to Color.White.copy(brightness * .7f))
    }
    return background(light, shape).border(1.dp, rim, shape)
}
