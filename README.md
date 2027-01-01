<p align="center">
  <img src="src/main/resources/icon.png" width="96" height="96" alt="Coda 应用图标">
</p>

<h1 align="center">Coda for Windows</h1>

<p align="center">
  <a href="https://github.com/Wow-CaiCai/Coda">Coda</a> 的非官方 Windows 移植版<br>
  在同一个播放器里听本地音乐、管理跨平台歌单，让逐字歌词跟随音乐显示在桌面上。
</p>

<p align="center">
  <strong><a href="https://github.com/FeoEarth/CodaWindows/releases/download/v0.1.6/Coda-0.1.6-windows-x64-installer.exe">下载 0.1.6 安装版</a></strong>
  · <a href="https://github.com/FeoEarth/CodaWindows/releases/download/v0.1.6/Coda-0.1.6-windows-x64.zip">免安装 ZIP</a>
  · <a href="https://github.com/FeoEarth/CodaWindows/releases/latest">最新版本</a>
  · <a href="PRIVACY.md">隐私说明</a>
  · <a href="https://github.com/FeoEarth/CodaWindows/issues">反馈问题</a>
</p>

## 0.1.6 更新

- **歌词与液态玻璃**　自动滚动歌词时保持景深模糊，并平滑过渡模糊变化，修复滚动结束后突然闪烁的问题（[#5](https://github.com/FeoEarth/CodaWindows/issues/5)）。平衡全界面液态玻璃效果，补齐侧栏、菜单、气泡和通知条材质，GPU 渲染滚动时保持光学效果稳定。
- **代理与 TUN 兼容**　在「设置 → 播放与网络」支持「跟随系统」「直连」和「手动代理」（HTTP / SOCKS5，[#7](https://github.com/FeoEarth/CodaWindows/issues/7)）。统一覆盖插件、LX、封面、音频、下载、插件包、更新和 AMLL 歌词请求，兼容代理端解析域名与 TUN Fake-IP。
- **歌单与播放**　本地和在线歌单、喜欢、专辑页新增「定位当前播放」（[#10](https://github.com/FeoEarth/CodaWindows/issues/10)），歌单封面流随切歌自动跟随当前曲目（[#9](https://github.com/FeoEarth/CodaWindows/issues/9)）。修复单曲循环拖动进度后曲尾迟到错误导致跳过或重试的问题（[#11](https://github.com/FeoEarth/CodaWindows/issues/11)）。
- **与 iPhone 交换数据**　兼容 iPhone 单账号剪贴板与插件状态变更，支持通过接力队列向 iPhone 发送歌单或将对方队列存为本地歌单（[#8](https://github.com/FeoEarth/CodaWindows/issues/8)）。

## 0.1.5 更新

- **按音源授权 HTTP**　在「管理权限」为可信插件或 LX 音源选择[允许公网 HTTP](docs/plugins.md#http-地址)。即使播放地址未提前声明或每首歌都换域名，也无需逐首确认。默认仍按地址询问，已拒绝的地址继续受限。明文内容可能被读取或篡改。
- **系统媒体面板**　为 Windows 设置 Coda 应用标识，向系统提供可独立读取的封面。切到没有封面的歌曲时清除上一张图片。详见[免安装版问题 #4](https://github.com/FeoEarth/CodaWindows/issues/4)。
- **播放与登录**　改进跨平台曲目的译名匹配，切换播放来源模式后按新选择重新匹配。短信登录可以在有效期内继续输入验证码。云盘和收藏列表支持继续加载。
- **队列与桌面歌词**　拖动队列中的歌曲到列表边缘时自动滚动。桌面歌词解锁后，悬停可切歌、调字号或重新锁定。
- **本地音乐与安装**　拖入单首歌曲后可选择立即播放。扫描结果区分文件缺失和读取失败，支持打开目录和重试。安装程序会显示最终安装目录。

## 0.1.4 更新

- **自定义界面和字号**　在「设置 → 外观与性能 → [界面与字体](docs/ui.md#界面与字体)」调整主窗口的整体比例，或只放大文字。两项设置会分别保存，也可以一键恢复默认大小。
- **改善宽屏排版**　宽窗口下的设置目录分成两栏，详情页居中，两侧留白也能滚动。浏览页会根据窗口宽度调整正文字号、列表间距和封面大小。

## 0.1.3 更新

- **恢复「喜欢的音乐」歌单顺序**　打开平台歌单或从封面直接播放时，按[歌单详情](docs/plugins.md#在线歌单的曲目顺序)排列曲目，保留完整歌单中的重复位置。星标仍按账号的喜欢记录显示。若平台给出的总数偏大，页面会显示实际载入的曲目数。
- **修复系统设置跳转**　在「设置 → 播放与网络」点「打开 Windows 代理设置」，直接进入系统代理页。播放设备里的声音设置使用相同方式打开。若系统拦截跳转，应用会提示[手动打开路径](docs/system.md#打开系统设置)。

## 0.1.2 更新

- **批量授权插件与 LX 音源**　一次导入多个文件或链接，在同一张清单中统一设置，也能逐项调整。已有项目可在「插件」或「自定义音源」中点[批量授权](docs/plugins.md#批量授权)。需要明文 HTTP 时，核对地址后可一次允许各自列出的地址。
- **简化首次配置**　在[导入默认项](docs/plugins.md#导入默认项)里选择常用权限。新项目会预选符合条件的 HTTPS 访问、音频和交互登录选项，确认后生效。登录、播放、跨平台匹配或下载受阻时，点[权限引导](docs/plugins.md#权限引导)检查对应设置。
- **自选缓存与离线音乐目录**　在「设置 → 存储空间 → [存储位置](docs/library.md#存储与清理)」统一或分别设置播放、歌词和封面缓存，也能单独指定离线音乐目录。完全退出再打开后生效。旧文件和已有下载任务保留在原处。
- **液态玻璃与动画**　在「设置 → 外观与性能」中选择[玻璃画质与动效](docs/ui.md#液态玻璃与动效)，分别控制透明度、边缘色散、交互动效和播放页动态背景。自动模式会根据显示缩放和窗口大小调整画质。

## 安装与升级

支持 **Windows 10 / 11 x64**。两个版本都包含 Java 运行时和音频解码器。网页登录和部分插件页面需要 [Microsoft Edge WebView2 Runtime](https://developer.microsoft.com/microsoft-edge/webview2/)。

| 版本 | 首次使用 | 升级 |
| --- | --- | --- |
| 安装版 | 运行安装程序，选择安装位置和快捷方式 | 从托盘退出后运行新安装包，或在应用内更新 |
| 免安装版 | 将 ZIP 完整解压到新文件夹，打开 `Coda.exe` | 退出后解压到另一个空文件夹，确认可用后再清理旧目录 |

两版共用当前 Windows 用户的音乐库和设置。升级前建议备份重要数据。**当前安装包未使用 Authenticode 签名**，Windows 可能显示“未知发布者”。请从本仓库下载，用 PowerShell 对照 [SHA256SUMS](https://github.com/FeoEarth/CodaWindows/releases/download/v0.1.6/SHA256SUMS) 核对对应文件的 SHA-256。

```powershell
Get-FileHash .\Coda-0.1.6-windows-x64-installer.exe -Algorithm SHA256
```

## 快速上手

1. **听本地音乐**　首次打开时选择音乐文件或文件夹，也可以把歌曲拖进窗口。播放本地文件无需账号或插件。
2. **搜索在线音乐**　在「设置 → 插件」添加可信的插件源或本地插件包，检查权限并启用。按 `Ctrl + F` 搜索。可用内容取决于插件、平台和账号权限。
3. **看歌词**　点击底部曲目信息展开播放页，按 `Ctrl + L` 打开歌词，或按 `Ctrl + Shift + D` 显示桌面歌词。
4. **切换播放设备**　点击播放栏的扬声器，选择输出设备与模式。想和其他应用同时出声时，保留默认的标准模式。

**使用纯净直通前，请先调低耳放、功放或 DAC 的音量。** 直通模式绕过应用的软件音量和静音，设备还需支持音源的采样率与格式。

## 功能一览

| 功能 | 可以做什么 |
| --- | --- |
| 音乐库 | 扫描本地目录，按专辑或歌手浏览，管理收藏、歌单、下载与播放历史 |
| 跨平台搜索 | 按来源筛选结果，比较同一录音的多个版本，切换音源与音质 |
| 音源匹配 | 原平台插件停用后，仍可用其他获授权的曲库查找同一录音。LX 自动选源支持双路错峰竞速，可在播放设置中关闭以减少额度消耗 |
| 音频输出 | 使用 WASAPI 标准、高品质独占或纯净直通模式，按设备情况调节缓冲 |
| 连续播放 | 调整队列顺序，使用淡入淡出、AutoMix 智能混音和定时停止 |
| 歌词与桌面 | 查看逐字歌词、翻译和罗马音，使用迷你播放器、桌面歌词、系统媒体键和托盘菜单 |
| 跨设备 | 手动备份和恢复资料，选择同步目录，在兼容设备间接力播放 |

## 常见问题

### 为什么只有本地音乐？

应用不附带曲库或第三方平台插件。请先按[首次使用指南](docs/quickstart.md)安装并启用插件。已登录但看不到歌单时，在左上角确认对应账号已参与显示。

### 用汽水音源播放 QQ 音乐或网易云的歌，为什么找不到版本？

要在线查找汽水版本，请为汽水插件打开「搜索」和「自动跨源匹配」，再检查 LX 音源的联网和自动匹配权限。原平台插件可以保持停用。如果提示签名服务未授权，请核对地址，分别确认[游客或当前账号的授权](docs/plugins.md#汽水音乐的签名服务)。

### 如何检查更新？

在「帮助 → 关于与检查更新」中手动检查，也可以开启每天自动检查。正式版默认只接收正式更新，下载无需 GitHub 令牌。离线校验和安装版回退见[更新说明](docs/update.md)。

### 播放异常时如何反馈？

先切回标准模式，检查系统默认输出设备。若仍能复现，请记录 Windows 版本、输出模式和操作步骤。可在「帮助 → 运行日志」开启 15 分钟详细诊断，再按本次启动和类别筛选。提交 [Issue](https://github.com/FeoEarth/CodaWindows/issues/new) 前，请删除账号、令牌、个人路径和带签名的链接。

## 使用指南

- [桌面操作与快捷键](docs/ui.md) · [播放设备与 AutoMix](docs/playback.md) · [音乐库、备份与接力](docs/library.md)
- [插件与 LX 音源](docs/plugins.md) · [媒体缓存](docs/resources.md) · [Windows 集成与网页登录](docs/system.md)
- [日志与性能排查](docs/diagnostics.md) · [数据与隐私](PRIVACY.md)

## 从源码构建

项目使用 Kotlin/JVM 和 Compose Desktop。请在 Linux x64 上准备 JDK 21、MinGW-w64、NSIS 等[构建工具](docs/build.md)。Gradle Wrapper 会下载匹配的 Gradle 版本。

```bash
git clone https://github.com/FeoEarth/CodaWindows.git
cd CodaWindows
./gradlew --dependency-verification=strict check installDist stageWindows
scripts/release.sh
(cd dist && sha256sum -c SHA256SUMS)
```

正式构建需要干净的 Git 工作树。安装包、免安装版、对应源码和校验清单位于 `dist/`。从源码 ZIP 构建时，请使用 `scripts/release.sh --candidate`。

## 免责声明

Coda Windows 是独立维护的第三方播放器，与原版 Coda 的发行方及各音乐平台没有隶属关系。请只安装可信插件，按需授予网络、账号和文件权限。第三方服务可能变更、停用或限制账号。音乐、封面和歌词等内容的权利归各自权利人所有，请遵守所在地法律及平台条款，仅播放和保存已获授权的内容。

## 致谢与许可

感谢 [Wow-CaiCai/Coda](https://github.com/Wow-CaiCai/Coda) 的作者和贡献者。Windows 版参考原版的桌面交互、播放机制和插件协议，部分 Kotlin 代码移植自 [FeoEarth/CodaAndroid](https://github.com/FeoEarth/CodaAndroid)。

歌词与智能混音使用了 [MeloX](licenses/MeloX.md) 的部分实现和 [BeatNet](native/playback/licenses/BeatNet.md) 模型。插件运行环境基于 [QuickJS](licenses/QuickJS.md)，媒体解码使用 [FFmpeg](https://ffmpeg.org/)。

本项目按 [GNU AGPL 3.0 或更高版本](LICENSE) 发布。第三方代码、模型和资源保留各自的许可与署名，详见 [NOTICE.md](NOTICE.md) 和 [licenses](licenses/)。
