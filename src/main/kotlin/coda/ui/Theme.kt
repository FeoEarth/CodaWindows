// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 DesignSystem/Theme.swift and GlassSurface.swift adapted for Compose Desktop.
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.text.ExperimentalTextApi::class)
package coda.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import dev.chrisbanes.haze.*
import java.util.Locale
import org.jetbrains.skiko.GraphicsApi

// The app's Chinese labels must remain readable on non-Chinese desktops.
// A face may be installed but have no glyphs for any of those labels.
internal fun windowsTypeface(locale: Locale, supports: (String, String) -> Boolean): String? {
    val region = when {
        locale.language == "ja" -> "JP"
        locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO") -> "TC"
        else -> "SC"
    }
    val local = when {
        region == "JP" -> "Yu Gothic UI"
        region == "TC" -> "Microsoft JhengHei UI"
        locale.language == "zh" -> "Microsoft YaHei UI"
        else -> "Segoe UI Variable Text"
    }
    val faces = listOf(local, "Microsoft YaHei UI", "Microsoft JhengHei UI", "Yu Gothic UI",
        "Noto Sans CJK $region", "Noto Sans CJK SC", "Noto Sans CJK TC", "Noto Sans CJK JP",
        "Source Han Sans SC", "Noto Serif CJK $region", "Noto Serif CJK SC", "SimSun",
        "Segoe UI Variable Text", "Segoe UI", "Arial", "Noto Sans", "DejaVu Sans").distinct()
    return faces.firstOrNull { supports(it, "Coda音乐库歌詞あア") }
        ?: faces.firstOrNull { supports(it, "Coda音乐库") }
        ?: faces.firstOrNull { supports(it, "Coda") }
}

internal val uiFamily by lazy {
    if (!com.sun.jna.Platform.isWindows()) FontFamily.SansSerif
    else runCatching {
        // DirectWrite and AWT can disagree. Check the renderer once at startup.
        val fonts = org.jetbrains.skia.FontMgr.default
        windowsTypeface(Locale.getDefault(Locale.Category.DISPLAY)) { name, sample ->
            fonts.matchFamilyStyle(name, org.jetbrains.skia.FontStyle.NORMAL)?.use { face ->
                face.getStringGlyphs(sample).all { it.toInt() != 0 }
            } == true
        }?.let { FontFamily(it) }
    }.getOrNull() ?: FontFamily.SansSerif
}

internal fun warmUiFamily() {
    runCatching { uiFamily }
}

private fun style(size: Int, height: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = uiFamily, fontWeight = weight, fontSize = size.sp, lineHeight = height.sp,
    fontSynthesis = FontSynthesis.None, letterSpacing = 0.sp)
private val type = Typography(
    headlineLarge = style(28,35,FontWeight.SemiBold),headlineMedium = style(24,30,FontWeight.SemiBold),
    headlineSmall = style(20,27,FontWeight.SemiBold),titleLarge = style(21,27,FontWeight.SemiBold),
    titleMedium = style(17,23,FontWeight.SemiBold),titleSmall = style(15,21,FontWeight.Medium),
    bodyLarge = style(13,20),bodyMedium = style(13,19),bodySmall = style(12,18),
    labelLarge = style(13,18,FontWeight.Medium),labelMedium = style(12,16),labelSmall = style(11,15)
)

internal val LocalInputSession = staticCompositionLocalOf<Session?> { null }

internal val detailMotion: Boolean
    @Composable get() = LocalInputSession.current?.let { it.clientAnimations && !it.highContrast && !it.background } ?: true

// Read the returned state inside drawing or graphicsLayer to keep frames out of composition.
@Composable
internal fun detailProgress(target: Float, duration: Int = 140): State<Float> {
    if (!detailMotion) return rememberUpdatedState(target)
    // Most list controls leave the viewport without ever being hovered. Allocate
    // an animation only on first movement and release it again when settled.
    val idle = remember { mutableFloatStateOf(target) }
    var moving by remember { mutableStateOf(false) }
    if (!moving && idle.floatValue == target) return idle
    val motion = remember { Animatable(idle.floatValue) }
    LaunchedEffect(target, duration) {
        moving = true
        motion.animateTo(target, tween(duration))
        idle.floatValue = target
        moving = false
    }
    return motion.asState()
}

@Composable internal fun CodaTheme(dark: Boolean, session: Session, content: @Composable () -> Unit) {
    val scheme = if (dark) night else day
    MaterialTheme(colorScheme = scheme, typography = type) {
        val scroll = remember(scheme) {
            ScrollbarStyle(minimalHeight = 20.dp,thickness = 6.dp,shape = CircleShape,
                hoverDurationMillis = 130,unhoverColor = scheme.onSurface.copy(.085f),
                hoverColor = scheme.onSurface.copy(.40f))
        }
        CompositionLocalProvider(LocalScrollbarStyle provides scroll, LocalInputSession provides session,
            LocalContentColor provides scheme.onSurface,content = content)
    }
}

internal val LocalChromeGlass = compositionLocalOf { true }
internal val LocalAccelerated = compositionLocalOf { false }

internal fun GraphicsApi.accelerated() = when (this) {
    GraphicsApi.OPENGL, GraphicsApi.DIRECT3D, GraphicsApi.METAL, GraphicsApi.VULKAN -> true
    else -> false
}

// Only downsample the backdrop. Keep the raster renderer's bounded work at high DPI.
internal fun glassInputScale(density: Float, accelerated: Boolean): Float =
    if (accelerated) (.5f / kotlin.math.sqrt(density)).coerceIn(.25f, .5f)
    else (.25f / density).coerceIn(.125f, .5f)

// A desktop mouse can also give a button focus. Observe the input at each
// window or modal boundary without consuming navigation or pointer events.
@Composable
internal fun Modifier.focusInput(): Modifier {
    val session = LocalInputSession.current ?: return this
    return onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
        session.keyboardFocus = false
    }.onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown) when (event.key) {
            Key.Tab, Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight -> session.keyboardFocus = true
        }
        false
    }
}

@Composable
internal fun Modifier.focusRing(focused: Boolean, shape: Shape = CircleShape,
                                color: Color = colors.primary, group: Boolean = false): Modifier {
    if (!focused || LocalInputSession.current?.keyboardFocus == false ||
        androidx.compose.ui.platform.LocalInputModeManager.current.inputMode != androidx.compose.ui.input.InputMode.Keyboard) return this
    return if (group) border(1.dp, color.copy(.65f), shape) else border(2.dp, color, shape)
}

@OptIn(ExperimentalHazeApi::class)
@Composable
internal fun Modifier.glassBackdrop(state: HazeState, material: HazeStyle): Modifier {
    val scale = glassInputScale(LocalDensity.current.density, LocalAccelerated.current)
    return hazeEffect(state, material) { inputScale = HazeInputScale.Fixed(scale) }
}

/** The source is the scrolling page alone. Sampling the bar or a second translucent
 * bar causes feedback on resize. The fallback remains opaque without blur. */
@Composable internal fun Session.GlassCapsule(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val dark = colors.background.luminance() < .4f
    val palette = colors
    val face = if (dark) Color.Black.copy(.14f) else Color.White.copy(.10f)
    val material = remember(dark, palette) {
        HazeStyle(palette.background, HazeTint(palette.surface.copy(if (dark) .60f else .56f)),
            18.dp, 0f, HazeTint(palette.surface))
    }
    val stroke = remember(dark) { Brush.linearGradient(listOf(
        Color.White.copy(if (dark) .28f else .58f), Color.White.copy(if (dark) .04f else .10f),
        Color.Black.copy(if (dark) .14f else .09f), Color.White.copy(if (dark) .14f else .30f))) }
    val lighting = remember(dark) { Brush.linearGradient(listOf(
        Color.White.copy(if (dark) .07f else .18f), Color.White.copy(.01f), Color.Black.copy(if (dark) .06f else .02f))) }
    val glowStops = remember(dark) { listOf(Color.White.copy(if (dark) .16f else .30f), Color.Transparent) }
    var focused by remember { mutableStateOf(false) }
    var point by remember { mutableStateOf(Offset.Zero) }
    var hover by remember { mutableStateOf(false) }
    val glow = detailProgress(if (hover) 1f else 0f, 150)
    val glass = if (LocalChromeGlass.current && showGlass && !pageScrolling) Modifier.glassBackdrop(haze, material).background(face).background(lighting)
        else Modifier.background(palette.surface)
    // The blurred fill is its own layer. Playhead ticks and the pointer glow
    // repaint above that layer and do not sample the scrolling page again.
    // The glow stays behind the controls, matching the previous behind-draw.
    Box(modifier.shadow(if (dark) 3.dp else 4.dp, CircleShape, clip = false,
            ambientColor = Color.Black.copy(.26f), spotColor = Color.Black.copy(.32f))
        .clip(CircleShape).border(1.dp, stroke, CircleShape)
        .focusRing(focused, group = true).onFocusChanged { focused = it.hasFocus }.focusGroup()
        .onPointerEvent(PointerEventType.Move) {
            val next = it.changes.firstOrNull()?.position ?: return@onPointerEvent
            if (!hover || (point - next).getDistance() >= 8f) point = next
            hover = true
        }.onPointerEvent(PointerEventType.Exit) { hover = false },
        contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().graphicsLayer { clip = false }.then(glass))
        Box(Modifier.matchParentSize().graphicsLayer { clip = false }.drawWithCache {
            val radius = maxOf(44.dp.toPx(), minOf(size.maxDimension, 260.dp.toPx()) * .55f)
            val brush = Brush.radialGradient(glowStops, point, radius)
            onDrawBehind {
                val amount = glow.value
                if (amount > .001f && showGlass) drawRect(brush, alpha = amount)
            }
        })
        content()
    }
}
