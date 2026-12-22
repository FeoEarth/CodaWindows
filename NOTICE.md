# Coda Windows 版权与第三方声明

Copyright © 2026 FeoEarth 及 Coda Windows 贡献者。应用按 [GNU Affero General Public License v3.0 或更高版本](LICENSE) 分发。下列组件保留各自的版权与条款，文件头中的 SPDX 标识适用于相应文件。软件按现状提供，无适销性或特定用途适用性保证。

## 来源与修改

- 液态玻璃的材质、光学参数和分级参考 [FeoEarth/CodaAndroid](https://github.com/FeoEarth/CodaAndroid) 的 `GlassMaterial`、`GlassPreferences` 和 `GlassPerformance`（FeoEarth 及贡献者，AGPL-3.0-or-later）。Windows 使用独立的桌面采样、交互和负载控制实现。
- 插件批量审核、权限选择和地址过滤参考 [FeoEarth/CodaAndroid](https://github.com/FeoEarth/CodaAndroid) 的 `PluginBatch`、`PluginBatchUi`、`PluginInstallPolicy` 和 `NetworkTargets`（FeoEarth 及贡献者，AGPL-3.0-or-later）。Windows 另行实现了多脚本审核、已安装项目的批量编辑和 HTTP 清单确认。

- 平台图标、品牌别名和图像读取规则移植自 [FeoEarth/CodaAndroid](https://github.com/FeoEarth/CodaAndroid) 的 `PlatformPresets`、`PlatformGlyph`、`PlatformMarks`、`PlatformStyle` 和 `PlatformMarkImage`（FeoEarth 及贡献者，AGPL-3.0-or-later）。Windows 使用 Compose Desktop 与 Skia 渲染，并按本地插件包版本隔离图片。

- 运行日志、限时诊断和导出设计参考了 [FeoEarth/CodaAndroid 的诊断实现](https://github.com/FeoEarth/CodaAndroid)和 [Wow-CaiCai/Coda v0.1.7 的 RunLog](https://github.com/Wow-CaiCai/Coda/blob/1e8deb626ff2b2d270bd967a2a9e1c8f674b8c4c/Sources/Coda/Core/Storage/RunLog.swift)。沿用 AGPL-3.0-or-later，针对 Windows 重写持久化、界面和播放链路采样。

- [Wow-CaiCai/Coda v0.1.7](https://github.com/Wow-CaiCai/Coda/tree/1e8deb626ff2b2d270bd967a2a9e1c8f674b8c4c)（Wow-CaiCai 及贡献者，AGPL-3.0-or-later）提供桌面交互、插件 SDK、歌词与播放算法参考。平台图形由该版本的 `DesignSystem/PlatformMark.swift` 转写为 Compose 矢量路径，保留原作者与许可证。应用图标由该版本的 [site/assets/icon.png](https://github.com/Wow-CaiCai/Coda/blob/1e8deb626ff2b2d270bd967a2a9e1c8f674b8c4c/site/assets/icon.png) 缩放并转为 Windows 图标。Coda 的上游包括 [missuo/Kumone](https://github.com/missuo/kumone)，保留原作者的 [LGPL-3.0](licenses/dependencies/Kumone-LGPL-3.0.txt) 声明及 [Beans-Music 的 MIT 声明](licenses/dependencies/Beans-Music.md)。
- [FeoEarth/CodaAndroid](https://github.com/FeoEarth/CodaAndroid)（FeoEarth 及贡献者，AGPL-3.0-or-later）是 Kotlin 业务逻辑、歌词、媒体库、AutoMix、插件宿主和 QuickJS 适配的直接来源。2026 年 Windows 版本更改包名、运行时、进程管理、界面、音频和系统集成，使用 Compose Desktop、WASAPI、WebView2 等 Windows 接口。保留的上游说明文件中所述 Android、Kumone 和 Apple 平台路径及历史功能仅用于标明来源。
- Copyright youshen2 与 [MeloX](https://github.com/youshen2/MeloX) 贡献者。歌词的 QRC、TTML、声部处理与 AutoMix 的分析、规划、时序和混音代码含 GPL-3.0-only 改编部分，详见 [MeloX 来源记录](licenses/MeloX.md) 与 [GPLv3](licenses/GPL-3.0.txt)。GPLv3 与 AGPLv3 第 13 条允许这些部分组合，各自的许可继续适用。
- [BeatNet](https://github.com/mjhydri/BeatNet) 通用模型 1，Mojtaba Heydari，CC BY 4.0。论文 *BeatNet: CRNN and Particle Filtering for Online Joint Beat, Downbeat, Tempo and Meter Tracking*，Mojtaba Heydari、Frank Cwitkowitz、Zhiyao Duan，ISMIR 2021。沿用 MeloX 的 FP16 转换与 Coda Android 的张量重排，Windows 版本保留权重并适配 C++ 推理和 JNI。源码中的 `native/playback/licenses/BeatNet.md` 与 `BeatNet-LICENSE` 在安装包内位于 `licenses/playback/`。
- KRC 解码经 Coda 移植自 [WXRIW/Lyricify-Lyrics-Helper](licenses/Lyricify-Lyrics-Helper.md)，Copyright WXRIW 及贡献者，[Apache-2.0](licenses/Lyricify-Lyrics-Helper-LICENSE)。录音名称规范化使用 BYVoid 及贡献者的 [OpenCC 1.1.9](licenses/OpenCC.md) 字典，[Apache-2.0](licenses/OpenCC-LICENSE.txt)。逐字 LRCX 时间还原参考 [bodian-music-api 0.1.2 和 folia-major](licenses/dependencies/Bodian.md)，保留 AGPL-3.0 条款。[AMLL TTML 数据库](licenses/dependencies/AMLL-TTML-DB.md) 由社区维护，数据库未打入包内。
- 汽水音频处理和经授权的插件签名协议适配源于 [SodaM](https://github.com/sodahub-org/sodam/tree/f43a22b6239e4fb6c4c099566f6722bcecfb9b60)、[libresoda](https://github.com/sodahub-org/libresoda/tree/5edd2ff3b825f0a16b1e281204822ee06842df9c) 与 music-lib，保留 [libresoda NOTICE](licenses/dependencies/libresoda-NOTICE.md) 和 AGPL 声明。详见源码 `native/playback/licenses/Qishui-API.md`，包内 `licenses/playback/Qishui-API.md`。Windows 应用未捆绑其登录 SDK、官方安全脚本或平台插件。
- 脚本引擎为 Fabrice Bellard 和 Charlie Gordon 的 [QuickJS 2026-06-04](licenses/QuickJS-LICENSE.txt)（MIT），JNI 包装层基于 HarlonWang 的 [quickjs-wrapper 2.4.0](licenses/quickjs-wrapper-LICENSE.txt)（Apache-2.0）。Windows 修改了构建与宿主桥接方式，源码见 `native/plugins/`、`PIN` 与 `CODA_PATCHES.md`。LX 源兼容参考 [LX Music](https://github.com/lyswhut/lx-music-desktop) 协议及 Coda 的 LX 预加载脚本。外部插件及用户导入的脚本由各自作者授权。

## JVM 组件

[Windows 依赖表](licenses/dependencies/JVM.md) 列出 Maven 坐标、版本、原始制品与 SHA-256。附 [Apache-2.0 全文](licenses/dependencies/Apache-2.0.txt)。以下说明补充各制品的通知文件及原生资源。

- Kotlin、Kotlinx、Compose Multiplatform、Skiko、JBR API 及注解来自 JetBrains 与各项目贡献者。AndroidX、Material 及图标来自 Android Open Source Project 和 Google。液态玻璃使用 Copyright 2025 Kyant 及贡献者的 [Backdrop 2.0.2](https://github.com/Kyant0/AndroidLiquidGlass) 和 [Shapes 1.2.1](https://github.com/Kyant0/Shapes)。毛玻璃效果使用 Christopher Banes 及贡献者的 [Haze 1.7.3](licenses/Haze-LICENSE.txt)。以上 JVM 组件为 Apache-2.0。核心和扩展图标 JAR 保留被引用的类和元数据。部分 JAR 调整了压缩方式，类文件内容保持不变。
- Skiko 0.156.1 的 [NOTICE](licenses/dependencies/Skiko-NOTICE.txt) 与 [Skia 版权及 BSD 许可](licenses/dependencies/Skia-LICENSE)。[Skia m156 的依赖清单](https://github.com/JetBrains/skia/blob/6416302ae5/DEPS) 中图像、字体、压缩与 Unicode 数据的相关许可见 `licenses/dependencies/skia/`。This software is based in part on the work of the Independent JPEG Group. Portions of this software are copyright © The FreeType Project (www.freetype.org). All rights reserved.
- Square 与 Lysine 项目的 OkHttp、Okio 为 Apache-2.0。OkHttp 中的 Public Suffix List 使用 [MPL-2.0](licenses/dependencies/MPL-2.0.txt)，原始数据见 [OkHttp 5.5.1 对应源码](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat)。Apache HttpComponents Core 见 [LICENSE](licenses/HttpCore-LICENSE) 与 [NOTICE](licenses/HttpCore-NOTICE)。ZXing Core 使用 Apache-2.0，附 [NOTICE](licenses/dependencies/ZXing-NOTICE)。
- JNA 的原生桥只保留 Windows x64。JNA 与 JNA Platform 采用 Apache-2.0 授权选项，附 [libffi 许可](licenses/dependencies/libffi-LICENSE)。JSON-java 20261213 的 [公共领域声明](licenses/dependencies/JSON-java-LICENSE)。Bouncy Castle 1.87 使用 [The Legion of the Bouncy Castle Inc. 许可](licenses/BouncyCastle-LICENSE)。bc-ed25519-1.87.jar 由本项目从经校验的原始制品中提取轻量 Ed25519 验签类和所需依赖。保留原始类字节，未分发 JCA Provider、注册描述或其签名，发行文件由本项目记录摘要。

## Windows 运行时及工具

- Eclipse Temurin Windows x64 JDK 21.0.13.1+2 经 jlink 生成精简运行时，模块清单见 runtime/release。另置于 runtime/bin 的 CodaVM.exe 是本项目的 UTF-8 启动入口，调用随附 OpenJDK jli.dll，源码见 packaging/virtual-machine.cpp。Oracle、Eclipse Adoptium 及其他贡献者的版权、GPLv2、Classpath Exception 和各模块条款见发行包的 `runtime/NOTICE`、`runtime/legal/`。按 `runtime/release` 记录可获取 [OpenJDK 对应源码](https://github.com/adoptium/jdk21u/tree/8799347eca78943c35c07c3b1842df37f0467f11)、[Temurin 构建脚本](https://github.com/adoptium/temurin-build/tree/8d9fd6fa96e5066571a13823b07c2934e5958d8b) 和 [发行记录](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2)。正式发行包同时提供 `Coda-<版本>-runtime-source.zip`，含 [Temurin 源码归档](https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk-sources_21.0.13.1_2.tar.gz) 与构建脚本。
- FFmpeg 9.1 与 zlib 1.4 来自各自项目及贡献者。主程序调用独立的 ffmpeg 和 ffprobe，采用 LGPL-2.1-or-later 配置，共用六个 FFmpeg 动态库并静态链接 zlib。允许替换工具、修改和重新编译。包内 `licenses/ffmpeg/` 保留版权及许可，随附的 `Coda-<版本>-media-source.zip` 含两个项目的完整源码和独立构建脚本。
- iCloud Drive 辅助程序改编自 Coda Android 的 [rclone v1.76.1](https://github.com/rclone/rclone/tree/v1.76.1/backend/iclouddrive) 移植，保留 Nick Craig-Wood 等作者的 MIT 声明，调整进程通信和 Windows 文件交互。应用源码含 `native/icloud/src` 和构建脚本。发行包的 `licenses/icloud/` 含 `rclone-MIT.txt` 和 Go 1.26.12 的 `Go-LICENSE`。
- WebView2Loader.dll 来自 Microsoft WebView2 SDK 1.0.4402.50，Copyright Microsoft Corporation，BSD-3-Clause。安装包中的 `licenses/system/WebView2-LICENSE.txt` 和 `WebView2-NOTICE.txt` 保留微软原文。系统的 Evergreen Runtime 通过微软独立提供。
- 原生代码由 [MinGW-w64](licenses/dependencies/MinGW-w64-copyright.txt) 和 GCC 构建，使用 [GCC Runtime Library Exception 3.1](licenses/dependencies/GCC-Runtime-Library-Exception.txt)。安装外壳使用 [NSIS](licenses/dependencies/NSIS-copyright.txt) 和 zlib。Gradle Wrapper 由 Gradle Inc. 及贡献者按 Apache-2.0 提供。

## 获取和分发源码

[Coda Windows 项目](https://github.com/FeoEarth/CodaWindows) 的发行版应与匹配的应用源码 ZIP、媒体工具源码 ZIP、依赖源码获取说明及校验清单一同提供。应用源码包含构建与安装脚本，详见配套源码包内的 `docs/build.md`。如发布修改版本，请保留署名、许可、变更及日期说明，并为适用 AGPL 第 13 条的远程用户提供对应源码。再分发者需确保外部运行时的对应源码持续可得。

本项目不代表上游作者、音乐平台或第三方组件供应商。软件许可不授予音乐、歌词、封面、服务或商标的权利。
