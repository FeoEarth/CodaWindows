// SPDX-License-Identifier: AGPL-3.0-or-later
// Player bar and full player based on Wow-CaiCai/Coda v0.1.7.
package coda.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.foundation.window.WindowDraggableArea
import coda.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt
import kotlin.math.abs

// AdaptiveCapsulePlayerBar.expandGesture. The bottom 11 dp belong to the
// scrubber, whose horizontal gesture must survive drifting off the rail.
internal fun expandPlayer(translation: Float, predicted: Float) =
    translation <= -8 && (translation < -24 || predicted < -60)

private fun Session.expandOnDrag(scrubber: Boolean = true) = Modifier.pointerInput(scrubber) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        if (scrubber && down.position.y >= size.height - 11.dp.toPx()) return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var dragging = false
        while (true) {
            val move = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
            tracker.addPosition(move.uptimeMillis, move.position)
            val y = (move.position.y - down.position.y) / density
            if (y <= -8) dragging = true
            if (dragging) move.consume()
            if (!move.pressed) {
                if (dragging && expandPlayer(y, y + tracker.calculateVelocity().y / density * .2f) && !full)
                    runCommand(Command.Full)
                break
            }
        }
    }
}

@Composable
internal fun Session.playbackLayout(): Playback = playerDisplay

// Only throttle unassisted forward progress. Scrubbing, pausing and track
// changes must reflect the latest sample, even inside the same display interval.
internal fun sameProgressInterval(previous: Playback, next: Playback, interval: Int) =
    previous.currentId == next.currentId && previous.durationMs == next.durationMs &&
        previous.playing && next.playing && !previous.loading && !next.loading &&
        next.positionMs - previous.positionMs in 0L until interval.toLong()

internal fun sameRailPosition(previous: Playback, next: Playback, interval: Int) =
    sameProgressInterval(previous, next, interval) &&
        previous.positionMs / 1000 == next.positionMs / 1000

@Composable
private fun Session.railClock(): State<Playback> {
    LocalPlayerFrame.current?.let { return it }
    val interval = when {
        !graphics.accelerated -> 170
        graphics.quality == FluidQuality.Low -> 160
        else -> 80
    }
    val clock = remember(player, interval) {
        player.state.distinctUntilChanged { a, b -> sameRailPosition(a, b, interval) }
    }
    return clock.collectAsState(player.state.value)
}

@Composable
private fun Session.LiveSeekBar(p: Playback, seek: SeekPreview, modifier: Modifier, thickness: Float, capsule: Boolean = false,
                                live: Boolean = !background && !full) {
    // The shell stays composed underneath the full player. Stop its clock
    // collector while covered, but use a fresh sample during the transition.
    val clock = if (live) railClock() else rememberUpdatedState(player.state.value)
    SeekBar(p, clock, seek, modifier, thickness, capsule)
}

// MainWindow.compactBottomChrome uses IOSMiniPlayerBar even on macOS.
// Keep the extra commands in a context menu without adding a fourth button.
@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun Session.MiniBar() {
    val p = playbackLayout()
    val song = p.song
    var menu by remember(p.currentId) { mutableStateOf<IntOffset?>(null) }
    Box(Modifier.fillMaxSize().then(if (song != null) expandOnDrag(scrubber = false) else Modifier)
        .onPointerEvent(PointerEventType.Press) { event ->
            if (event.buttons.isSecondaryPressed && event.changes.none { it.isConsumed }) {
                if (song == null) openMainMenu() else menu = event.changes.firstOrNull()?.position?.round()
                event.changes.forEach { it.consume() }
            }
        }) {
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 40.dp, max = 50.dp).clip(small)
                .then(if (song == null) Modifier else Modifier.semantics { contentDescription = "展开正在播放" }
                    .action { runCommand(Command.Full) }),
                Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                // A locked desktop window can outlive the queue. Reuse the
                // empty artwork slot so the compact transport never moves.
                if (song == null && overlay) LyricButton(null, 40)
                else Cover(song, Modifier.size(40.dp).shadow(3.dp, small).clip(small), thumbnail = 40.dp)
                Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
                    Line(song?.title ?: "未在播放", size = 14, weight = FontWeight.SemiBold)
                    if (p.error != null && p.accessHelp != null) PlaybackSubtitle(p, size = 12)
                    else Line(p.error ?: song?.artist?.ifBlank { "Coda" } ?: "Coda", size = 12,
                        color = if (p.error != null) colors.error else colors.onSurfaceVariant)
                }
            }
            Transport(p, order = false, hit = 36, size = 20)
        }
        menu?.let { position ->
            Box(Modifier.offset { position }.size(1.dp)) {
                Extra(p, dismiss = { menu = null })
            }
        }
    }
}

@Composable
internal fun Session.Controls() {
    val p = playbackLayout()
    val item = p.current
    val song = item?.song
    val enabled = song != null
    val seek = remember(p.currentId) { SeekPreview(p.currentId) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(52.dp)
        .then(if (enabled) expandOnDrag() else Modifier), contentAlignment = Alignment.Center) {
        val layout = CapsulePlan(maxWidth.value)
        val hit = layout.hit
        Row(Modifier.fillMaxWidth().padding(horizontal = layout.inset.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (layout.split) {
                Transport(p, layout.order, hit, 19)
                Spacer(Modifier.width(10.dp))
            }
            Box(Modifier.weight(1f).height(52.dp)) {
                // Keep two lines above the seek track when larger text needs more room.
                val largeText = LocalDisplayScale.current.font > 110
                Row(Modifier.fillMaxWidth().padding(top = if (largeText) 1.dp else 3.dp)
                    .height(if (largeText) 44.dp else 40.dp).clip(small)
                    .semantics { if (enabled) contentDescription = "展开正在播放" }
                    .then(if (enabled) Modifier.action { runCommand(Command.Full) } else Modifier),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                    val artworkShape = RoundedCornerShape(7.dp)
                    if (layout.cover) Cover(song, Modifier.size(32.dp).shadow(3.dp, artworkShape).clip(artworkShape)
                        .border(.5.dp, colors.onSurface.copy(.08f), artworkShape), thumbnail = 32.dp)
                    Column(Modifier.weight(1f)) {
                        Row(Modifier.fillMaxWidth(),Arrangement.spacedBy(4.dp),Alignment.CenterVertically) {
                            Text(song?.title ?: "未在播放",Modifier.weight(1f,fill = false),fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,lineHeight = 18.sp,maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            if (song != null && layout.favorite) Heart(song,inline = true)
                        }
                        PlaybackSubtitle(p, seek, size = 12)
                    }
                }
                LiveSeekBar(p, seek, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(11.dp),
                    thickness = 2.5f, capsule = true)
            }
            if (layout.split) Extra(p, layout)
            Spacer(Modifier.width(layout.utilityGap.dp))
            if (layout.split) {
                if (layout.panels) {
                    LyricButton(item?.id, layout.utilityHit)
                    Glyph(Mirror.FormatListBulleted, "播放队列", queue, enabled && p.radioSource == null, 19, layout.utilityHit) {
                        runCommand(Command.Queue)
                    }
                    Spacer(Modifier.width(layout.utilityGap.dp))
                }
                DevicePicker(layout.utilityHit)
                Loudness(p, maxOf(32, layout.utilityHit))
            } else {
                Transport(p, false, hit, 18, previous = layout.previous)
                if (layout.more) Extra(p, layout)
            }
        }
    }
}

@Composable
private fun Session.PlaybackSubtitle(p: Playback, seek: SeekPreview? = null, size: Int = 11) {
    val song = p.song
    val preview = remember(seek, p) {
        derivedStateOf { if (seek?.tracking == true) seek.elapsed(p) / 1000 else null }
    }.value
    val line = when {
        preview != null && seek != null -> time(preview * 1000) + "  /  " + time(seek.duration(p))
        song == null -> "Coda"
        p.error != null -> p.error.orEmpty()
        p.mixTarget != null -> "混音 ${p.mixPercent ?: 0}% · ${p.mixTarget}"
        p.loading -> "正在加载…"
        else -> listOf(song.artist, song.album).filter(String::isNotBlank).joinToString(" — ").ifBlank { "Coda" }
    }
    val help = p.accessHelp
    if (preview == null && p.error != null && help != null) {
        Line("权限引导 ›  $line", Modifier.fillMaxWidth().action { accessGuide = help }, size, colors.primary)
    } else Line(line, size = size, color = if (p.error == null) colors.onSurfaceVariant else colors.error)
}

// Match AppleMusicCapsuleScrubber / NowPlayingScrubber. A late duration
// correction must not move the preview or change the target on release.
internal class SeekPreview(private val slot: String?) {
    private var captured by mutableStateOf<Long?>(null)
    private var fraction by mutableFloatStateOf(0f)
    val tracking get() = captured != null

    fun update(value: Float?, p: Playback) {
        if (value == null || slot == null || slot != p.currentId || p.durationMs <= 0) {
            captured = null
            return
        }
        if (captured == null) captured = p.durationMs
        fraction = value.coerceIn(0f, 1f)
    }

    fun duration(p: Playback) = captured ?: p.durationMs.coerceAtLeast(0)
    fun elapsed(p: Playback) = if (tracking) (fraction.toDouble() * duration(p)).toLong()
        else p.positionMs.coerceIn(0, duration(p))

    fun target(value: Float, live: Playback): Long? {
        if (slot == null || slot != live.currentId || live.durationMs <= 0 || !value.isFinite()) return null
        return (value.coerceIn(0f, 1f).toDouble() * duration(live)).toLong().coerceAtMost(live.durationMs)
    }
}

@Composable
private fun Session.SeekBar(p: Playback, clock: State<Playback>, seek: SeekPreview, modifier: Modifier, thickness: Float,
                            capsule: Boolean = false, immersive: Boolean = false) {
    key(p.currentId) {
        PlayerRail({
            val sample = clock.value
            if (sample.currentId == p.currentId) sample.positionMs.toFloat() / sample.durationMs.coerceAtLeast(1) else 0f
        }, modifier, "播放进度", thickness,
            p.currentId != null && p.durationMs > 0, immersive = immersive, capsule = capsule,
            keyStep = 5000f / p.durationMs.coerceAtLeast(1), onPreview = { seek.update(it, p) }) { value ->
            val item = p.currentId ?: return@PlayerRail
            seek.target(value, player.state.value)?.let { player.seekFor(item, it) }
        }
    }
}

@Composable
private fun Session.Progress(scale: Float) {
    val p = playbackLayout()
    val clock = if (background) rememberUpdatedState(p) else railClock()
    val seek = remember(p.currentId) { SeekPreview(p.currentId) }
    // Keep sub-second samples for scrubbing. Only rebuild the text when
    // the displayed second actually changes, including during a drag.
    val elapsed by remember(clock, seek) { derivedStateOf { seek.elapsed(clock.value) / 1000 } }
    val remaining by remember(clock, seek) {
        derivedStateOf { (seek.duration(clock.value) - seek.elapsed(clock.value)) / 1000 }
    }
    // Keep 21 dp for the quality selector even on the 40 dp short-window row.
    val short = scale < .9f
    SeekBar(p, clock, seek, Modifier.fillMaxWidth().height(if (short) 17.dp else minOf(24f, 24 * scale).dp),
        7 * scale, immersive = true)
    Spacer(Modifier.height(if (short) 2.dp else (5 * scale).dp))
    val tint = Color.White.copy(.65f)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Box(Modifier.weight(1f), Alignment.CenterStart) { Line(time(elapsed * 1000), size = 11, color = tint) }
        QualityBadge(p)
        Box(Modifier.weight(1f), Alignment.CenterEnd) {
            Line(time(remaining * 1000, remaining = true), size = 11, color = tint)
        }
    }
}

private fun Playback.canRejectRadio(state: PlatformState): Boolean {
    val track = song ?: return false
    return track.sourceId == radioSource && state.sources.any {
        it.id == radioSource && it.account.orEmpty() == track.accountId &&
            it.installation == track.installation && "dislikeSong" in it.members
    }
}

// PlayerService.fmTrash advances first. A late response must not skip the new song.
private fun Session.rejectRadio(snapshot: Playback) {
    val song = snapshot.song ?: return
    val item = snapshot.currentId ?: return
    if (player.state.value.currentId != item || !snapshot.canRejectRadio(online.state.value)) return
    player.advanceRadio(item)
    work("已反馈") { online.rejectRecommendation(song, daily = false) }
}

@Composable
private fun Session.Transport(p: Playback, order: Boolean, hit: Int, size: Int, previous: Boolean = true, large: Boolean = order && full) {
    val enabled = p.currentId != null
    val small = if (large) (size * .61f).roundToInt() else 16
    if (order && p.radioSource != null) {
        val state by online.state.collectAsState()
        Glyph(R.DeleteOutline, "不喜欢并切到下一首",enabled = p.canRejectRadio(state), size = small, hit = hit) {
            rejectRadio(p)
        }
    } else if (order) {
        val mode = if (p.shuffle) "随机播放" else "顺序播放"
        Glyph(R.Shuffle, "播放顺序 · $mode", p.shuffle,
            enabled, small, hit) { runCommand(Command.Order) }
    }
    if (previous) Glyph(R.FastRewind, "上一首  " + commands.label(Command.Previous), enabled = enabled && p.radioSource == null, size = size, hit = hit) { player.previous() }
    Box(contentAlignment = Alignment.Center) {
        val scene = LocalChromeGlass.current
        if (enabled && scene.tier != GlassTier.Off) {
            GlassFace(Modifier.size((hit - 4).coerceAtLeast(1).dp).graphicsLayer(), scene, GlassRole.Control, CircleShape)
        }
        val retry = !p.playing && p.error != null
        val label = when { retry -> "重试播放"; p.playing -> "暂停"; else -> "播放" }
        Glyph(when { retry -> R.Refresh; p.playing -> R.Pause; else -> R.PlayArrow },
            "$label  " + commands.label(Command.Toggle), enabled = enabled,
            size = (if (large) (size * 40f / 28f).roundToInt() else size + 5).coerceAtMost(hit - 4), hit = hit) { player.toggle() }
        if (p.loading) CircularProgressIndicator(Modifier.size((hit - 2).dp), color = LocalContentColor.current.copy(.55f), strokeWidth = 1.5.dp)
    }
    Glyph(R.FastForward, "下一首  " + commands.label(Command.Next), enabled = enabled, size = size, hit = hit) { player.next() }
    if (order) Glyph(if (p.repeat == Repeat.ONE) R.RepeatOne else R.Repeat, "循环模式 · " + p.repeat.label(),
        p.repeat != Repeat.OFF, enabled && p.radioSource == null, small, hit) { cycle(p) }
}

private fun Session.volumeWheel() = Modifier.pointerInput(player) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Scroll) continue
            val change = event.changes.firstOrNull() ?: continue
            val delta = change.scrollDelta.y
            if (!change.isConsumed && delta.isFinite() && delta != 0f) {
                change.consume()
                player.volume((player.state.value.volume - delta.coerceIn(-3f,3f) * .04f).coerceIn(0f,1f))
            }
        }
    }
}

@Composable
private fun Session.VolumeRow(p: Playback, trackHeight: Float = 4f, immersive: Boolean = false) {
    if (directOutput) {
        Box(Modifier.fillMaxWidth().height(28.dp), Alignment.Center) {
            Line("直通 · 请用设备调节音量", size = 12)
        }
        return
    }
    // Muting from the bar and unmuting in another window should restore the same value.
    Row(Modifier.fillMaxWidth().then(volumeWheel()), verticalAlignment = Alignment.CenterVertically) {
        MuteButton(p)
        PlayerRail({ p.volume }, Modifier.weight(1f).height(28.dp), "音量", trackHeight, true, live = true,
            immersive = immersive, commit = player::volume)
        Glyph(Mirror.VolumeUp, "最大音量", size = 19, hit = 28) { player.volume(1f) }
    }
}

@Composable
private fun Session.MuteButton(p: Playback) {
    Glyph(if (p.volume == 0f) Mirror.VolumeOff else Mirror.VolumeDown,
        if (p.volume == 0f) "恢复音量" else "静音", size = 17, hit = 28) {
        if (p.volume > 0f) {
            prefs.putFloat("ui.lastVolume", p.volume)
            player.volume(0f)
        } else player.volume(prefs.getFloat("ui.lastVolume", .75f).takeIf { it > 0 && it <= 1 } ?: .75f)
    }
}

@Composable
private fun Session.Loudness(p: Playback, hit: Int = 32) {
    if (directOutput) {
        Glyph(R.Lock, "纯净直通 · 请用设备调节音量", size = 16, hit = hit) {
            notify("直通时软件音量和静音不可用，请用设备调节音量")
        }
        return
    }
    var show by remember { mutableStateOf(false) }
    Box(volumeWheel()) {
        Glyph(when {
            p.volume == 0f -> Mirror.VolumeOff
            p.volume < .5f -> Mirror.VolumeDown
            else -> Mirror.VolumeUp
        },
            "音量 ${(p.volume * 100).roundToInt()}%  " + commands.label(Command.Up) + " / " + commands.label(Command.Down),
            size = 18, hit = hit) { show = true }
        if (show) CodaPopover(194.dp, { show = false },radius = 20.dp, navigateRows = false) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Row(Modifier.fillMaxWidth().padding(8.dp).then(volumeWheel()), verticalAlignment = Alignment.CenterVertically) {
                MuteButton(p)
                PlayerRail({ p.volume }, Modifier.weight(1f).height(28.dp).focusRequester(focus),
                    "音量", 4f, true, live = true, commit = player::volume)
                Line((p.volume * 100).roundToInt().toString() + "%", Modifier.width(40.dp), size = 12)
            }
        }
    }
}

@Composable
private fun Session.Extra(p: Playback, layout: CapsulePlan? = null, dismiss: (() -> Unit)? = null) {
    val hit = if (full) 40 else 32
    // Without a track the More button is disabled. Narrow players have
    // no other slot for closing desktop lyrics.
    if (layout?.panels == false && p.song == null && overlay) {
        LyricButton(null, hit)
        return
    }
    var open by remember(p.currentId) { mutableStateOf(dismiss != null) }
    var mode by remember { mutableStateOf("") }
    val song = p.song
    val hiddenPanels = dismiss != null || layout?.panels == false
    val hiddenOrder = dismiss != null || layout?.order == false
    if (!open && (dismiss != null || mode == "main")) LaunchedEffect(Unit) {
        dismiss?.invoke()
        if (mode == "main") {
            mode = ""
            openMainMenu()
        }
    }
    Box {
        if (dismiss == null) Glyph(R.MoreHoriz, "更多操作与播放设置", enabled = song != null,
            hit = hit, size = if (full) 22 else 19) { mode = ""; open = true }
        CodaMenu(open, { open = false }, Modifier.widthIn(min = 180.dp, max = 335.dp).heightIn(max = 390.dp)) {
            if (mode != "") Menu("返回", R.ChevronLeft) { mode = "" }
            when (mode) {
                "song" -> currentQueueActions(remember(p.currentId) { p }).forEach { (label, click) ->
                    Menu(label) { open = false; click() }
                }
                "volume" -> Box(Modifier.width(224.dp).padding(horizontal = 8.dp)) { VolumeRow(p) }
                "lyrics" -> LyricSourceOptions { open = false }
                "lyricDisplay" -> LyricDisplayOptions { open = false }
                "sleep" -> listOf(-1, 0, 10, 15, 20, 30, 45, 60, 90, 120).forEach { n ->
                    Menu(sleepLabel(n)) { player.sleep(n); open = false }
                }
                else -> {
                    if (full || dismiss != null) Menu("主菜单  F10", R.Menu) { mode = "main"; open = false }
                    if (!full) Menu("歌词显示 · " + (lyricDisplay.active?.command?.title ?: "已关闭"), R.Subtitles) {
                        mode = "lyricDisplay"
                    }
                    if (song != null) {
                        Menu("歌词来源与时间校正", R.Lyrics) { mode = "lyrics" }
                        Menu("歌曲操作", R.MusicNote) { mode = "song" }
                        Menu(if (coda.online.SongLinks.forTrack(song) != null) "复制链接" else "复制歌曲信息",
                            R.ContentCopy) { open = false; copyShare(song) }
                        if (song.sourceId != "local") Menu("下载", R.Download) {
                            open = false
                            requestDownloads(listOf(song))
                        }
                        if (p.error != null) {
                            Text(p.error.orEmpty(), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                color = colors.error, fontSize = 12.sp, lineHeight = 17.sp)
                            p.accessHelp?.let { help -> Menu("权限引导", R.VerifiedUser) { open = false; accessGuide = help } }
                            if (!p.playing) Menu("重试播放", R.Refresh) { open = false; player.resume() }
                        }
                        if (p.mixStatus.isNotEmpty()) Menu(p.mixStatus, enabled = false) {}
                        val lock = p.qualityLockLabel()
                        Menu(lock ?: "音质与音源", R.HighQuality, enabled = lock == null) { open = false; openQuality() }
                    }
                    if (hiddenPanels) {
                        Menu("播放队列", Mirror.QueueMusic, p.radioSource == null) { open = false; runCommand(Command.Queue) }
                    }
                    if (dismiss != null || layout?.split == false) {
                        if (directOutput) Menu("直通 · 设备控制音量", R.Lock, enabled = false) {}
                        else Menu("音量 · ${(p.volume * 100).roundToInt()}%", Mirror.VolumeUp) { mode = "volume" }
                    }
                    if (p.radioSource == null) {
                        Menu(if (p.shuffle) "关闭随机" else "随机播放", R.Shuffle) { player.shuffle(!p.shuffle) }
                        Menu("循环模式 · " + p.repeat.label(), R.Repeat) { cycle(p) }
                        if (!directOutput) Menu("自动混音 · " + if (p.autoMix) "开" else "关", R.GraphicEq) { player.autoMix(!p.autoMix) }
                    } else {
                        if (hiddenOrder) {
                            val state by online.state.collectAsState()
                            Menu("不喜欢并切到下一首", R.DeleteOutline, p.canRejectRadio(state)) { open = false; rejectRadio(p) }
                        }
                        Menu("停止自动续播", R.Radio) { open = false; player.endRadio() }
                    }
                    if (directOutput) Menu("纯净直通 · 输出设置", R.Speaker) { open = false; go(Page.Devices) }
                    else Menu("混音设置", R.Tune) { open = false; go(Page.Mix) }
                    Menu(if (p.sleepAtEnd) "当前歌曲结束后关闭" else p.sleepUntilMs?.let { "定时关闭 · %tR".format(it) } ?: "定时关闭", R.Timer) { mode = "sleep" }
                    if (full) Menu(if (overlay) "关闭桌面歌词" else "显示桌面歌词", R.Subtitles) {
                        open = false
                        runCommand(Command.Overlay)
                    }
                    Menu("歌词设置", R.Lyrics) { open = false; go(Page.Lyrics) }
                    if (!hiddenPanels) Menu("播放队列", Mirror.QueueMusic, p.radioSource == null) {
                        open = false
                        runCommand(Command.Queue)
                    }
                    Menu("播放设备", R.Speaker) { open = false; go(Page.Devices) }
                    Menu("迷你播放器", R.PictureInPictureAlt) { open = false; mini = !mini }
                }
            }
        }
    }
}

private fun Repeat.label() = when (this) { Repeat.OFF -> "循环关闭"; Repeat.ALL -> "列表循环"; Repeat.ONE -> "单曲循环" }
private fun Session.cycle(p: Playback) = player.repeat(Repeat.entries[(p.repeat.ordinal + 1) % 3])

@Composable
internal fun Session.NowPlaying() {
    // Keep compact and plain-text scroll positions without retaining the
    // bitmaps. Leave interactive panels and the desktop lyrics window intact.
    val saved = rememberSaveableStateHolder()
    if (releaseHiddenUi && (panel == PlayerPanel.Artwork || panel == PlayerPanel.Lyrics)) return
    saved.SaveableStateProvider("panel") { PlayerContent() }
}

@Composable
private fun Session.PlayerContent() {
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    DisposableEffect(this) { onDispose { playerDrag = 0f } }
    // Feed drag and spring samples directly to the two layers. The player
    // subtree and the route underneath need only the drag start/end events.
    val follow = Modifier.graphicsLayer {
        val displacement = playerDrag
        translationY = displacement
        clip = displacement > 0f
        if (clip) shape = RoundedCornerShape((displacement / density / 8).coerceAtMost(18f).dp)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(follow) { PlayerSurface() }
        // The hit region stays in window coordinates, independent of the moving surface.
        val height = maxHeight.value
        val hover = remember { MutableInteractionSource() }
        val hovered by hover.collectIsHoveredAsState()
        val tint by detailProgress(if (hovered || dragging) .6f else .38f, 150)
        Box(Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(120.dp, 24.dp)
            .then(hand).hoverable(hover)
            .semantics { contentDescription = "收起播放页" }
            .clickable(hover, indication = null, role = Role.Button) { full = false }
            .pointerInput(height) {
                var settling: Job? = null
                try {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val move = event.changes.firstOrNull { it.id == down.id } ?: break
                            val delta = move.position - down.position
                            tracker.addPosition(move.uptimeMillis, move.position)
                            if (!dragging && maxOf(abs(delta.x), abs(delta.y)) <= 3.dp.toPx()) {
                                if (!move.pressed) break
                                continue
                            }
                            move.consume()
                            val y = delta.y / density
                            if (!dragging) {
                                settling?.cancel()
                                dragging = true
                            }
                            playerDrag = playerPull(y, height) * density
                            if (!move.pressed) {
                                val predicted = y + tracker.calculateVelocity().y / density * .2f
                                if (dismissPlayer(height, y, predicted)) full = false
                                break
                            }
                        }
                        if (dragging) {
                            dragging = false
                            if (!animateUi) playerDrag = 0f
                            else settling = scope.launch {
                                animate(playerDrag, 0f, animationSpec = spring(.9f, 220f)) { value, _ ->
                                    playerDrag = value
                                }
                            }
                        }
                    }
                } finally {
                    settling?.cancel()
                    dragging = false
                    playerDrag = 0f
                }
            }, Alignment.TopCenter) {
            Box(follow.size(44.dp, 5.dp).drawBehind {
                drawRoundRect(Color.White, cornerRadius = CornerRadius(size.height / 2), alpha = tint)
            })
        }
    }
}

// Match the DWM caption at the top edge, then let the artwork show through.
internal val playerCaption = Color(0xFF293237)

@Composable
private fun Session.PlayerSurface() {
    val p = playbackLayout()
    val song = p.song
    val darkArtwork = colors.background.luminance() < .4f
    val playerColors = remember { night.copy(onSurfaceVariant = Color(0xFFE9E8EE)) }
    MaterialTheme(colorScheme = playerColors) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val compact = if (useSplitPlayer(maxWidth.value, maxHeight.value)) null
                    else CompactPlayerPlan(maxWidth.value, maxHeight.value, panel != PlayerPanel.Artwork)
                // The visible cover and its fluid texture share one authorized read and decode.
                val artwork = rememberArtwork(song, if (compact?.inlineCover == true) 320 else 900)
                val frames = remember { PlayerFrames() }
                // FluidBackground stops its spectrum reader and clock as soon
                // as the window is hidden. Retain the still frame for quick restores.
                val backdrop = graphics.glass.playerBackground && !releaseHiddenUi
                val dynamic = backdrop && song != null && artwork.picture != null && p.playing && !p.loading &&
                    graphics.quality.fps > 0 && graphics.quality != FluidQuality.High
                // Only high quality takes a second view of the fluid layer. The
                // lyrics, cover, transport and playback clock are never in it.
                val tier = LocalGlassTier.current
                val useCover = backdrop && song != null && artwork.picture != null
                val busy = tier == GlassTier.Full && frames.glassBudget.busy
                val glass = rememberGlassScene(tier.player(useCover, busy))
                Box(Modifier.matchParentSize().glassSource(glass, playerCaption)) {
                    if (backdrop && song != null) FluidBackground(song, artwork, darkArtwork, frames)
                    else StaticPlayerBackground()
                }
                val topTint = if (titleBar == null) playerCaption else Color.Black.copy(.18f)
                PlayerGradient(Modifier.fillMaxWidth().height(64.dp),
                    Brush.verticalGradient(listOf(topTint, topTint.copy(alpha = 0f))))
                // Keep both footers on the same surface, with a soft shade beneath the white controls.
                PlayerGradient(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(112.dp),
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(if (highContrast) .30f else .15f))))
                val clock = if (dynamic) frames.sample else null
                CompositionLocalProvider(LocalBottomClearance provides 0.dp, LocalPlayerFrame provides clock,
                    LocalChromeGlass provides glass) {
                    // Keep in-progress favorites and list positions across the layout change.
                    val content = remember {
                        movableContentOf<Playback, Boolean> { state, wide -> PlaybackPanel(state, wide) }
                    }
                    if (compact == null) {
                        val plan = SplitColumnPlan(maxWidth.value, maxHeight.value)
                        SplitPlayer(p, plan, artwork) { content(p, true) }
                    } else {
                        val plan = compact
                        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Alignment.TopCenter) {
                            Box(Modifier.width(plan.width.dp).height(maxOf(this@BoxWithConstraints.maxHeight, plan.heightNeeded.dp))) {
                                CompactPlayer(p, plan, artwork) { content(p, false) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.PlaybackPanel(p: Playback, split: Boolean) {
    val song = p.song
    when (panel) {
        PlayerPanel.Artwork, PlayerPanel.Lyrics -> LyricPane(p, split)
        PlayerPanel.Queue -> QueueBody(inline = true)
        PlayerPanel.Comments -> PlayerComments(song)
        PlayerPanel.Add -> if (song != null) key(song.key) {
            FavoriteContent(song) { panel = basePanel }
        }
    }
}

@Composable
private fun Session.trackDestinations(song: Song?): List<Entry> {
    val services by online.state.collectAsState()
    val source = services.sources.find { it.id == song?.sourceId }
    return remember(song, source) {
        if (song != null && source != null) song.relations(source) else emptyList()
    }
}

@Composable
private fun Session.Artwork(p: Playback, size: Dp, artwork: ArtworkImage) {
    val scale = if (detailMotion) animateFloatAsState(if (p.playing) 1f else .95f, spring(.78f, 320f))
        else rememberUpdatedState(1f)
    val song = p.song
    val album = trackDestinations(song).firstOrNull { it.category == Category.ALBUM }
    val shadow = if (graphics.quality == FluidQuality.Low) Modifier
        else Modifier.dropShadow(round, androidx.compose.ui.graphics.shadow.Shadow(
            radius = 36.dp,
            color = Color.Black.copy(.45f), offset = DpOffset(0.dp, 18.dp)))
    CoverContent(song, Modifier.size(size).graphicsLayer { scaleX = scale.value; scaleY = scaleX }
        .then(shadow)
        .then(when {
            album != null -> Modifier.semantics { contentDescription = "打开专辑 · ${album.title}" }
                .action { go(Page.Detail, album.sourceId, entry = album) }
            song != null -> Modifier.semantics { contentDescription = "歌曲详情" }.action { go(Page.Detail, song = song) }
            else -> Modifier
        }), artwork, large = true, playerCover = true)
}

@Composable
private fun Session.TrackHeader(p: Playback, scale: Float, artwork: ArtworkImage, inlineCover: Dp = 0.dp) {
    val song = p.song
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        if (inlineCover > 0.dp) {
            CoverContent(song, Modifier.size(inlineCover).clip(small)
                .semantics { contentDescription = "显示封面" }.action { panel = PlayerPanel.Artwork }, artwork, large = false)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f).clip(small).then(if (song != null) Modifier.action {
            go(Page.Detail, song = song)
        } else Modifier), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Line(song?.title ?: "未在播放", size = (17 * scale).roundToInt().coerceAtLeast(15),
                weight = FontWeight.SemiBold)
            val subtitle = (15 * scale).roundToInt()
            if (song == null || p.error != null || p.loading) {
                PlaybackSubtitle(p, size = subtitle)
            } else {
                val artists = trackDestinations(song).filter { it.category == Category.ARTIST }
                var show by remember(song, artists) { mutableStateOf(false) }
                Box {
                    val link = if (artists.isEmpty()) Modifier else Modifier.clip(small).action {
                        val artist = artists.singleOrNull()
                        if (artist == null) show = true else go(Page.Detail, artist.sourceId, entry = artist)
                    }
                    Line(song.artist.ifBlank { artists.joinToString(" / ") { it.title }.ifBlank { song.album } },
                        link, subtitle, Color.White.copy(.62f))
                    CodaMenu(show, { show = false }) {
                        artists.forEach { artist ->
                            Menu(artist.title) { show = false; go(Page.Detail, artist.sourceId, entry = artist) }
                        }
                    }
                }
            }
        }
        if (song != null) Heart(song) {
            panel = if (panel == PlayerPanel.Add) basePanel else PlayerPanel.Add
        }
        Extra(p)
    }
}

@Composable
private fun Session.TransportRow(p: Playback, width: Float, scale: Float) {
    val hit = minOf(58 * scale, width / 5).toInt().coerceAtLeast(10)
    val inset = ((width / 5 - hit) / 2).coerceAtLeast(0f)
    Row(Modifier.fillMaxSize().padding(horizontal = inset.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Transport(p, true, hit, minOf(hit - 8, (28 * minOf(scale, width / 280)).roundToInt()).coerceAtLeast(16))
    }
}

@Composable
internal fun PanelButton(icon: ImageVector, label: String, selected: Boolean, enabled: Boolean,
                        compact: Boolean, click: () -> Unit) {
    val side = if (compact) 36 else 44
    val emphasis by detailProgress(if (selected) 1f else 0f, 165)
    Box(Modifier.size(side.dp).graphicsLayer { alpha = .65f + .35f * emphasis }
        .semantics { this.selected = selected }, Alignment.Center) {
        val shape = RoundedCornerShape(11.dp)
        val rim = if (LocalGlassTier.current != GlassTier.Off) Modifier.glassEdge(shape, dark = true, raised = false) else Modifier
        Spacer(Modifier.size((side - 6).dp).graphicsLayer {
            alpha = emphasis
            scaleX = .86f + .14f * emphasis
            scaleY = scaleX
        }.background(Color.White.copy(.16f), shape).then(rim))
        Glyph(icon, label, enabled = enabled, hit = side, size = 20, onClick = click)
    }
}

@Composable
private fun Session.UtilityRow(p: Playback, showVolume: Boolean, compact: Boolean, widthAllowsName: Boolean = false) {
    val enabled = p.song != null
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        if (compact) {
            DevicePicker()
            Spacer(Modifier.weight(1f))
        } else Box(Modifier.weight(1f)) { DevicePicker(named = showVolume || widthAllowsName) }
        if (!showVolume) Loudness(p)
        if (compact || showVolume || widthAllowsName) {
            PanelButton(R.Palette, "背景与画质", playerSheet?.tool == PlayerTool.Graphics, enabled, compact) {
                openGraphics()
            }
        }
        PanelButton(R.ChatBubbleOutline, "歌曲评论", panel == PlayerPanel.Comments, enabled, compact) {
            panel = if (panel == PlayerPanel.Comments) basePanel else PlayerPanel.Comments
        }
        PanelButton(Mirror.FormatListBulleted, "播放队列", panel == PlayerPanel.Queue, enabled && p.radioSource == null, compact) {
            runCommand(Command.Queue)
        }
        val lyrics = panel == PlayerPanel.Lyrics || !compact && panel == PlayerPanel.Artwork
        PanelButton(R.Lyrics, if (compact && lyrics) "显示封面" else "歌词", lyrics, enabled, compact) {
            panel = if (compact && lyrics) PlayerPanel.Artwork else PlayerPanel.Lyrics
        }
    }
}

@Composable
private fun Session.CompactPlayer(p: Playback, plan: CompactPlayerPlan, artwork: ArtworkImage, body: @Composable () -> Unit) {
    val showsPanel = panel != PlayerPanel.Artwork
    val scale = plan.scale
    // Creating a playlist needs text input and a scrolling destination list.
    // At short heights give that panel the whole column until dismissed.
    if (plan.expandFavorites && panel == PlayerPanel.Comments) {
        // Reserve room for at least one reply, the editor and the panel switcher.
        Column(Modifier.fillMaxSize().padding(top = plan.top.dp, bottom = plan.bottom.dp)) {
            Box(Modifier.weight(1f)) { body() }
            Box(Modifier.fillMaxWidth().height(plan.footer.dp)) { UtilityRow(p, true, compact = true) }
        }
        return
    }
    if (plan.expandFavorites && panel == PlayerPanel.Add) {
        Box(Modifier.fillMaxSize().padding(top = plan.top.dp)) { body() }
        return
    }
    Column(Modifier.fillMaxSize().padding(top = plan.top.dp, bottom = plan.bottom.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(plan.gap.dp)) {
        if (!showsPanel) Box(Modifier.fillMaxWidth().weight(1f), Alignment.Center) {
            if (!plan.inlineCover) Artwork(p, plan.cover.dp, artwork)
        }
        Box(Modifier.fillMaxWidth().height(plan.metadata.dp)) {
            TrackHeader(p, scale, artwork, when { !plan.inlineCover -> 0.dp; plan.short -> 40.dp; else -> 72.dp })
        }
        if (showsPanel) Box(Modifier.fillMaxWidth().weight(1f)) { body() }
        Column(Modifier.fillMaxWidth().height(plan.progress.dp)) { Progress(plan.sliderScale) }
        Box(Modifier.fillMaxWidth().height(plan.transport.dp)) { TransportRow(p, plan.width, scale) }
        if (plan.volume > 0) Box(Modifier.fillMaxWidth().height(plan.volume.dp), Alignment.Center) { VolumeRow(p, 7 * plan.sliderScale, true) }
        Box(Modifier.fillMaxWidth().height(plan.footer.dp)) { UtilityRow(p, plan.volume > 0, compact = true) }
    }
}

@Composable
private fun Session.SplitPlayer(p: Playback, plan: SplitColumnPlan, artwork: ArtworkImage, body: @Composable () -> Unit) {
    val scale = plan.scale
    val controls = plan.controls
    Row(Modifier.fillMaxSize().padding(top = 45.dp, bottom = 8.dp)) {
        Box(Modifier.width(plan.half.dp).fillMaxHeight(), Alignment.TopCenter) {
            Column(Modifier.width(controls.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(plan.topPadding.dp))
                Artwork(p, plan.cover.dp, artwork)
                Spacer(Modifier.height((32 * plan.gapScale).dp))
                Box(Modifier.fillMaxWidth().height((56 * scale).dp)) { TrackHeader(p, scale, artwork) }
                Spacer(Modifier.height((12 * plan.gapScale).dp))
                Column(Modifier.fillMaxWidth().height((52 * scale).dp)) { Progress(minOf(1.1f, scale)) }
                Spacer(Modifier.height((12 * plan.gapScale).dp))
                Box(Modifier.fillMaxWidth().height((64 * scale).dp)) { TransportRow(p, controls, scale) }
                if (plan.volume) {
                    Spacer(Modifier.height((25 * plan.gapScale).dp))
                    Box(Modifier.height((32 * scale).dp), Alignment.Center) {
                        VolumeRow(p, 7 * minOf(1.1f, scale), true)
                    }
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.fillMaxWidth().height(44.dp)) { UtilityRow(p, plan.volume, compact = false, widthAllowsName = controls >= 284) }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight().padding(end = plan.inset.dp)) { body() }
    }
}

// Navigation.rightPanel and Panels.swift keep the dock reachable while browsing.
@Composable
private fun Session.SidePlayerPanel(width: Dp, close: () -> Unit, body: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val chrome = windowChrome(maxWidth,maxHeight)
        val bottom = chrome.clearance + if (chrome.short) 0.dp else 6.dp
        Box(Modifier.fillMaxSize().padding(bottom = bottom)) {
            // Do not paint a modal scrim or a window-sized hover/focus target.
            Box(Modifier.fillMaxSize().pointerInput(close) { detectTapGestures { close() } })
            Surface(Modifier.align(Alignment.CenterEnd).padding(top = chrome.top + 6.dp, end = 16.dp)
                .fillMaxHeight().width(width),shape = round, shadowElevation = 10.dp,
                border = BorderStroke(1.dp,colors.outlineVariant.copy(.55f))) {
                CompositionLocalProvider(LocalBottomClearance provides 8.dp) { body() }
            }
        }
    }
}

@Composable
internal fun Session.Queue() {
    SidePlayerPanel(340.dp,{ queue = false }) { QueueBody() }
}

internal enum class PlayerPanel(val label: String) { Artwork("封面"), Lyrics("歌词"), Queue("播放队列"), Comments("歌曲评论"), Add("添加到歌单") }

@Composable
internal fun Session.SideLyrics() {
    val p = playbackLayout()
    MaterialTheme(colorScheme = night) {
        SidePlayerPanel(320.dp,{ lyricSide = false }) {
            Column(Modifier.fillMaxSize().padding(horizontal = 12.dp,vertical = 6.dp)) {
                Bar {
                    Title(p.song?.title ?: "歌词",Modifier.weight(1f),size = 15)
                    Glyph(R.Close,"关闭歌词",size = 16,hit = 28) { lyricSide = false }
                }
                HorizontalDivider(color = Color.White.copy(.1f))
                LyricPane(p)
            }
        }
    }
}

@Composable
internal fun Session.MiniPlayer() {
    val state = rememberWindowState(width = 436.dp, height = 86.dp)
    Window({ mini = false }, state, title = "Coda · 迷你播放器", alwaysOnTop = true,
        undecorated = true, transparent = true, resizable = false, onPreviewKeyEvent = { event ->
            if (event.key == Key.Escape && event.type == KeyEventType.KeyDown && !ModalGate.active) {
                mini = false
                true
            } else handleKey(event)
        }, onKeyEvent = ::unhandledSpace) {
        activity.CompanionWindow(window)
        RestoreBounds("mini", window, false)
        window.FocusMainLayer()
        WindowDraggableArea(Modifier.fillMaxSize()) {
            val p = playbackLayout()
            val seek = remember(p.currentId) { SeekPreview(p.currentId) }
            Surface(Modifier.fillMaxSize().padding(3.dp), shape = round,
                border = BorderStroke(1.dp, colors.outlineVariant), color = colors.surface.copy(.97f)) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Cover(p.song, Modifier.size(42.dp), thumbnail = 42.dp, miniPlayer = true)
                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                            Line(p.song?.title ?: "未在播放", weight = FontWeight.SemiBold)
                            PlaybackSubtitle(p, seek)
                        }
                        Transport(p, false, 31, 20)
                        Loudness(p)
                        Glyph(R.OpenInFull, "返回主窗口", hit = 30, size = 17) {
                            showMain()
                            mini = false
                        }
                        Glyph(R.Close, "关闭迷你播放器", hit = 30, size = 17) { mini = false }
                    }
                    LiveSeekBar(p, seek, Modifier.fillMaxWidth().height(16.dp), thickness = 3f, live = true)
                }
            }
        }
    }
}
