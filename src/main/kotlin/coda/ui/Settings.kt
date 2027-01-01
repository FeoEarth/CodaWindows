// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coda.core.PlatformState

internal class SettingsLink(val page: Page, val keywords: String, val icon: () -> ImageVector)
internal class SettingsSection(val name: String, val links: List<SettingsLink>)

// Only search local labels. Building the directory must not load fonts, query
// Windows components, run a plugin or instantiate icons below the viewport.
private val directory = listOf(
    SettingsSection("常用设置", listOf(
        SettingsLink(Page.Appearance, "主题 深色 浅色 界面缩放 缩放比例 字体大小 界面字号 文字大小 放大 缩小 高分屏 DPI 模糊 玻璃 液态玻璃 毛玻璃 透明度 减少透明度 折射 边缘色散 交互动效 动效 播放页背景 背景画质 动态背景 流动背景 图形接口 渲染 GPU 加速 GPU加速 硬件加速 显卡 省电 流畅 均衡 高画质 Direct3D OpenGL CPU 画质 质量 性能 后台内存优化 后台省内存 内存占用 150 MB 低功耗 静态 无操作检测 无交互 等待时间 空闲时间 闲置 暂停动画 频谱") { R.Palette },
        SettingsLink(Page.Shortcuts, "按键 键盘 热键 按键冲突 恢复默认快捷键 空格") { R.Keyboard },
        SettingsLink(Page.Network, "音质偏好 期望音质 无损 Hi-Res HiRes 下载 计费 全景声 封面 系统代理 手动代理 代理地址 端口 SOCKS5 Proxy 直连") { R.Headphones },
        SettingsLink(Page.Mix, "AutoMix 混音 响度 均衡 交叉淡化 过渡 预加载") { R.GraphicEq },
        SettingsLink(Page.Lyrics, "桌面歌词 双行 解锁 锁定 水平居中 歌词字体 歌词字号 翻译 逐字高亮 罗马音 注释 底色") { R.Lyrics },
    )),
    SettingsSection("音乐来源", listOf(
        SettingsLink(Page.Account, "账号 登录 扫码 短信 验证码 游客 排序 账号聚合 平台 剪贴板") { R.ManageAccounts },
        SettingsLink(Page.CustomSources, "LX 自定义源管理 脚本 公网 HTTP HTTPS 按地址询问 拒绝记录 撤销授权 一键允许 批量授权 导入默认项 自动匹配") { R.Waves },
        SettingsLink(Page.Plugins, "订阅 安装 权限 插件源 公网 HTTP 按地址询问 拒绝记录 撤销授权 一键允许 批量授权 导入默认项 签名服务 令牌 Token") { R.Extension },
    )),
    SettingsSection("音乐库与数据", listOf(
        SettingsLink(Page.Storage, "歌曲缓存 播放缓存 自动管理 清理 离线音乐 自定义路径 下载位置 存储位置 缓存目录 歌词 封面 文件夹") { R.Storage },
        SettingsLink(Page.LocalSettings, "文件夹 扫描 隐藏 恢复 导出 备份") { R.LibraryMusic },
        SettingsLink(Page.Transfer, "歌单 转移 迁移歌单") { R.SyncAlt },
        SettingsLink(Page.Sync, "iCloud iPhone 恢复会话 共享文件夹 共享账号 登录状态 接力播放") { R.Sync },
    )),
    SettingsSection("系统与帮助", listOf(
        SettingsLink(Page.Devices, "输出模式 扬声器 耳机 WASAPI 共享 标准模式 高品质独占模式 纯净直通模式 采样率 DAC Hi-Fi Bit-perfect Bitperfect Exclusive DSP") { R.Speaker },
        SettingsLink(Page.System, "Windows 集成 开机启动 托盘 最小化 全局快捷键 全局热键 通知 WebView2 退出") { R.DesktopWindows },
        SettingsLink(Page.Logs, "性能 内存 诊断 导出") { Mirror.Article },
        SettingsLink(Page.Update, "版本 更新 回退 许可 开源协议 版权声明") { R.Info },
    )),
)

internal fun settingsSections(filter: String): List<SettingsSection> {
    val term = filter.filterNot(Char::isWhitespace)
    return directory.mapNotNull { section ->
        val matches = section.links.filter { link ->
            // The unfiltered page already has the interactive account manager.
            if (term.isEmpty()) link.page != Page.Account
            else section.name.contains(term) || link.page.label.contains(term, ignoreCase = true) ||
                link.keywords.filterNot(Char::isWhitespace).contains(term, ignoreCase = true)
        }
        if (matches.isEmpty()) null else SettingsSection(section.name, matches)
    }
}

internal fun PlatformState.pluginSummary(): String {
    val installed = plugins.filterNot { it.lx }
    return when {
        installed.isEmpty() -> ""
        installed.any { it.error != null || it.details?.approved == false } -> "需要处理"
        else -> "已启用 ${installed.count { it.enabled }} / ${installed.size}"
    }
}

// Keep each section together, with the original directory order down each column.
internal fun settingsColumns(sections: List<SettingsSection>): List<List<SettingsSection>> =
    if (sections.isEmpty()) emptyList() else sections.chunked((sections.size + 1) / 2)

@Composable
internal fun Session.SettingsHome(page: Route, syncDir: String) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val state by online.state.collectAsState()
    // A QR login must survive recycling of the account section.
    val startLogin = loginPresenter(state)
    val filter = page.filter
    val sections = remember(filter) { settingsSections(filter) }
    val layout = LocalPageLayout.current
    val width = layout.settingsWidth(maxWidth, LocalDensity.current.fontScale)
    val split = width > layout.formWidth
    val spacious = split && layout.spaciousDirectory(maxHeight - LocalBottomClearance.current)
    PreferenceFeed(limit = width) {
        item(key = "heading") {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 14.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Title(page.page.label, Modifier.weight(1f), 25)
                val searchWidth = if (split) Modifier.width(320.dp)
                    else Modifier.widthIn(max = 300.dp).fillMaxWidth(.68f)
                Field(filter, "搜索设置", searchWidth, search = true,
                    submit = { sections.singleOrNull()?.links?.singleOrNull()?.let { go(it.page) } }) {
                    page.filter = it
                    page.scroll.requestScrollToItem(0)
                }
            }
        }
        if (filter.isBlank()) item(key = "accounts") { SettingsAccounts(state, startLogin) }
        if (sections.isEmpty()) item { PreferenceNote("没有匹配的设置，试试「音质」或「桌面歌词」。") }
        else if (split) item(key = "directory") {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(PageLayout.columnGap)) {
                for (column in remember(sections) { settingsColumns(sections) }) {
                    Column(Modifier.weight(1f)) {
                        for (section in column) key(section.name) {
                            SettingsGroup(section, state, syncDir, filter.trim(), compact = !spacious && filter.isBlank())
                        }
                    }
                }
                if (sections.size == 1) Spacer(Modifier.weight(1f))
            }
        } else for (section in sections) item(key = section.name) {
            SettingsGroup(section, state, syncDir, filter.trim(), compact = filter.isBlank())
        }
    }
}

@Composable
private fun Session.SettingsGroup(
    section: SettingsSection, state: PlatformState, syncDir: String, query: String, compact: Boolean,
) {
    if (compact) Caption(section.name, Modifier.padding(start = 6.dp, bottom = 4.dp))
    else Title(section.name, Modifier.padding(start = 6.dp, bottom = 7.dp), 15)
    PreferenceLinks {
        for (link in section.links) key(link.page) {
            val status = when (link.page) {
                Page.Appearance -> "主题、缩放、字体与液态玻璃"
                Page.Devices -> audioRoute.mode.title
                Page.Mix -> if (directOutput) "直通中 · 已停用"
                    else if (playbackLayout().autoMix) "AutoMix · 已开启" else "AutoMix · 已关闭"
                Page.Plugins -> remember(state.plugins) { state.pluginSummary() }
                Page.Sync -> when (syncDir) {
                    "" -> "已关闭"
                    ":icloud:" -> "iCloud Drive"
                    else -> "共享文件夹"
                }
                else -> ""
            }
            val matched = if (query.isEmpty() || link.page.label.contains(query, true)) null
                else link.keywords.split(' ').firstOrNull { it.contains(query, true) }
            PreferenceLink(link.page, link.icon(), matched ?: status, compact = compact)
        }
    }
}
