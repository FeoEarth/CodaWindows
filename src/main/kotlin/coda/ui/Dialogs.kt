// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.key.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.focus.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Includes nested prompts, e.g. a browser permission above the login sheet.
 * The window's preview handler must leave these keys to the modal layer. */
internal object ModalGate {
    private class Layer(val dismiss: State<() -> Unit>, val backdrop: State<Boolean>)
    private val sheets = mutableStateListOf<Layer>()
    private var passiveBackdrops by mutableIntStateOf(0)
    val active get() = sheets.isNotEmpty()
    val needsBackdrop get() = sheets.any { it.backdrop.value } || passiveBackdrops > 0
    @Composable fun Enter(onDismiss: () -> Unit, backdrop: Boolean = false) {
        val dismiss = rememberUpdatedState(onDismiss)
        // A quality change must not move an older sheet above a nested prompt.
        val sampling = rememberUpdatedState(backdrop)
        DisposableEffect(Unit) {
            val layer = Layer(dismiss, sampling)
            sheets.add(layer)
            onDispose { sheets.remove(layer) }
        }
    }

    @Composable fun HoldBackdrop(enabled: Boolean = true) {
        if (!enabled) return
        DisposableEffect(Unit) {
            passiveBackdrops++
            onDispose { passiveBackdrops = (passiveBackdrops - 1).coerceAtLeast(0) }
        }
    }

    // When a dialog has no text field, focus can stay on the Compose window.
    // Escape dismisses the topmost prompt only. Never invoke its primary action.
    fun handle(event: KeyEvent): Boolean {
        val dismiss = sheets.lastOrNull()?.dismiss ?: return false
        if (event.key != Key.Escape) return false
        if (event.type == KeyEventType.KeyDown) dismiss.value()
        return true
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun CodaSheet(onDismiss: () -> Unit, width: Dp = 480.dp, height: Dp = 600.dp,
                       content: @Composable ColumnScope.() -> Unit) {
    ModalGate.Enter(onDismiss, backdrop = true)
    val dim = if (colors.surface.luminance() < .4f) .28f else .14f
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        scrimColor = Color.Black.copy(dim))) {
        val radius = if (height == Dp.Unspecified && width <= 370.dp) 28.dp else 24.dp
        val frame = Modifier.padding(12.dp).widthIn(max = width).fillMaxWidth()
            .then(if (height == Dp.Unspecified) Modifier else Modifier.heightIn(max = height).fillMaxHeight())
        FloatingPanel(frame.presentLayer(), radius, 22.dp) {
            Column(Modifier.fillMaxWidth().focusInput().onPreviewKeyEvent(ModalGate::handle), content = content)
        }
    }
}

/** A bounded body scrolls independently from the decision buttons. */
@Composable
internal fun CodaDialog(title: String, onDismiss: () -> Unit, accept: String, onAccept: () -> Unit,
                        enabled: Boolean = true, cancel: String? = "取消",
                        secondary: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    CodaSheet(onDismiss,456.dp,Dp.Unspecified) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, top = 15.dp, end = 15.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title,Modifier.weight(1f),style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2,overflow = TextOverflow.Ellipsis)
            PanelClose(onDismiss)
        }
        val scroll = rememberScrollState()
        Box(Modifier.weight(1f,fill = false).heightIn(max = 410.dp).fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(start = 20.dp,end = 20.dp,bottom = 18.dp),
                Arrangement.spacedBy(10.dp),content = content)
            Box(Modifier.matchParentSize()) { VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight()) }
        }
        HorizontalDivider(Modifier.padding(horizontal = 18.dp),color = colors.onSurface.copy(.08f))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),verticalAlignment = Alignment.CenterVertically) {
            secondary?.invoke()
            Spacer(Modifier.weight(1f))
            if (cancel != null) DialogButton(cancel,onClick = onDismiss)
            DialogButton(accept,primary = true,enabled = enabled,onClick = onAccept)
        }
    }
}

// MainWindow.ToastOverlay and ToastCenter. No pointer target over the top bar.
internal class Notice(val message: String, val scan: ScanResult? = null) {
    val durationMs = (if (scan?.playKey == null) 3000L else 6000L) +
        1500L * (message.lineSequence().count { it.isNotBlank() } - 1).coerceIn(0, 4)
}

@Composable
internal fun Session.CodaMessages(modifier: Modifier = Modifier) {
    val motion = detailMotion
    AnimatedContent(notice,modifier,transitionSpec = {
        if (!motion) (EnterTransition.None togetherWith ExitTransition.None) using null
        else (slideInVertically(tween(240)) { -it } + fadeIn(tween(180))) togetherWith
            (slideOutVertically(tween(160)) { -it } + fadeOut(tween(120))) using SizeTransform(clip = false)
    }, contentAlignment = Alignment.TopCenter) { current ->
        if (current != null) {
            val tier = LocalGlassTier.current
            ModalGate.HoldBackdrop(tier != GlassTier.Off && tier != GlassTier.Still)
            FloatingPanel(Modifier.padding(horizontal = 16.dp).widthIn(max = 460.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, radius = 20.dp, elevation = 8.dp,
                role = GlassRole.Toolbar) {
                Row(Modifier.padding(17.dp, 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(current.message, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium,
                        fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
                    current.scan?.takeIf { it === scanResult }?.let { PlayScanResult(it) }
                }
            }
        }
    }
}

@Composable
internal fun DialogButton(text: String, modifier: Modifier = Modifier, primary: Boolean = false,
                          enabled: Boolean = true, destructive: Boolean = false, onClick: () -> Unit) {
    val dark = colors.surface.luminance() < .4f
    val fill by detailColor(when {
        !enabled -> colors.onSurface.copy(.065f)
        destructive -> colors.error.copy(.12f)
        primary -> if (dark) colors.primary else colors.secondary
        else -> colors.onSurface.copy(if (dark) .12f else .075f)
    })
    val ink = when {
        !enabled -> colors.onSurface.copy(.48f)
        destructive -> colors.error
        primary -> colors.onPrimary
        else -> colors.onSurface
    }
    val sheen = remember(primary) {
        Brush.verticalGradient(listOf(Color.White.copy(if (primary) .12f else .055f), Color.Transparent))
    }
    Box(modifier.widthIn(min = 76.dp).height(34.dp).clip(CircleShape).drawBehind { drawRect(fill) }
        .then(if (enabled) Modifier.background(sheen).capsuleAction(onClick) else
            Modifier.semantics { role = Role.Button; disabled() }).padding(horizontal = 14.dp),Alignment.Center) {
        Line(text,size = 13,weight = if (primary) FontWeight.SemiBold else FontWeight.Medium,color = ink)
    }
}

@Composable
internal fun PanelClose(dismiss: () -> Unit, label: String = "关闭") {
    Box(Modifier.background(colors.onSurface.copy(.065f), CircleShape)) {
        Glyph(R.Close,label,size = 16,hit = 30,onClick = dismiss)
    }
}

/** Short macOS alert or text prompt. The decision row stays outside the scrollable message. */
@Composable
internal fun CodaAlert(title: String, message: String, dismiss: () -> Unit, confirm: String,
                       submit: () -> Unit, valid: Boolean, single: Boolean, destructive: Boolean,
                       input: (@Composable () -> Unit)? = null) {
    val document = single && input == null && message.length > 500
    CodaSheet(dismiss, if (document) 680.dp else if (input == null) 316.dp else 344.dp, Dp.Unspecified) {
        val scroll = rememberScrollState()
        val cancel = remember { FocusRequester() }
        // With no editor the initially focused action must be safe for credentials and deletes.
        if (input == null) LaunchedEffect(Unit) { cancel.requestFocus() }
        Box(Modifier.fillMaxWidth().weight(1f,fill = false).heightIn(max = if (document) 580.dp else 350.dp)) {
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(22.dp,22.dp,22.dp,0.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Image(appIconPainter(),null,Modifier.size(60.dp).shadow(5.dp,RoundedCornerShape(14.dp)))
                Spacer(Modifier.height(12.dp))
                Text(title,style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center)
                if (message.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    if (document) androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    } else Text(message,style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        textAlign = if (message.length > 80 || message.contains('\n')) TextAlign.Start else TextAlign.Center)
                }
            }
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd)
                    .fillMaxHeight().padding(vertical = 10.dp))
            }
        }
        if (input != null) Column(Modifier.fillMaxWidth().padding(start = 20.dp,end = 20.dp,top = 16.dp)) { input() }
        Row(Modifier.fillMaxWidth().padding(20.dp,18.dp,20.dp,20.dp), Arrangement.spacedBy(10.dp)) {
            if (!single) DialogButton("取消",Modifier.weight(1f).focusRequester(cancel),onClick = dismiss)
            DialogButton(confirm,Modifier.weight(1f).then(if (single) Modifier.focusRequester(cancel) else Modifier),
                primary = true,enabled = valid,destructive = destructive,onClick = submit)
        }
    }
}
