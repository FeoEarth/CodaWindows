# Windows 桌面集成与网页登录

## 桌面事件

`WindowsSystem.start` 在数据目录里取得独占锁。第二次启动通过绑定在 127.0.0.1 的临时端口唤起窗口、原样转交参数后退出。端点文件和随机令牌由主实例持有，正常退出时删除。同一账号下能读写该目录的应用不属于隔离边界。安装包的“打开方式”和自启都指向安装目录下的 `Coda.exe`。自启由用户在设置中启用，注册到当前用户 `Software\Microsoft\Windows\CurrentVersion\Run` 的 `Coda` 字符串值。

托盘菜单支持显示窗口、播放暂停、切歌和退出。双击图标显示窗口。通知由系统托盘发送，实际显示受 Windows 通知设置影响。全局快捷键启用后使用 Ctrl + Alt 加空格、左、右分别播放暂停、上一首、下一首。任一注册失败都会撤销本组注册。关闭开关或退出时释放。

`native/system/desktop.cpp` 在独立 STA 的隐藏顶层窗口中接收热键、电源挂起和恢复事件，以 `ISystemMediaTransportControlsInterop.GetForWindow` 连接系统媒体控件。媒体按钮和进度请求回到播放器，歌曲、艺术家、专辑、播放状态、时长、位置和本地封面由应用推送。向系统提供的时间单位是 100 纳秒。MinGW 的头文件未覆盖部分 WinRT 接口，源文件按 Windows 元数据声明所用前缀，目标限定为 x64。系统媒体接口不可用时，热键和托盘仍可单独工作。

创建媒体会话的进程是 `CodaVM.exe`。创建窗口前设置进程的 AppUserModelID 为 `FeoEarth.Coda`，并在刷新媒体属性后重新设置 AppMediaId。两个可执行文件共用 Coda 图标和产品名，各自保留原有清单。免安装版也能在当前用户的 `HKCU\Software\Classes\AppUserModelId\FeoEarth.Coda` 提供显示名。仅在新建临时键时写入 `DisplayName=Coda`，不覆盖已有注册，不记录应用所在目录。

封面由应用按原有权限加载。仅当媒体信息变化时，原生桥在调用方的 I/O 线程读取本地图片，限制为 8 MiB。桌面线程用内存流创建 `RandomAccessStreamReference`，系统无需访问图片路径或音源地址。切到无封面的歌曲时清空缩略图。进度与播放状态更新不会重读文件。

## 打开系统设置

「播放与网络」中的代理按钮和播放设备的声音设置入口通过 Windows Shell 打开系统设置。应用只传入内置的 `ms-settings:network-proxy` 或 `ms-settings:sound`，不传入插件参数。随包 Java 运行时的 `Desktop.browse` 会直接启动默认浏览器，因此只用于网页。

如果系统拒绝打开，按 Win + I，再选择「网络和 Internet → 代理」或「系统 → 声音」。打开设置本身不会修改代理或音频设备。

## 计费网络

`meteredNetwork()` 使用 Windows 网络列表管理器的 `INetworkCostManager.GetCost`，不指定目的地址，查询系统当前的 Internet 连接。无需对外发送探测请求。调用方应在 IO 工作线程运行。每次调用均在同一线程初始化 COM、取得接口、读取并释放接口，最后平衡初始化计数。常量和接口顺序见 Windows SDK 的 `netlistmgr.h`。

- 按流量付费、固定额度、漫游、已达或接近流量上限均返回 `true`。
- 明确标记为无限制，且没有上述风险标志时返回 `false`。单纯拥塞不改变计费判断。
- 其余情况返回 `null`，包括系统未提供费用、接口不可用或非 Windows 主机。调用方应保留“未知”语义。

## WebView2 运行时

主界面使用 Compose Desktop。网页登录需要 Microsoft Edge WebView2 Evergreen Runtime，兼容性取决于运行时是否支持 InPrivate 控制器、CookieManager 和 `ICoreWebView2_18` 等接口。设置中可以检查版本，点击安装会打开[微软官方下载页](https://developer.microsoft.com/microsoft-edge/webview2/#download-section)，由用户运行安装程序。缺少或过旧时网页登录会报告失败。本地播放无需 WebView2。

`native/system/build.sh` 下载并校验 Microsoft.Web.WebView2 1.0.4402.50，交叉编译使用包内的 WebView2.h，通过 SDK 的 MIDL 声明为 MinGW 生成 IID。发行目录包含 x64 官方 WebView2Loader.dll 和 coda_system.dll，微软许可与声明在 `licenses/system`。JNA 按安装目录绝对路径加载。每个窗口独有 STA、消息泵、随机目录和 InPrivate 会话。关闭会停止宿主请求、拒绝等待中的调用、关闭控制器，并在子进程释放文件句柄后尝试清理目录。强制终止进程或持续文件占用可能留下临时目录，下次创建不会复用它。

## 插件边界

桌面桥在用户发起的登录流程中检查 `auth@1`、`net`、`ui.web`、交互登录授权和账号状态。更换插件、来源、账号或撤销授权时，调用方会取消会话。插件不能指定目录或跨会话寻址窗口。授权前请核对来源和主机，尤其是可执行脚本的验证页面。

- `ui.openWebSession` 使用真实登录页。初始地址和普通完成前缀要求已授权公网 HTTPS 主机和标准端口。站点可以转到其他 HTTPS 身份提供方，浏览器自行处理网络、TLS 及该会话 Cookie。禁止向这些页面注入插件代码、导出宿主对象、打开弹窗、下载或启动外部协议。完成前缀按主机和路径等字段比对。按 Android 参考版收窄返回值，Cookie 完成只导出初始地址适用且明示名称的 Cookie，URL 完成只回传对应 URL。仅指定按钮时可手动结束并返回初始来源。手动按钮不能越过已声明的 Cookie 或 OAuth 条件。与原版指南中返回整个 Cookie 罐的描述有差异。
- OAuth 授权码流程绑定声明的 redirect_uri、state 和固定查询参数，拒绝重复字段、令牌回传和重放。无 Cookie 要求、种子或自定义 UA 且回调为明确端口的 HTTP 环回地址时，在启动系统默认浏览器前先绑定本机端口。只接受指定路径和 Host 的 GET。其他回调留在 WebView2 内拦截。外部浏览器使用用户自己的浏览器环境，宿主只能取得回调结果。取消关闭监听，无法关闭用户的浏览器标签。
- `ui.openPage` 沿用 Android 的受限验证文档。按授权 URL 建立来源，拦截主文档并注入随包发布的 coda-page.js。不会执行目标站点根文档。插件可通过 `runScript` 加载包内 JS，使用 `evaluate` 执行带命名参数的异步函数。脚本可读写该隔离页面的内容，请勿在插件脚本窗口输入与当前验证无关的敏感信息。
- 可编程页面禁止自由导航、表单和子框架。允许的脚本、样式、字体和图片 GET 由宿主检查授权、公共 DNS 和响应上限后返回。fetch 和 XHR 通过桥发送，同源地址及精确声明的 fetchHosts 可用。额外的 `window.webkit.messageHandlers.codaFetch` 仅接受精确声明的 fetchHosts 和 GET、POST，使用对应 URL 的页面 Cookie，过滤手工 Cookie、Host 和伪造来源等头，保留重定向响应，隐藏 Set-Cookie。传输层不自动跟随重定向。单个文本响应上限 1 MiB，静态资源 4 MiB。该脚本环境只提供登录验证需要的浏览器能力，不等同于通用浏览器或操作系统沙箱。
- 页面显示后用户点关闭会隐藏窗口并向页面派发 `coda:dismiss`。脚本主动 hide 不派发该事件。load 使用原控制器，保留 Cookie，丢弃旧文档回复。渲染器终止后会报告 page-lost 并允许 load 重试。整个浏览器进程中断时需重新发起登录。close 对同一句柄可重复调用，之后其他调用返回 cancelled。

## 验证系统媒体会话

Windows 11 可在独立交互式测试用户下验证系统媒体会话。准备好包含新编译的 `bin\coda_system.dll` 的测试目录，在源码目录使用 JDK 21 和 Windows PowerShell 5.1 运行以下命令。

```powershell
$env:CODA_TEST_SMTC = "1"
$env:CODA_TEST_WINDOWS_HOME = (Resolve-Path .\build\stage).Path
.\gradlew.bat test --rerun-tasks --tests coda.system.SmtcTest
```

测试通过独立进程读取全局媒体会话，核对应用 ID、显示名、封面文件删除后缩略图是否仍可读取，以及切到无封面歌曲后的清空行为。测试不播放音频。另需用解压后的 `Coda.exe` 在 Windows 11 快速设置和第三方顶栏中确认显示效果。
