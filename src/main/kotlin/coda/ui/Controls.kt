// SPDX-License-Identifier: AGPL-3.0-or-later
// Desktop controls. The input/slider primitives retain the platform's keyboard and IME behavior.
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package coda.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

@Composable
internal fun detailColor(target: Color, duration: Int = 130): State<Color> =
    if (detailMotion) animateColorAsState(target, tween(duration)) else rememberUpdatedState(target)

/** The icon may be a passive indicator in a larger, toggleable list row. */
@Composable
internal fun CodaCheck(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?,
                       modifier: Modifier = Modifier, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val line = when {
        focused || checked -> colors.primary
        hover -> colors.onSurfaceVariant
        else -> colors.onSurfaceVariant.copy(.55f)
    }
    val progress by detailProgress(if (checked) 1f else 0f, 125)
    val empty = colors.surface
    val fill = colors.primary
    val box = RoundedCornerShape(5.dp)
    val hit = if (onCheckedChange == null) Modifier else Modifier
        .toggleable(checked,source,null,enabled,Role.Checkbox,onCheckedChange)
    Box(modifier.size(30.dp).then(if (enabled && onCheckedChange != null) hand else Modifier)
        .then(hit).alpha(if (enabled) 1f else .44f),Alignment.Center) {
        if (focused) Box(Modifier.size(23.dp).border(1.dp,colors.primary.copy(.60f),small))
        Box(Modifier.size(17.dp).drawBehind {
            drawRoundRect(lerp(empty, fill, progress), cornerRadius = androidx.compose.ui.geometry.CornerRadius(5.dp.toPx()))
        }.border(1.dp,line,box),Alignment.Center) {
            Icon(R.Check,null,Modifier.size(14.dp).graphicsLayer {
                alpha = progress
                scaleX = .65f + .35f * progress
                scaleY = scaleX
            },colors.onPrimary)
        }
    }
}

@Composable
internal fun CodaSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?,
                        modifier: Modifier = Modifier, enabled: Boolean = true,
                        source: MutableInteractionSource = remember { MutableInteractionSource() }) {
    val hover by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    val position by detailProgress(if (checked) 1f else 0f)
    val stretch by detailProgress(if (pressed && detailMotion) 1f else 0f, if (pressed) 70 else 150)
    val idle = colors.onSurfaceVariant.copy(if (hover) .54f else .36f)
    val travel = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val active = colors.primary
    Box(modifier.size(42.dp,30.dp).then(if (enabled) hand else Modifier)
        .then(if (onCheckedChange == null) Modifier else Modifier.toggleable(checked,source,null,enabled,Role.Switch,onCheckedChange))
        .alpha(if (enabled) 1f else .44f),Alignment.Center) {
        if (focused) Box(Modifier.size(42.dp,28.dp).border(1.dp,colors.primary,CircleShape))
        Box(Modifier.size(36.dp,22.dp).drawBehind {
            drawRoundRect(lerp(idle, active, position), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f))
        }.padding(2.dp)) {
            Box(Modifier.size(18.dp).graphicsLayer {
                val width = 3.dp.toPx() * stretch
                translationX = travel * ((14.dp.toPx() - width) * position + width / 2f)
                scaleX = 1f + width / size.width.coerceAtLeast(1f)
                scaleY = 1f - .06f * stretch
            }.shadow(2.dp, CircleShape).glassKnob(pressed))
        }
    }
}

@Composable
internal fun CodaSlider(value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier,
                        valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
                        steps: Int = 0, enabled: Boolean = true,
                        onValueChangeFinished: (() -> Unit)? = null) {
    val source = remember { MutableInteractionSource() }
    val focus = remember { FocusRequester() }
    // After a click or drag, let the arrow keys fine-tune this slider.
    LaunchedEffect(source, enabled) {
        if (enabled) source.interactions.collect {
            if (it is PressInteraction.Press || it is DragInteraction.Start) focus.requestFocus()
        }
    }
    val focused by source.collectIsFocusedAsState()
    val dragging by source.collectIsDraggedAsState()
    val pressed by source.collectIsPressedAsState()
    val scale by detailProgress(if (enabled && detailMotion && (dragging || pressed)) 1.16f else 1f, 110)
    val thumbWidth = if (LocalGlassTier.current == GlassTier.Off) 1f else 1.1f
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    state.value = value
    // Material's key handler captures the last composed position. An arrow
    // can arrive between a pointer release (or a previous key) and that frame.
    val update: (Float) -> Unit = { next ->
        state.value = next
        onValueChange(next)
    }
    val right = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val arrows = if (!enabled || steps == 0) Modifier else Modifier.onPreviewKeyEvent { event ->
        val direction = when (event.key) {
            Key.DirectionLeft -> -right
            Key.DirectionRight -> right
            Key.DirectionDown -> -1
            Key.DirectionUp -> 1
            else -> return@onPreviewKeyEvent false
        }
        when (event.type) {
            KeyEventType.KeyDown -> {
                val step = (valueRange.endInclusive - valueRange.start) / (steps + 1)
                val next = (state.value + direction * step).coerceIn(valueRange)
                if (next != state.value) update(next)
            }
            KeyEventType.KeyUp -> onValueChangeFinished?.invoke()
            else -> return@onPreviewKeyEvent false
        }
        true
    }
    Slider(state,update,modifier.focusRequester(focus).then(arrows).then(if (enabled) hand else Modifier.alpha(.5f)),
        enabled = enabled,
        interactionSource = source,onValueChangeFinished = onValueChangeFinished,
        thumb = {
            Box(Modifier.size(16.dp).graphicsLayer { scaleX = scale * thumbWidth; scaleY = scale }
                .shadow(2.dp,CircleShape).glassKnob(dragging || pressed)
                .border(1.dp,if (focused) colors.primary else Color.Black.copy(.12f), CircleShape))
        }, track = {
            val f = ((value-valueRange.start)/(valueRange.endInclusive-valueRange.start).coerceAtLeast(.00001f)).coerceIn(0f,1f)
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.outlineVariant)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(f).background(colors.primary))
            }
        })
}

internal enum class ImeEdit { Start, Commit, Cancel }

@Composable
internal fun CodaInput(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier,
                       hint: String = "", password: Boolean = false, enabled: Boolean = true,
                       onSubmit: (() -> Unit)? = null, search: Boolean = false, selectAll: Boolean = false,
                       prominent: Boolean = false, onLoginPaste: (() -> Unit)? = null,
                       onCompositionChange: ((ImeEdit) -> Unit)? = null, focusKey: Int? = null) {
    val session = LocalInputSession.current
    val input = remember { Any() }
    DisposableEffect(session) { onDispose { session?.editing(input, false) } }
    var focused by remember { mutableStateOf(false) }
    val hoverSource = remember { MutableInteractionSource() }
    val hover by hoverSource.collectIsHoveredAsState()
    val focus = remember { FocusRequester() }
    // A populated search row starts with a clickable icon. Target the
    // editor itself so reopening search still accepts typing and Ctrl+A.
    if (focusKey != null) LaunchedEffect(focusKey) { focus.requestFocus() }
    val active = enabled && focused
    val frame = when { prominent -> RoundedCornerShape(12.dp); search -> RoundedCornerShape(10.dp); else -> small }
    val fill by detailColor(when {
        prominent -> colors.onSurface.copy(if (hover && !active) .082f else .06f)
        active -> colors.surface
        else -> colors.surfaceVariant.copy(.70f)
    }, 110)
    val edge by detailColor(when {
        active -> colors.primary.copy(if (prominent) .46f else .78f)
        prominent -> Color.Transparent
        hover -> colors.onSurfaceVariant.copy(.44f)
        else -> colors.outlineVariant
    }, 110)
    // Keep the focus ring inside the field so tight rows never crop it or shift the text.
    val ring by detailColor(colors.primary.copy(when {
        !active -> 0f
        prominent -> .10f
        else -> .20f
    }), 110)
    Row(modifier.height(when { prominent -> 48.dp; search -> 35.dp; else -> 32.dp })
        .clip(frame).hoverable(hoverSource, enabled).drawWithCache {
            // Read animated colors only during drawing. The existing clip keeps
            // the inner half of each centered stroke, including rounded corners.
            val outline = frame.createOutline(size, layoutDirection, this)
            val focusStroke = Stroke(6.dp.toPx())
            val edgeStroke = Stroke(2.dp.toPx())
            onDrawWithContent {
                drawRect(fill)
                drawContent()
                if (ring.alpha > 0f) drawOutline(outline, ring, style = focusStroke)
                if (edge.alpha > 0f) drawOutline(outline, edge, style = edgeStroke)
            }
        }
        .padding(start = if (prominent) 16.dp else 10.dp, end = if (prominent) 4.dp else 6.dp)
        .alpha(if (enabled) 1f else .50f),Arrangement.spacedBy(8.dp),Alignment.CenterVertically) {
        if (password) Icon(R.Lock,null,Modifier.size(16.dp),colors.onSurfaceVariant)
        else if (prominent && onSubmit != null && value.isNotBlank()) {
            CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                Glyph(R.Search, "搜索", size = 18, hit = 18, onClick = onSubmit)
            }
        } else if (search) Icon(R.Search,null,Modifier.size(if (prominent) 18.dp else 17.dp),colors.onSurfaceVariant)
        // Keep the IME composition and selection local, including when a parent filters input.
        var editor by remember { mutableStateOf(TextFieldValue(value,
            when {
                selectAll -> androidx.compose.ui.text.TextRange(0, value.length)
                prominent -> androidx.compose.ui.text.TextRange(value.length)
                else -> androidx.compose.ui.text.TextRange.Zero
            })) }
        val displayed = if (editor.text == value) editor else TextFieldValue(value,
            if (prominent) androidx.compose.ui.text.TextRange(value.length) else editor.selection)
        // Compose ends composition with unchanged text both on explicit
        // confirmation and just before dispatching focus loss. Resolve this
        // case once the current input event has finished.
        var confirming by remember { mutableStateOf(false) }
        fun finishConfirmation() {
            if (!confirming) return
            confirming = false
            onCompositionChange?.invoke(if (focused) ImeEdit.Commit else ImeEdit.Cancel)
        }
        SideEffect {
            if (editor.text != value) {
                editor = displayed
                confirming = false
                onCompositionChange?.invoke(ImeEdit.Commit)
            } else finishConfirmation()
        }
        BasicTextField(displayed, { next ->
            if ((!password || onLoginPaste != null) && next.text != value && looksLikeLoginData(next.text)) {
                if (onLoginPaste != null) onLoginPaste() else session?.notify(LOGIN_PASTE_HINT)
            } else {
                if (onCompositionChange != null) {
                    finishConfirmation()
                    if (editor.composition == null && next.composition != null) onCompositionChange(ImeEdit.Start)
                    if (editor.composition != null && next.composition == null) {
                        if (editor.text == next.text) confirming = true else onCompositionChange(ImeEdit.Commit)
                    }
                }
                editor = next
                if (next.text != value) onValueChange(next.text)
            }
        },Modifier.weight(1f).fillMaxHeight().focusRequester(focus)
            .semantics { if (hint.isNotBlank()) contentDescription = hint }
            .onFocusChanged { focused = it.isFocused; session?.editing(input, it.isFocused) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
            singleLine = true, enabled = enabled,
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onSubmit?.invoke() }),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                imeAction = ImeAction.Done,
                keyboardType = if (password) KeyboardType.Password else KeyboardType.Text),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            cursorBrush = SolidColor(colors.primary), decorationBox = { input ->
                Box(Modifier.fillMaxSize(), Alignment.CenterStart) {
                    if (value.isEmpty()) Caption(hint,size = 13)
                    input()
                }
            })
        if (enabled && value.isNotEmpty()) CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
            Glyph(R.Cancel, if (prominent) "清除搜索" else "清空输入", size = if (prominent) 17 else 15,
                hit = if (prominent) 44 else 23) {
                confirming = false
                onCompositionChange?.invoke(ImeEdit.Commit)
                onValueChange("")
                focus.requestFocus()
            }
        }
    }
}

@Composable
internal fun CodaMenu(expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
                      offset: DpOffset = DpOffset.Zero, content: @Composable ColumnScope.() -> Unit) {
    if (!expanded) return
    // Compose Desktop sends preview keys to the owner window before the popup.
    // Dismiss this layer without forwarding Escape/shortcuts to its player or sheet.
    val tier = LocalGlassTier.current
    ModalGate.Enter(onDismissRequest, backdrop = tier != GlassTier.Off && tier != GlassTier.Still)
    val density = LocalDensity.current
    val edge = with(density) { 6.dp.roundToPx() }
    val pxOffset = with(density) { IntOffset(offset.x.roundToPx(), offset.y.roundToPx()) }
    var placedAbove by remember { mutableStateOf(false) }
    val provider = remember(pxOffset, edge) { MenuPosition(pxOffset, edge) { placedAbove = it } }
    Popup(provider, onDismissRequest, PopupProperties(focusable = true)) {
        val focus = LocalFocusManager.current
        FloatingPanel(Modifier.widthIn(min = 148.dp, max = 396.dp).then(modifier)
            .presentLayer(above = placedAbove)
            .onPreviewKeyEvent(ModalGate::handle).onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) false
                else when (it.key) {
                    Key.DirectionUp -> focus.moveFocus(FocusDirection.Previous)
                    Key.DirectionDown -> focus.moveFocus(FocusDirection.Next)
                    else -> false
                }
            }, radius = 18.dp, elevation = 12.dp, role = GlassRole.Menu) {
            val scroll = rememberScrollState()
            Column(Modifier.width(IntrinsicSize.Max).verticalScroll(scroll).padding(vertical = 6.dp)) {
                // The menu owns a separate surface, including its own control hints.
                CompositionLocalProvider(LocalPlayerHints provides null) { content() }
            }
        }
    }
}

/** Compact, keyboard reachable chooser for short mutually exclusive values. */
@Composable
internal fun Segments(labels: List<String>, current: Int, modifier: Modifier = Modifier,
                      equalWidths: Boolean = false, onChange: (Int) -> Unit) {
    Row(modifier.selectableGroup().clip(small).background(colors.onSurface.copy(.065f)).padding(2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        labels.forEachIndexed { index, text ->
            val chosen = current == index
            val source = remember { MutableInteractionSource() }
            val hover by source.collectIsHoveredAsState()
            val focus by source.collectIsFocusedAsState()
            val corner = RoundedCornerShape(6.dp)
            val dark = colors.surface.luminance() <= .5f
            val bg by detailColor(when {
                chosen -> if (dark) colors.onSurface.copy(.18f) else Color.White
                hover -> colors.onSurface.copy(.055f)
                else -> Color.Transparent
            })
            val rim = if (chosen && LocalGlassTier.current != GlassTier.Off)
                Modifier.glassEdge(corner, dark, raised = false) else Modifier
            if (index != 0) Box(Modifier.width(1.dp).height(13.dp)
                .background(if (chosen || current == index - 1) Color.Transparent else colors.onSurface.copy(.13f)))
            Box((if (equalWidths) Modifier.weight(1f) else Modifier)
                .then(if (chosen) Modifier.shadow(2.dp, corner) else Modifier)
                .clip(corner).drawBehind { drawRect(bg) }.then(rim).then(hand)
                .focusRing(focus, corner)
                .selectable(chosen, source, indication = null, role = Role.Tab) { if (!chosen) onChange(index) }
                .heightIn(min = if (equalWidths) 28.dp else 25.dp)
                .padding(horizontal = if (equalWidths) 3.dp else 10.dp), Alignment.Center) {
                Line(text, size = if (equalWidths) 13 else 12, color = colors.onSurface,
                    weight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}
