// SPDX-License-Identifier: AGPL-3.0-or-later
// Palette from Coda 0.1.7 DesignSystem/Theme.swift and Coda Android CodaTheme.kt
@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package coda.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.time.format.DecimalStyle
import java.util.Locale

internal val R = Icons.Rounded
internal val Mirror = Icons.AutoMirrored.Rounded
internal val colors @Composable get() = MaterialTheme.colorScheme
internal val panelShape = RoundedCornerShape(14.dp)
internal val round = RoundedCornerShape(20.dp)
internal val small = RoundedCornerShape(8.dp)
internal val day = lightColorScheme(
    primary = Color(0xFFEC4949), onPrimary = Color.White,
    primaryContainer = Color(0xFFFCEFEF), onPrimaryContainer = Color(0xFFA22A35),
    background = Color(0xFFF5F5F7), onBackground = Color(0xFF1C1B21),
    surface = Color.White, onSurface = Color(0xFF1C1B21), surfaceVariant = Color(0xFFECECF0),
    onSurfaceVariant = Color(0xFF696872), outlineVariant = Color(0xFFE4E3E8),
    surfaceTint = Color.Transparent,
    secondaryContainer = Color(0xFFE9E8ED), onSecondaryContainer = Color(0xFF36353D),
    secondary = Color(0xFFC92929), onSecondary = Color.White,
    inverseSurface = Color(0xFF29292E), inverseOnSurface = Color.White,
    outline = Color(0xFF8C8C91), error = Color(0xFFB92530),
)
internal val night = darkColorScheme(
    primary = Color(0xFFFF6E61), onPrimary = Color(0xFF201113),
    primaryContainer = Color(0xFF2E1F1F), onPrimaryContainer = Color(0xFFFFCCCC),
    background = Color(0xFF101010), onBackground = Color.White,
    surface = Color(0xFF1B1B1E), onSurface = Color.White, surfaceVariant = Color(0xFF2D2D32),
    onSurfaceVariant = Color(0xFFADACB5), outlineVariant = Color(0xFF39393F),
    secondaryContainer = Color(0xFF353539), onSecondaryContainer = Color(0xFFE5E5EB),
    secondary = Color(0xFFFF958B), onSecondary = Color(0xFF241210),
    inverseSurface = Color(0xFFEEEEF2), inverseOnSurface = Color(0xFF18181C),
    outline = Color(0xFF76767B), error = Color(0xFFFF8F86),
    surfaceTint = Color.Transparent,
)
internal val hand = Modifier.pointerHoverIcon(PointerIcon.Hand)
internal fun Modifier.action(onClick: () -> Unit) = composed { control(true, onClick, small) }

internal fun Modifier.capsuleAction(onClick: () -> Unit) = composed { control(true, onClick, CircleShape) }

/** SectionHeader and DisclosureChevron form a single keyboard and pointer target. */
@Composable
internal fun ShelfHeading(title: String, modifier: Modifier = Modifier, size: Int = 22, open: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    val shift by detailProgress(if (hover && detailMotion) 2f else 0f, 120)
    Row(modifier.heightIn(min = 34.dp).then(hand)
        .focusRing(focus, small)
        .clickable(source,null,role = Role.Button,onClickLabel = "查看全部",onClick = open)
        .padding(end = 4.dp),Arrangement.spacedBy(4.dp),Alignment.CenterVertically) {
        Line(title,Modifier.weight(1f,fill = false),size,LocalContentColor.current.copy(if (pressed) .64f else 1f),FontWeight.SemiBold)
        Icon(R.ChevronRight,null,Modifier.size(18.dp).graphicsLayer { translationX = shift.dp.toPx() },colors.primary)
    }
}

@Composable
internal fun Line(text: String, modifier: Modifier = Modifier, size: Int = 13,
                  color: Color = LocalContentColor.current, weight: FontWeight = FontWeight.Normal) {
    Text(text, modifier, color, fontSize = size.sp, lineHeight = (size * 1.34f).sp,
        style = MaterialTheme.typography.bodyMedium, fontWeight = weight, maxLines = 1,
        overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun Caption(text: String, modifier: Modifier = Modifier, size: Int = 12) =
    Line(text, modifier, size, colors.onSurfaceVariant)

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier, size: Int = 22) =
    Line(text, modifier, size, weight = if (size >= 22) FontWeight.SemiBold else FontWeight.Medium)

@Composable
internal fun Modifier.control(enabled: Boolean, onClick: () -> Unit, shape: Shape = CircleShape,
                             ring: Color = colors.primary, pressDepth: Float = 0f, hint: String? = null): Modifier {
    if (!enabled) return semantics { disabled() }
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    val ink = LocalContentColor.current
    val motion = detailMotion
    val feedback by detailProgress(when {
        pressed -> 2f
        hover -> 1f
        else -> 0f
    }, if (pressed) 70 else 135)
    val target = if (hover && !pressed && hint != null) playerHint(hint) else this
    return target.then(hand).focusRing(focus, shape, ring).drawWithContent {
        val depth = (feedback - 1f).coerceIn(0f, 1f)
        if (feedback > 0f) drawRect(ink, alpha = .073f * feedback.coerceAtMost(1f) + .062f * depth)
        if (motion && pressDepth > 0f && depth > 0f) {
            scale(1f - pressDepth * depth) { this@drawWithContent.drawContent() }
        } else drawContent()
    }
        .clickable(source, indication = null, role = Role.Button, onClick = onClick)
}

// Animate the new symbol only. Keep a single accessible label and the original hit box.
@Composable
private fun Modifier.symbolChange(icon: ImageVector): Modifier {
    if (!detailMotion) return this
    var settled by remember { mutableStateOf(icon) }
    if (settled === icon) return this
    val size = remember(icon) { Animatable(.74f) }
    LaunchedEffect(icon) {
        size.animateTo(1f, spring(.65f, 640f))
        settled = icon
    }
    return drawWithContent { scale(size.value) { this@drawWithContent.drawContent() } }
}

@Composable
internal fun Glyph(icon: ImageVector, label: String, active: Boolean = false, enabled: Boolean = true,
                   size: Int = 19, hit: Int = 34, onClick: () -> Unit) {
    val button: @Composable () -> Unit = {
        val fg = if (active) colors.primary else LocalContentColor.current
        Box(Modifier.size(hit.dp).clip(CircleShape)
            .control(enabled, onClick, pressDepth = .10f, hint = label), Alignment.Center) {
            Icon(icon, label, Modifier.size(size.dp).symbolChange(icon), fg.copy(alpha = if (enabled) fg.alpha else fg.alpha * .32f))
        }
    }
    if (enabled && LocalPlayerHints.current != null) button() else TooltipArea(tooltip = {
        Surface(shape = small, color = colors.inverseSurface, shadowElevation = 3.dp) {
            Line(label, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), 12, colors.inverseOnSurface)
        }
    }) { button() }
}

@Composable
internal fun Pill(text: String, icon: ImageVector? = null, strong: Boolean = false,
                  enabled: Boolean = true, onClick: () -> Unit) {
    val bg = if (strong) colors.primary else colors.surfaceVariant
    val fg = if (strong) colors.onPrimary else colors.onSurface
    Row(Modifier.height(32.dp).clip(CircleShape).background(bg.copy(alpha = if (enabled) 1f else .52f))
        .control(enabled, onClick, ring = if (strong) fg else colors.primary, pressDepth = .035f).padding(horizontal = 12.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        val tint = fg.copy(alpha = if (enabled) 1f else .5f)
        if (icon != null) Icon(icon, null, Modifier.size(16.dp), tint)
        Line(text, size = 13, color = tint, weight = FontWeight.Medium)
    }
}

@Composable
internal fun Bar(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically, content)
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(panelShape).background(colors.surface)
        .border(1.dp,colors.outlineVariant.copy(.64f),panelShape)
        .padding(14.dp),Arrangement.spacedBy(9.dp), content = content)
}

@Composable
internal fun Blank(icon: ImageVector, title: String, note: String, action: @Composable () -> Unit = {}) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 26.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 470.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
            Box(Modifier.size(48.dp).background(colors.primaryContainer,CircleShape), Alignment.Center) {
                Icon(icon, null, Modifier.size(24.dp), colors.primary)
            }
            Title(title,size = 17)
            Text(note,color = colors.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,style = MaterialTheme.typography.bodyMedium)
            action()
        }
    }
}

internal val feedMaxWidth = 1440.dp

@Composable
internal fun Feed(state: LazyListState = rememberLazyListState(), inset: Int = 24,
                  bottom: Int = 0, limit: Dp = feedMaxWidth, content: LazyListScope.() -> Unit) {
    val session = LocalSession.current
    LaunchedEffect(session, state) {
        var moving = false
        try {
            snapshotFlow { state.isScrollInProgress }.collect { next ->
                if (next != moving) {
                    moving = next
                    session?.noteFeedScroll(next)
                }
            }
        } finally {
            if (moving) session?.noteFeedScroll(false)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment = Alignment.TopCenter) {
        val pad = if (maxWidth < 760.dp) minOf(inset,16).dp else inset.dp
        // Keep the whole viewport scrollable, including the margins of a centered list.
        val margin = ((maxWidth - limit) / 2).coerceAtLeast(0.dp)
        val end = if (inset == 0) 10.dp else pad
        LazyColumn(Modifier.fillMaxSize(),state,
            PaddingValues(margin + pad, 8.dp, margin + end,
                maxOf(bottom.dp, LocalBottomClearance.current)),content = content)
        VerticalScrollbar(rememberScrollbarAdapter(state),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

// Reveal just the obscured part. If a group is taller than the viewport,
// leave its heading in view. Respect bottom padding reserved for the player.
internal fun expandedScrollDistance(offset: Int, size: Int, bottom: Int) =
    minOf(offset,offset + size - bottom).coerceAtLeast(0)

internal suspend fun LazyListState.revealExpanded(item: LazyListItemInfo, animate: Boolean) {
    val layout = layoutInfo
    val delta = expandedScrollDistance(item.offset,item.size,layout.viewportEndOffset - layout.afterContentPadding)
    if (delta <= 0) return
    if (animate) animateScrollBy(delta.toFloat()) else scrollBy(delta.toFloat())
}

@Composable
internal fun Menu(label: String, icon: ImageVector? = null, enabled: Boolean = true, checked: Boolean? = null,
                  leading: (@Composable (Color) -> Unit)? = null, focusOnHover: Boolean = false, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val over by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    // A keyboard-navigable popover should highlight only one item. Move
    // focus on entry, then let arrow keys work under a stationary pointer.
    val target = if (enabled && focusOnHover) {
        val request = remember { FocusRequester() }
        if (over) LaunchedEffect(request) { request.requestFocus() }
        Modifier.focusRequester(request)
    } else Modifier
    val highlighted = enabled && (pressed || focused || over && !focusOnHover)
    val bg = when {
        !highlighted -> Color.Transparent
        pressed -> lerp(colors.secondary, colors.onSurface, .12f)
        else -> colors.secondary
    }
    val tint = if (highlighted) colors.onSecondary else colors.onSurface.copy(if (enabled) 1f else .45f)
    Row(Modifier.padding(horizontal = 6.dp).fillMaxWidth().heightIn(min = 32.dp)
        .clip(RoundedCornerShape(12.dp)).background(bg)
        .then(if (enabled) hand else Modifier)
        .then(target)
        .semantics { if (checked != null) selected = checked }
        .clickable(source,indication = null,enabled = enabled,role = if (checked == null) Role.Button else Role.RadioButton,onClick = onClick)
        .padding(horizontal = 10.dp, vertical = 5.dp),Arrangement.spacedBy(9.dp),Alignment.CenterVertically) {
        if (checked != null) {
            if (checked) Icon(R.Check,null,Modifier.size(15.dp),if (enabled && !highlighted) colors.secondary else tint)
            else Spacer(Modifier.size(15.dp))
        }
        if (icon != null) Icon(icon,null,Modifier.size(16.dp),tint)
        leading?.invoke(if (highlighted) bg else colors.surface)
        Text(label, color = tint, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun Choices(label: String, options: List<Pair<String, () -> Unit>>, icon: ImageVector? = null,
                     selectedIndex: Int = options.indexOfFirst { it.first == label }, maxWidth: Dp = 238.dp,
                     leading: (@Composable (Int, Color) -> Unit)? = null) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.widthIn(max = maxWidth).height(30.dp).clip(small).background(colors.surfaceVariant)
            .control(options.isNotEmpty(), { expanded = true },small).padding(horizontal = 10.dp),
            Arrangement.spacedBy(6.dp),Alignment.CenterVertically) {
            if (icon != null) Icon(icon,null,Modifier.size(15.dp),colors.onSurfaceVariant)
            if (selectedIndex in options.indices) leading?.invoke(selectedIndex,colors.surfaceVariant)
            Line(label,Modifier.weight(1f,fill = false),color = if (options.isNotEmpty()) colors.onSurface else colors.onSurfaceVariant)
            Icon(R.UnfoldMore,null,Modifier.size(15.dp),colors.onSurfaceVariant)
        }
        CodaMenu(expanded, { expanded = false }, Modifier.widthIn(max = 360.dp).heightIn(max = 380.dp)) {
            options.forEachIndexed { i,(title, action) ->
                Menu(title,checked = (i == selectedIndex).takeIf { selectedIndex >= 0 },
                    leading = leading?.let { draw -> { background -> draw(i,background) } }) { expanded = false; action() }
            }
        }
    }
}

@Composable
internal fun Toggle(text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val source = remember { MutableInteractionSource() }
    Row(Modifier.fillMaxWidth().clip(small).then(if (enabled) hand else Modifier)
        .toggleable(checked, source, null, enabled, Role.Switch, onChange),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Line(text, Modifier.weight(1f))
        CodaSwitch(checked, null, enabled = enabled, source = source)
    }
}

// Keep the system's digits without parsing a format string for every visible row.
@JvmOverloads
internal fun time(ms: Long, remaining: Boolean = false, locale: Locale = Locale.getDefault(Locale.Category.FORMAT)): String = buildString(10) {
    val total = ms.coerceAtLeast(0) / 1000
    val minutes = total / 60 % 60
    val seconds = total % 60
    if (remaining) append('-')
    if (total >= 3600) {
        append(total / 3600).append(':')
        if (minutes < 10) append('0')
    }
    append(minutes).append(':')
    if (seconds < 10) append('0')
    append(seconds)
    val zero = DecimalStyle.of(locale).zeroDigit
    if (zero != '0') for (i in indices) {
        val digit = this[i]
        if (digit in '0'..'9') this[i] = zero + (digit - '0')
    }
}
