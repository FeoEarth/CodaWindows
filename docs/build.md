# Windows x64 构建与测试

## Linux 构建机

在 Debian 13 x86-64 上准备 JDK 21（Linux）、Gradle 8.14.9（默认由 Wrapper 下载）、GCC/G++、MinGW-w64 x86-64 POSIX 线程版、NSIS 3.11、Python 3.10+、ImageMagick 6、curl、zip、unzip、Git、FFmpeg（含 ffprobe，Linux 回归测试用）、Node.js（网页桥测试用）。推荐安装 7-Zip，供脚本解包比对 NSIS 载荷。以下命令适用于 Debian。

```bash
sudo apt-get install openjdk-21-jdk-headless g++ make xz-utils g++-mingw-w64-x86-64-posix \
    nsis python3 imagemagick curl zip unzip git 7zip ffmpeg nasm nodejs util-linux
export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
x86_64-w64-mingw32-g++ -v
scripts/release.sh
(cd dist && sha256sum -c SHA256SUMS)
```

确认编译器报告 POSIX 线程模型。默认命令要求干净的 Git 工作树，以便在构建前后核实 HEAD 并用 `git archive` 生成对应源码包。正式产物及校验表写入 `dist/`。

解压源码包重新构建或存在开发中改动时，运行 `scripts/release.sh --candidate`。仅在刚刚执行了 `./gradlew test jar stageWindows` 后可用 `scripts/release.sh --skip-gradle` 复用 `build/stage/app`。两种模式都将同名产物和校验表写入 `dist/candidate/`，用 `(cd dist/candidate && sha256sum -c SHA256SUMS)` 验证。候选包缺少应用及运行时源码包，仅供本地验证。

同一工作树内串行构建。Linux 下 `release.sh` 使用 util-linux 的 `flock` 锁定工作树根目录，锁冲突时立即退出。缺少 `flock` 时会警告并继续。单独运行的 Gradle 和 `prepare.sh` 不受此锁保护。

可用 `GRADLE_BIN` 指向预装的同版本 Gradle 可执行文件，`CODA_CACHE` 指向绝对缓存目录（默认 `$XDG_CACHE_HOME/coda-windows` 或 `~/.cache/coda-windows`）。保留 TLS 校验。构建脚本将无认证 HTTP CONNECT 代理的 `HTTPS_PROXY` 映射到 Gradle 系统属性，有专用代理配置时请使用 `GRADLE_OPTS`。首次构建需要访问 Gradle 分发站、插件与 Maven 仓库、GitHub Releases、codeload.github.com、ffmpeg.org、zlib.net、dl.google.com 和 NuGet。构建与运行均不读取参考仓库。

## 产物与依赖

1. Gradle 运行宿主测试并把应用及 Windows 运行依赖放到 `build/stage/app`。Kotlin 与 Compose 编译插件均为 2.4.21。Compose Desktop 和 Material 3 使用 1.13.0，Skiko 使用该版 Compose 配套的 0.156.1。Windows 仅引入 windows-x64 原生库，Linux 的 Skiko 仅供开发机。JNA 在发行阶段只保留 Windows x64 的原生桥、Java 类和许可。
2. 可单独执行 `scripts/prepare.sh`。脚本验证 Eclipse Temurin 21.0.13.1+2 的 Windows x64 JDK 和 FFmpeg 9.1 与 zlib 1.4 源码包的 SHA-256，校验失败即停止。通过 scripts/link-runtime.sh 使用 Windows JDK 模块生成精简运行时，使用固定 JDK 21 的常量字符串共享与 jimage 校验。保留 javaw、java、jdk.httpserver、中文编码、完整区域数据、系统证书、无障碍支持及许可。移除独立的脚本、Web 服务器、密钥、Kerberos 和辅助功能检查等开发管理命令。另附 FFmpeg、ffprobe 和许可说明。Temurin 来自 [Adoptium](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2)，`scripts/build-ffmpeg.sh` 从完整源码交叉编译 FFmpeg，静态链接 zlib。两个命令共用六个版本化 DLL，禁用 GPL、nonfree 和外部自动探测，保留常用音频解码、管道、文件、本地 HTTP、封面缩放与 JPEG/PNG 编码。MP3 支持解码与流复制。首次构建需数分钟，详见 `build/ffmpeg.log`。重复构建复核 `build/media-tools` 的输入和输出摘要，删除该目录可强制重编译。
3. 每个 `native/*/build.sh` 接收目标 bin 绝对路径和 Windows JDK 目录。iCloud 构建脚本校验固定 Go 工具链，执行宿主测试并交叉编译 `bin/coda-drive.exe`，保留 Go 和 rclone 许可。MinGW 静态链接自身运行库，JNI 编译使用 include 及 include/win32。WebView2Loader 来自微软 SDK 的固定 NuGet 包，校验见 `native/system/build.sh`。系统仍需 [WebView2 Evergreen Runtime](https://developer.microsoft.com/microsoft-edge/webview2/) 才能打开相关网页功能。安装程序不后台下载或安装它。
4. `scripts/trim-runtime.py` 核对原始摘要后，按字节码引用保留核心和扩展图标，剔除两个仅含元数据的兼容包及未被引用的 Compose 预览工具。通过 JDK 21 的 jdeps 构造独立的 bc-ed25519 库，保留轻量验签 API 引用的原始类。构建时逐项对比保留内容并记录新摘要。主要 UI 类在 JAR 内直接存储，交给外层按相邻数据压缩。
5. `scripts/launcher.sh` 构建带图标的 GUI PE。`scripts/desktop_classpath.py` 从精简后的 JAR 生成固定类路径，优先查找启动时常用的 Compose、Coda 和 Kotlin 类。`CodaVM.exe` 仅对完整的 `-cp app\*` 使用这份列表，插件子进程保留自己的精简类路径。启动器以绝对路径调用 runtime/bin/CodaVM.exe，工作目录设为程序目录，`java.library.path=bin`。主进程和插件子进程复用同一入口及随附的 Temurin jli.dll。进程清单启用 UTF-8，避免英文系统的默认代码页把中文目录变成问号。通过 UTF-16 环境变量传递调用目录和参数，避开 shell、通配符和 Java @file 展开。Bootstrap 设置 `coda.home` 和 `coda.cwd`，将参数传给 `coda.MainKt`。单次参数编码须少于 32767 个 UTF-16 码元。调试时可直接在程序目录执行以下 PowerShell 命令，观察控制台输出。

   ```powershell
   .\runtime\bin\CodaVM.exe "-Dcoda.home=$PWD" "-Dcoda.cwd=$PWD" "-Djava.library.path=bin" -cp "app\*" coda.MainKt
   ```

   首次正常退出时，启动器用本次加载的类列表在本机生成 AppCDS 缓存。低优先级任务最多等待 27 秒，重新打开 Coda、运行安装程序或可用物理内存低于 512 MiB 时取消。只在生成成功后发布 `runtime/coda-desktop.jsa`。后续启动由 HotSpot 校验缓存，失效时仍可正常打开。

6. 使用相同顺序的发行类路径运行 `scripts/ReleaseRuntimeTest.java`。`python3 scripts/audit.py build/stage` 核对 licenses/dependencies/JVM.md 中的依赖摘要、启动器内置类路径和实际 JAR 清单，并检查 PE 架构、导入和延迟导入、随附类与资源、JNI 导出名与编译后描述符、JNA 桥接入口和关键许可文件。详情写入 `build/windows-audit.log`。静态检查无法确认驱动、动态 LoadLibrary、设备和真实 COM 会话的行为。
7. 测试和构建文件只进入源码归档。NSIS 使用 32 MiB 字典和 LZMA 整体压缩，ZIP 使用 Deflate 最高压缩级别。使用同一个 `build/stage` 生成 `Coda-<版本>-windows-x64.zip` 和 `Coda-<版本>-windows-x64-installer.exe`，含 `payload.sha256` 和记录版本、源码提交的 `BUILD.txt`。构建脚本逐个解压 ZIP 条目并与 staging 对比。若发现 7z，执行 `scripts/verify-installer.sh` 提取安装内容逐文件比对。同时生成 `Coda-<版本>-media-source.zip`，含未修改的 FFmpeg、zlib 源码及独立构建脚本。正式构建另有 `Coda-<版本>-source.zip` 和 `Coda-<版本>-runtime-source.zip`，包括 Coda 源码、Temurin 源码及构建脚本。以本次输出目录中 `SHA256SUMS` 列出的文件为准。当前 Windows 安装包没有 Authenticode 签名。SHA-256 摘要仅验证文件完整性。不同时间构建的归档时间戳和签名元数据可能有差异。对外分发前须随附匹配源码、构建脚本、署名与第三方许可，保留媒体工具源码包，并核实 Temurin 等外部依赖的对应源码供应。

## 安装和卸载

- 适用 Windows 10/11 x64。每用户默认安装到 `%LOCALAPPDATA%\Programs\Coda`，添加开始菜单快捷方式、应用卸载项及可用的“打开方式”注册，保留系统默认播放器。NSIS 的安装外壳可为 32 位，应用与目标运行时为 x64。安装和卸载均支持 `/S` 静默运行。
- 首次交互安装可输入或浏览选择本机固定磁盘的已有父目录，自动追加专用的 `Coda` 子目录。完整路径最多 170 字符，拒绝已有同名目录、目录联接和用户数据目录。安装页显示最终目录。静默首装使用默认路径，覆盖安装、升级和回退沿用已登记位置。若确认原目录已经缺失且父目录符合安全要求，手动运行安装程序时可重新选择位置。
- 首屏显示安装、覆盖安装、升级或回退状态，以及当前用户路径和载荷占用。可选择是否显示桌面快捷方式。全新安装默认勾选，升级沿用桌面图标现状。同名快捷方式指向其他目标时跳过。可从许可页返回调整，完成页可取消马上启动。静默安装不会主动启动客户端。
- 如提示应用占用，从托盘退出所有 Coda 实例再点重试。先解包到同级 Coda.next，带安装标识的原目录切换为 Coda.previous，再切换新目录。切换失败会尝试恢复旧目录。从应用内启动的升级会保留一份 Coda.rollback，详见 [应用更新](update.md)。如果安装中断，先退出应用并备份残留目录。正式目录缺失且 previous 完整时先还原 previous，再移走遗留的 next 和 previous 后重装。
- 在 Windows“已安装的应用”中卸载。程序目录由安装器管理，升级或卸载时会被整体删除，勿把音乐或个人文件放在此处。卸载清理对应快捷方式、卸载项、关联项及指向该安装的自启项。用户数据 `%LOCALAPPDATA%\Coda` 保留，删除前请确认本地配置和凭据备份需求。
- 免安装版完整解压到独立目录后运行 `Coda.exe`，更新时退出程序并解压到新目录。它与安装版共用用户数据，不自动隔离配置。故障排查先查看 `%LOCALAPPDATA%\Coda\logs\coda.log`，分享前移除私有路径、凭据和链接中的敏感值。

## 真机复验

在全新 Windows x64 测试用户的交互桌面中运行。脚本会实际安装、覆盖安装并卸载，保留诊断数据。可传 `-PreviousInstaller` 指定旧版安装包；缺省执行同版本重装。

```powershell
.\scripts\windows-smoke.ps1 -Installer .\dist\Coda-0.1.5-windows-x64-installer.exe -Portable .\dist\Coda-0.1.5-windows-x64.zip
```

该脚本检查文件摘要、中文空格目录启动、WAV 转 FLAC 并对比双声道浮点 PCM、第二实例退出、升级与回退、旧文件清理和用户数据保留。另需手动确认“打开方式”打开中文歌曲、播放与切换设备、SMTC、托盘、登录自启、WebView2 交互、真实插件服务和异常恢复。Linux 构建和安装包解包检查均不能证明 Windows 实机通过。

### WASAPI 实机检查

在 Windows 测试机器上先退出 Coda，选择默认输出并调低硬件音量。从源码目录使用 JDK 21 和已解压的同版便携包运行下列命令，按实际位置设置 `$app`。脚本只写入全零样本，不读取用户配置或歌曲。

```powershell
$app = (Resolve-Path '.\build\stage').Path
$out = New-Item -ItemType Directory -Path (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))
javac --release 21 -encoding UTF-8 -proc:none -cp "$app\app\*" -d $out.FullName scripts/WasapiAudit.java
if ($LASTEXITCODE) { throw 'WasapiAudit compile failed' }
& "$app\runtime\bin\CodaVM.exe" "-Djava.library.path=$app\bin" -cp "$($out.FullName);$app\app\*" WasapiAudit --shared
if ($LASTEXITCODE) { throw 'Shared mode failed' }
```

关闭其他音频应用后可把最后一条启动命令的 `--shared` 改为 `--exclusive`。此项会临时独占默认设备，检查 DSP 独占、44.1 至 192 kHz 的六种速率与四种立体声样本格式，再次打开共享输出。记录实际协商的格式和驱动拒绝项。若没有可用的 DSP 独占或直通格式，脚本以失败退出。

该检查只验证打开、写入、时钟推进、排空和释放。`capacityMs` 是驱动实际返回的缓冲容量，可能小于后台的 160 或 200 毫秒目标。`drainMs` 从启动返回计到首次观察到缓冲已空，包含轮询误差，不能用作物理输出延迟。要确认设备端逐位一致，还需通过独立的数字回录或 DAC 校验功能比对已知 PCM。另需在切换采样率和系统休眠期间更改默认设备，确认直通暂停且新设备无意外输出。

### 后台播放与内存

在独立 Windows x64 测试桌面安装 Python 3 和 JDK 21，设置 JAVA_HOME。使用本地可信的便携包。加入 `--dual` 可同时验证普通插件和 LX 的 HTTP 地址审核及重新激活。

```powershell
python -X utf8 scripts/windows-playback.py dist/Coda-0.1.5-windows-x64.zip --dual --maximum-mb 150
python -X utf8 scripts/windows-playback.py dist/Coda-0.1.5-windows-x64.zip --dual --sustained --maximum-mb 150
```

使用当前提交构建的包。第一条测试连续手动切歌和恢复窗口。第二条只测托盘，把四首各 90 秒的歌加入队列，在隐藏 10 秒后观察约四分钟。每 10 秒确认一次播放进度，每 30 秒唤起一次插件和 LX。要求至少两次自然切歌、八次脚本唤醒，并检查观察期间模拟输出缓冲没有耗尽。两条命令都检查每个后台区间的进程组工作集峰值，单位为十进制 MB。

脚本只替换临时副本的引导类，使用隔离配置、本地 WAV、FFmpeg、按时钟接收 PCM 的测试输出和独立桌面歌词。LX 只返回一条测试网址，不访问该地址。测试包括最小化、收起到托盘、连续切歌、唤起脚本、重新打开窗口和 Ctrl+U。每约 150 毫秒采样进程组。门槛使用包含共享页的工作集，另列可获取的专用工作集。CPU 按单个逻辑核计算。此检查不覆盖物理声卡和独立显卡。

## 可选的媒体工具回归

在 Linux 安装系统 FFmpeg 以生成独立的测试样本。建议同时安装 NASM，构建时启用 x86 汇编优化，播放时由 FFmpeg 按实际处理器选择指令。缺少 NASM 时仍可编译通用版本。安装或升级 NASM 后，`prepare.sh` 会重新编译。

以下命令用同一份配置和源码重新编译 Linux 媒体工具，以合成音频测试 WAV、MP3、FLAC（含 96 kHz）、M4A（AAC 与 ALAC）、Ogg、Opus、元数据、PNG 封面转 JPEG 和本机 HTTP 回环解码，并对照自动检测和关闭 CPU 扩展后的帧数与采样值。该项仅验证宿主构建，另需 Windows 真机复验。

```bash
scripts/build-ffmpeg.sh build/windows/media-source build/media-host host
python3 scripts/check-media.py build/media-host/bin
```

## 独立桌面检查

### Linux 离线窗口回归

在 Linux x64 上准备带 AWT 的完整 JDK 21、Xvfb、xauth、xfwm4、dbus-run-session 和中文字体（例如 Noto Sans CJK）。先运行测试及分阶段构建，再运行下列脚本。请在构建候选包裁剪 JAR 之前执行。窗口测试结束前不要在同一目录重新编译或打包，以免后台插件进程在唤醒时读到不完整的类文件。

```bash
./gradlew test stageWindows
for mode in catalog search search-hidpi light dark hidpi compat welcome guide audio audio-hidpi restore; do
  scripts/test-window-linux.sh "$mode" || exit 1
done
```

每次在独立的虚拟屏幕中启动 Compose，截图和状态断言位于 `build/window-<模式>-*/`。脚本复用本次 Gradle 构建缓存中同版本的 Linux Skiko，运行结束清理本次测试用户目录。若字体缺字，可通过 `FONTCONFIG_FILE` 指向仅含有效 TrueType 或 OpenType 字体的配置。目录与设置操作使用 1 倍缩放和两个无网络权限的 QuickJS 测试源，测试类不进入应用。浅色、深色、2 倍缩放、软件兼容渲染（`compat`）与使用声明使用 `WindowAudit`。前四种模式还会检查最小化与隐藏期间画面的释放和恢复。记录窗口实际使用的渲染后端，`compat` 要求窗口进入 `SOFTWARE_COMPAT`。`guide` 在独立的虚拟屏幕和剪贴板内检查初次选择平台、取消、误粘登录数据、中文输入法候选确认和表情删除，只使用虚构内容。X11 的缩放和窗口装饰与 Windows 有差异。
