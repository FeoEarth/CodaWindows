// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.DiagnosticEntry
import coda.DiagnosticOperation
import coda.LogLevel
import coda.LogSnapshot
import coda.LogMode
import coda.LogFormat
import coda.LogConfig
import coda.Diagnostics
import kotlinx.coroutines.*
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal fun eventCategory(event: String) = DiagnosticEntry.parse(event)?.category ?: "应用"
internal fun isFailedEvent(event: String) = DiagnosticEntry.parse(event)?.level == LogLevel.ERROR

internal enum class LogRange(val label: String) {
    All("全部时间"), Current("本次启动"), Day("最近 24 小时"), Week("最近 7 天")
}

internal enum class LogView(val label: String) {
    HISTORY("历史"), ERRORS("异常"), TRACE("链路"), PERFORMANCE("性能")
}

internal data class LogFilter(
    val term: String = "", val category: String? = null, val level: LogLevel? = null,
    val range: LogRange = LogRange.All, val operation: DiagnosticOperation? = null,
    val view: LogView = LogView.HISTORY, val pluginId: String? = null,
) {
    fun predicate(session: String, now: Instant): (DiagnosticEntry) -> Boolean {
        val since = when (range) {
            LogRange.Day -> now.minus(1, ChronoUnit.DAYS)
            LogRange.Week -> now.minus(7, ChronoUnit.DAYS)
            else -> null
        }
        val query = term.trim()
        return { entry ->
            val relevant = when (view) {
                LogView.HISTORY -> true
                LogView.ERRORS -> entry.level == LogLevel.ERROR
                LogView.TRACE -> entry.operation != null
                LogView.PERFORMANCE -> entry.category == "性能" || "ms" in entry.details.substringBefore("  ")
            }
            relevant && (operation == null || operation == entry.operation) &&
                (pluginId == null || pluginId == entry.pluginId) &&
                (range != LogRange.Current || entry.session == session) &&
                (since == null || entry.time in since..now) &&
                (level == null || level == entry.level) && (category == null || category == entry.category) &&
                (query.isEmpty() || entry.raw.contains(query, true) || entry.category.contains(query) ||
                    entry.level.label.contains(query) || entry.description().contains(query))
        }
    }

    fun select(rows: List<DiagnosticEntry>, session: String, now: Instant) = rows.filter(predicate(session, now))
}

private val labels = mapOf(
    "application.previous.unclean" to "上次运行未正常结束", "logs.marker.failed" to "无法更新退出标记",
    "playback.first.audio" to "首个音频块已输出", "playback.handoff" to "预载曲目接管播放",
    "playback.buffer.recovered" to "恢复播放缓冲", "playback.buffer.wait" to "等待播放缓冲",
    "playback.switch.accepted" to "音源切换完成", "playback.switch.rollback" to "切源失败，退回上一音源",
    "playback.pause" to "暂停播放", "playback.resume" to "恢复播放",
    "playback.mix.begin" to "开始混音", "playback.mix.end" to "混音结束",
    "playback.candidate.unavailable" to "候选音源不可用", "playback.error" to "播放失败",
    "playback.queue.skipped" to "当前歌曲无法播放，已跳过",
    "plugins.dispatch" to "调用插件", "plugins.session" to "准备插件会话",
    "login.restore" to "恢复会话", "login.save" to "保存登录状态", "login.qr.confirmed" to "扫码已确认",
    "login.qr.waiting" to "等待扫码", "login.qr.scanned" to "已扫码，等待确认",
    "login.qr.expired" to "二维码已过期", "login.qr.pending" to "等待扫码结果",
    "performance.ui.peak" to "界面响应峰值（30 次采样）",
    "playback.request" to "请求播放", "playback.preload.request" to "请求预载下一首",
    "playback.preload.fallback" to "预载未找到音源，按播放设置继续查找",
    "playback.decoder.ready" to "解码器就绪", "playback.switch.request" to "请求切换音源",
    "desktop.background.trim" to "回收后台图形缓存",
    "desktop.background.audio" to "音频缓冲告警，暂时解除后台内存限制",
    "desktop.background.idle" to "分页频繁，回收闲置插件",
    "desktop.background.headroom" to "分页频繁，暂时增加播放可用内存",
    "desktop.background.pressure" to "分页压力持续，暂时解除后台内存限制",
    "desktop.background.resume" to "播放状态稳定，开始逐步恢复后台内存预算",
    "desktop.background.unavailable" to "系统未启用后台内存限制",
    "desktop.background.restore.failed" to "未能恢复前台内存设置",
    "desktop.heap.unavailable" to "运行环境不支持动态堆设置",
    "desktop.heap.restore.failed" to "未能恢复前台堆设置",
    "desktop.start" to "启动桌面服务", "desktop.tray.unavailable" to "系统托盘不可用",
    "desktop.media.unavailable" to "系统媒体控件不可用", "hotkeys.busy" to "全局快捷键被占用",
    "plugins.clipboard" to "读取剪贴板音源", "plugins.catalog" to "选择订阅插件",
    "lx.address" to "确认音源地址", "lx.address.allowed" to "已允许音源访问", "lx.address.denied" to "已拒绝音源访问",
    "plugins.restore" to "载入已安装插件", "plugins.update.current" to "未发现新版本",
    "plugins.enable" to "切换插件状态", "plugins.restart" to "重新启动插件", "plugins.mode" to "切换来源模式",
    "plugins.unsubscribe" to "取消订阅", "plugins.uninstall" to "卸载插件", "plugins.rollback" to "回退插件版本",
    "plugins.permissions" to "调整插件权限", "plugins.revoke" to "撤销插件授权", "plugins.clear-data" to "清除插件数据",
    "plugins.service" to "设置插件服务", "plugins.sync" to "同步插件", "lx.restore" to "载入自定义音源",
    "plugins.http.direct" to "直连插件站点", "plugins.http.proxy" to "通过代理连接插件站点",
    "plugins.http.direct.retry" to "直连重新请求", "plugins.http.proxy.retry" to "通过代理重新请求",
    "startup" to "应用启动", "window.ready" to "主窗口就绪", "shutdown" to "应用退出",
    "performance.startup" to "启动耗时", "performance.ui.slow" to "界面响应延迟",
    "performance.ui.brief.slow" to "界面短时卡顿（抽样）",
    "performance.ui.recovered" to "界面恢复响应", "plugins.file" to "读取本地文件",
    "plugins.url" to "读取插件直链", "plugins.subscription" to "读取订阅", "plugins.save-index" to "保存订阅",
    "plugins.download" to "下载插件包", "plugins.review" to "审核权限", "plugins.install" to "安装插件",
    "plugins.lx-install" to "导入 LX 音源", "plugins.registration" to "注册来源", "plugins.refresh" to "刷新插件",
    "plugins.batch" to "批量安装", "plugins.update" to "检查插件更新", "lx.resolve" to "解析自定义音源",
    "resolution.match.incomplete" to "歌曲信息不足，无法跨平台核对",
    "resolution.match.missing" to "未找到相同录音", "resolution.match.ambiguous" to "多个录音并列，请手动核对版本",
    "resolution.match.found" to "已匹配相同录音", "lx.tier.fallback" to "自定义音源尝试较低音质",
    "lx.duration.rejected" to "自定义音源时长不符或仅供试听",
    "lyrics.load" to "读取歌词", "library.scan" to "扫描音乐库", "login.confirm" to "确认登录",
    "playback.queue.save" to "保存队列", "playback.resolve" to "解析音频", "playback.decode" to "解码音频",
    "playback.stream" to "读取在线音频",
    "playback.output.open" to "打开播放设备", "playback.output.write" to "写入播放设备",
    "playback.started" to "开始播放", "playback.completed" to "播放完毕", "playback.ended" to "结束播放",
    "playback.queue.restore" to "恢复队列", "playback.output.retry" to "重试播放设备", "playback.buffer.timeout" to "播放缓冲超时",
    "playback.automix.analysis" to "分析自动混音", "playback.switch.rollback" to "已回退到原音源",
    "download.queued" to "下载已排队", "download.waiting" to "等待网络连接", "download.running" to "正在下载",
    "download.paused" to "下载已暂停", "download.failed" to "下载失败", "download.complete" to "下载完成",
    "download.prepare" to "准备下载", "download.transfer" to "传输音频文件", "download.inspect" to "校验下载文件",
    "download.commit" to "保存下载文件", "library.scan.walk" to "读取音乐目录", "library.scan.inspect" to "读取音乐信息",
    "lyrics.search" to "搜索歌词", "lyrics.choose" to "选择歌词", "lyrics.match" to "匹配歌词",
    "lyrics.primary" to "获取原始歌词", "lyrics.amll" to "查找 AMLL 歌词", "lyrics.load.empty" to "未找到歌词",
    "lyrics.load.unavailable" to "歌词暂不可用", "lyrics.preferred" to "获取指定来源歌词",
    "login.web" to "网页登录", "login.sms" to "短信登录", "login.qr" to "扫码登录",
    "login.challenge" to "登录验证", "login.session.expired" to "登录已过期", "login.renew" to "续期登录",
    "transfer.catalog" to "读取两端歌单", "transfer.preview" to "预览歌单迁移", "transfer.apply" to "写入目标歌单",
    "transfer.search" to "搜索替代录音", "transfer.edit" to "调整匹配结果", "sync.drive" to "同步 iCloud",
    "update.import" to "校验本地更新包", "update.launch" to "启动安装程序", "update.credentials" to "管理更新凭据",
    "update.check" to "检查应用更新", "update.download" to "下载更新", "sync" to "同步资料库",
)
private val reasons = mapOf(
    "signer-config" to "签名服务尚未配置", "signer-account" to "当前账号未授权", "signer-permission" to "签名权限不足",
    "signer-token-required" to "签名服务需要令牌", "signer-token-rejected" to "签名服务拒绝了令牌",
    "signer-protocol" to "签名协议不兼容", "signer-forbidden" to "签名服务拒绝访问",
    "signer-unavailable" to "签名服务暂时不可用",
    "dns" to "域名解析失败", "tls" to "安全连接失败", "timeout" to "超时", "access" to "访问受限",
    "incomplete" to "音频传输中断",
    "connection" to "连接失败", "package-hash" to "摘要校验失败", "package-index" to "订阅格式错误",
    "package-body" to "内容读取中断", "package-kind" to "文件类型不支持", "package-archive" to "压缩包异常",
    "package-length" to "文件为空或不完整", "package-size" to "文件过大", "package-identity" to "插件标识或版本与目录不符",
    "http" to "服务器响应异常", "rate-limited" to "请求过于频繁", "membership-required" to "需要会员权限",
    "service-unavailable" to "音源服务暂时不可用",
    "auth-required" to "需要登录", "browser-unavailable" to "网页组件不可用", "unsupported" to "不支持此操作",
    "permission-denied" to "未获授权", "runtime-lost" to "插件进程已退出", "missing-file" to "找不到文件",
    "lx-catalog-required" to "缺少可供 LX 匹配的曲库",
) + coda.plugins.LxIssue.entries.associate { it.code to it.description }

private fun DiagnosticEntry.description(): String {
    val action = name.substringBefore(".failed")
    val prefix = if (action != name) action else name.substringBeforeLast('.')
    val title = labels[name] ?: labels[prefix] ?: return name
    val state = when {
        labels.containsKey(name) -> ""
        action != name -> "失败"
        name.endsWith(".timeout") -> "超时"
        name.endsWith(".started") || name.endsWith(".start") -> "开始"
        name.endsWith(".completed") -> "完成"
        name.endsWith(".cancelled") -> "已取消"
        name.endsWith(".partial") -> "部分完成"
        else -> return name
    }
    val reason = reasons[details.substringAfter("reason=", "").substringBefore(' ')]
    return listOfNotNull(title, reason ?: state.takeIf { it.isNotEmpty() }).joinToString(" · ")
}

private val timeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")

@Composable
private fun LogRow(row: DiagnosticEntry, zone: ZoneId, onCopy: () -> Unit, onTrace: (DiagnosticOperation) -> Unit) {
    var expanded by remember(row) { mutableStateOf(false) }
    val tint = when (row.level) {
        LogLevel.ERROR -> colors.error
        LogLevel.WARN -> if (colors.background.luminance() > .5f) Color(0xff995500) else Color(0xffffc163)
        else -> colors.onSurfaceVariant
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Bar {
            Column(Modifier.weight(1f)) {
                Line("${row.category}  ·  ${row.level.label}     ${timeFormat.format(row.time.atZone(zone))}", color = tint, size = 12)
                Line(row.description(), weight = FontWeight.Medium)
                val info = listOfNotNull(
                    row.pluginId, row.member,
                    row.operation?.let { "操作 ${it.number}" }, row.item?.let { "第 $it 项" },
                    row.details.substringBefore("  ").substringBefore("reason=").trim().takeIf { it.isNotBlank() && !it.contains('.') }
                        ?.replace("HTTP=", "HTTP ")?.replace("ms", " ms")?.replace("count=", "条目数 "),
                )
                if (info.isNotEmpty()) Caption(info.joinToString("  ·  "))
            }
            Glyph(if (expanded) R.ExpandLess else R.ExpandMore, if (expanded) "收起详情" else "展开详情") { expanded = !expanded }
        }
        if (expanded) {
            SelectionContainer {
                Text(row.raw, Modifier.fillMaxWidth().padding(vertical = 8.dp), fontSize = 12.sp, lineHeight = 18.sp,
                    color = colors.onSurfaceVariant, fontFamily = FontFamily.Monospace)
            }
            PreferenceActions {
                Pill("复制此条", R.ContentCopy) { onCopy() }
                row.operation?.let { op -> Pill("查看完整链路") { onTrace(op) } }
            }
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
}

private const val LOG_PAGE_SIZE = 500
private val logCategories = listOf("应用", "插件", "账号", "音源", "播放", "下载", "音乐库", "歌词", "封面",
    "同步", "歌单迁移", "更新", "设置", "存储", "性能")

@Composable
private fun Session.LogSettings(log: Diagnostics, config: LogConfig, snapshot: LogSnapshot?, reload: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    fun save(action: () -> Unit) = work {
        withContext(Dispatchers.IO) { action() }
        reload()
    }
    fun limits(days: Int = config.retentionDays, disk: Int = config.diskMiB, buffer: Int = config.bufferKiB) =
        save { log.setLimits(days, disk, buffer) }
    PreferenceActions {
        Choices("记录 · ${config.mode.label}", LogMode.entries.map { mode ->
            mode.label to { save { log.setMode(mode) } }
        })
        if (config.mode == LogMode.DETAILED) {
            val until = if (config.untilMs == 0L) "不自动恢复" else {
                val end = Instant.ofEpochMilli(config.untilMs).atZone(ZoneId.systemDefault())
                "${DateTimeFormatter.ofPattern("HH:mm").format(end)} 恢复${config.previous.label}"
            }
            Choices(until, listOf(5, 15, 30, 60, 120, 0).map { minutes ->
                (if (minutes == 0) "不自动恢复" else "${minutes} 分钟后恢复") to {
                    save { log.setMode(LogMode.DETAILED, minutes) }
                }
            })
        } else Pill("详细诊断 15 分钟") { save { log.setMode(LogMode.DETAILED) } }
        Pill(if (expanded) "收起设置" else "保留与容量", R.Tune) { expanded = !expanded }
    }
    if (expanded) {
        PreferenceNote("保留天数、磁盘上限和写入缓冲。减小上限可能删除旧记录。")
        PreferenceActions {
            Choices("${config.retentionDays} 天", listOf(1, 3, 7, 14, 30, 60, 90).map { n ->
                "$n 天" to { limits(days = n) }
            })
            Choices("磁盘 ${config.diskMiB} MiB", listOf(1, 5, 10, 20, 50, 100, 128).map { n ->
                "$n MiB" to { limits(disk = n) }
            })
            Choices("缓冲 ${config.bufferKiB} KiB", listOf(64, 128, 256, 512, 1024, 2048, 4096).map { n ->
                "$n KiB" to { limits(buffer = n) }
            })
        }
        snapshot?.let {
            Caption("磁盘 ${it.diskBytes / 1024} KiB  ·  排队约 ${(it.bufferedBytes + 1023) / 1024} KiB")
        }
    }
    when (config.mode) {
        LogMode.OFF -> PreferenceNote("已停止写入。仍可查看、导出或清空已保存的记录。")
        LogMode.ERRORS -> PreferenceNote("仅记录错误和未捕获的异常。")
        LogMode.DETAILED -> PreferenceNote("请重现问题，再从异常记录查看完整链路。详细诊断会增加采样和日志量。")
        else -> Unit
    }
}

@Composable
internal fun Session.LogsPanel() {
    val log = requireNotNull(diagnostics)
    val owner = route
    var filter by remember(owner) { mutableStateOf(LogFilter(pluginId = owner.id.ifEmpty { null })) }
    var page by remember(filter) { mutableIntStateOf(0) }
    var version by remember { mutableIntStateOf(0) }
    var live by remember { mutableStateOf(false) }
    var format by remember { mutableStateOf(LogFormat.ZIP) }
    var config by remember(log) { mutableStateOf(log.config) }
    var memory by remember { mutableStateOf<coda.DesktopMemory?>(null) }
    var snapshot by remember(filter, page) { mutableStateOf<LogSnapshot?>(null) }
    var failure by remember { mutableStateOf("") }
    val zone = remember { ZoneId.systemDefault() }
    fun reload() {
        config = log.config
        version++
    }
    LaunchedEffect(config) {
        if (config.untilMs > 0) {
            while (config.untilMs > System.currentTimeMillis()) {
                delay((config.untilMs - System.currentTimeMillis()).coerceIn(1, 5_000))
            }
            reload()
        }
    }
    LaunchedEffect(log, version, live, filter, page) {
        if (filter.term.isNotEmpty()) delay(200)
        do {
            try {
                val predicate = filter.predicate(log.session, Instant.now())
                val offset = page * LOG_PAGE_SIZE
                val next = withContext(Dispatchers.IO) { log.snapshot(offset, LOG_PAGE_SIZE, predicate) }
                if (next.valid()) snapshot = next
                memory = if (log.observing) withContext(Dispatchers.IO) { coda.DesktopMemory.capture() } else null
                failure = ""
            } catch (e: Exception) {
                ensureActive()
                snapshot = null
                failure = "无法读取日志，请检查数据目录和访问权限"
            }
            if (live) delay(5_000)
        } while (live && isActive)
    }
    val events = snapshot?.takeIf { it.valid() }?.entries.orEmpty()
    val errors = remember(events) { events.count { it.level == LogLevel.ERROR } }
    fun copy(rows: List<DiagnosticEntry>) {
        val current = snapshot ?: return
        work("已复制") {
            val text = withContext(Dispatchers.Default) { rows.joinToString("\n") { it.raw } }
            check(current.valid()) { "日志已清空" }
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }
    fun export(all: Boolean) {
        val type = format
        val prefix = if (all) "Coda-logs" else "Coda-filtered"
        val active = filter
        choose("保存日志", save = "$prefix.${type.extension}") { files ->
            work("日志已导出") {
                val predicate = if (all) null else active.predicate(log.session, Instant.now())
                withContext(Dispatchers.IO) { log.export(File(files.first()), format = type, matches = predicate) }
            }
        }
    }
    PreferenceFeed {
        item {
            PreferenceHeading("运行日志")
            Panel {
                LogSettings(log, config, snapshot, ::reload)
                if (log.observing) {
                    memory?.let { Caption(it.description()) }
                    coda.DesktopMemory.lastBackground?.let { Caption("上次后台采样  ·  " + it.description()) }
                }
                HorizontalDivider(color = colors.outlineVariant)
                Bar {
                    Field(filter.term, "搜索插件 ID、调用、错误码或操作编号", Modifier.weight(1f)) { filter = filter.copy(term = it) }
                    Glyph(R.Refresh, "刷新日志") { reload() }
                }
                PreferenceActions {
                    Choices(filter.view.label, LogView.entries.map { option ->
                        option.label to { filter = filter.copy(view = option, operation = null, level = null) }
                    })
                    Choices(filter.range.label, LogRange.entries.map { option -> option.label to { filter = filter.copy(range = option) } })
                    Choices(filter.category ?: "全部分类", (listOf(null) + logCategories).map { option ->
                        (option ?: "全部分类") to { filter = filter.copy(category = option) }
                    })
                    if (filter.view != LogView.ERRORS)
                        Choices(filter.level?.label ?: "全部级别", (listOf(null) + LogLevel.entries).map { option ->
                            (option?.label ?: "全部级别") to { filter = filter.copy(level = option) }
                        })
                    if (filter != LogFilter()) Pill("重置筛选") { filter = LogFilter() }
                }
                filter.operation?.let { PreferenceNote("链路 ${it.session} · 操作 ${it.number}") }
                filter.pluginId?.let { PreferenceNote("仅显示插件 $it 的诊断记录") }
                Bar {
                    Caption("本页 ${events.size} 条  ·  $errors 条错误", Modifier.weight(1f))
                    Caption("自动刷新")
                    CodaSwitch(live, { live = it; page = 0 })
                }
                if (page > 0 || snapshot?.more == true) PreferenceActions {
                    Pill("上一页", enabled = page > 0) { live = false; page-- }
                    Caption("第 ${page + 1} 页")
                    Pill("下一页", enabled = snapshot?.more == true) { live = false; page++ }
                }
                PreferenceActions {
                    Choices(format.name, LogFormat.entries.map { type -> type.name to { format = type } })
                    Pill("导出全部", R.Download, true) { export(true) }
                    Pill("导出筛选结果", enabled = events.isNotEmpty()) { export(false) }
                    Pill("复制本页", enabled = events.isNotEmpty()) { copy(events) }
                    Pill("清空", R.DeleteOutline) {
                        ask("清空本机运行日志？", "所有分类的运行日志都会删除，已导出的文件会保留。", confirm = "清空", destructive = true) {
                            work {
                                withContext(Dispatchers.IO) { log.clear() }
                                snapshot = null
                                filter = LogFilter()
                                page = 0
                                reload()
                            }
                        }
                    }
                }
                PreferenceNote("仅在本机记录，不会自动上传。列表使用本地时间，导出使用 UTC，包含所有匹配页。分享前请检查内容。")
                snapshot?.let {
                    if (it.dropped > 0 || it.writeErrors > 0)
                        Text("本次运行有 ${it.dropped} 条日志因队列已满被丢弃，${it.writeErrors} 条未能写入。", color = colors.error)
                }
            }
            Spacer(Modifier.height(12.dp))
            when {
                failure.isNotBlank() -> Text(failure, color = colors.error)
                snapshot == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                events.isEmpty() -> Caption(if (filter == LogFilter()) "暂无运行日志" else "没有符合条件的记录")
            }
        }
        items(events) { row ->
            LogRow(row, zone, { copy(listOf(row)) }) { operation ->
                filter = LogFilter(operation = operation, view = LogView.TRACE)
                owner.scroll.requestScrollToItem(0)
            }
        }
    }
}
