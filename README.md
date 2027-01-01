# AuraASL

**Aura Android Subsystem of Linux** —— 在 Android 上无 root 运行 Ubuntu 24.04 LTS（arm64）的 WSL1 风格 Linux 子系统。

不需要 root、不需要解锁 Bootloader、不需要虚拟化。AuraASL 用 `ptrace` + `seccomp` 在用户态为 Linux 程序重建一套文件系统与权限视图：直接运行 Ubuntu 的 ELF 二进制，`apt` / `dpkg` 正常工作，并通过真实 PTY 提供终端。

当前版本 **核心 1.38 / 终端 1.34 · 桌面 1.21 · 浏览器 1.1**，支持 Android 8.0+（API 26+），已在 Android 14 上验证。

## 特性

- **无需 root**：应用沙箱内运行完整 Ubuntu 24.04 LTS arm64 rootfs，约 30 MB 基础包按需下载
- **可用的 apt / dpkg**：`fakeroot` 语义仿真让包管理系统正常工作
- **终端**：真实 PTY、xterm 子集（256 色、备用屏、回滚、复制粘贴、底部功能键）
- **手机共享文件夹**（1.30+）：`内部存储/AuraASL` ↔ Linux `/mnt/phone`，双向实时直通，不复制、不占双份空间；`/sdcard` 映射整个内部存储
- **系统文件管理器挂载**：系统「文件」App 的侧栏出现「AuraASL Linux 根目录」，可像本地文件夹一样浏览、复制、重命名、删除
- **旧环境迁移**：已安装旧版 WSL1（`com.wsl1.core`）时，可把旧 rootfs 迁移到新包名；支持保留 `.bashrc`、补回 npm 等缺失文件
- **DNS 自动配置**：每次会话启动时从 Android 当前网络读取 DNS 写入 `/etc/resolv.conf`
- **图形桌面（1.34 起）**：独立 APK「AuraASL 桌面」（`com.AuraASL.desktop`）——横屏仿 Ubuntu 24.04 GNOME：顶栏 / 左侧 Dock / 桌面图标 / 可拖动窗口；右上角「键盘」按钮一键从左右两侧滑出**半透明分体键盘**，再按一下收起回到触控桌面；内置终端 1.1 起**直连 AuraASL 核心 PTY**，跑真实的 Ubuntu bash / apt / vim；1.2 起支持**长按选词、拖动扩展选区、复制到系统剪贴板**；1.3 起**文件应用直连核心 rootfs**，浏览真实家目录 / 子目录 / 手机共享文件夹，打开并保存文本文件；1.4 起**核心开放显示服务**——rootfs 里的客户程序（及同签名 Android 应用）可创建外部窗口、推文本网格或 RGBA 像素帧，桌面本地渲染并回传触控 / 键盘输入；1.5 起**分体键盘补全为 64 键**（数字 / 符号 / Alt / Home / End / PgUp / PgDn）且键帽缩小；1.6 起 **Dock 新增「浏览器」图标**（概览网格同步为 6 个应用）；1.7 起**浏览器改为在桌面内打开独立窗口**——Chrome 风格标签栏 / 工具栏 / 地址栏 / 菜单，多标签、可拖动、最大化 / 最小化 / 关闭，复用浏览器内核（本地代理改写 + 扩展兼容层）后桌面 APK 自带，不再跳转独立 APK（独立浏览器仅保留作安卓测试 UI）；1.8 起内嵌浏览器**默认按电脑网页加载**——WebView 改用桌面 Linux Chrome 的 User-Agent（保留内核 Chrome 版本）并配合宽视口 / 整页缩放，不再被站点识别成手机而返回手机版网页；1.9 起**桌面全局界面缩放为 0.80**——顶栏、Dock、桌面图标、窗口标题栏与正文、图标、分体键盘、内嵌浏览器顶栏全部按 80% 基准重算，整体小一档；1.10 起**可以运行需要图形桌面的 Linux 应用（VS Code 等）**——rootfs 里 `aura-gui code .` 拉起 Xvfb + x11vnc + 应用，核心自带静态桥 `aura-x11` 把画面按 `PIXELRECT` 局部推给桌面像素窗口并回传触控 / 键盘输入；1.11 起修复**内嵌浏览器本地代理超时 / `ERR_SOCKET_NOT_CONNECTED`**——CONNECT 隧道不再丢已读缓冲、域名多地址 IPv4 优先重试、等代理就绪后再创建 WebView 并加直连兜底；1.12 起**内嵌浏览器支持下载**——http / https（含重定向）与 `data:` 链接真正保存文件到手机共享文件夹「内部存储/AuraASL/Download」（Linux 里即 `/mnt/phone/Download`），首次下载申请存储权限；1.13 起**文件管理器里点 `.deb` 有「打开方式」**——可选用终端 `apt install -y` 安装或文本编辑器打开；1.14 起「打开方式」改为**桌面自绘弹窗**（修复部分 ROM 上系统 `AlertDialog` 只显示取消、选项不渲染的问题）并加**安装包架构检测**——辨认 `_amd64` / `_arm64` / `_all`，amd64 包在 arm64 手机上提示不兼容并给 VS Code 提供「用浏览器下载 arm64 版」直达链接；1.15 起修复「用终端安装」只回显 `^Capt install …` 后会话就结束、apt 没执行的问题——终端会话已结束时自动重开，并等 shell 提示符出来后才敲安装命令（输入先排队，不再打断还在启动的 init/bash），会话结束后敲任意键也会自动重连；核心 1.36 修复**指向 `/mnt/phone` / `/sdcard` 的符号链接解析**——这类目标在 rootfs 之外不能写相对路径（apt 2.7 用 `dpkg --recursive` 把本地 deb 软链进 `/tmp/apt-dpkg-install-XXXXXX/` 后 dpkg stat 报 ENOENT），改为写翻译后的宿主真实绝对路径，本地 `.deb` 安装最后一步不再失败；核心 1.37 修复 **`/proc/self/exe` 指向 ld.so**——动态 ELF 实际由 ld.so 启动，导致 Electron / Chromium 用 `dirname(/proc/self/exe)` 找不到 `icudtl.dat` 报 `Invalid file descriptor to ICU data received` 崩溃，现在 `readlink(/proc/self/exe)` 返回逻辑程序路径（如 `/usr/share/code/code`），VS Code 可以启动；1.16 起**终端支持单指上下滑动查看历史输出**（手指下滑看更早、上滑回最新，不必再用双指）；1.17 起**支持 Ctrl+V 粘贴手机剪贴板**（分体键盘 Ctrl 锁存 + V，终端写入 PTY、编辑器插入光标处）；1.18 起**`.deb` 安装全程无人值守**（预置 VS Code 不加微软源 + 非交互 + 先续完半装，不再卡在 debconf 的 yes/no 提问）；1.19 起**终端卡住自动抓核心现场**（投递命令后静默 20 秒且没回到提示符，就把各访客进程的 state/wchan/syscall 与 PTY 模式直接打在终端屏幕上，截图即现场）；核心 1.38 起**在 rootfs 里预置 VS Code 安装包的 debconf 答案**（每会话首次进 shell 静默执行 `debconf-set-selections` 把「Add Microsoft apt repository…?」设为 false 并打标记，手动 `apt install code_*.deb` 或点 `.deb` 安装都不再出现 `[yes/no]` 提问，也就不会卡在输入上）；1.20 起修复**自动安装命令被 Ctrl+C 冲掉一截**（活会话投递命令前先单独写一个 Ctrl+C 清残留输入 / 前台进程，隔 260ms 再写命令——之前 `^C` 和整条命令挤在同一批字节里，tty 收到 `^C` 冲刷输入队列会把命令吃掉开头，真机上表现为回显完整却是 `bash: pt: command not found`、再点一次又正常）；1.21 起修复 **VS Code 半装自愈与解包误报**（`apt install` 解包大包静默期间不再 20 秒误报卡住、提示也不劝人按 Ctrl+C；命令装完自检 `nls.messages.json`，缺了就自动 `apt install --reinstall` 补全，解决真机上「NLS MISSING: 4977」的根源）
- **浏览器（1.40 起）**：独立 APK「AuraASL 浏览器」（`com.AuraASL.browser`）——系统 WebView + 进程内本地代理 `127.0.0.1` 随机端口：**明文 HTTP 改请求头 / 响应头 / 状态码 / 正文**；**HTTPS GET/HEAD 由 WebView 拦截重发（正常证书校验）后改写响应**；启动时自动通过 `ProxyController` 把本应用 WebView 指向本地代理，规则可在应用内编辑并在保存后立即生效。1.41 起（浏览器 1.1）内置 **WebExtensions 兼容层**：安装 `.zip / .crx / .xpi` 扩展包，隔离世界注入内容脚本、隐藏后台 WebView 承载 background / service worker，`chrome.*`（`browser.*`）基础 API，并把扩展 `declarativeNetRequest` 规则接入本地代理与 HTTPS 改写

## 安装与使用

### 安装

从 `dist/` 或 Release 附件下载 APK（核心为 1.38、终端仍为 1.34，桌面是独立应用 1.21，可单独安装，终端 / 文件 / 外部窗口 / 图形应用功能需核心已安装 rootfs；桌面 1.7 已内置浏览器内核，不再依赖独立浏览器 APK）：

| 文件 | 应用 | 包名 |
|---|---|---|
| `auraasl-core-1.35.apk` | AuraASL 核心（含显示服务与 `PIXELRECT`、图形应用桥 `aura-x11` / `aura-gui`） | `com.auraasl.core` |
| `auraasl-shell-1.34.apk` | AuraASL 终端（本版未变） | `com.auraasl.shell` |
| `auraasl-core-1.38.apk` | AuraASL 核心（1.58 预置 VS Code 安装的 debconf 答案，不再问 `[yes/no]`；含 1.37 `/proc/self/exe` 修复、1.36 软链指向 `/mnt/phone` 修复、1.35 debug 变体修复、1.34 显示服务、图形模式 `aura-x11` / `aura-gui`） | `com.auraasl.core` |
| `auraasl-desktop-1.21.apk` | AuraASL 桌面（图形化第二十二步：VS Code 半装自愈 + 解包不再误报（解包大包时静默放宽到 3 分钟、提示别按 Ctrl+C；装完自检 `nls.messages.json`，缺了自动 `--reinstall` 补全）；含 1.20 自动安装命令不再被 Ctrl+C 冲掉一截（`^C` 与命令隔 260ms 分两段写）、1.19 终端卡住自动抓核心现场、1.18 `.deb` 安装全程无人值守（预置 VS Code 不加微软源、非交互、先 `dpkg --configure -a`），修复 debconf 问 yes/no 后卡住；含 1.17 Ctrl+V 粘贴手机剪贴板、1.16 终端单指上下滑动查看历史输出、1.15 `.deb`「用终端安装」不执行修复（会话结束自动重开 + 等提示符再输入 + 键盘任意键重连）、1.14 自绘打开方式弹窗与架构检测、1.13 终端安装、1.12 浏览器下载、1.11 代理稳定性修复、1.10 像素窗口 `PIXELRECT` / 图形应用窗口、全局界面缩放 0.80、内嵌浏览器、64 键分体键盘） | `com.AuraASL.desktop` |
| `auraasl-browser-1.1.apk` | AuraASL 浏览器（1.41：本地代理 + WebView 响应改写 + 扩展兼容层；安卓独立 UI，仅测试用，桌面 1.7 已内置同一内核） | `com.AuraASL.browser` |

四个 APK 使用同一签名（核心与终端需同时安装，桌面 / 浏览器可选）；升级直接覆盖安装即可（所有版本签名一致，签名 SHA-256：`9a3c4075193c55356bb6385044987a457144fcb9af946646437bbeec8e07252c`）。

```bash
adb install -r auraasl-core-1.38.apk      # 1.38：预置 VS Code 安装的 debconf 答案，apt 装 code.deb 不再问 [yes/no]
adb install -r auraasl-shell-1.34.apk     # 终端（未变，已装可跳过）
adb install -r auraasl-desktop-1.21.apk   # 图形桌面（VS Code 半装自愈 + 解包不再误报；含 1.20 自动安装命令不再被 Ctrl+C 冲掉一截、1.19 终端卡住自动抓现场、.deb 安装无人值守、debconf 不再卡住、Ctrl+V 粘贴、终端单指上下滑动查看历史、自绘弹窗、架构检测、浏览器下载、代理修复、像素窗口局部更新 + 图形应用）
adb install -r auraasl-browser-1.1.apk    # 可选：独立浏览器（仅安卓独立测试用）
```

### 三步开始

1. 打开 **AuraASL 核心**，点「安装 / 修复 Ubuntu 24.04 (ARM64)」。
   默认从清华镜像下载 `ubuntu-base-24.04.5-base-arm64.tar.gz`，失败自动切换中科大 / 官方源；也可以点「从本地 tar.gz 导入」使用自己准备的 Ubuntu base rootfs。
2. 打开 **AuraASL 终端**，点「打开 Ubuntu 终端」，出现 `root@auraasl:~#`。
3. 先执行 `apt update`，之后即可 `apt install <包名>`。

### AuraASL 桌面 1.21（图形化第二十二步：VS Code 半装自愈 + 解包不再误报）

打开 **AuraASL 桌面** 即进入横屏全屏的仿 Ubuntu 24.04 GNOME 桌面。桌面本身可独立启动，但**终端窗口与文件窗口需要绑定「AuraASL 核心」**（与核心同签名，安装核心并装好 Ubuntu rootfs 后即可用；文件浏览读写的也是核心里的真实 rootfs）：

- **直接触控（不显示鼠标指针）**：单指轻点 = 左键（点 Dock 开应用、点桌面图标、点窗口 × 关闭、点文件网格 / 设置开关）；单指按住窗口标题栏拖动 = 移动窗口。
- **全局界面缩放（1.9）**：桌面所有自绘尺寸统一以「系统 density × 0.80」为基准（常量 `Ui.UI_SCALE`，桌面顶栏 / Dock / 桌面图标 / 窗口标题栏 / 正文与终端字体 / 图标 / 分体键盘 / 内嵌浏览器 Chrome 顶栏与窗口边距都按它计算），比 1.8 整体小一档；真机上若还想更小 / 更大，只改这一个系数即可（改完重出预览图与 APK）。网页内容本身由 WebView 渲染，不受此系数影响。
- **图形应用窗口（1.10）**：像素窗口的帧缓存改为可变 `Bitmap`，显示服务新增 `PIXELRECT <id> <x> <y> <w> <h> <b64>` 局部更新（单块 ≤ 131072 像素）；桌面收到后只改写对应矩形并直接按目标矩形缩放绘制，不再整帧 base64 或重建缩放位图。rootfs 里运行 `aura-gui code .`（见下节）即可在桌面里打开 VS Code 等 X11 应用；其余交互与 1.9 相同。
- **内嵌浏览器网络修复（1.11）**：修桌面内嵌浏览器偶尔长时间超时 / 报 `net::ERR_SOCKET_NOT_CONNECTED`——（1）`LocalProxy` 的 CONNECT 隧道改回沿用读取请求头的缓冲流转发，不再丢掉与 CONNECT 同包到达的首段数据（旧版在宿主单测里直接超时失败）；（2）域名连接改为 IPv4 优先、逐地址 5 秒重试（DNS 6 秒超时、总预算 15 秒），不再死等第一个可能是 IPv6 的地址 15 秒；（3）桌面等 `setProxyOverride` 回调完成后再创建浏览器窗口与 WebView（WebView 会锁定创建时的代理配置），`ProxyConfig` 增加直连兜底。核心 / 终端 / 浏览器版本不变。
- **内嵌浏览器下载（1.12）**：每个标签 WebView 注册 `DownloadListener`，点下载链接 / 下载按钮真正保存文件。首次下载弹出存储权限申请，授权后存到手机「内部存储/AuraASL/Download」（Linux 里即 `/mnt/phone/Download`，可直接 `apt install /mnt/phone/Download/xxx.deb`）；拒绝授权则回退到应用专属下载目录并在提示里给出完整路径。后台线程用 `HttpURLConnection` 下载（带当前页 Cookie 与桌面 UA），手动跟随最多 5 次重定向，文件名优先取最后一跳 `Content-Disposition`（支持 `filename*` 中文名）→ 其次监听器给的 `Content-Disposition` → 最后 URL 路径末段；自动清洗非法字符、重名加 ` (1)`、先写 `.part` 再改名；支持 `data:` URL，`blob:` 链接暂不支持。开始 / 完成 / 失败均有 Toast 提示（完成时写明手机与 Linux 两侧路径）。
- **VS Code 半装自愈 + 解包不再误报（1.21）**：真机装完启动 VS Code 仍报 `NLS MISSING: 4977`（缺 `nls.messages.json`）。根源是 `apt install` 解包 400MB 大包时 dpkg 会安静一两分钟，1.19/1.20 的卡住监视 20 秒就误报、提示还劝用户按 Ctrl+C，一按就把解包截断留下半装的包；再点安装时 dpkg 认为版本已装好不再解包，文件永远补不回来。现在：① 末行是 `Unpacking …` / `Preparing to unpack …` 时报警门槛放宽到 180 秒（`UNPACK_QUIET_MS`，仍会报，只是不在正常解包时误报），普通场景仍 20 秒；② 诊断文字改为「千万别按 Ctrl+C（中途打断会留下半装的包）」；③ 安装命令末尾自检 `resources/app/out/cli.js` 在而 `nls.messages.json` 缺失/为空时自动 `apt install --reinstall -y <同一个 deb>` 补全，最后打印 `[AuraASL] VS Code 文件完整，可以启动`（或仍缺时提示看 `df -h /` 剩余空间）。
- **自动安装命令不再被 Ctrl+C 冲掉（1.20）**：真机上点 `.deb` →「用终端安装」，偶发出现终端回显完整 `apt install …`、bash 却报 `bash: pt: command not found`（命令开头一截被吃），再点一次又正常。原因：活会话投递命令时把 `\u0003`（Ctrl+C，清残留输入）和整条命令拼在同一批字节里一次写进 PTY，tty 收到 `^C` 触发 SIGINT 并冲刷输入队列，紧跟的字节被吞掉一截（正好从 `^C` 到 `apt` 的 `a`，剩下 `pt install …` 被执行）。现在改为两段写：先单独写一个 `\u0003`，隔 260ms（`INTR_SETTLE_MS`）再写 `命令 + \r`；期间会话关闭 / 重开 / 又有新提交时旧延时任务自动作废，不会发出过期命令。
- **终端卡住自动抓现场（1.19）**：桌面点 `.deb` →「用终端安装」投递命令后每秒监视——静默 20 秒、会话还活着、末行又不是 shell 提示符时就自动 `probe()` 抓各访客进程现场并取 `logTail()`，把 `现场：…state/wchan/syscall` 与 `tty ICANON/ECHO/…` 直接打在终端屏幕上（只报一次，回到提示符自动解除）；正常装完不会误报。
- **`.deb` 安装无人值守（1.18）**：点 `.deb` →「用终端安装（自动完成，不提问）」生成的命令会先 `debconf-set-selections` 预置「不加微软 apt 源」为 false（跳过 postinst 里会卡住的 `gpg --dearmor`），再以 `DEBIAN_FRONTEND=noninteractive` 跑 `dpkg --configure -a`（续完上次半装 / 半配置）+ `apt install -y`，全程不提问，不再停在 VS Code 的 `[yes/no]`。
- **Ctrl+V 粘贴手机剪贴板（1.17）**：用分体键盘点一下 `Ctrl`（橙色高亮锁存）再点 `V`，读取手机系统剪贴板文本粘进当前窗口——终端窗口写入 PTY（单行命令粘贴后回车执行，带换行的文本按行归一为回车逐行送出，会话已结束自动重开再补发；中文 UTF-8 原样写入），文本编辑器插入到光标处（换行统一为 `\n`）；剪贴板为空 / 当前窗口不支持 / 没有文本窗口都有对应轻提示，粘贴成功提示「已粘贴 N 个字符」；外部客户窗口仍原样转发 `Ctrl+V`。
- **终端单指滑动（1.16）**：单指在终端内容区上下滑即可翻看历史输出——手指向下滑看更早的输出（上一行 / 上一屏），向上滑回到最新；纵向为主且移动超过 9dp 才进入滚动（横向滑动不误触），按行高逐行跟手滚动、到顶 / 到底自动停，与双指滚轮共用同一套回滚缓冲逻辑；长按选词后再拖动仍是扩展选区，二者互不冲突。
- **终端安装修复（1.15）**：点 `.deb` 的「用终端安装」后终端只回显 `^Capt install -y '…'` 再打一行 `[AuraASL] 会话已结束`、apt 没执行——因为命令直接写进 PTY，撞上了还在探测 bash 的 `auraasl-init`（开头的 Ctrl+C 打断探针 / 让未装好 SIGINT 处理的 bash 退出），而本来已结束的会话则被 `write` 直接丢弃。现在 `TerminalSession` 在收到 shell 第一次输出（提示符）前不写任何字节：命令与按键先排队，提示符出来再按序补发；会话已结束（或正在启动）时点安装会自动重开新会话再送命令；会话结束后敲任意键 / 方向键也会自动重连；旧后端迟到回调按会话代数丢弃。\n- **打开方式修复与架构检测（1.14）**：点 `.deb` 弹出的「打开方式」改为桌面 Canvas 自绘弹窗（标题 / 文件名 + 体积 / 路径 / 架构提示 + 竖排按钮；点遮罩或返回键关闭，路径按 `/` 折行），不再依赖系统 `AlertDialog`（真机上 `setItems` 选项不显示，只剩「取消」）。打开时从文件名解析架构（`code_…_amd64.deb` → amd64，`_arm64` → arm64，`_all` 架构无关），与当前系统（`os.arch`，真机 `aarch64` → arm64）比较：一致则主按钮仍是「用终端安装（apt install -y）」；不一致（如 arm64 手机装了 amd64 包）会橙色提示「两者不兼容，直接安装会失败」，VS Code 包给主按钮「用浏览器下载 arm64 版」（内嵌浏览器打开官方 arm64 直链，下到共享文件夹后再回「文件」安装），其他包给「仍在终端尝试安装」留后路。
- **文件管理器 .deb 打开方式（1.13）**：在桌面「文件」应用（`/mnt/phone/Download` 或 rootfs 任意目录）点 `.deb` 不再按文本打开报「文件太大」，而是弹出「打开方式」：选「用终端安装（apt install -y）」会自动在桌面终端窗口执行 `apt install -y '<路径>'`（先 Ctrl+C 清掉残留输入，路径单引号转义，apt 自动处理本地包依赖），选「用文本编辑器打开」走原来的文本编辑器，选「取消」关闭。其他文件行为不变。
- **长按拖动图标**：按住桌面图标约 0.4 秒拿起（图标放大浮起 + 轻震），拖动摆放位置，松手记住（SharedPreferences 持久化，限制在 Dock 右侧桌面区域内）。
- **双指滚轮**：两根手指在屏幕上同时上下滑动 = 鼠标滚轮，滚动最上层窗口的内容（终端历史输出、文本编辑器、文件网格）；滚动条会随位置移动，新输出 / 输入自动回到底部跟随。终端从 1.16 起也支持**单指上下滑动**查看历史（见上）。
- **右上角「键盘」按钮**：按下后左右两侧滑出两块**半透明分体键盘**（1.5 起共 64 键：左半 `Esc 1-5 -` / `Tab QWERT [` / `Ctrl ASDFG ]` / `Shift ZXCVB` + 反斜杠 / `Alt` + 反引号 + 空格；右半 `6-0 = Del` / `YUIOP;'` / `HJKL,./` / `NM ←↑↓→` / `Home End PgUp PgDn 退格 回车`），Shift 出大写与 `!@#$%^&*()_+{}|:"<>?~`（锁存时键帽直接显示上档符号），Alt / Ctrl 锁存管下一个键；左右手可同时按；按钮变橙色「收起」，再点一次收起回到触控桌面。键盘面板只占屏幕下方约 47% 高度，键帽缩小为约 44×28dp，不再遮挡大半屏幕。
- **键盘展开时自动让位**：当前窗口会自动顶到键盘上方的可见条带里，收起后恢复原来位置和大小，边打字边能看到输出。
- **内置应用**（左侧 Dock）：文件（核心 rootfs 真实目录）、终端（真实 PTY）、文本编辑器（可输入 / 保存文件）、设置、关于、**浏览器（1.6 新增，第 6 个图标；1.7 起在桌面内打开）**；点「活动」或 Dock 最下面的九宫格进入应用概览（6 列应用网格）。
- **桌面内嵌浏览器（1.7）**：点 Dock 最下面的地球仪图标或概览里的「浏览器」，在桌面里**打开一个与终端 / 文件同级的独立窗口**（不再跳转独立 APK），窗口外壳是仿 Chrome 深色界面，页面区是真实 WebView；窗口可拖动、缩放到最大 / 还原（顶栏三键）、最小化到 Dock（橙色运行点）、关闭，也可按返回键先退网页再收起。详见下一节。
- **终端直连核心 PTY（1.1）**：每个终端窗口绑定核心后开一个独立 bash 会话（与「AuraASL 终端」同一协议），直接显示真实 Ubuntu 输出：**256 色 / 粗体 / 下划线 / 反显、备用屏（vim / htop / apt）、UTF-8、3000 行回滚**；分体键盘的字符、回车、退格、Tab、Del、方向键、Esc、Ctrl+字母（Ctrl+C / Ctrl+L / Ctrl+D…）全部发给 PTY；键盘展开窗口变矮时自动 `TIOCSWINSZ` 同步列行数，排版不乱。
- **终端回滚与提示**：单指上下滑（1.16 起；双指同样可用）按行翻阅历史输出，打字自动回到底部；关闭窗口 / 退出桌面会结束会话；未安装核心或 rootfs 未就绪时终端窗口内直接显示原因。
- **终端长按选择文本（1.2）**：在终端内容区长按约 0.42 秒（轻震）选中按点所在的词（点在空白选中单格），不松手拖动可跨行扩展 / 反向选择；松手保留橙色高亮选区并浮出「复制 / 全选 / 取消」操作条：复制写入系统剪贴板并提示「已复制 N 个字符」，全选整段（含回滚历史），取消 / 点别处 / 返回键清除选区。选区按文档行列锚定，滚轮回滚、新输出刷新与键盘改变行数都不会跑偏。
- **文件浏览核心 rootfs（1.3）**：点 Dock「文件」打开**主目录 `/root`**，4 列网格展示真实条目（文件夹 / 折角文档图标 + 名称 + 大小，隐藏 `.bashrc` 等点文件）：`Desktop / Documents / Downloads / Music / Pictures / Videos` 由核心在 rootfs 里自动补建，另有虚拟入口「共享文件夹」（→ 手机 `内部存储/AuraASL`，Linux 里即 `/mnt/phone`）；点文件夹进入、点路径条或「上一级」回上级（按返回键也能回上一级，最终可看到 `/` 的 bin/boot/etc/usr…）；双指滚轮滚动网格，路径条右侧显示项目数；读取失败显示原因并可点按重试。
- **打开与保存文本（1.3）**：点文本文件（≤ 512 KB，最多读取 256 KB）在内置文本编辑器打开，编辑器标题与顶部显示文件名 / 路径，右上角橙色「保存」按钮写回 rootfs 并提示「已保存 文件名（大小）」；二进制文件或过大文件给出轻提示。终端里 `cd ~/Downloads && echo hi > a.txt` 新建的文件，在文件窗口点一下就能看到并打开。
- **显示服务 · 外部客户程序窗口（1.4；1.35 起支持局部更新与图形应用）**：核心在 `127.0.0.1` 开放本地窗口协议（端口写在 rootfs 的 `run/aura/display.port` 等文件），rootfs 里的程序（以及同签名 Android 应用经 `IAuraCore.getDisplay()`）可让桌面创建**外部窗口**：文本网格窗口（按列 / 行排版）或 RGBA 像素帧窗口（等比缩放居中显示）；1.35 起像素窗口支持 `PIXELRECT` 局部更新，配合 `aura-gui` / `aura-x11` 可直接跑 VS Code 等 X11 图形程序（见下节）。点按 / 拖动内容区按客户坐标回传指针事件，分体键盘的字符与功能键回传按键事件，× 关闭或客户断开时互相关闭；核心自带静态示例客户端 `/usr/local/bin/aura-display`（`aura-display text` / `aura-display pixels` / `aura-display listen`）。
- **返回键逐层退出**：概览 → 选区 → 键盘 → 文件窗口上一级 → 最上层窗口 → 退出桌面。

`dist/desktop-preview/` 里是用宿主端渲染工具（见“构建”）截出的各状态效果图（共 35 张，均按 1.9 的 0.80 缩放重新渲染）：桌面、终端、分体键盘、输入、窗口拖动、概览、编辑器、长按拖图标、双指滚轮滚动、长按选词 / 拖动扩展 / 复制 / 全选 / 取消选区、文件主目录 / Downloads / 打开文本 / 保存 / 共享文件夹 / 根文件系统、外部像素窗口 / 拖动标题栏 / 外部文本网格窗口 / 关闭外部窗口，以及 1.7 的**内嵌浏览器窗口**（起始页、example.com 含示例扩展徽标、扩展管理、规则编辑、地址栏编辑、键盘展开时窗口贴合键盘上方的紧凑顶栏）；其中外部像素窗口（第 26 张）与 1.10 图形应用窗口走同一渲染路径，可作观感参考。

### 图形应用（X11 / VS Code；核心 1.35 + 桌面 1.10 及以上）

让需要图形桌面的 Linux 程序（VS Code、GIMP、xterm 等）在 AuraASL 桌面里以像素窗口运行。**桌面必须在前台**，在桌面里的终端窗口执行（终端 App 也可以，但桌面会被切到后台看不到窗口）：

```bash
# 首次：aura-gui 会提示用 apt 自动安装 xvfb / x11vnc（约数十 MB，需联网）
# 也可提前手动装：
#   apt-get update && apt-get install -y --no-install-recommends \
#       xvfb x11vnc x11-xkb-utils xkb-data x11-xserver-utils

# 安装 VS Code（arm64，示例；本版本不内置）
apt update && apt install -y wget
wget -O /tmp/code.deb https://update.code.visualstudio.com/latest/linux-deb-arm64/stable
apt install -y /tmp/code.deb

# 在桌面窗口里打开 VS Code（当前目录）
cd ~/项目 && aura-gui code .
```

- **`aura-gui` 启动脚本**（`/usr/local/bin/aura-gui`，资产源 `tools/aura-x11/aura-gui.sh`）：`aura-gui [--size WxH] [--title 标题] [--scale N] [--no-install] <命令> [参数…]`。默认虚拟屏幕 1280×800（宽 240..2560、高 180..1600、总像素 ≤ 200 万）；缺 `Xvfb` / `x11vnc` 时交互提示 apt 安装（`--no-install` 或非交互时只报错退出）；选空闲 X 显示号 20..59 与 VNC 端口 5901..5959（每个实例独立）；用 `setsid` 启动应用，退出或桌面关窗时结束应用进程组并清理 Xvfb / x11vnc；日志 `/tmp/aura-gui-*.log`。对 `code / code-insiders / code-oss / codium / cursor / electron / google-chrome / chromium` 等自动追加 `--no-sandbox --disable-gpu --disable-dev-shm-usage --force-device-scale-factor=2`（`--scale 1.5` 调小界面、`--scale 1` 关闭，Xvfb 下软件渲染）。
- **`aura-x11` 桥**（静态 aarch64，APK assets → `/usr/local/bin/aura-x11`，源码 `tools/aura-x11/aura-x11.c`）：读显示服务端口 → `HELLO` / `CREATE PIXELS`；连接 `127.0.0.1` 上 `x11vnc` 的 RFB 3.8（无密码），发 `SetPixelFormat`（32bpp / 24 depth / 小端 true-color，红 16 绿 8 蓝 0）与 `SetEncodings`（仅 Raw），请求增量 `FramebufferUpdate`，把原始矩形转 RGBA 后按 256×256 分块用 `PIXELRECT` 推送（首帧整屏）；反向读显示服务 `INPUT`：指针按下 / 移动 / 抬起与按钮掩码 → RFB `PointerEvent`，字符按 Unicode keysym、键名（Enter / Backspace / Left…）按 X keysym、Ctrl / Shift / Alt 组合拆成“修饰键按下 → 键 → 修饰键抬起”。桌面关窗发 `CLOSED` 后桥退出 0。
- **显示服务 `PIXELRECT`（核心 1.35）**：`PIXELRECT <id> <x> <y> <w> <h> <base64(rgba)>` 只能更新已用 `PIXELS` 建过帧的像素窗口；校验坐标 / 尺寸 / 连接归属 / 越界 / 长度（`w*h*4`）/ 单块 ≤ 131072 像素（512 KB），成功回 `OK`、失败回中文 `ERR`；`IAuraDisplay.aidl` 新增 `setPixelsRect(int id, int x, int y, int width, int height, in byte[] rgba)`（核心 / 桌面 / 终端三份同步）。核心启动 / 新建会话时 `RootfsManager.ensureGuiBridge()` 把 `aura-x11` 与 `aura-gui` 装到 rootfs `/usr/local/bin`（带版本标记、`chmod 0755`）。
- **桌面像素窗口（1.10）**：`DeskWindows` 保留 `int[] clientPixels` 帧缓存与可变 `Bitmap`，`setClientPixelsRect` 只写对应矩形并 `setPixels`，删除整张缩放位图缓存，绘制直接用 `drawBitmap(bitmap, src, dst, null)` 按目标矩形缩放；`DesktopDisplay.setPixelsRect` → `DesktopView.extSetPixelsRect`（post 主线程）→ `DeskWindows.setClientPixelsRect`。
- **输入与交互**：点窗口内容 = 鼠标左键并按下 / 拖动 / 抬起；分体键盘的字符、回车、退格、方向、Home / End、Esc、Ctrl / Shift / Alt 组合送进当前窗口；标题栏拖动与 × 关闭沿用外部窗口；双击 / 滚轮 / 右键暂无映射。
- **边界**：无真机环境——debug 变体核心构建与桌面 release 构建、宿主协议单测（`tools/aura-x11/test_bridge.py`：假显示服务 + 假 RFB）、真实 Xvfb + x11vnc 端到端（`tools/aura-x11/test_e2e_host.py`）均已通过，但**手机 rootfs 里 apt 安装、VS Code 实际帧率与输入、Electron 在应用沙箱内的稳定性需实机验证**；软件渲染、无 GPU；无剪贴板共享 / 无声音 / 无文件拖放；单指指针（无右键 / 滚轮）；非 Electron 应用不加额外参数，1280×800 下可能偏小；桌面必须在前台且窗口不能超出空闲显示号 / VNC 端口范围；VS Code 等程序与 Xvfb / x11vnc 需自行在 rootfs 里 apt 安装。

### 桌面内嵌浏览器（桌面 1.7）

桌面 1.7 把浏览器做成了一个桌面窗口（真实 Android `WebView` 作为子 View 叠加在 Canvas 桌面之上，顶栏仍是自绘），**内核与独立浏览器 APK 共用**（`browserlib` 模块直接编译 `browser/src/main/java` 与 assets，桌面 APK 体积约 1.2 MB，含默认规则、`ext_runner.js`、`ext_shim.js`）：

- **Chrome 风格顶栏**：深色配色。最上面是标签栏（标签带站点色块和标题，可点按切换、点 `×` 关闭，最多 6 个标签，`+` 新建）；右侧是最小化 / 最大化（还原）/ 关闭三键；下面是工具栏：后退、前进、刷新（加载中变停止）、圆角地址栏（锁形站点图标、占位「搜索或输入网址」）、拼图扩展按钮（有启用的扩展时带蓝点）、`⋮` 菜单（新建标签页 / 主页 / 扩展管理 / 规则编辑 / 关闭窗口）；窗口宽度不足或高度变矮时自动切**紧凑顶栏**（高度小约 9dp）。
- **多标签与导航**：每个标签一个独立 WebView；切换标签时旧标签暂停并隐藏、新标签恢复；关闭最后一个标签即关闭窗口；点链接 / 地址栏输入在标签内跳转，内置起始页的搜索框与 Bing / example.com / httpbin / 扩展 / 规则快捷块可点。
- **地址栏与分体键盘**：点地址栏进入编辑态（蓝色描边，全选当前网址），**桌面分体键盘自动展开**，字符与退格 / 删除 / 左右 / Home / End / 回车 / Esc 都直接编辑地址；`Ctrl+L` 聚焦地址栏、`Ctrl+R` 刷新、`Ctrl+T` 新标签、`Ctrl+W` 关标签、`Ctrl+A / C / X / V` 全选 / 复制 / 剪切 / 粘贴；回车用 `BrowserUrl.normalize` 归一化（自动补 `https://`、含空格或无点号转必应搜索、保留 `http://` 与内置页），提交后键盘收起。
- **电脑网页（1.8）**：每个标签的 WebView 默认 UA 由手机版（`Linux; Android … Mobile Safari`）换成桌面 Linux Chrome UA（`Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/<内核版本> Safari/537.36`，Chrome 版本号取自 `WebSettings.getDefaultUserAgent`，解析失败回退 `120.0.0.0`），并保持宽视口 + 整页缩放（约 980px 电脑版布局等比缩进窗口），站点按电脑网页返回与排版；另外在文档开始前注入脚本把 `navigator.userAgentData.mobile` 置为 `false`、`platform` 置为 `Linux x86_64`，防止个别站点靠客户端提示仍判手机。独立浏览器 1.1（安卓独立测试壳）保持手机 UA 不变。
- **网页输入**：点页面时收起地址栏编辑并隐藏系统输入法（不弹安卓键盘），之后分体键盘的字符通过 JS 注入当前聚焦的 `input / textarea / contentEditable`（正确的输入事件与选区），功能键可退格 / 删除 / 回车（表单自动提交）/ Tab 切换焦点 / Esc 失焦 / 方向键移动光标或滚动 / PageUp / PageDown / Home / End 滚动页面。
- **键盘让位**：分体键盘展开时，浏览器窗口自动压到键盘上方的条带里并切紧凑顶栏；收起恢复原来的位置与大小（最大化状态会重新铺满）；适配态不允许最大化 / 拖动，拖顶栏空白或标签不会把窗口拖出键盘上方。
- **窗口行为**：拖动顶栏空白或标签移动窗口（最大化时先从手指处缩回普通尺寸再跟随），双击无效；最大化铺满顶栏与 Dock 之间的区域，还原回原矩形；最小化隐藏到 Dock（地球仪图标亮橙色运行点）；点桌面图标 / 桌面其他窗口 / 打开概览 / 打开外部窗口时会先隐藏浏览器；关闭窗口销毁全部标签 WebView 与内核（停本地代理）。
- **复用的内核能力**：进程内本地代理 `127.0.0.1` 随机端口 + `ProxyController` 把 WebView 指向代理（明文 HTTP 请求 / 响应 / 正文改写；HTTPS GET/HEAD 由 `BrowserWebViewClient` 拦截重发改写）；默认规则来自 `assets/default_rules.txt`；扩展兼容层（安装 `.zip / .crx / .xpi`、隔离世界内容脚本、隐藏后台页、`chrome.*` 基础 API、DNR 规则接入代理）与独立浏览器 1.1 相同。
- **内置页面**：虚拟域名 `https://aura.internal` 承载原本的独立 Activity——`/extensions` 扩展管理（选择扩展包 / 安装示例扩展 / 启停 / 卸载，安装前有确认页列出名称、版本、权限）、`/rules` 规则编辑（保存即热更新、语法错误中文提示、恢复默认）、`/confirm-install` 安装确认。选扩展包走系统文件选择器（`ACTION_OPEN_DOCUMENT`，上限 32 MB）。
- **独立浏览器 APK 的去向**：`auraasl-browser-1.1.apk` 仍保留，作为安卓独立 UI 的测试壳（与本版本共用同一 `BrowserCore`，功能不变）；桌面 1.7 的 `AndroidManifest` 已移除对它的 `<queries>` 可见性，也不再 `startActivity`。
- **1.7 边界**：无真机环境，内嵌浏览器只做了 release 编译、宿主 JVM 单测与预览机渲染核对，**键盘向网页注入输入、扩展安装、代理改写是否在真机 WebView 上全部生效需实机验证**；不支持弹出新窗口（未开启多窗口支持，`target=_blank` 可能无响应）；下载见 1.12（保存在共享文件夹，`blob:` 链接不支持）；不支持 HTTPS POST / 任意响应体 MITM（仍与 1.0 / 1.1 相同仅 GET/HEAD）；扩展兼容层能力子集不变；窗口内容区是真实 WebView，桌面截屏工具无法截 WebView 内容，预览图里的页面区为模拟绘制。

### AuraASL 浏览器 1.0（浏览器第一步）

独立应用「AuraASL 浏览器」（`com.AuraASL.browser`，与核心 / 桌面同签名但可单独安装）：系统 WebView 负责页面与渲染，**规则改写由「本地代理 + WebView 拦截」两条路一起完成**：

```
WebView
  ├─ 明文 http://  ── 本地代理 127.0.0.1:随机端口（ProxyController 自动挂载）
  │                    · 改请求头（加 / 改 / 删），POST 请求体原样转发
  │                    · 改状态码 / 响应头，文本正文替换（gzip / deflate 解压后重算长度）
  │                    · 命中 block 直接 403
  └─ https://      ── CONNECT 隧道（按主机名 block，其余端到端 TLS 直通）
                       └─ 命中规则的 GET/HEAD → shouldInterceptRequest 用应用内 HTTP 客户端
                          正常校验证书重发，改写请求头 / 状态码 / 响应头 / 文本正文后返回
                          （自动带回 Cookie 并写回 Set-Cookie）
```

- **自动代理**：启动时先起本地代理（只监听 `127.0.0.1` 随机端口），再通过 AndroidX `ProxyController.setProxyOverride()` 把本进程 WebView 指向它；生效后才加载首屏。不修改系统设置、不影响其他应用；系统 WebView 不支持 `PROXY_OVERRIDE` 或等待超时（6 秒）时降级直连并在规则页说明（HTTPS 拦截改写仍可用）。
- **规则语法**（点右上角「规则」编辑，保存即生效；格式错误按行号提示并保留原规则）：

  ```
  rule 名称
    match *://example.com/*          # 通配符，不区分大小写
    request X-Aura = 1              # 改写请求头，值留空 = 删除
    response X-Aura-Resp = 1        # 改写响应头，值留空 = 删除
    replace 查找 => 替换             # 文本响应正文替换（\n \t \\ 转义）
    status 404                      # 改写状态码
    block                           # 直接拦截（返回 403）
  end
  ```

  多条规则可命中同一 URL，按出现顺序合并，后出现的同名头覆盖前面的；`replace` 依次执行。默认规则自带 httpbin 演示：给 `*://httpbin.org/*` 加 `X-Aura-Client: AuraASL-Browser`，并把 `/html` 正文里的 Herman Melville 替换为 AuraASL Browser；另有注释好的广告域名拦截、删除 CSP 模板。
- **验证方法**：打开应用进入起始页点「httpbin.org/html（改写演示）」，页面标题文字应变为 `Hello AuraASL Browser`；在规则页能看到「本地代理已启动 127.0.0.1:端口」「代理覆盖：已生效」和 HTTP / CONNECT / 改写 / 拦截计数（访问 http 明文站点后 HTTP 计数会增加，HTTPS 站点 CONNECT 计数增加）。改一条规则保存后刷新页面即生效。
- **默认安全**：不内置 CA、不信任用户 CA、不忽略 SSL 错误；HTTPS 重发走系统正常证书校验。HTTPS 的 POST 请求体、WebSocket / SSE / 视频流以及大响应（>4 MB 或代理缓冲 >8 MB）不改写、按原样透传。
- **1.0 阶段边界**：这是独立浏览器 + 规则改写的最小闭环；**扩展兼容层已在 1.1 接入（见下一节）**；本地 CA 的 MITM（改写 HTTPS POST / 任意响应体）留作后续用户显式开启的高级开关。

### AuraASL 浏览器 1.1（浏览器第二步：扩展兼容层）

浏览器 1.1 在 1.0 的「本地代理 + WebView 拦截」之上加入 **WebExtensions 兼容层**，可直接安装 Chrome / Firefox 风格扩展包并让内容脚本、后台与 DNR 网络规则运行起来：

```
扩展包 .zip / .crx / .xpi
  └─ ExtensionPackage 解包校验 → ExtensionStore 安装到私有目录（extensions/<id>/）
       ├─ content_scripts → 隔离世界（每扩展独立）document_start 起注入 ext_shim.js + 脚本
       ├─ background / service_worker → 隐藏后台 WebView（aura-extension.invalid/_bg）承载
       └─ declarativeNetRequest 静态规则 → ExtensionNetwork
              └─ LocalProxy（明文 HTTP / CONNECT 主机拦截）与 BrowserWebViewClient（HTTPS GET/HEAD 重发）
```

- **安装与管理**：点浏览器右上角「扩展」→「选择扩展包」（`.zip / .crx / .xpi`，上限 32 MB）或「安装示例扩展」。安装前会列出名称、版本、权限和主机范围并要求确认；列表里可启用 / 停用、卸载。扩展配置变化后回到浏览器会提示「扩展配置已更新，刷新当前页后生效」。
- **示例扩展验证**：安装示例扩展后访问 `https://example.com`，页面右下角应出现「AuraASL 示例扩展已注入 · 后台回复 pong」徽标；同一条 DNR 规则会给主文档加 `X-Aura-Sample: 1` 响应头（可在规则页 / 调试工具核对）。
- **已支持的扩展能力**：

  | 类别 | 支持内容 |
  |---|---|
  | manifest | MV2 / MV3：`permissions`、`host_permissions`、`content_scripts`（`matches / exclude_matches / js / css / run_at / all_frames`）、`background`（`scripts / page / service_worker`）、`action / browser_action / page_action`、`options_ui / options_page`、`declarative_net_request.rule_resources`、`web_accessible_resources`、`_locales` + `__MSG_key__` |
  | `chrome.*` / `browser.*` | `runtime`（`id / getManifest / getURL / sendMessage / onMessage / onInstalled / onStartup / openOptionsPage / getPlatformInfo`）、`storage.local / sync / session`（`get / set / remove / clear / onChanged`）、`tabs`（`query / get / create / update`）、`action`（`setTitle / setBadgeText / setBadgeBackgroundColor / setIcon`）、`i18n`、`permissions.contains / request / remove`；不传回调返回 Promise，Firefox 风格与 Chrome 回调风格均可 |
  | DNR | `block / allow / allowAllRequests / redirect`（`url / extensionPath / regexSubstitution`）/ `modifyHeaders`（`set / append / remove`）；条件 `urlFilter`（`*`、`|`、`||`、`^`）、`regexFilter`、`requestDomains / initiatorDomains / excluded*`、`domainType`、`resourceTypes / requestMethods / excluded*`、`priority` |
  | 隔离与资源 | 内容脚本按扩展隔离在世界中注入，扩展代码访问不到原生桥对象；`web_accessible_resources` 与扩展页面经虚拟域名 `aura-extension.invalid/<扩展ID>/<路径>` 提供，仅对已启用扩展开放并校验路径 |

- **当前不支持的扩展能力**：popup / options 页仅能作为普通页面打开，不提供浏览器扩展弹窗；`scripting.executeScript / insertCSS`、`tabs.sendMessage`、阻塞式 `webRequest`、动态权限申请、DNR 动态规则、`queryTransform / upgradeScheme / tabIds` 均未实现，调用时返回明确中文错误；MV3 service worker 用隐藏后台页承载，无独立生命周期与休眠唤醒。

### 手机共享文件夹

1. 在 **AuraASL 核心** 中点击「手机共享文件夹（内部存储/AuraASL）」，在系统弹窗中允许存储权限。
2. 手机 `内部存储/AuraASL` 与 Linux `/mnt/phone` 实时互通；手机上的系统「文件」、相册、微信、USB/MTP 里往该文件夹放文件，终端里 `ls /mnt/phone` 立即可见，反之亦然。
3. Linux 中的 `/sdcard`、`/mnt/sdcard`、`/storage/emulated/0` 指向整个手机内部存储，可直接读写 `Download`、`DCIM` 等目录。

注意：

- `/mnt/phone` 是专用交换文件夹；`/sdcard` 是整个内部存储，执行 `rm` / `mv` 前请确认路径。
- 共享存储是 Android FUSE，挂载属性 `noexec`：直接在其中 `chmod +x`、创建符号链接或执行二进制可能受限。需要运行的脚本或程序先 `cp` 到 `/root` 或 `/usr/local` 再执行。
- 未授权存储权限时，`/mnt/phone`、`/sdcard` 仅为 rootfs 内的空目录，不映射、不影响其他功能。
- 如果 `内部存储/AuraASL` 已是普通文件夹，会直接复用其中内容；若同名位置是普通文件，需先重命名或删除。

### 系统「文件」中的 Linux 根目录

系统文件管理器侧栏会出现 **AuraASL Linux 根目录**（SAF `DocumentsProvider`），可浏览整个 rootfs，并支持复制、移动、重命名、删除、用其他 App 打开编辑。绝对符号链接按 chroot 语义解析，不会逃逸到 Android 宿主路径。

### 从旧版 WSL1 迁移

旧版 `com.wsl1.core` 仍安装在同一设备上时（两版使用同一签名）：

- 在核心界面点「从旧版 WSL1 导入旧环境」，将旧 rootfs 迁移到 `com.auraasl.core`；
- 若迁移后缺少 npm 全局命令等文件，点「补回旧版缺少的文件（npm 等）」，仅增量拉取 `usr/local`、`usr/lib/node_modules`、`/root/.nvm`、`/root/.bashrc` 等目录，不删除现有文件。

## 工作原理

Android 与 Ubuntu 共用 Linux 内核和 aarch64 系统调用号，因此这里不需要指令级翻译；缺的是**命名空间、权限语义和部分伪文件系统**。AuraASL 在监管进程里用 `seccomp` 只拦截翻译表内约 40 个系统调用，再由 `ptrace` 改写路径与返回值：

| 问题 | 处理方式 |
|---|---|
| 应用没有 `chroot`，绝对路径会落到宿主根 | 入口改写 `openat` / `statx` / `newfstatat` / `mkdirat` / `renameat` / `unlinkat` 等路径参数，将 `/` 映射到 rootfs，并做 chroot 语义的 `..` 钳制 |
| `PT_INTERP` 与 `#!` 在真实根下打开会 `ENOENT` | 拦截 `execve`：动态 ELF 改由 rootfs 的 `ld-linux-aarch64.so.1` 加载，脚本展开 shebang |
| `readlink` / `getcwd` 会泄漏宿主路径 | 出口剥离 rootfs 前缀 |
| 无 `CAP_CHOWN` / `CAP_SETUID` / `sys_admin` | `getuid` 返回 0，`chown`、`setuid`、`mount`、`chroot` 等假成功（fakeroot） |
| `/proc`、`/sys`、`/dev` 在 rootfs 里为空 | 穿透到真实节点；`/proc/version`、`cpuinfo`、`meminfo`、`mounts` 等改为 rootfs 内合成文件 |
| Android zygote 的 seccomp 白名单拦截 `rseq` 等调用 | 接管 `SIGSYS` 并改写为 `-ENOSYS`，让 glibc 走降级分支 |
| 共享目录需要真实双向互通 | 路径翻译层将 guest 的 `/mnt/phone`、`/sdcard` 直接映射到宿主真实目录；`..` 按虚拟路径规范化，`dirfd` 与 `pwd` / `readlink` 同步反向还原 |
| rootfs 缺少可用 DNS | 会话启动与网络变化时把当前网络的 DNS 写入 `/etc/resolv.conf` |

架构：

```
┌────────────── AuraASL 终端 (com.auraasl.shell) ──────────────┐
│  TerminalView / TerminalEmulator   底部功能键 / 诊断          │
│          │  PTY master fd（AIDL SessionHandle）              │
└──────────┼───────────────────────────────────────────────────┘
           ▼
┌────────────── AuraASL 核心 (com.auraasl.core, :core) ────────┐
│  CoreService（前台服务，signature 权限）                      │
│    ├ RootfsManager   下载 / 解包 / rootfs 补丁 / 共享目录    │
│    └ Native.startSession() → spawn 队列（监管线程内 fork）    │
│          ┌────────────────────────────────────────────┐      │
│          │ 监管线程 (super.c)：seccomp 过滤 + ptrace    │      │
│          │ 入口改路径 / 替换 exec / 假成功 / 出口修值   │      │
│          └────────────────┬───────────────────────────┘      │
│                           ▼                                  │
│          bash → apt → dpkg → …（运行于 <files>/rootfs）      │
└──────────────────────────────────────────────────────────────┘
```

关键设计点：

- **监管线程自己 `fork`**：ptrace 归属是线程而非进程，`PTRACE_TRACEME` 之后只有执行 `fork()` 的同一线程能 `wait` 到子进程。
- **self-pipe 唤醒**：`SIGCHLD` 处理器向 pipe 写一字节，监管线程 `poll` 后非阻塞 `waitpid(WNOHANG)` 收割；不依赖 `signalfd`（ART 进程内其他 Java 线程不会屏蔽 `SIGCHLD`）。
- **只拦关心的 syscall**：`seccomp-bpf` 对翻译表之外的调用直接 `ALLOW`，`read` / `write` / `mmap` / `futex` 等高频调用不产生停点。
- **多线程/子进程**：开启 `PTRACE_O_TRACECLONE/FORK/VFORK/EXEC`，新建任务继承会话并重设 ptrace 选项。
- **栈上临时区**：改写后的路径直接写入 tracee 栈顶下方未使用区域，不注入额外系统调用。

## 构建

依赖：JDK 17+、Android SDK（platform 34、build-tools 34.0.0）、NDK `26.1.10909125`、CMake ≥ 3.18。

```bash
./build.sh            # debug 构建
./build.sh release    # release 构建（沿用同一 debug key 签名，便于自签安装）
# 注意：核心 / 终端在两种模式下都用 debug 变体（release 变体下会话首进程 execve 会报 ENOENT，见 1.31 / 1.35 记录）；桌面 / 浏览器用 release 变体。
```

构建脚本会先运行 host 侧检查，再产出 `dist/auraasl-core.apk`、`dist/auraasl-shell.apk`、`dist/auraasl-desktop.apk` 和 `dist/auraasl-browser.apk`：

- `core/src/test/test_path.c`：路径翻译单元测试（绝对/相对路径、`..` 钳制、`/proc` `/sys` `/dev` 穿透、共享目录映射、反翻译）
- `core/src/test/test_audit.c`：`NETLINK_AUDIT` 假 EAFNOSUPPORT 约定
- `core/src/test/test_supervisor_wake.c`：ART 多线程环境下 self-pipe 唤醒回归测试
- `core/src/test/test_seccomp_sigsys.c`：`SIGSYS` → `-ENOSYS` 兜底回归测试
- `core/src/test/test_seccomp_filter.c`：seccomp 过滤器逐条核对与真内核验证（含参数门控；门控旁未登记号必须 ALLOW）
- `core/src/test/test_syscall_stage.c`：全量 ptrace 模式下 `PTRACE_EVENT_EXEC` 之后的入口/出口判定回归测试（`PTRACE_GET_SYSCALL_INFO`）
- `core/src/test/test_mem.c`：tracee 内存批量读写回归测试
- `core/src/test/test_elf.c`：exec 计划构建测试（一次 open 探测、字符串池一次写入、脚本嵌套 ld.so、超长 argv 回退）
- `core/src/test/bench_layers.c`：分层基准（读串、线程状态查找、exec argv 批量读写，仅打印）
- `tools/termtest/.../SnapshotTest.java`：终端快照与回滚定位（纯 JVM）
- `tools/displaybridge-test/.../DisplayBridgeHostTest.java`：显示服务协议宿主测试（HELLO / PING / 文本与像素窗口 / 连接隔离 / 断线清理，以及 1.35 的 12 项 `PIXELRECT` 用例：建帧后整块更新、参数与应答、越界 / 负坐标 / 长度不符 / 零尺寸 / 超 131072 像素、跨连接拒绝、已关闭窗口拒绝、文本窗口拒绝）
- `tools/aura-x11/`：图形应用支持——`test_bridge.py` 用假显示服务 + 假 RFB 服务验证 RFB 握手指令与像素格式、Raw 矩形按 256×256 分块成 `PIXELRECT` 后的 RGBA 颜色、指针 / 字符 / 键名 / Ctrl / Shift / Alt / 中文 keysym、`CLOSED` 退出；`test_e2e_host.py`（需宿主有 Xvfb / x11vnc / libX11）用真实 Xvfb + x11vnc + `aura-gui` 脚本 + 桥 + ctypes 画的 X11 窗口跑通画面到达、点击与按键被 X 收到、关窗后进程组清理
- `desktop/src/test/java/com/AuraASL/desktop/DesktopCoreTest.java`：分体键盘几何（2400×1080 / 2340×1080 / 1920×1200 / 3200×1440 下不重叠、在面板内、命中正确）、文本缓冲（含打开文件 `setText`）、终端会话契约（后端只开一次 / 输出进模拟器 / 回滚 / resize 转发 / 关闭 / 错误状态）、文本选择的文档行读取（历史行 / 屏幕行 / 越界）、核心文件协议解析（转义文件名 / 错误透传 / 文本截断 / 二进制 / 保存结果）、内嵌浏览器（地址归一化 `BrowserUrl.normalize`：自动补 https / 保留 http 与内置页 / 搜索 / 转义；`BrowserChromeLayout` 在 360~1000dp 宽 × 1~6 标签 × 普通 / 紧凑下标签互不重叠、窗口三键 / 导航三键 / 地址栏 / 扩展 / 菜单 / 5 个菜单项都在窗内且不互相压住，紧凑顶栏比普通矮 8dp 以上）、电脑网页 UA（Android 手机 UA → 保留 Chrome 版本并去掉 Android / Mobile 标记，空 UA / 无版本 / 空版本回退 120.0.0.0，桌面 JS 脚本含 userAgentData 修正）
- `tools/desktoppreview/`：宿主端“截图机”——最小 Android Canvas 兼容层（含剪贴板桩）直接驱动真实的 `DesktopView`（终端用内存桩 `FakeTerminalBackend` 输出彩色内容，文件用内存桩 `FakeFileService` 模拟核心家目录 / 子目录 / 共享文件夹），逐状态输出 PNG 到 `/tmp/auraasl_deskprev/out` 并打印复制的剪贴板文本与保存的文件路径，没有真机也能核对界面、长按选词 / 复制与文件浏览逻辑
- `tools/guestfiles-test/`：宿主 JVM 直接跑核心 `GuestFiles`（主目录骨架 / 共享文件夹与 `/sdcard` 映射 / 越界符号链接拒绝 / 读截断 / 二进制 / 写文件）
- `tools/browsertest/`：浏览器宿主单测 `BrowserHostTest`（规则解析 / 合并 / 校验错误、gzip 解码改写，真实回环 HTTP 服务 + `LocalProxy` 验证 GET / POST 请求与响应改写、gzip 响应解压替换并重算长度、状态码改写、删头、block 403、CONNECT 隧道透传与拦截、CONNECT 头与首段隧道数据同包不丢缓冲、localhost 多地址 IPv4 优先重试；62 项断言）、`DownloadHostTest`（下载核心：Content-Disposition `filename` / `filename*`、URL 文件名、清洗 / 限长 / 重名、真实 HTTP 下载逐字节比对 + Cookie / UA 透传 + 进度 + `.part` 清理、302 重定向、`data:` URL、404 / `blob:` 拒绝；41 项断言）与 `ExtensionHostTest`（manifest MV2/MV3 解析与本地化、ZIP/CRX 解析与路径穿越 / 超限拒绝、扩展存储、DNR 条件与动作、示例扩展、`LocalProxy` 联合 DNR；187 项断言）
- `tools/check_syscalls.py`：用 NDK 头文件核对翻译表，防止系统调用号冲突

也可以直接用 Android Studio 打开仓库根目录（Gradle 8.9 + AGP 8.5.2）。

## 已知限制

| 限制 | 说明 |
|---|---|
| `targetSdk = 28` | Android 10 起 SELinux 禁止 `untrusted_app_29+` 执行应用私有目录中的文件，而 AuraASL 必须从 rootfs `exec` Ubuntu ELF。保持在 `untrusted_app_27` 域（与 Termux 相同做法）。因此无法上架 Google Play，侧载与 Android 14 运行不受影响 |
| 不是真 root | 全部为应用沙箱内的用户态仿真。`chown` 只改变“看起来的”属主，`/proc/sys` 写入只落到仿真文件，`mknod` 设备节点不实际创建 |
| 无独立 PID / mount 命名空间 | 不能运行 systemd 等需要特权或真挂载的服务管理器；普通后台进程、shell 脚本可用 |
| 仅 arm64 | 不支持 32 位（armeabi-v7a）；rootfs 为 arm64 |
| 共享目录为 FUSE | `noexec`、不支持符号链接/权限位语义；跨文件系统 `mv` 会退化为复制加删除 |
| DNS | 当前直接使用 Android 上报的 DNS。部分移动网络下运营商 DNS 从应用内不可达，可手动修改 `/etc/resolv.conf`（如 `nameserver 223.5.5.5`、`nameserver 119.29.29.29`） |
| 截屏/录屏 | 终端页允许截屏；旧版本受密码输入类型影响被系统当作安全键盘，现使用 `TYPE_NULL` 输入方式 |
| 浏览器改写范围 | AuraASL 浏览器 1.1 起支持 Chrome/Firefox 扩展包（兼容层子集）；HTTPS POST 请求体、WebSocket / SSE / 视频流不改写；默认不启用本地 CA 的 MITM；系统 WebView 不支持 `PROXY_OVERRIDE` 时明文 HTTP 代理自动降级直连 |
| 浏览器扩展子集 | 扩展 popup / options 仅作页面打开，不是可交互弹窗；`scripting`、`tabs.sendMessage`、`webRequest` 阻塞式 API、动态权限申请未实现；MV3 service worker 以隐藏后台页承载，无独立生命周期；DNR 不支持动态规则与 `queryTransform / upgradeScheme / tabIds` |
| 图形应用（1.35） | 需在 rootfs 里用 apt 安装 `xvfb` / `x11vnc`（`aura-gui` 首次会提示自动装）及目标程序（如 VS Code arm64 deb）；软件渲染无 GPU、无剪贴板共享 / 声音 / 右键 / 滚轮，单指指针 + 分体键盘输入；桌面必须在前台，关窗即结束应用；无真机，帧率与输入待实机确认 |
| 作业控制 | 最小实现：`Ctrl-Z`、`fg`、`bg`、`jobs` 与 `kill -STOP` 可用 |

## 排查问题

查看日志：

```bash
adb logcat -s AuraASL:* auraasl-core:* auraasl-shell:* auraasl-desktop:* AuraRootfs:* AuraLegacy:*
```

- 终端 4 秒内收不到任何输出，会自动把核心进程最近的日志贴到屏幕上，无需 adb。
- 终端底部「诊断」键会输出当前所有访客进程的状态（`state`、`wchan`、`syscall`）；`state=T` 表示被停住，`wchan=sk_wait_data` 表示在等待网络数据。
- 个别 ROM 上 seccomp 行为异常时，可强制退回全量 ptrace 模式：

```bash
adb shell setprop debug.auraasl.seccomp 0
# 重启 AuraASL 核心进程后生效
```

常见现象：

| 现象 | 处理 |
|---|---|
| `cd /mnt/phone` 报 `No such file or directory` | 确认核心 APK 为 1.35，覆盖安装后彻底结束两个 App 并新建会话 |
| `ping` 能解析域名，`git` / `curl` 报 `Could not resolve host` | DNS 服务器不可达或超时，修改 `/etc/resolv.conf`（见“已知限制”中的 DNS 一条） |
| 迁移后 `codebuddy` 等命令 `command not found` | 核心界面点「补回旧版缺少的文件（npm 等）」，并确认 `/root/.bashrc` 中 PATH 未被覆盖 |
| 终端整页无输出 | 查看 4 秒后屏幕上的核心日志，或按第「排查问题」中的 logcat 过滤查看 |
| 命令在共享目录里 `Permission denied` | 共享存储 `noexec`，先复制到 `/root` 再 `chmod +x` |

## 版本与更新日志

当前版本：核心 **1.38**、终端 **1.34**、桌面 **1.21**、浏览器 **1.1**。历史版本的详细变更、问题修复记录见 [CHANGELOG.md](CHANGELOG.md)，各版本安装包与源码归档在 `dist/` 下。

## 目录结构

```
core/                                  AuraASL 核心 APK
  src/main/aidl/com/auraasl/core/      IAuraCore / IPrepareCallback / SessionHandle
  src/main/java/com/auraasl/core/
    CoreService.java                   前台服务 + AIDL 实现
    RootfsManager.java                 下载 / 解包 / 补丁 / 运行期伪文件 / 共享目录 / 家目录骨架
    GuestFiles.java                    桌面文件接口实现：rootfs / 共享目录列目录、读写文本（路径越界保护）
    SharedFolders.java                 内部存储/AuraASL 共享目录管理
    TarExtractor.java                  流式 tar 解包（检查结束块）
    LegacyImporter.java                旧版 WSL1 环境迁移与补全
    RootfsProvider.java                SAF 文档提供者（AuraASL Linux 根目录）
    Native.java                        JNI 入口
    MainActivity.java                  核心控制界面
  src/main/cpp/
    super.c                            ptrace 监管主循环 + 系统调用表 + seccomp
    path.c                             命名空间 / 共享目录翻译（可 host 单测）
    mem.c                              tracee 内存读写与栈上临时区
    elf.c                              PT_INTERP / shebang 解析与 exec 计划
    session.c                          spawn 队列 / PTY / 会话生命周期
    log.c                              logcat + 进程内日志环形缓冲区
    jni.c                              JNI 绑定（构建串 AuraASL/1.35）
  src/main/assets/                     打包进 APK 的 rootfs 文件：auraasl-init / aura-display / aura-x11 / aura-gui
  src/test/                            host 侧单元测试与基准

shell/                                 AuraASL 终端 APK
  src/main/java/com/auraasl/shell/
    TerminalActivity.java              会话生命周期 + 底部功能键
    TerminalView.java                  渲染 / 输入 / 回滚
    TerminalEmulator.java              VT100/xterm 子集解析
    CoreClient.java                    AIDL 绑定
    Pty.java                           窗口大小 ioctl
  src/main/cpp/pty.c

desktop/                               AuraASL 桌面 APK（1.15：1.51 修复 .deb 终端安装（会话自动重连 + 等提示符再输入）；1.14：1.50 .deb 打开方式自绘弹窗 + 架构检测；1.13：1.49 文件管理器 .deb 打开方式；1.12 / 1.48 内嵌浏览器下载到共享文件夹；1.11 / 1.47 内嵌浏览器代理稳定性修复；1.10 / 1.46 像素窗口 PIXELRECT 局部更新 + 图形应用）
  src/main/java/com/AuraASL/desktop/
    DesktopActivity.java               横屏全屏沉浸入口：FrameLayout 底层 DesktopView、上层内嵌浏览器窗口；返回键逐层退出 + 退出时关闭会话
    DesktopView.java                   桌面总装：顶栏 / Dock（6 应用，含浏览器入口）/ 桌面图标（长按拖动）/ 概览 / 多点触控（点按 + 双指滚轮）/ 键盘联动（浏览器可见时输入优先路由给它）
    DesktopBrowser.java                内嵌浏览器控制接口（打开 / 隐藏 / 输入路由 / 键盘让位 / 桌面尺寸变化）
    EmbeddedBrowserController.java     内嵌浏览器控制器：创建 / 显示 / 销毁 BrowserWindow、选扩展包、Toast、键盘请求、窗口边界
    BrowserWindow.java                 内嵌浏览器窗口：多标签 WebView、地址栏编辑与光标、分体键盘输入注入网页、内置页动作、拖动 / 最大化 / 键盘适配
    BrowserChromeView.java             Chrome 风格顶栏视图：触摸命中（标签 / 按钮 / 地址栏 / 菜单）与窗口拖动
    BrowserChromeLayout.java           顶栏几何布局（标签栏 / 工具栏 / 窗口三键 / 导航键 / 地址栏 / 菜单项命中矩形，纯 Java，可单测）
    BrowserChromeRenderer.java         顶栏绘制（深色 Chrome 配色：标签、地址栏、按钮图标、进度条、下拉菜单、紧凑态）
    BrowserInternalPages.java          内置页面 aura.internal：扩展管理 / 规则编辑 / 安装确认与动作分发
    BrowserUrl.java                    地址栏输入归一化（补 https / 搜索 / 保留协议，纯 Java，可单测）
    BrowserDesktopMode.java            电脑网页模式：手机 UA → 桌面 Linux Chrome UA（保留内核版本）+ 桌面客户端提示 JS（纯 Java，可单测）
    DeskWindows.java                   窗口管理与内置应用（真实文件浏览 / 真实终端 / 文本编辑器并保存 / 设置 / 关于）+ 终端文本选择与复制浮条 + 像素窗口可变位图与 PIXELRECT 局部更新
    GuestFileService.java              文件数据接口（列目录 / 读文本 / 写文本，核心与预览桩共用）
    GuestFileProto.java                核心文件行协议解析（纯 Java，可单测）
    CoreFileService.java               绑定 AuraASL 核心的异步文件服务（排队 / 超时 / 后台线程）
    TerminalSession.java               终端窗口会话：模拟器 + 尺寸/输入/回滚/状态（纯 Java，可单测）
    TerminalEmulator.java              xterm 子集模拟器（256 色 / 备用屏 / 回滚 / 文本选择文档行读取）
    TerminalBackend.java               终端后端接口（核心 PTY / 预览桩）
    CoreTerminalBackend.java           绑定 AuraASL 核心：openSession + PTY 读/写线程 + resize
    CoreClient.java                    核心 AIDL 绑定（同 shell）
    ExternalInput.java                 外部客户窗口输入 / 关闭事件出口（纯 Java）
    DesktopDisplay.java                IAuraDisplay 桌面实现：外部窗口创建 / 更新 / 局部像素更新 / 关闭
    CoreDisplayService.java            向核心注册显示服务（绑定 / 重连 / 解绑）
    Pty.java                           窗口大小 ioctl（native）
    SplitKeyboard.java                 半透明分体键盘：双指同按、Shift/Ctrl 锁存、滑入滑出动画
    KeyboardLayout.java                键盘几何与命中（纯 Java，可单测）
    TextBuffer.java                    编辑器文本缓冲（纯 Java，可单测）
    Wallpaper.java / Icons.java / Ui.java  壁纸渲染、手绘图标（含浏览器地球仪）、绘制基础与全局缩放系数 UI_SCALE=0.80
  src/main/aidl/com/auraasl/core/      IAuraCore / IPrepareCallback / SessionHandle / IAuraDisplay / IAuraInputCallback（与核心一致）
  src/main/cpp/pty.c                   桌面专用的 TIOCSWINSZ JNI（libauraasldesktop.so）
  src/test/java/.../DesktopCoreTest.java  桌面纯逻辑单测

browser/                               AuraASL 浏览器 APK（1.1：1.41 本地代理 + WebView 响应改写 + 扩展兼容层）
  src/main/java/com/AuraASL/browser/
    BrowserApp.java                   独立浏览器进程入口：创建并启动 BrowserCore
    BrowserCore.java                  共享浏览器内核（独立 APK 与桌面内嵌共用）：规则加载 / 本地代理启动 / ProxyController 挂载 / 扩展运行时与资源分发 / 规则读写 / shutdown
    BrowserActivity.java              地址栏 / 导航 / 刷新 / 规则入口 + WebView
    BrowserWebViewClient.java         HTTPS GET/HEAD 命中规则时重发改写，block 返回 403 拦截页
    ProxySetup.java                   用 ProxyController 把本应用 WebView 指向 127.0.0.1 本地代理
    LocalProxy.java                   本地 HTTP 代理：明文改写请求 / 响应 / 正文，HTTPS CONNECT 隧道
    RuleEngine.java                   规则解析 / 通配匹配 / 头与正文替换合并（纯 Java，可单测）
    HttpRewrite.java                  字符集 / gzip / deflate 解压与正文替换（纯 Java，可单测）
    RuleStore.java                    规则文本的 SharedPreferences 存储与默认规则加载
    MiniJson.java                     轻量 JSON 解析 / 序列化（纯 Java）
    ExtensionManifest.java            manifest（MV2/MV3 子集）解析、主机 / 内容脚本匹配、__MSG__ 本地化
    ExtensionPackage.java             ZIP / CRX / XPI 解包与路径 / 大小安全校验
    ExtensionStore.java               扩展安装目录、启停、卸载、storage 持久化
    ExtensionNetwork.java             DNR 静态规则解析 / 条件匹配 / 动作合并（modifyHeaders、redirect、block、allow）
    ExtensionStorage.java             chrome.storage 数据操作与变更集（纯 Java）
    ExtensionPolicy.java              扩展权限判断（存储 / 主机范围）
    ExtensionBridge.java              隔离世界桥：每扩展注入 shim + runner，转发原生 API 与消息
    ExtensionRuntime.java             扩展运行时：注入包组装、后台消息路由、chrome.* API 处理、标签 / 动作状态
    ExtensionResourceHandler.java     虚拟域名 aura-extension.invalid 提供扩展页面与 web_accessible_resources
    SampleExtension.java              内置 MV3 示例扩展（内容脚本 + service worker + DNR 规则）
    ExtensionsActivity.java           扩展管理页：选择安装包 / 示例扩展、权限确认、启停、卸载
    RulesActivity.java                规则编辑页：代理状态、校验保存、恢复默认
  src/main/assets/default_rules.txt   默认规则与语法说明
  src/main/res/xml/network_security_config.xml  仅信任系统根 CA，允许明文 http

browserlib/                            桌面内含的浏览器内核模块（Android library）：直接编译 browser/src/main/java 与 assets，向桌面提供 BrowserCore
  build.gradle.kts / src/main/AndroidManifest.xml

tools/                                 构建辅助（静态探针、系统调用表检查、终端测试、desktop 预览截图含内嵌浏览器效果图、显示桥测试、aura-x11 图形桥与测试、aura-display 示例客户端、浏览器宿主单测）
dist/                                  构建产物与发布包（dist/desktop-preview/ 为桌面效果图）
CHANGELOG.md                           版本更新日志
```

## 参与贡献

欢迎提交 Issue 与 Pull Request：报告问题时请附上机型、Android 版本、APK 版本（`AuraASL/1.35` 构建串）以及相关 logcat 输出。
