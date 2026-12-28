// SPDX-License-Identifier: AGPL-3.0-or-later
// Windows adaptation of Wow-CaiCai/Coda 0.1.7 AccountSwitcherPopover and AccountSwitcherCard.
package coda.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.core.*
import kotlinx.coroutines.*

internal data class AccountCard(val source: Source, val account: Account?) {
    val current get() = account?.id == source.account
}

internal fun cards(platforms: List<Source>, accounts: List<Account>): List<AccountCard> =
    platforms.filterNot { it.matchOnly }.flatMap { source ->
        val signed = accounts.filter { it.sourceId == source.id }.map { AccountCard(source,it) }
        if (source.account == null) signed + AccountCard(source,null) else signed
    }

internal fun PlatformState.switcherLabel(count: Int) = when {
    count > 0 -> "$count 个平台"
    sources.any { !it.matchOnly } -> "平台与账号"
    else -> "添加音乐平台"
}

@Composable
internal fun Session.AccountAvatar(source: Source, account: Account?, size: Int = 34) {
    val canLoad = account != null && account.id == source.account && !account.avatar.isNullOrBlank() && !account.expired
    Box(Modifier.size(size.dp).clip(CircleShape).background(colors.surface),Alignment.Center) {
        if (canLoad) {
            Cover(Song(source.id,account.id,account.name,cover = account.avatar,kind = "ACCOUNT_AVATAR",
                accountId = account.id, installation = source.installation),Modifier.fillMaxSize(), thumbnail = size.dp)
        } else if (account != null) {
            Box(Modifier.fillMaxSize().background(colors.primaryContainer),Alignment.Center) {
                val name = reviewLabel(account.name).ifBlank { "?" }
                Line(name.substring(0,name.offsetByCodePoints(0,1)),size = (size * .43f).toInt(),color = colors.onPrimaryContainer)
            }
        } else SourceMark(platformMarks.declaration(source),source.name,size)
    }
}

@Composable
internal fun Session.AccountSwitcher(inlineLabel: String? = null, iconOnly: Boolean = false) {
    val state by online.state.collectAsState()
    val count = aggregate(state.sources).size
    var open by remember(selection) { mutableStateOf(false) }
    var switching by remember(selection) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val angle by detailProgress(if (open) 180f else 0f, 160)
    Box {
        if (inlineLabel != null) {
            Row(Modifier.focusRequester(focus).clip(small)
                .semantics { contentDescription = "切换参与聚合的平台" }
                .control(!switching, { open = !open }), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Image(appIconPainter(), null, Modifier.size(16.dp).clip(RoundedCornerShape(4.dp)))
                Line(inlineLabel, size = 13, color = colors.onSurfaceVariant, weight = FontWeight.Medium)
            }
        } else GlassCapsule(Modifier.height(36.dp).widthIn(max = 215.dp)) {
            Row(Modifier.fillMaxHeight().focusRequester(focus)
                .then(if (switching) Modifier.semantics { disabled() } else Modifier.capsuleAction { open = !open })
                .padding(start = 8.dp, end = if (iconOnly) 8.dp else 12.dp),
                Arrangement.spacedBy(if (iconOnly) 2.dp else 8.dp), Alignment.CenterVertically) {
                Image(appIconPainter(),null,Modifier.size(22.dp).clip(RoundedCornerShape(6.dp)))
                if (!iconOnly) Line(state.switcherLabel(count),weight = FontWeight.SemiBold)
                if (switching) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                else Icon(R.ExpandMore,"切换参与聚合的平台",Modifier.size(15.dp).graphicsLayer { rotationZ = angle },colors.onSurfaceVariant)
            }
        }
        if (!open) return@Box
        fun dismiss() { open = false }
        CodaPopover(300.dp, ::dismiss, above = false, radius = 20.dp, maxHeight = 460.dp) {
            val entries = cards(ordered(state.sources),state.accounts)
            val scroll = rememberLazyListState()
            val first = remember { FocusRequester() }
            DisposableEffect(Unit) {
                onDispose { if (!open) runCatching { focus.requestFocus() } }
            }
            LaunchedEffect(Unit) { first.requestFocus() }
            Box {
                LazyColumn(Modifier.fillMaxWidth().focusRequester(first).focusGroup(),scroll,
                    PaddingValues(12.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(entries, key = { it.source.id to it.account?.id }) { entry ->
                        val account = entry.account
                        val source = entry.source
                        val enabled = entry.current && aggregation.includes(source)
                        AccountOption(entry,state,enabled,!switching) {
                            when {
                                account?.expired == true && !enabled -> { dismiss(); go(Page.Account,source.id) }
                                entry.current -> work { participate(source.id, account == null, !enabled) }
                                else -> {
                                    switching = true
                                    work {
                                        try { online.select(source.id,account?.id) }
                                        finally { switching = false }
                                    }
                                }
                            }
                        }
                    }
                    if (entries.isEmpty()) item {
                        Column(Modifier.padding(6.dp),Arrangement.spacedBy(10.dp)) {
                            Title("还没有音乐平台",size = 15)
                            PreferenceNote("启用插件后，可在这里选择参与推荐和音乐库的平台。")
                            val step = state.platformStep()
                            Pill(step.label,R.Extension,true) { dismiss(); go(step.page) }
                        }
                    } else item {
                        Row(Modifier.fillMaxWidth().clip(small).action { dismiss(); go(Page.Account) }
                            .padding(horizontal = 8.dp,vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                            Line("管理账号", Modifier.weight(1f))
                            Icon(R.ChevronRight,null,Modifier.size(17.dp),colors.onSurfaceVariant)
                        }
                    }
                }
                Box(Modifier.matchParentSize()) {
                    VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
        }
    }
}

@Composable
internal fun Session.AccountOption(entry: AccountCard, state: PlatformState, active: Boolean,
                                  enabled: Boolean, onClick: () -> Unit) {
    val (source, account) = entry
    val plugin = state.plugins.find { it.id == source.pluginId }
    val brand = platformMarks.declaration(source)
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val hover by interactions.collectIsHoveredAsState()
    val pressed by interactions.collectIsPressedAsState()
    val shape = RoundedCornerShape(16.dp)
    val palette = remember(brand?.palette, source.id, active) {
        accountCardColors(source.id, brand?.palette.orEmpty(), active)
    }
    val scale by if (!detailMotion) rememberUpdatedState(1f) else animateFloatAsState(when {
        pressed -> .98f
        hover -> 1.015f
        else -> 1f
    }, spring(dampingRatio = .8f, stiffness = 580f))
    val invalid = account?.expired == true || source.problem != null
    val membership by produceState("", account, source, plugin?.version) {
        value = ""
        if (account != null && entry.current && !invalid && "getMembership" in source.members) {
            val binding = runCatching { app.transferIdentity(source.id) }.getOrNull() ?: return@produceState
            val cached = memberships[source.id to binding]
            if (cached != null && System.nanoTime() - cached.first < 300_000_000_000L) value = cached.second
            else try {
                val label = withTimeout(10_000) { reviewLabel(online.membership(source.id)) }
                ensureActive()
                if (app.transferIdentity(source.id) == binding) {
                    memberships[source.id to binding] = System.nanoTime() to label
                    value = label
                }
            } catch (failure: Exception) {
                ensureActive()
                value = "会员信息暂不可用"
            }
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
        .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (pressed) .85f else 1f }
        .clip(shape).drawWithCache {
            val base = Brush.verticalGradient(listOf(palette[1], palette[3]))
            val glow = Brush.radialGradient(listOf(palette[0], palette[0].copy(0f)),
                center = Offset(size.width * .28f, size.height * .26f), radius = size.width * .52f)
            val shade = Brush.verticalGradient(listOf(palette[2].copy(0f), palette[2].copy(.55f)),
                startY = size.height * .5f)
            onDrawBehind {
                drawRect(base)
                if (active) {
                    drawRect(glow)
                    drawRect(shade)
                }
            }
        }
        .border(if (focused) 2.dp else .5.dp, if (focused) colors.primary else colors.onSurface.copy(.08f), shape)
        .semantics { selected = active }
        .then(if (enabled) hand else Modifier).clickable(interactions,null,enabled,role = Role.Button,onClick = onClick)
        .padding(horizontal = 12.dp),Arrangement.spacedBy(10.dp),Alignment.CenterVertically) {
        if (account == null) {
            Box(Modifier.size(40.dp).background(Color.White.copy(.15f), CircleShape).drawBehind {
                val stroke = 1.5.dp.toPx()
                drawCircle(Color.White.copy(.6f), radius = size.minDimension / 2 - stroke / 2,
                    style = Stroke(stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))))
            }, Alignment.Center) {
                Icon(R.Person, null, Modifier.size(21.dp), Color.White.copy(.85f))
            }
        } else Box(Modifier.border(1.5.dp, Color.White.copy(.9f), CircleShape)) {
            AccountAvatar(source, account, 40)
        }
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.background(colors.surface, CircleShape)) { SourceMark(brand, source.name, 16) }
                Line(reviewLabel(source.name), Modifier.weight(1f), 14, Color.White, FontWeight.Bold)
                Line(when {
                    !entry.current -> "切换账号"
                    active -> "当前 · 已参与聚合"
                    else -> "当前 · 未参与聚合"
                }, size = 11, color = Color.White)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (account != null) Box(Modifier.background(Color.White, CircleShape).padding(2.dp)
                    .size(6.dp).background(when {
                        invalid -> Color(0xFFD93D44)
                        entry.current -> Color(0xFF2AA260)
                        else -> Color(0xFF85858F)
                    }, CircleShape))
                Line(listOfNotNull(account?.let { reviewLabel(it.name) } ?: "游客", when {
                    invalid -> if (account?.expired == true) "已过期" else "暂不可用"
                    account == null -> if (active) "已选中" else "点击选用"
                    else -> membership.takeIf(String::isNotBlank)
                }).joinToString(" · "), size = 12, color = Color.White.copy(.95f))
            }
        }
        Box(Modifier.size(22.dp).background(if (active) Color.White else Color.Black.copy(.2f), CircleShape),
            Alignment.Center) {
            Icon(if (active) R.Check else R.Remove, if (active) "已参与聚合" else "未参与聚合",
                Modifier.size(15.dp), if (active) colors.primary else Color.White)
        }
    }
}

// FlowingMixArtwork at rest. Keep text legible even on a plugin-supplied white palette.
internal fun accountCardColors(id: String, palette: List<String>, active: Boolean): List<Color> {
    val provided = palette.mapNotNull { it.removePrefix("#").takeIf { code -> code.length == 6 }
        ?.toIntOrNull(16)?.let { rgb -> Color(rgb or 0xff000000.toInt()) } }.take(4)
    val hue = (id.hashCode() and 0xffff) % 360f
    val tones = listOf(.55f, .38f, .25f, .28f)
    return tones.mapIndexed { index, tone ->
        val color = provided.getOrNull(index) ?: provided.firstOrNull()?.let {
            lerp(it, Color.Black, index * .15f)
        } ?: Color.hsl((hue + index * 13f) % 360, .61f, tone)
        val grey = color.red * .299f + color.green * .587f + color.blue * .114f
        val ink = if (active) color else lerp(Color(grey, grey, grey), color, .22f)
        val limit = if (active) .14f else .105f
        val factor = kotlin.math.sqrt(limit / ink.luminance().coerceAtLeast(limit))
        Color(ink.red * factor, ink.green * factor, ink.blue * factor)
    }
}
