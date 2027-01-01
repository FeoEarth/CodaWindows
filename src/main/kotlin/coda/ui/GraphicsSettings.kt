// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import java.util.Properties
import java.util.prefs.Preferences
import org.jetbrains.skiko.GraphicsApi

internal const val FLUID_KEY = "ui.fluid"
private const val RENDERER_KEY = "ui.renderer"

internal enum class FluidQuality(val label: String, val width: Int, val fps: Int) {
    Auto("自动", 288, 30), Balanced("均衡", 240, 24), High("高画质", 480, 45),
    Low("省电", 160, 15), Off("静态", 320, 0)
}

// The Skiko backend owns native peers and swap chains for the entire window.
// Select it before the first font warm-up. Skiko keeps its normal fallback order.
internal enum class RenderMode(val label: String, val api: String?) {
    Auto("自动", null), Direct3D("GPU · Direct3D", "DIRECT3D"),
    OpenGL("GPU · OpenGL", "OPENGL"), Software("CPU · 软件渲染", "SOFTWARE");

    companion object {
        fun available(windows: Boolean) = entries.filter { windows || it != Direct3D }
        fun read(prefs: Preferences, windows: Boolean = coda.playback.windows): RenderMode {
            val value = prefs.get(RENDERER_KEY, "")
            return available(windows).firstOrNull { it.name == value } ?: Auto
        }
    }
}

// DXGI may only offer WARP. Skia can open a Direct3D context in that case,
// but the entire shader then competes with the audio thread for CPU time.
internal fun RenderMode.backend(probe: () -> Int): String? = when (this) {
    RenderMode.Software, RenderMode.OpenGL -> api
    else -> when (probe()) {
        0 -> RenderMode.Software.api
        2 -> if (this == RenderMode.Auto) RenderMode.Software.api else api
        else -> api
    }
}

internal fun configureRenderer(prefs: Preferences, properties: Properties = System.getProperties()) {
    // Skiko's FrameWatcher can call System.gc() every 30 seconds during
    // playback. Leave ordinary JVM collections and Coda's idle policy intact.
    properties.putIfAbsent("skiko.gc.auto", "false")
    // On Windows the full-window Direct3D layer can present the new frame
    // in the same resize step as the native window. Other renderers ignore it.
    properties.putIfAbsent("skiko.rendering.windows.direct3DSynchronousLiveResize", "true")
    properties.configureBackend(RenderMode.read(prefs), coda.playback.windows, System.getenv("SKIKO_RENDER_API")) {
        // Unknown hardware and older development DLLs keep Skiko's fallback order.
        try { coda.system.Mailbox.native.codaGraphicsAdapter() }
        catch (_: UnsatisfiedLinkError) { -1 }
    }
}

internal fun Properties.configureBackend(choice: RenderMode, windows: Boolean, environmentApi: String?, probe: () -> Int) {
    val key = "skiko.renderApi"
    val explicit = environmentApi ?: getProperty(key)?.takeIf { choice == RenderMode.Auto }
    val api = explicit ?: (if (windows) choice.backend(probe) else choice.api)?.also { setProperty(key, it) }
    // Skiko's software backend alone does not stop AWT creating a Direct3D
    // device and swap surfaces on resize. Respect a user's explicit JVM flag.
    if (windows) when (api) {
        "SOFTWARE", "SOFTWARE_FAST", "SOFTWARE_COMPAT", "DIRECT_SOFTWARE" -> putIfAbsent("sun.java2d.d3d", "false")
    }
}

internal class PlayerGraphicsSettings(private val prefs: Preferences) {
    val glass = GlassOptions(prefs)
    val initial = RenderMode.read(prefs)
    var selected by mutableStateOf(initial)
        private set
    var renderer by mutableStateOf<GraphicsApi?>(null)
    val accelerated get() = renderer?.accelerated() == true
    var quality by mutableStateOf(FluidQuality.Auto)
        private set

    init { readQuality() }

    fun readQuality() {
        val name = prefs.get(FLUID_KEY, "")
        quality = FluidQuality.entries.firstOrNull { it.name == name } ?: FluidQuality.Auto
    }

    fun select(mode: RenderMode) {
        prefs.put(RENDERER_KEY, mode.name)
        selected = mode
    }

    fun select(mode: FluidQuality) {
        prefs.put(FLUID_KEY, mode.name)
        quality = mode
    }
}

@Composable
private fun Session.IdleSettings() {
    Toggle("无操作检测", activity.enabled, onChange = activity::detect)
    if (!activity.enabled) {
        PreferenceNote("开启后，长时间不用 Coda 会暂停背景动画和频谱。音乐和歌词照常播放。")
        return
    }
    var editing by remember { mutableStateOf(false) }
    val wait = activity.minutes
    val presets = listOf(1, 3, 5, 10, 15, 30, 60)
    Bar {
        Line("等待时间", Modifier.weight(1f))
        val options = presets.map { minutes ->
            "$minutes 分钟" to { editing = false; activity.waitMinutes(minutes) }
        } + ("自定义…" to { editing = true })
        Choices("$wait 分钟", options, selectedIndex = presets.indexOf(wait).takeIf { it >= 0 } ?: presets.size)
    }
    if (editing) {
        var input by remember { mutableStateOf(wait.toString()) }
        val value = idleMinutes(input)
        fun save() {
            activity.waitMinutes(value ?: return)
            editing = false
        }
        Bar {
            Field(input, "分钟数", Modifier.weight(1f), auto = true, submit = ::save, selectAll = true,
                onLoginPaste = { input = ""; notify(LOGIN_PASTE_HINT) }) { input = it.takeIf { text -> text.length <= 16 }.orEmpty() }
            Line("分钟")
            Pill("取消") { editing = false }
            Pill("保存", strong = true, enabled = value != null, onClick = ::save)
        }
        if (value == null) Line("请输入 1 到 1440 之间的整数", color = colors.error)
    }
    PreferenceNote("在 Coda 里 $wait 分钟没操作后暂停背景动画和频谱。移动鼠标或按键即可恢复。音乐和歌词照常播放。")
}

@Composable
internal fun Session.PlayerGraphics() {
    val options = graphics
    var advanced by remember { mutableStateOf(false) }
    val glass = options.glass
    Bar {
        Line("液态玻璃", Modifier.weight(1f))
        Choices(glass.mode.label, GlassMode.entries.map { mode -> mode.label to { glass.select(mode) } })
    }
    if (glass.mode != GlassMode.Off) {
        PreferenceNote(when {
            highContrast -> "系统高对比度已开启，当前使用纯色。"
            LocalGlassTier.current == GlassTier.Still -> "当前已暂停背景采样，以降低绘制负载。"
            glass.shaderFailed -> "当前图形接口无法绘制折射，本次运行已改用毛玻璃。"
            !options.accelerated -> "软件渲染使用毛玻璃，滚动时暂停模糊。"
            glass.mode == GlassMode.Auto && LocalGlassTier.current == GlassTier.Reduced ->
                "当前窗口较大或缩放较高，已自动使用节能折射，暂停景深与色散。"
            glass.mode == GlassMode.Auto -> "当前使用高画质折射。窗口较大或缩放较高时自动节能，音频缓冲告警时暂停采样。"
            glass.mode == GlassMode.Full -> "启用曲面折射、景深和色彩增强。音频缓冲告警时暂停采样。"
            glass.mode == GlassMode.Reduced -> "降低玻璃背景的取样分辨率，关闭景深与色散。文字和图标保持清晰。"
            else -> "保留背景模糊，不使用折射。"
        })
        Toggle("减少透明度", glass.reduceTransparency, onChange = glass::reduce)
        if (glass.mode == GlassMode.Full || glass.mode == GlassMode.Auto)
            Toggle("边缘色散", glass.dispersion, enabled = LocalGlassTier.current == GlassTier.Full,
                onChange = glass::dispersion)
    }
    Toggle("交互动效", glass.motion, onChange = glass::motion)
    PreferenceNote(if (clientAnimations && !highContrast) "控制导航滑块、按压反馈、页面和弹窗过渡。"
        else "已按 Windows 辅助功能设置减少动效。")
    Toggle("播放页动态背景", glass.playerBackground, onChange = glass::playerBackground)
    if (glass.playerBackground) {
        Bar {
            Line("播放页背景画质", Modifier.weight(1f))
            Choices(options.quality.label, FluidQuality.entries.map { mode -> mode.label to { options.select(mode) } })
        }
        PreferenceNote(when (options.quality) {
            FluidQuality.Auto -> "根据电脑负载自动调整背景动画，不影响音质。"
            FluidQuality.High -> "画面更细腻，动画更流畅，耗电也更高。"
            FluidQuality.Balanced -> "兼顾画面清晰度和流畅度。"
            FluidQuality.Low -> "保留动态背景，减少特效和耗电。"
            FluidQuality.Off -> "保留封面配色，停止背景动画。"
        })
    } else PreferenceNote("已使用纯色背景，适合远程桌面。")
    IdleSettings()
    if (coda.playback.windows) {
        Toggle("后台内存优化", backgroundEconomy) {
            backgroundEconomy = it
            prefs.putBoolean("ui.backgroundEconomy", it)
        }
        PreferenceNote("最小化或收起到托盘后收紧内存预算，暂停时进一步释放闲置资源。音乐和桌面歌词继续播放。")
    }
    val gpu = options.selected != RenderMode.Software
    Toggle("优先使用 GPU 加速", gpu) { options.select(if (it) RenderMode.Auto else RenderMode.Software) }
    val running = when (val api = options.renderer) {
        null -> "正在检测"
        GraphicsApi.DIRECT3D -> "Direct3D"
        GraphicsApi.OPENGL -> "OpenGL"
        else -> if (api.accelerated()) api.name else "CPU 软件渲染"
    }
    val status = when {
        options.renderer == null -> "正在检测图形设备…"
        options.accelerated -> "正在使用 GPU 加速（$running）。"
        options.initial == RenderMode.Software -> "正在使用 CPU 渲染。"
        else -> "GPU 加速暂不可用，已自动改用 CPU。"
    }
    val note = when {
        System.getenv("SKIKO_RENDER_API") != null -> "图形接口由系统环境变量指定。"
        options.initial != options.selected -> "完全退出并重新启动 Coda 后生效。"
        options.accelerated && options.initial.api != null && options.initial.api != options.renderer?.name ->
            "指定的接口不可用，已自动切换。"
        else -> ""
    }
    PreferenceNote(status + note)
    if (options.initial != options.selected && System.getenv("SKIKO_RENDER_API") == null) ExitToApply()
    if (gpu) {
        Disclosure("高级图形选项", advanced) { advanced = !advanced }
        if (advanced) Bar {
            Line("图形接口", Modifier.weight(1f))
            Choices(options.selected.label, RenderMode.available(coda.playback.windows)
                .filterNot { it == RenderMode.Software }.map { mode -> mode.label to { options.select(mode) } })
        }
    }
}
