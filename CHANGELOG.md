# AuraASL 更新日志

**AuraASL**（Aura Android Subsystem of Linux）是基于 Android 14 的 WSL1 风格 Linux 子系统：由 `AuraASL 核心`（ptrace + seccomp 翻译 aarch64 系统调用，在应用沙箱里模拟 chroot 运行 Ubuntu 24.04 LTS arm64 rootfs）与 `AuraASL 终端`（PTY 终端界面）两个 APK 组成。

- 最新版本：核心 **1.40**（versionCode 40）、终端 **1.34**（versionCode 34，本版未变）；图形桌面 **AuraASL 桌面 1.25**（包名 `com.AuraASL.desktop`，1.64 图形启动 · `code` 自动走 aura-gui 开桌面窗口 + aura-gui 适配 VS Code 启动器，versionCode 26）；浏览器 **AuraASL 浏览器 1.1**（包名 `com.AuraASL.browser`，1.41 浏览器第二步，versionCode 2）
- 核心构建串：`AuraASL/1.40 (built Jan  2 2027 14:28:22)`；终端仍为 `AuraASL/1.34`
- 包名：`com.auraasl.core`（核心）/ `com.auraasl.shell`（终端）
- 签名 SHA-256：`9a3c4075193c55356bb6385044987a457144fcb9af946646437bbeec8e07252c`（所有版本同一签名，可直接覆盖安装）
- 包名沿革：1.24 及以前为 `com.wsl1.core` / `com.wsl1.shell`；1.25 更名 AuraASL 但仍用旧包名；**1.26 起独立为 `com.auraasl.*`**。新旧包名可同时安装，旧版 WSL1 核心保留时可用「从旧版 WSL1 导入旧环境」把旧 rootfs 迁移过来。

---

## 1.64 — 2027-01-02（图形启动：VS Code 不报 4977 却没窗口——`code` 自动经 aura-gui 在桌面窗口里打开：核心 1.40 + 桌面 1.25）

**现象（真机截图，核心 1.39 + 桌面 1.24）**：`code --help` 正常（NLS 4977 已根治），但敲 `code --no-sandbox --user-data-dir=/root/.vscode` 后立刻回到提示符，桌面上没有窗口。

- **原因一：直接敲 `code` 不经图形启动器**。`/usr/share/code/bin/code` 只是 CLI 启动器（`ELECTRON_RUN_AS_NODE` 跑 `cli.js`，再派生 Electron 主进程）；没有 `DISPLAY` 时主进程开不了窗口就退出了，命令行本身不留输出。AuraASL 里图形程序要走 1.35 起的图形桥：`aura-gui code`（起 Xvfb 虚拟显示 + x11vnc + `aura-x11`，把画面和触控/键盘接到桌面的像素窗口）。1.24 安装脚本打印的“启动命令：code --no-sandbox --user-data-dir=/root/.vscode”是旧的、少了 `aura-gui`。
- **原因二：`aura-gui` 对 VS Code 这种“启动器再派生主进程”的程序有两个坑**：
  1. `bin/code` 启动器派生完 Electron 主进程后自己很快退出，`aura-gui` 原来只盯启动器 PID（启动 0.8 秒还在、之后随时退出），一退出就判定“应用已退出”把 Xvfb / x11vnc / 桥全清掉——主进程跟着死，窗口根本出不来。现在对 `code / code-insiders / code-oss / codium / cursor` 自动补 `--wait`（官方 CLI 参数：等主进程退出），启动器会一直活到窗口关闭；
  2. `bin/code` 以 root 运行时有硬检查：参数里没有 `--user-data-dir` 就直接拒绝启动。现在 `aura-gui` 在 root 下且参数里没带 `--user-data-dir` 时自动补 `--user-data-dir=/root/.vscode`（用户自己传了就不覆盖）。
  3. 应用比窗口先退（崩溃 / 缺库 / 参数错）时把 `/tmp/aura-gui-app-N.log` 末尾 12 行打出来，方便截图定位。
- **核心 1.40**：更新 APK 内置的 `aura-gui`（`tools/aura-x11/aura-gui.sh`），部署标记 `.aura-gui.ver` 从 `1` 升到 `2`；另外把 `code` 图形启动包装作为 asset `aura-code` 自动部署到 rootfs 的 `/usr/local/bin/code`（标记 `.aura-code.ver`）。装完核心划掉后台重开就会自动就位，不用重装 rootfs，也不用重跑 .deb 安装脚本。
- **桌面 1.25**：
  1. 安装脚本补完 VS Code 后也写同一个薄包装 `/usr/local/bin/code`（核心 1.40 启动时也会自动部署）：`--help / --version / --status / --list-extensions / --install-extension / --uninstall-extension / --update-extensions / --show-versions / --locate-shell-integration-path / --locate-extension` 这些命令行查询照常直通 `/usr/bin/code`；其它情况（没有 `DISPLAY` 时）自动 `exec /usr/local/bin/aura-gui code "$@"`。这样用户照旧敲 `code --no-sandbox --user-data-dir=/root/.vscode` 或 `code .`，就会在桌面里开出 VS Code 窗口（`aura-gui` 内部设好 `DISPLAY` 后再调 `code` 时包装直接放行，不会递归）；
  2. 安装脚本提示改为“启动命令：code（自动走 aura-gui 在桌面窗口里打开 VS Code）”，并提示首次需要 Xvfb / x11vnc：`aura-gui` 会问是否用 apt 安装，按 Y 回车；若找不到 `aura-gui` 就明确提示先重装核心 1.40 并重开。
- **验证**：宿主上用假 `code` 脚本验证 `aura-gui` 实际传参：`--no-sandbox --disable-gpu --disable-dev-shm-usage --force-device-scale-factor=2 --user-data-dir=/root/.vscode --wait .`；用户自己带 `--user-data-dir=/root/.vscode` 时不重复注入、只补 `--wait`；`tools/aura-x11` 桥测试与 `aura-gui` 端到端测试全部通过；`DesktopCoreTest` 新增 1.25 断言（`/usr/local/bin/code` 包装、无 DISPLAY 转 `aura-gui code`、帮助/版本不走图形启动）全通过；`:core:assembleDebug` / `:desktop:assembleRelease` 通过。
- **版本与产物**：核心 **1.40**（versionCode 40）`dist/auraasl-core-1.40.apk` 1099034 字节，SHA-256 `d86ec789af7f2e247b11dc2a8e72c3d599f9fb5fcf6d476b59c6f46c6e8e1e53`；桌面 **1.25**（versionCode 26）`dist/auraasl-desktop-1.25.apk` 1187914 字节，SHA-256 `6322acf3889d3446668bbb0fa7992259e338c021b4cc0591823cbf2881908eea`；同签名 `9a3c4075…07252c`，可直接覆盖 1.39 / 1.24。终端 1.34 / 浏览器 1.1 未变。增量包 `AuraASL-核心1.40-桌面1.25-增量.zip`。

**怎么用**：先装核心 1.40、再装桌面 1.25 → 划掉「AuraASL 核心」与桌面后台重开（核心启动会把新的 `aura-gui` 和 `/usr/local/bin/code` 包装自动放进 rootfs）→ 在桌面里的终端敲 `code --no-sandbox --user-data-dir=/root/.vscode` 或 `aura-gui code`（桌面要保持在前台，显示服务才连着）。如果提示 `aura-gui: 缺少 Xvfb 或 x11vnc … 现在用 apt 自动安装？[Y/n]`，按 Y 回车等它装完（约几十 MB）；装完窗口就会出现在桌面里。若仍没有窗口，终端会打印 `aura-gui:` 开头的报错或 `/tmp/aura-gui-app-N.log` 末尾几行，截图即可继续定位。

---

## 1.63 — 2027-01-02（核心 1.39：新线程漏装 TRACESECCOMP 导致路径翻译失效——VS Code `NLS MISSING: 4977` 的真正根因；桌面 1.24：`/usr/bin/code` 改相对链接）

**这次不是靠想，是拿真 Android arm64 环境实测出来的。** 在无 KVM 的 x86_64 沙箱里用 `qemu-system-aarch64-headless`（TCG 软模拟）跑起 Android 11 arm64（API 28）模拟器，装不进官方 emulator 前端就直连 qemu；模拟器里没有现成执行器，就用 NDK 把 `core/src/main/cpp` 的引擎原样编成一个独立可执行 `aslrun`（`session_spawn` 起 guest `/bin/bash`，seccomp-bpf + ptrace 全走真代码），自带 Ubuntu 24.04 arm64 rootfs，经 `adb reverse` + 宿主 HTTP 代理打通 apt，把官方 `code_1.151.1-1797642995_arm64.deb` 的 `/usr/share/code` 和 70 个依赖库在模拟器里跑起来。

- **真机复现**：未修复的引擎在模拟器里跑 `code --help` / `code --wait`，稳定复现真机同款报错：
  `Error reading NLS messages file /usr/share/code/resources/app/out/nls.messages.json: Error: ENOENT` → `!!! NLS MISSING: 4977 !!!`。同一份 rootfs 里 `nls.messages.json` 明明在（1949705 字节、JSON 可解析），同步/异步/回调三种读法单独跑都成功——说明不是文件缺失，是**某个线程的路径翻译整个失效**。
- **根因（`super.c`）**：`PTRACE_O_TRACECLONE/FORK` 自动带出的子任务，tracer 会分别收到「父任务的 CLONE 事件」和「子任务自己的 attach SIGSTOP」两样东西，**但到达顺序不保证**。原代码只在 CLONE 事件里把子任务标成 `newborn`、等它的 SIGSTOP 来了才 `PTRACE_SETOPTIONS`。Electron/Node 启动时一次 clone 出四五个 libuv 线程，子任务的 SIGSTOP 经常先到：此时 tstate 里 `newborn=0`，落进 `fresh` 兜底分支被直接 `resume_cont` 放走——**`PTRACE_O_TRACESECCOMP` 从未装上**。没有它，seccomp 过滤器里的 `SECCOMP_RET_TRACE` 按“没人要”处理，该线程的 `openat/stat/readlink` 全部按真实根执行：`/usr/share/code/...` 这种 guest 路径直接查无此文件。Node 读 `nls.messages.json` 恰好是在 libuv 工作线程里异步读 → ENOENT → `_VSCODE_NLS_MESSAGES` 没设 → 主进程取第 4977 号本地化文案时炸出 `NLS MISSING: 4977`。真机日志里也能看到同一批线程（`newborn=0 fresh=1 opts_set=0`）被放行。
- **1.39 修法**：`tstate` 增加 `traced` 标志；新增幂等的 `apply_trace_options()`；`handle_stop()` 最开头——**在任何停点分支之前**——只要 `!ts->traced` 就先把选项装上：首个停点是 SIGSTOP（attach 停）就吞掉放行，其它停点（如应用层 SIGSYS）装完选项继续按原逻辑处理。`session.c` 根进程 SETOPTIONS 成功后调用 `wsl1_mark_traced()` 避免重复；CLONE 事件里 `newborn = ts->traced ? 0 : 1`（子任务若已先停过，就不存在待处理的 attach 停了）；`rescue_paused()` 救回的 tracee 也先补装选项。PTRACE_SETOPTIONS 本身幂等，重复调用无害。
- **实测对比（模拟器内同一 rootfs、同一命令）**：
  - 修复前：`code --no-sandbox --user-data-dir=/root/.vscode --help` → `rc=1`，`Error reading NLS messages file ... ENOENT`，随后 `cli.js` 抛 `NLS MISSING: 4977`；
  - 修复后：同一条命令 `rc=0`，正常打印 `Visual Studio Code 1.151.1` 与完整 `Usage: code [options] [paths...]` / `Options -d --diff …` 帮助文本（这些文案全部来自 `_VSCODE_NLS_MESSAGES`，即 NLS 已加载）；
  - 负对照：未修复引擎同一命令必现 ENOENT。
- **桌面 1.24**：`/usr/bin/code` 改写成**相对符号链接** `../share/code/bin/code`（`ln -sfn`；装完就补，不再只在缺失时补）。原因：AuraASL 里 guest 的绝对符号链接由内核按真实根解析，`/usr/share/code/bin/code` 在 Android 根上不存在，一执行就 `command not found`；引擎的 `fixAbsoluteSymlinks` 只处理 rootfs 既有链接，安装脚本新建的得自己写相对路径。
- **其它**：`DesktopCoreTest` 新增断言（脚本含 `ln -sfn ../share/code/bin/code /usr/bin/code`、不含旧的绝对路径 `ln -sf "$APP/bin/code"`）；核心 1.39（versionCode 39）、桌面 1.24（versionCode 25），同签名 `9a3c4075…07252c`，可直接覆盖安装。模拟器里 TCG 太慢（`code` 主进程起 Electron 窗口还需要 GPU/显示服务），所以 GUI 窗口本身没在模拟器里画出来，但导致 4977 的“CLI/NLS 加载路径”已经在真 Android arm64 用户态下验证通过。

**怎么用**：核心 1.39 与桌面 1.24 **两个都装**（先核心后桌面）→ 划掉后台重开 → 终端里 `code --no-sandbox --user-data-dir=/root/.vscode`（或 `/usr/bin/code`，现在链接是好的）。已经装好 VS Code 的机器不用重装 deb。
- **版本与产物**：核心 **1.39**（versionCode 39）`dist/auraasl-core-1.39.apk` 1098455 字节，SHA-256 `26e67cb635aede523d9fdedd423b04ec968c3d8d2dc7805bb06d295303a9cb01`；桌面 **1.24**（versionCode 25）`dist/auraasl-desktop-1.24.apk` 1187026 字节，SHA-256 `e95fdee40db61c6ad931d1def52f1b1bb45f2b2f0600dafcea6c0b1cca020670`；均为 `9a3c4075…07252c` 同签名，可直接覆盖 1.38 / 1.23。终端 1.34 / 浏览器 1.1 未变。增量包 `AuraASL-核心1.39-桌面1.24-增量.zip`（两个 APK 都要装：先核心后桌面）。

---

## 1.62 — 2027-01-02（图形化 · VS Code 半装补齐：按安装包清单只补缺失字节，先腾空间：桌面 1.23）

**真机 1.22 仍报 `NLS MISSING: 4977` 的定位**：拿官方 `code_1.151.1-1797642995_arm64.deb` 核对，包内 2772 个文件、解包共 884MB；按字节累计 `out/nls.messages.json` 落在 **87.2%~87.4%**，它之后还有 440 个文件、约 109MB（`out/vs/**` 界面包、`product.json`、`package.json`、`resources.pak` 等）。真机上 `cli.js`（50.6% 处）还在，而 `nls.messages.json` 及其后的内容全缺 → 就是解包走到约 87% 时空间耗尽留下的半装。1.22 的两条路都过不去：`dpkg -i` 要整包重解、每个文件还先写一份 `.dpkg-new`（相当于要双倍空间，206MB 的 `code` 二进制第一步就卡死）；`apt --reinstall` 又要先复制 226MB 进缓存。

- **安装脚本重写为“只补缺失字节、原地写入”（`DeskWindows.debInstallScript`）**：
  1. 用 `dpkg-deb -c` 读安装包自带清单（路径 + 大小），`find -printf` 扫磁盘后一次 `awk` 比对，算出缺哪些文件、缺多少字节（不依赖 dpkg 数据库，也不跑 dpkg/apt）；
  2. 只把“缺失或大小不符”的文件用 `dpkg-deb --fsys-tarfile | tar -x -C / -T` 原地解出来：不复制 deb 缓存、不建 `.dpkg-new`，只需要补齐那点字节；
  3. 空间不够时按“越不影响启动越先删”排序腾地方：apt 缓存与软件源索引 → Download 里多余的旧 `code*.deb` → `LICENSES.chromium.html`(19MB) → `bin/code-tunnel`(13MB) → 非英文语言包(45MB) → Copilot 扩展(40MB) → `@microsoft/copilot-sdk-linux-arm64`(219MB) → npm 缓存；删掉的包内文件记入排除表，补文件时不会又装回去；
  4. 验收：清单 0 缺失 + `cli.js / main.js / nls.messages.json / nls.messages.js / product.json` 非空，才打印“VS Code 文件完整，可以启动了”和启动命令；缺 `/usr/bin/code` 时补建链接；最后 `timeout 45 dpkg --configure -a` 尽力把 dpkg 状态补成 installed；
  5. 空间仍不够就直接说“还差约 X MB、现在只剩 Y MB”并打印诊断，不再盲目解包。
- **实测（真实官方包）**：Ubuntu 24.04 amd64 chroot 里用 780MB tmpfs 挂 `/usr/share/code` 模拟手机满盘，解包官方 arm64 deb 自然停在 87% 附近（`nls.messages.json` 被截断在 819200 字节，另有 295 个 0 字节文件）；运行 1.23 脚本：`缺 296 个文件，约 111 MB` → 自动清许可证/语言包/Copilot 扩展/Copilot 运行时共腾出 337MB → 原地补齐 → `解包结束（返回 0）`、`缺 0 个文件`、`nls.messages.json` 1949705 字节且 JSON 可解析、补建 `/usr/bin/code`，全程 19 秒。另用 300MB tmpfs 做失败场景：脚本正确输出“空间不够：补齐还需要约 299 MB，现在只剩 52 MB”以及 df/du 诊断，没有崩溃也没有乱解包。
- **其它**：1.22 的单测断言改写为 1.23（脚本不含 `dpkg -i "$DEB"` / `apt install -y`，用 `dpkg-deb -c` + `tar -x -T /tmp/auraasl-missing`，按目标分区 `df -Pk` 算空间，各清理项齐全）；`DesktopCoreTest` 全通过；`:desktop:assembleRelease` 通过。
- **版本与产物**：桌面 **1.23**（versionCode 24），release，`dist/auraasl-desktop-1.23.apk` 1186894 字节，SHA-256 `275742076afadf75bc63cf21dff78d7b6e97aaaf23e3f08ea8266b2faf3000d8`，同签名 `9a3c4075…07252c`，可直接覆盖 1.22。核心 1.38 / 终端 1.34 / 浏览器 1.1 未变。增量包 `AuraASL-桌面1.23-增量.zip`。
- **怎么用**：装桌面 1.23 → 划掉后台重开 → 文件管理器 `Download` 点 `code_…_arm64.deb` →「用终端安装」→ 等 `[AuraASL] VS Code 文件完整，可以启动了` → 执行 `code --no-sandbox --user-data-dir=/root/.vscode`。解包期间屏幕安静是正常的，别按 Ctrl+C。

---

## 1.61 — 2027-01-02（图形化 · VS Code 半装根治：dpkg -i 直装 + 缺文件从 deb 精确提取：桌面 1.22）

**背景：真机装了 1.21 重跑安装后启动仍是 `NLS MISSING: 4977` / `nls.messages.json: ENOENT`（截图里自检走完仍缺）。下载官方 `code_1.151.1-1797642995_arm64.deb` 核对：包内确实有 `/usr/share/code/resources/app/out/nls.messages.json`（1,949,705 字节），但整包 226 MB、`Installed-Size` 886 MB。`apt install` 会先把 deb 复制到 `/var/cache/apt/archives` 再解包，空间紧张时解包到 86% 处的 `out/nls.*` 就 ENOSPC 留下半装；1.21 的 `apt install --reinstall` 又要再复制一份 226 MB 缓存，所以永远补不上。**

- **安装改走脚本 + `dpkg -i` 直装（`DeskWindows.installDeb` / `debInstallScript`）**：安装前把完整 bash 脚本写到 guest 的 `/root/.auraasl-install-code.sh`，终端只敲一行 `bash '/root/.auraasl-install-code.sh' '<deb>'`（避免长命令撞 tty canonical 行缓冲上限）；写脚本失败则回退 1.21 内联命令。脚本步骤：
  1. 清 `/var/cache/apt/archives/*.deb`（保留当前安装包）与 `partial/`；清理后根目录可用 < 500 MB 时再清可重建的 `/var/lib/apt/lists/*`；
  2. `debconf-set-selections` 预置 `add-microsoft-repo=false` + `dpkg --configure -a` 续半装，再 `dpkg -i "$DEB"`（直接读手机共享目录里的 deb，不复制缓存；半装只需补缺的部分）；失败时 `apt-get -f install -y --no-install-recommends` 补依赖；
  3. 对照 `dpkg -L code` 逐个 `[ -e ]` 找缺失文件，用 `dpkg-deb --fsys-tarfile "$DEB" | tar -x -C / -T <缺失清单>` 精确补全（不联网、不重解整包）；再对 `cli.js / nls.messages.json / nls.messages.js / nls.keys.json / nls.metadata.json` 做兜底提取；
  4. 验收：三个关键文件非空**且** `dpkg -s code` 状态含 `ok installed` 才打印 `VS Code 文件完整，可以启动了` + 启动命令（`code --no-sandbox --user-data-dir=/root/.vscode`）；否则打印 dpkg 状态、`df -h /`、`ls out`、`dpkg -l code`、`dpkg -L code | grep`、`du -sh /usr/share/code /var/cache/apt /var/lib/apt/lists`，截图即可定位；`No space left` 时明确提示空间不足。
- **解包静默门槛 180 → 300 秒（`TerminalSession.UNPACK_QUIET_MS`）**：官方包 886 MB，手机 proot 重解包可能超过 3 分钟，放宽到 5 分钟避免中途弹“卡住”诊断干扰。
- **验证**：
  - 下载官方 arm64 deb 校验 SHA-256 与官网 `x-sha256` 一致，`dpkg-deb -c` 确认包含 `nls.messages.json / nls.messages.js / nls.keys.json / nls.metadata.json`。
  - Ubuntu 24.04 amd64 chroot + 真实官方 out 文件（109 MB）打的 code 测试包：装好后删掉 `nls.messages.json`、`nls.messages.js`，运行脚本：`dpkg -i` 显示 `Unpacking code (1.151.1-…) over (…)` 重新解包补回两文件，打印 `VS Code 文件完整，可以启动了` + 启动命令（10.9 秒）。
  - 用假 `dpkg -i`（直接返回 0）模拟“包状态已装但文件被删”：脚本对照清单发现 `缺失文件：3 个`，`dpkg-deb --fsys-tarfile | tar` 0.7 秒补回 3 个 NLS 文件，验收通过；同时验证缓存里保留当前安装包、删掉旧 `code-stale.deb`。
  - `DesktopCoreTest` 新增 15 项断言全部通过（脚本 shebang、`dpkg -i`、不再依赖 `apt --reinstall`、清缓存保留当前包、缺失清单提取、关键文件兜底、`ok installed` 验收、启动命令、`\n` 转义、诊断 du、脚本命令单引号转义、5 分钟解包门槛）。
- **版本与产物**：桌面升到 **1.22**（versionCode 23），release，`dist/auraasl-desktop-1.22.apk` 1184930 字节，SHA-256 `e0e4018cbdbd3ae80a948c90ce5dd7500750441d23c0f6ad8613f28ce8d376ed`，同签名 `9a3c4075…07252c`，可直接覆盖 1.21。核心 1.38 / 终端 1.34 / 浏览器 1.1 未变。增量包 `AuraASL-桌面1.22-增量.zip`。
- **怎么用**：装桌面 1.22 → 划掉后台重开 → 文件管理器 `Download` 再点 `code_…_arm64.deb` →「用终端安装」。看到 `[AuraASL] VS Code 文件完整，可以启动了` 后再启动。若仍失败，终端会打印诊断行，截图反馈即可（不会再出现“无信息地仍缺”）。

---

## 1.60 — 2027-01-01（图形化 · VS Code 半装自愈 + 解包误报修复：桌面 1.21）

**背景：真机装完 VS Code 启动仍报 `Error reading NLS messages file /usr/share/code/resources/app/out/nls.messages.json: ENOENT` + `NLS MISSING: 4977`。结合前一张截图里终端正显示着 1.19 的「现场」提示（末尾还写着「等不及就按 Ctrl+C 中断后再试」），真正链路是：`apt install` 解包 VS Code 这种 400MB 的大包时 dpkg 会安静一两分钟，1.19/1.20 的卡住监视只等 20 秒就误报，提示又劝用户按 Ctrl+C → 解包被打断、`nls.messages.json` 这类靠后的文件没落地；再点一次装时 dpkg 认为版本已装好直接返回，文件永远补不回来。**

- **不再把「正常解包」当成卡住（`TerminalSession`）**：加大 `UNPACK_QUIET_MS = 180000`，末行是 `Unpacking …` / `Preparing to unpack …` 时把报警门槛放宽到 3 分钟（仍然会报，只是不会在正常解包时误报）；诊断文字里的秒数改为本次实际等待的秒数（`stallQuietMs`）。普通命令 / debconf 提问等场景仍按 20 秒判定，行为不变。
- **诊断提示不再劝人中断（`StallDiag`）**：改为「命令还在后台跑着，先别关窗口；解包大文件（Unpacking…）本来就要一两分钟，请等它跑完，千万别按 Ctrl+C（中途打断会留下半装的包，之后还得重装）。确实是卡在提问/等输入再按 Ctrl+C。」
- **安装命令自带自检 + 自愈（`DeskWindows.debInstallCommand`）**：`apt install -y` 之后检查 `/usr/share/code/resources/app/out/cli.js` 在、而 `nls.messages.json` 缺失（空文件也算缺）时，自动 `apt install --reinstall -y <同一个 deb>` 重新解包补全；最后按结果打印 `[AuraASL] VS Code 文件完整，可以启动` 或 `[AuraASL] 仍缺 nls.messages.json：多半是存储空间不足，先看 df -h / 的剩余空间`。
- **验证**：
  - `DesktopCoreTest` 新增/更新断言并通过：`looksLikeUnpacking` 识别 `Unpacking …` / `Preparing to unpack …`、不误认 `Progress:` 与提示符；解包期间 30 秒、179 秒都不报警，180 秒后才报；诊断文案带实际 `180 秒`；安装命令含自检、`--reinstall`、`文件完整` 提示与 `df -h` 兜底，且仍为单行、路径转义正确。
  - 真实 Ubuntu 24.04 apt/dpkg（宿主 amd64 chroot）+ 含 `usr/share/code/resources/app/out/{cli.js,nls.messages.json}` 的测试 code 包：首次安装打印 `VS Code 文件完整，可以启动`；手动删掉 `nls.messages.json` 模拟半装后重跑同一条命令，打印 `VS Code 文件不完整…自动重新解包` → `Unpacking code (…) over (…)` → 打印 `VS Code 文件完整，可以启动`，文件恢复。
- **版本与产物**：桌面升到 **1.21**（versionCode 22），release 变体，`dist/auraasl-desktop-1.21.apk` 1182686 字节，SHA-256 `7862f7f8a5de157af46a4ad691aebf963826d56cbe4fb77918c95f13d1af347c`，同签名 `9a3c4075…07252c`，可直接覆盖 1.20。核心 1.38 / 终端 1.34 / 浏览器 1.1 未变。另附增量包 `AuraASL-桌面1.21-增量.zip`（桌面 APK + 安装说明 + 更新日志）。
- **怎么把手机上已半装的 VS Code 补好**：装好桌面 1.21 后，重新点一次 `Download` 里的 `code_…_arm64.deb` →「用终端安装（自动完成，不提问）」；终端会自动发现缺 `nls.messages.json` 并 `--reinstall` 重解包，看到 `[AuraASL] VS Code 文件完整，可以启动` 即可。若最后提示仍缺文件，按提示看 `df -h /` 剩余空间。

---

## 1.59 — 2027-01-01（图形化 · 修复自动安装命令被 Ctrl+C 冲掉一截：桌面 1.20）

**背景：真机上点 `.deb` →「用终端安装」，终端第一行显示完整的 `apt install -y '/mnt/phone/Download/code_…_arm64.deb'`，紧接着却报 `bash: pt: command not found`（回显里有 `a`，bash 收到的却是 `pt install …`）；再点一次又正常。i.e. 自动投递的安装命令偶发丢了开头一截。**

- **根因**：`TerminalSession.drainQueued()` 在活会话里投递命令时，把 `\u0003`（Ctrl+C，用来清掉终端里残留的输入 / 前台进程）和整条命令**拼在同一批字节里一次写进 PTY**。对照真机截图：被吃掉的部分正好是 `\u0003` 起、直到 `apt` 的 `a` 为止的前缀（含 `echo … debconf-set-selections; … dpkg --configure -a; … ` 与 `a`），剩下的 `pt install -y '…'` 被 bash 当命令执行 → `pt: command not found`。tty 收到 INTR 字符（^C）会触发 SIGINT 并冲刷输入队列，同一批紧跟的字节被内核 / shell 吞掉一截；竞态决定吞多少、吞不吞得到，所以第一次丢、第二次正常。
- **修复**：活会话投递命令改为**两段写**——先**单独**写一个 `\u0003`，等 `INTR_SETTLE_MS = 260ms`（线程延时，不占 UI 线程）再把 `命令 + \r` 写进 PTY；期间会话被关闭 / 重开或又有新提交（`lineSeq` 递增）则旧延时任务作废，不会发出过期的命令。新开 / 重开的会话本来就不发 ^C（等提示符再敲），这条路径不变。
- **验证**：`DesktopCoreTest` 更新 3 项断言——活会话第一次写入只有 `w0:\u0003`，隔 260ms 后才出现 `w0:echo hi\r`；连续两次 `submit` 只发最新那条（旧命令不再出现）；全套单测通过。
- **版本与产物**：桌面升到 **1.20**（versionCode 21），release 变体，`dist/auraasl-desktop-1.20.apk` 1181914 字节，SHA-256 `30bff8af472f9b6c101e5919d72e581832333bd36e4a982ac966765afdbf7aa3`，同签名 `9a3c4075…07252c`。核心 1.38 / 终端 1.34 / 浏览器 1.1 未变。另附增量包 `AuraASL-桌面1.20-增量.zip`（桌面 APK + 安装说明 + 更新日志）。
- **边界**：真机上无法直接调试 tty 冲刷时序，本修复按「^C 与命令分批 + 间隔」消除竞态；若仍偶发，仍可用「等 20 秒自动现场」或手动把命令前多打一个空格兜底。

---

## 1.58 — 2027-01-01（核心 · 预置 VS Code 安装的 debconf 答案：apt 装 code.deb 不再问 [yes/no]，手动装也不会卡住）

**背景：真机上 `apt install code_*.deb` 停在 `Add Microsoft apt repository for Visual Studio Code? [yes/no]`，输入 yes 回车后终端没有下文。这一版不再去猜「输入为什么没送到」——直接从根上让这个问题永远不出现。**

- **rootfs 级预置**：核心每次开会话写运行期文件（`RootfsManager.ensureDebconfPreseed`，经 `writeRuntimeFiles → ensureGuestTweaks`，老 rootfs 升级核心后第一次开终端就自动补上）——
  - 在 rootfs 放 `/usr/local/bin/auraasl-debconf-preseed`：首次执行时 `printf 'code code/add-microsoft-repo boolean false\n' | debconf-set-selections`，成功后写 `/var/lib/auraasl/debconf-preseed.done` 标记；之后每次只做一次 `[ -e 标记 ]` 检查，不再 fork；
  - 在 `/etc/bash.bashrc`（`bash -i`，桌面终端经 `auraasl-init`）与 `/etc/profile.d/00-auraasl.sh`（`bash -l`，终端 App 默认登录 shell）各追加一行幂等钩子：`[ -x … ] && [ ! -e 标记 ] && /usr/local/bin/auraasl-debconf-preseed`，已有标记就什么都不做，屏幕上不会多出任何输出；
  - 只在 rootfs 已有 debconf 基础数据库（`/var/cache/debconf/config.dat`）时生效；任何一步失败都不打标记，下次进 shell 自动重试。
- **效果**：不管是从桌面点 `.deb`「用终端安装」（1.18 已有无人值守命令），还是自己手敲 `apt install -y /mnt/phone/Download/code_xxx_arm64.deb`，debconf 里这个问题的答案已经是 `false` 且 `seen`，postinst 不会再显示 `[yes/no]`、不会跑 `gpg --dearmor`、也不会写入微软 apt 源；VS Code 本体照常装好（以后要更新时手动下载新 deb 覆盖安装即可）。
- **顺带查清 1.18 预置的另一半**：`debconf-set-selections` 要在「已有合法 `config.dat`（Ubuntu base 自带）」的 rootfs 上才写得进去——在清空 `config.dat` 的极端状态下它会报 `Cannot find a question` 并静默失败，本版的脚本同样对这种情况保持「失败就不打标记，下次再试」。
- **验证（真实 Ubuntu 24.04 rootfs 实测，宿主 amd64 chroot 同版本 apt/dpkg/debconf）**：
  1. 全新 debconf 库 + 未装 code：把钩子写进 `bash.bashrc` 后开 `bash -i`，屏幕输出与原来完全一致（仅正常提示符），随后 `debconf-show code` 显示 `* code/add-microsoft-repo: false`，标记文件已生成；
  2. 同一状态下直接 `apt install -y code-fake-amd64.deb`（不带 `DEBIAN_FRONTEND`、不预置命令）：全程 **未出现 `[yes/no]`**，无需任何键盘输入，退出码 0，`code` 状态 `ii`，`/usr/share/keyrings/microsoft.gpg` 不存在、`/etc/apt/sources.list.d/` 只有 `ubuntu.sources`；
  3. 之前 1.18 命令（命令内预置 + `DEBIAN_FRONTEND=noninteractive` + 先 `dpkg --configure -a`）在同一全新状态下复测同样通过（不提问、不跑 gpg、装好）。
- **版本与产物**：核心升到 **1.38**（versionCode 38），构建串 `AuraASL/1.38 (built Jan  1 2027 11:33:15)`（debug 变体，与 1.37 相同），`dist/auraasl-core-1.38.apk` 1097784 字节，SHA-256 `5e7074c58c01ae20751743311f452728c3d5cf8b1c970c79f94a957f548426b2`，同签名 `9a3c4075…07252c`，可直接覆盖 1.37；终端 1.34、桌面 1.19、浏览器 1.1 未变。另附增量包 `AuraASL-核心1.38-增量.zip`（核心 APK + 本说明 + 更新日志）。
- **边界**：无真机环境，核心 Java 改动按 debug 变体编出 APK 并校验签名 / 版本串 / 资源与 dex 内脚本文案；预置脚本与 bash 钩子的实际行为在宿主 Ubuntu 24.04 rootfs 上验证。真机上装好核心 1.38 后，先划掉「AuraASL 核心」和桌面再重开，新开一个终端窗口钩子才会登记；如果旧终端窗口里还残留着之前那半装的 code，先 `dpkg --configure -a` 或重跑一次 `apt install -y code_*.deb` 即可续完。

---

## 1.57 — 2027-01-01（图形化 · 终端卡住自动抓核心现场：桌面 1.19）

**背景：上一版（1.18）已经把 `.deb` 安装改成全程无人值守（预置「不加微软源」+ `DEBIAN_FRONTEND=noninteractive` + 先 `dpkg --configure -a`），点一次就能装完。但「答 yes 之后卡在 60%」的根因还没在真机上抓到现场：apt 把终端切成 raw 模式、debconf Teletype 提问、postinst 里的 `gpg --dearmor` 都只在手机上跑得到，桌面一次又只能开一个终端窗口，卡住时没法另开窗口 `ps` 看是谁在挂。这一版让终端自己把现场抓出来。**

- **自动诊断（不用用户做任何额外操作）**：从桌面点 `.deb` →「用终端安装」投递命令后，桌面每秒检查一次——如果终端已经 **20 秒没有任何新输出**、会话还活着、而且屏幕最后一行**不是 shell 提示符**（命令明显还没跑完），就自动向核心要一次「现场」并**直接打在终端屏幕上**：
  - 头部：`[AuraASL] 终端 20 秒没有新输出，已自动抓取核心现场（把这张截图发给开发者即可定位）：`
  - 正文：核心的进程现场（每个访客进程的 state / wchan / syscall，如 `S/n_tty_read/read /usr/share/debconf/frontend`、`S/pipe_read/read gpg`、`S/do_wait/wait4 dpkg`）+ PTY 模式（`ICANON/ECHO/ISIG/ICRNL/OPOST`）；
  - 结尾：`[AuraASL] 命令还在后台跑着，先别关窗口；等不及就按 Ctrl+C 中断后再试。`
  - 每次投递命令**只报一次**；一旦屏幕末行回到提示符（例如 `root@auraasl:~#`）就自动解除监视，正常装完不会误报。
- **实现**：
  - `TerminalBackend` 新增 `diagDump()`：`CoreTerminalBackend` 调核心 `probe()`（监管线程下一轮把现场打进环形日志）→ 等 450ms → 取 `logTail()`；
  - `TerminalSession` 新增 `stallWatch/stallFired/lastOutputAt`、`checkInstallStall(now)`（静默阈值 20s、只报一次）、`looksLikePrompt()`（末行像 `…@… #/$` 即认为命令已结束）、`captureDiagnostic()`、`showDiagnostic()`（只喂模拟器，不往 PTY 写字节）；
  - `TerminalEmulator` 新增 `lastNonEmptyLine()`；新增纯类 `StallDiag`（把 16KB 日志裁成尾巴 ~1100 字符、从整行开始、加头尾说明）；
  - `DeskWindows.pollStall()` 由 `DesktopView` 的 1 秒 tick 驱动，抓到现场后回 UI 线程打进终端屏幕。
- **验证**：`DesktopCoreTest` 新增 16 项断言全部通过（提示符识别：`root@auraasl:~#` / `auraasl@auraasl-phone:~$` 算提示符，进度条 / debconf 提问行 / 空行不算；`StallDiag` 头部秒数、现场内容、Ctrl+C 提示、空现场兜底、长日志按整行裁尾；会话逻辑：刚提交不算卡住、静默 20 秒判定卡住、同一次投递只报一次、能取回核心现场、诊断确实打进终端屏幕、回到提示符后不算卡住）；预览机新增 `45-terminal-stall-diag.png`（共 45 张）——终端里出现诊断头部 + 现场行（`debconf/frontend`、`dpkg`、`code.postinst`、`gpg`、`tty ICANON=0 ECHO=0`）；`:desktop:assembleRelease` 通过，产物 versionCode 20 / 1.19 / debuggable=0 / 同签名 `9a3c4075…07252c`。
- **版本与产物**：桌面升到 **1.19**（versionCode 20），`dist/auraasl-desktop-1.19.apk` 1181218 字节，SHA-256 `b3446b394d46628abc42a64935b122f9eb1ca50051b2dd143a042e97c5715501`，可直接覆盖 1.18；核心 1.37、终端 1.34、独立浏览器 1.1 未变。
- **使用提示**：装 1.18 及以上后，`.deb` 安装本来就不该再问 yes/no；如果以后在终端里跑命令又卡住（屏幕 20 秒没动静），终端会自己把「现场」打出来，直接截图发给开发者即可定位。上一次「答 yes 后卡住」我们已排除是「gpg 不存在/文件缺失」这类问题（`gpg --dearmor` 在标准 rootfs 上是纯过滤器、不拉起 agent），剩下的疑点集中在 apt 的 raw 模式输入转发与 debconf Teletype 前端读输入这两处，等现场抓回来就能一锤定音。

## 1.56 — 2027-01-01（图形化 · .deb 安装全程无人值守，修复 debconf 提问卡住：桌面 1.18）

**问题（来自真机反馈）：在桌面终端装 VS Code 的 arm64 deb，apt 走到 `Configuring code` 时弹出 `Add Microsoft apt repository for Visual Studio Code? [yes/no]`，输入 yes 之后就卡住不动了（进度条停在 60%）。**

- **根因**：这是 deb 安装脚本（postinst）的 debconf 交互提问；答 yes 后脚本要执行 `gpg --dearmor` 把微软签名密钥写进 `/usr/share/keyrings/microsoft.gpg` 并写 apt 源，这一步在这台手机上卡住（而且桌面一次只能开一个终端窗口，卡住后也没法另开终端排查）。手机 rootfs 根本用不上微软 apt 源。
- **修复（桌面 1.18）**：桌面「点 `.deb` → 用终端安装」生成的命令改为全程无人值守，一条命令搞定：
  1. `echo "code code/add-microsoft-repo boolean false" | debconf-set-selections` —— 预先把 VS Code 这个提问的答案设为 **false**，postinst 直接跳过写源和 `gpg --dearmor`；
  2. `DEBIAN_FRONTEND=noninteractive` —— 之后任何 debconf 提问都按默认值自动通过、不读键盘，不会再停在 `[yes/no]`；
  3. 先 `dpkg --configure -a` 续完上次卡住 / 中断留下的半装、半配置状态，再 `apt install -y`；
  - 弹窗里的按钮文案同步改为「用终端安装（自动完成，不提问）」。
- **验证**：`DesktopCoreTest` 新增 7 项安装命令断言全部通过（预置答案、`debconf-set-selections`、先 `dpkg --configure -a`、`DEBIAN_FRONTEND=noninteractive`、路径单引号转义、单行无换行）；预览机 44 张截图重新生成（37 弹窗显示新按钮文案）；`:desktop:assembleRelease` 通过，产物 versionCode 19 / 1.18 / debuggable=0 / 同签名 `9a3c4075…07252c`。
- **版本与产物**：桌面升到 **1.18**（versionCode 19），`dist/auraasl-desktop-1.18.apk` 1179566 字节，SHA-256 `216614d5440975d04b31bb7212cacfc79fd84831c63462b6f471f63df7907c95`，可直接覆盖 1.17；核心 1.37、终端 1.34、独立浏览器 1.1 未变。
- **使用提示**：装上 1.18 后在桌面文件管理器里重新点一次 `code_…_arm64.deb` →「用终端安装（自动完成，不提问）」，它会自动完成之前半装的 VS Code，不再问 yes/no，也不会再卡；装完终端会直接回到提示符，再运行 `code --no-sandbox --user-data-dir=/root/.vscode`。

## 1.55 — 2027-01-01（图形化 · 终端 / 编辑器支持 Ctrl+V 粘贴手机剪贴板：桌面 1.17）

**需求（来自真机反馈）：桌面之前只能把终端选区复制出去，没法把手机剪贴板的内容粘进来；希望在桌面里按 Ctrl+V 粘贴。**

- **Ctrl+V 粘贴手机剪贴板**：用分体键盘点一下 `Ctrl`（高亮锁存）再点 `V`，读取手机系统剪贴板里的文本并粘到当前窗口：
  - **终端**：文本写入 PTY，命令行回显（单行命令粘贴后按回车执行；带换行的文本按行归一为回车逐行送出 `\r`）；会话已结束时沿用 `termWrite` 自动重开新会话再补发；中文 / UTF-8 原样写入。
  - **文本编辑器**：插入到光标处，换行统一为 `\n`，光标跟随、自动滚动。
  - 其他窗口（文件 / 设置 / 关于）提示「当前窗口不支持粘贴」；没开任何文本窗口提示「先打开终端或编辑器再粘贴」；剪贴板没有文本提示「剪贴板为空」；外部客户窗口仍按原样转发 `Ctrl+V` 键事件；粘贴成功顶部提示「已粘贴 N 个字符」。
- **实现**：`DeskWindows.Host` 新增 `readClipboard()`（`DesktopView` 用 Android `ClipboardManager.hasPrimaryClip()` / `getPrimaryClip()` 取主剪贴板并 `coerceToText`，异常安全返回空串）；`DeskWindows.controlChar` 对 `V` 单独走 `pasteClipboard()` / `pasteText(Win, text)`；换行归一抽成纯类 `ClipboardText`（`forEditor` / `forTerminal` / `isEmpty`）供宿主单测。
- **验证**：`DesktopCoreTest` 新增 8 项 `ClipboardText` 断言全部通过（CRLF/CR/LF 归一、单行中文不变、null 视为空、空判断）；预览机新增 2 张截图（43 终端 Ctrl+V 回显 `echo 粘贴自手机剪贴板 OK` 并提示「已粘贴 16 个字符」；44 编辑器 Ctrl+V 插入两行文本并提示「已粘贴 29 个字符」），共 44 张正常；顺手修正预览机概览坐标（旧按 5 个应用居中会点到设置，现按 6 个居中，09/44 才能打开真正的编辑器）并让假终端桩按 UTF-8 回显中文；`:desktop:assembleRelease` 通过，产物 versionCode 18 / 1.17 / debuggable=0 / 同签名 `9a3c4075…07252c`。
- **版本与产物**：桌面升到 **1.17**（versionCode 18），`dist/auraasl-desktop-1.17.apk` 1179450 字节，SHA-256 `dca7db85df9895ba007a4360c3cd42937a5207e70cfb434431108dfb420df30f`，可直接覆盖 1.16；核心 1.37、终端 1.34、独立浏览器 1.1 未变。
- **使用提示**：打开终端或文本编辑器 → 点右上角「键盘」→ 点一下 `Ctrl`（橙色高亮）→ 再点 `V`，就会粘贴手机剪贴板里的内容；终端里剪贴板带换行的文本会逐行执行，只想暂存可以先在编辑器里粘贴。Android 10+ 首次读取剪贴板若系统弹出「已访问剪贴板」提示属正常。

## 1.54 — 2027-01-01（图形化 · 终端支持单指上下滑动查看历史输出：桌面 1.16）

**需求（来自真机反馈）：终端之前的滚动只能用双指上下滑（双指滚轮），单指在终端内容区滑动没反应，在手机上想回看上一行 / 更早的输出很不方便。**

- **单指滑动滚终端**：手指在终端内容区**向下滑** = 看更早的输出（上一行 / 上一屏），**向上滑** = 回到更新的输出，滑到顶部 / 底部自动停住。滚轮不再需要第二根手指。
- **手势判定**：按下后移动超过 9dp 且**纵向位移大于横向**才进入滚动（横向滑动不会误触发）；进入后逐帧把纵向位移交给 `DeskWindows.scroll(Win, dyPx)`，和双指滚轮共用同一套「按行高换算整行 + 回滚缓冲钳制」逻辑，跟手、整行对齐，滚到历史顶部 / 底部自动停，不会跳行；滚动期间不触发点击，光标在 `scrollOffset != 0` 时隐藏，滚回底部恢复。
- **不冲突**：长按 0.42 秒选词后再拖动仍是扩展选区（选区优先）；松手后轻点行为不变；终端窗口标题栏拖动 / 其他应用（编辑器、文件网格）的单指手势保持不变（它们仍用双指滚轮）。
- **实现**：`DesktopView` 新增 `termScrollDrag` 状态（`ACTION_DOWN` / `ACTION_CANCEL` / 双指进入滚轮 / 抬起时清理；`ACTION_MOVE` 里优先走终端滚动分支）；`DeskWindows` 把 `scroll(float)` 拆出 `scroll(Win, float)` 重载（双指仍滚最上层窗口，单指滚按下的那个终端窗口），`isTerminal(Win)` 改为包内可见。顺带修正拖动窗口标题栏时 `lastX/lastY` 在移动分支未更新、位移逐帧累积的旧问题。
- **排查附记（同批真机日志，非本版代码改动）**：VS Code 启动报 `Error reading NLS messages file /usr/share/code/resources/app/out/nls.messages.json: ENOENT` 并随后 `!!! NLS MISSING: 4977 !!!`——确认是**该文件在真机上确实不存在**（deb 包内有这个 1949705 字节的文件，postinst 也不删除它，应是此前某次 dpkg 失败 / 安装不完整留下的半装状态），不是核心翻译层问题；重装 code 包即可（`apt install --reinstall -y /mnt/phone/Download/code_…_arm64.deb`，空间不足先看 `df -h /`）。
- **验证**：预览机新增 3 张截图（40 终端底部 → 41 单指下滑后上翻约 6 行，显示 [8]–[21] → 42 单指上滑回到底部，与 40 逐字节一致），共 42 张；`:desktop:assembleRelease` 通过，产物 versionCode 17 / 1.16 / debuggable=0 / 同签名 `9a3c4075…07252c`。
- **版本与产物**：桌面升到 **1.16**（versionCode 17），`dist/auraasl-desktop-1.16.apk` 1178962 字节，SHA-256 `0605303c7bfab9b04279a9b2d62c0b2c626074d51a5090a00fae077197b23333`，可直接覆盖 1.15；核心 1.37、终端 1.34、独立浏览器 1.1 未变。
- **使用提示**：装好 1.16 后打开终端，单指在终端窗口里上下滑即可翻看历史输出（下滑看更早，上滑回最新）；长按选词拖动仍是扩展选区。之前的 NLS 报错请先在终端确认 `ls -l /usr/share/code/resources/app/out/nls.messages.json`，若确实不存在，重装 code 包后再 `code --no-sandbox --user-data-dir=/root/.vscode`。

## 1.53 — 2026-12-31（核心 1.37：修复 `/proc/self/exe` 指向 ld.so，Electron / VS Code 启动报 `Invalid file descriptor to ICU data received`）

**现象（真机截图）：VS Code arm64 已经装好，`code --no-sandbox …` 能跑到 Electron 的提权警告，随后崩溃：**

```
[0101/030247.985929:ERROR:base/i18n/icu_util.cc:232] Invalid file descriptor to ICU data received.
Trace/breakpoint trap
```

- **根因（翻译层的 `/proc/self/exe` 语义偏差）**：这层为了绕开「内核按真实根打开 `PT_INTERP`」（`elf.c`），动态 ELF 实际 exec 的是 `ld-linux-aarch64.so.1`，程序自己只是 ld.so 的第一个参数。于是内核记下的可执行文件是 **ld.so**，guest 里 `readlink("/proc/self/exe")` 返回的是 `/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1`，而真实 Linux 返回的是 `/usr/share/code/code`。Chromium / Electron 在 Linux 上用 `dirname(readlink("/proc/self/exe"))` 当资源目录（`base::DIR_MODULE` → `DIR_ASSETS`），拿到 ld.so 目录去找 `icudtl.dat` 必然打不开 → `LoadIcuData(data_fd=无效)` 打印这句错误后 `CHECK` 崩溃（SIGTRAP）。同样的问题也会让 node（`process.execPath`）、CLI 类的 `argv` 自检程序拿到 ld.so。
- **修复（`exec_plan.exe` + `tstate.exe` + readlink 出口替换）**：
  - `elf.c`：`exec_plan` 新增 `exe[WSL1_MAXPATH]`，`exec_build_plan` 把 guest 视角的逻辑可执行文件路径算好——动态 ELF 是程序本身（经 `realpath` 解析掉符号链接再去掉 rootfs 前缀，如 `/usr/share/code/code`）、脚本是解释器（如 `/usr/bin/env`）、静态程序 / 宿主穿透程序是原路径。
  - `super.c`：`handle_exec` 入口把 `plan.exe` 记进 `tstate.exe_pending`，`PTRACE_EVENT_EXEC` 真正成功时提升为 `tstate.exe`（exec 失败不会换）；`CLONE/FORK/VFORK` 子任务继承父进程的 `exe`；`ts_drop` 释放。
  - `readlinkat` 拦截：入口认出 `/proc/self/exe`、`/proc/thread-self/exe`、`/proc/self/task/<tid>/exe`、`/proc/<pid>/exe`，出口直接把记录下来的逻辑路径写回 tracee 缓冲区（按 readlink 语义截断、返回真实长度），不再返回 ld.so 或被翻译过的宿主路径；其他 readlink 仍走原来的 detranslate。
- **验证**：`test_elf.c` 新增 3 项断言（动态 ELF `plan.exe=/usr/bin/hello`、脚本 `plan.exe=/usr/bin/env`、缺失解释器 `/bin/missing`），host 版 `ELF PLAN PASS`；NDK 交叉编译 `super.c` / `elf.c` / `path.c` 无警告；`:core:assembleDebug` 通过，产物 versionCode 37 / 1.37 / `debuggable` / 同签名 `9a3c4075…07252c`，原生库构建串 `AuraASL/1.37 (built Dec 31 2026 19:07:12)`。
- **版本与产物**：核心升到 **1.37**（versionCode 37，仍为 debug 变体），`dist/auraasl-core-1.37.apk` 1057396 字节，SHA-256 `ee8269424763eb1a0bb3331b8c7399ad4669ffcf59c6e749aa9b180089f38838`，可直接覆盖 1.36；桌面 1.15、终端 1.34、浏览器 1.1 未变。
- **使用提示**：装 1.37 后划掉核心 / 桌面最近任务重开桌面。在终端里用 `code --no-sandbox --user-data-dir=/root/.vscode` 启动（root 下 Electron 要求同时给 `--no-sandbox` 和 `--user-data-dir=<目录>`，不能只写半截）。这次 `icudtl.dat` 能找到了，应该能看到 VS Code 窗口开起来；若还报别的错（GPU / 共享内存 / 缺库），把终端或窗口截图发我继续修。
- **当前边界**：无真机环境——`/proc/self/exe` 的记录与替换需你实机确认；该修复只影响 glibc 动态程序的 `/proc/self/exe`，对静态程序 / 宿主 bionic 程序保持原样。

## 1.52 — 2026-12-31（核心 1.36：修复软链指向 /mnt/phone 共享目录时解析失败，apt 装本地 deb 最后一步 dpkg ENOENT）

**现象（真机截图）：桌面 1.15 已经能自动等提示符并在终端里跑 `apt install -y /mnt/phone/Download/code_…_arm64.deb`，95 个依赖全部下载、解包、配置完成，最后装 code 本体时失败：**

```
dpkg: error: cannot stat pathname '/tmp/apt-dpkg-install-P0IiE1/096-code_1.151.1-1797642995_arm64.deb': No such file or directory
E: Sub-process /usr/bin/dpkg returned an error code (2)
```

- **根因（翻译层符号链接相对化 bug）**：Ubuntu 24.04 的 apt 2.7 安装本地 deb 时用 `dpkg --recursive`，把每个 deb 在 `/tmp/apt-dpkg-install-XXXXXX/` 里建**符号链接**（`096-code_….deb -> /mnt/phone/Download/code_….deb`）再交给 dpkg。翻译层 `handle_symlink` 会把绝对目标改写成相对目标（避免内核按真实根解析跑出 rootfs）：`/mnt/phone/Download/code.deb` 被写成 `../../mnt/phone/Download/code.deb`。但 `/mnt/phone` 是直通宿主「内部存储/AuraASL」的虚拟路径，`rootfs/mnt/phone` 根本不存在，内核顺着相对链接找到的是 `rootfs/mnt/phone/...` → ENOENT。依赖包都来自 `/var/cache/apt/archives`（在 rootfs 内），相对路径正好落在 `rootfs/var/cache/...`，所以 001–095 正常，只有最后这个共享目录里的本地包失败，整批回滚。
- **修复（`core/src/main/cpp/path.c` `wpath_relativize`）**：目标经 `wpath_redirect` 翻译后**不在 rootfs 里**（`/mnt/phone`、`/sdcard`、`/proc`、`/system`、`/dev` 等直通宿主真实路径）时，不再写相对路径，直接写翻译后的真实绝对路径，让内核按真实位置解析；`readlink` 出口的 `wpath_detranslate` 会把它还原成 `/mnt/phone/...`（或去掉 rootfs 前缀），guest 看到的仍是虚拟路径。rootfs 内的目标（含重定向回 rootfs 的 `/dev/shm`）保持原来的相对写法，chroot 语义不变。这一修同时解决「rootfs 里任何指向 `/mnt/phone` 的软链（`ln -s`、桌面文件管理器/编辑器等）一访问就 ENOENT」的问题。
- **验证**：`test_path.c` 新增 11 项且 `ALL PASS`——`/mnt/phone` 目标输出宿主共享真实路径、`/sdcard` 同、`/proc` 穿透用绝对路径、rootfs 内目标仍相对、`/dev/shm` 仍相对；并做端到端用例：按修复后的字符串在宿主上真建软链并 `stat` 成功（旧相对写法确实 ENOENT，反证有效）。
- **版本与产物**：核心升到 **1.36**（versionCode 36，仍为 debug 变体，会话首进程 `auraasl-init` 可正常 exec），`dist/auraasl-core-1.36.apk` 1056248 字节，SHA-256 `64451a14e53b3909a4e91e2838c5837a4377683dca595f03ba3dbc0ad769e36e`，构建串 `AuraASL/1.36 (built Dec 31 2026 15:36:22)`，可直接覆盖 1.35；桌面 1.15、终端 1.34、浏览器 1.1 未变。
- **使用提示**：装 1.36 后（核心是后台服务，装完划掉核心/桌面最近任务或重启手机更稳妥）回桌面「文件 → 共享文件夹 → Download」再点 `code_…_arm64.deb` 用终端安装：依赖已装好的会跳过，apt 会把本地包软链进 /tmp 后由 dpkg 直接读共享目录里的 deb 本体；装完可执行 `code`。若 dpkg 提示状态异常可按提示跑 `dpkg --configure -a` / `apt -f install -y`。
- **当前边界**：无真机环境——核心 1.36 的软链解析依赖你在真机重跑确认；另外 apt 会把 120 MB 的 deb 直接从共享目录读取解包，首次会稍慢。

## 1.51 — 2026-12-31（图形化 · 修复 .deb「用终端安装」只回显不执行：终端会话结束时自动重开 + 等 shell 提示符再敲命令：桌面 1.15）

**现象（真机截图）：点「用终端安装」后终端里只有一行 `^Capt install -y '/mnt/phone/Download/code_…_arm64.deb'` 和 `[AuraASL] 会话已结束`，apt 根本没跑，会话直接断了。**

- **根因**：安装命令是直接 `write` 进终端 PTY 的，没有等 shell 就绪。① 终端窗口是新建的时候，核心的 `auraasl-init` 还在 fork bash 探针 / exec 交互式 bash，命令开头的 `\u0003`（Ctrl+C）把探针打断或让还没装好 SIGINT 处理的 bash 当场退出——tty 回显了命令，会话却结束了；② 复用的终端如果本来就「会话已结束」（exit / 出错），`TerminalSession.write` 直接丢弃，点了毫无反应。
- **`TerminalSession` 改造**：新增 `inputReady`（收到 shell 第一次输出 = 提示符之前，键盘与命令一个字节都不往后端写，先排队）、`submit(line)`（活会话：立刻发并先 Ctrl+C 清残留；启动中：等提示符再发；已结束：自动重开新会话后排进队列）、`restart()`（换代重开、关旧后端；旧后端迟到的回调按代数丢弃，不会污染新会话）、重试一次（新会话中途又断了自动再来一次）、8 秒无输出兜底强发；`close()` 同样换代，避免关闭后迟到回调。
- **`DeskWindows`**：`installDeb` 改用 `submit`（会话已结束时提示「终端会话已结束，已重新打开并安装 …」）；终端键盘输入统一走 `termWrite`——会话已结束后敲任意键/方向键自动重开一个新会话，不用关窗口重开。
- **验证**：`DesktopCoreTest` 新增 14 项（提示符前不写任何字节、提示符后按序补发命令与提前敲的键、新会话命令不带 Ctrl+C、活会话立刻发且带 Ctrl+C、会话结束后重开新会话并关闭旧后端、新提示符后才送命令、旧后端迟到回调被丢弃、`restart` 与键盘触发重开）；预览机 39 张截图正常；`:desktop:assembleRelease` 通过，产物 versionCode 16 / 1.15 / `debuggable=0` / 同签名 `9a3c4075…07252c`。
- **版本与产物**：桌面升到 **1.15**（versionCode 16），`dist/auraasl-desktop-1.15.apk` 1179026 字节，SHA-256 `9172429ec05651f6b49c5e9ec0378954aed46b0bf81a9b0621450a32c1c30565`，可直接覆盖 1.14；核心 1.35、终端 1.34、独立浏览器 1.1 未变。
- **使用提示**：装好 1.15 后回「文件 → 共享文件夹 → Download」点 `code_…_arm64.deb` → 主按钮「用终端安装（apt install -y）」，这次终端会等提示符出来再自动敲入安装命令，apt 输出可直接在窗口里看；缺依赖就再执行 `apt -f install -y`。如果会话又结束，敲任意键或重新点一次安装都会自动开新会话重试。
- **当前边界**：无真机环境——提示符等待与自动重开的实机时序需确认；若 apt 因无网络 / 代理拉不到依赖，终端会打印 `Failed to fetch` / `Temporary failure resolving`，把输出截图发我。

## 1.50 — 2026-12-31（图形化 · 修复 .deb「打开方式」选项不显示 + 增加安装包架构检测：桌面 1.14）

**修两个问题：① 真机上「打开方式」弹窗只显示标题 / 文件名 / 取消，两个选项根本没渲染（部分 ROM 的 `AlertDialog` + `setItems` 不可靠），所以既点不到「用终端安装」也点不到「文本编辑器」；② 从 VS Code 官网下到的是 `code_…_amd64.deb`（x86_64），而手机 rootfs 是 arm64，`apt install` 必然报架构不匹配——现在打开就提示并引导下载 arm64 版。**

- **自绘弹窗（`DesktopView`）**：去掉系统 `AlertDialog`，改为在桌面 Canvas 上自绘深色圆角弹窗（标题「打开方式」/ 文件名 + 体积 / 路径 / 架构提示 + 竖排按钮，主按钮橙色）；点按钮执行，点弹窗外遮罩或按返回键关闭，长路径按 `/` 折行；命中测试走 `beginGesture` 最顶层的 `G_DEB_ITEM` / `G_DEB_BG`。
- **架构检测（新增 `DebPackage.java`）**：`archFromName` 取文件名最后一个下划线后的架构词（`code_1.151.1-1797643246_amd64.deb` → amd64、`_arm64` → arm64、`_all` 架构无关），`hostArch()` 把 `os.arch`（真机 `aarch64`）归一为 `arm64`，`isForeign` 判断不兼容；未知架构不拦截。
- **不兼容时的引导**：弹窗橙色提示「安装包架构：amd64，当前系统：arm64；两者不兼容，直接安装会失败（需要 arm64 版本）」；已知软件（VS Code `code_*.deb` / `code-insiders_*.deb`）提供主按钮「用浏览器下载 arm64 版」，点它用桌面内嵌浏览器直接打开官方 arm64 直链 `https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64`（下载仍进共享文件夹 `/mnt/phone/Download`，下完再回「文件」点它就能装）；未知软件则提供「仍在终端尝试安装」留后路。
- **浏览器接口**：`DesktopBrowser` 新增 `openUrl(String)`；`EmbeddedBrowserController` 先记下待打开网址，等窗口（含代理就绪后的异步创建）建好再交给 `BrowserWindow.openUrl`——只有起始页时复用该标签，否则新建标签。
- **验证**：`DesktopCoreTest` 新增 16 项（amd64/arm64/all 解析、`.part` 不算、`x86_64→amd64` / `aarch64→arm64`、`isForeign` 四种组合、VS Code arm64 地址、体积格式化、伪装 arm64 宿主流程全部通过）；预览机新增 4 张截图（`36-shared-download` / `37-deb-open-compatible` / `38-deb-dialog-dismissed` / `39-deb-open-foreign`，共 39 张）核对弹窗排版、长路径折行、点击遮罩关闭；`:desktop:assembleRelease` 通过，产物 versionCode 15 / 1.14 / `debuggable=0` / 同签名 `9a3c4075…07252c`。
- **版本与产物**：桌面升到 **1.14**（versionCode 15），`dist/auraasl-desktop-1.14.apk` 1177742 字节，SHA-256 `c520078dd990bd31eb7954f1bf7ce25dd8025f3fd3947d0bfbdafc60875faf2d`，可直接覆盖 1.13；核心 1.35、终端 1.34、独立浏览器 1.1 未变。
- **使用提示**：VS Code 官网默认给 x64 的 `.deb`，arm64 请用弹窗里的「用浏览器下载 arm64 版」或手动选 Arm64；安装输出在终端窗口里可看，缺依赖时 `apt -f install -y`。
- **当前边界**：无真机环境——自绘弹窗与「下载 arm64 版」跳转需实机确认；架构只从文件名判断（正常 Debian 包名都带架构）；不会自动卸载已下的 amd64 包（可自行删除或留着）。

## 1.49 — 2026-12-31（图形化 · 文件管理器 .deb 打开方式：桌面 1.13 支持终端安装）

**桌面「文件」应用里点 `.deb` 不再提示「文件太大，暂不打开」：改为弹出「打开方式」选择框——「用终端安装（apt install -y）」/「用文本编辑器打开」/「取消」。选安装会在桌面终端窗口里直接执行 `apt install -y '<路径>'`，安装输出、进度和缺少依赖的提示都能在终端里看到。**

- **打开方式选择**：`DeskWindows.openGuestFile` 识别 `.deb`（不区分大小写，`.deb.part` 不算）后调用宿主 `askOpenDeb`，`DesktopView` 用 `AlertDialog` 列出软件包名、大小与路径及两个选项；其他文件仍走文本编辑器（>512 KB 仍提示暂不打开，二进制文件仍提示无法用文本编辑器打开）。
- **终端安装**：`DeskWindows.installDeb` 打开（或复用）桌面终端窗口，先发 Ctrl+C 清掉可能残留的输入 / 前台进程，再写入 `apt install -y '<路径>'` 回车；路径用 shell 单引号转义（空格、中文、单引号都安全）；apt 会自动解析本地 deb 的依赖，缺依赖时可再 `apt -f install -y`。
- **验证**：`isDebFile`（`code_arm64.deb` / `x.DEB` 为真、`x.deb.part` 为假）与 `debInstallCommand`（`apt install -y '/mnt/phone/Download/code_arm64.deb'`，含空格与单引号路径转义正确）核对通过；预览机补 `AlertDialog` / `Formatter` / `android.R` 最小桩后 35 张截图正常生成；`:desktop:assembleRelease` 通过，产物 versionCode 14 / 1.13 / `debuggable=0` / 同签名。
- **版本与产物**：桌面升到 **1.13**（versionCode 14），`dist/auraasl-desktop-1.13.apk` 1174554 字节，SHA-256 `3921e54a715e4dea4510e003e61fdd712d1699ec6d441dd51e0b7cab7cc3525c`，同签名 `9a3c4075…07252c`，可直接覆盖 1.12；核心 1.35、终端 1.34、独立浏览器 1.1 未变。
- **当前边界**：无真机环境——选择框与终端自动执行需实机确认；对话框使用 Android Material 深色弹窗（与桌面 Canvas 风格略不同）；终端里若正在运行交互程序，先 Ctrl+C 会中断它；仅桌面「文件」应用里的 `.deb` 有此入口，安卓系统文件管理器不会调用桌面打开 `.deb`。

## 1.48 — 2026-12-31（图形化 · 内嵌浏览器下载：桌面 1.12 支持下载，文件进共享文件夹）

**桌面内嵌浏览器现在可以下载文件（1.12）：以前点网页上的下载按钮没有任何反应、不会保存任何文件（WebView 未注册 `DownloadListener`，也没有「下载到哪」这一步）；现在 http / https（含重定向）与 `data:` 链接都会真正下载，保存到手机「内部存储/AuraASL/Download」（Linux rootfs 里即 `/mnt/phone/Download`），可直接在终端里 `apt install /mnt/phone/Download/code_arm64.deb`。**

- **下载入口**：桌面每个标签 WebView 注册 `DownloadListener`，交给 `EmbeddedBrowserController.onDownload`；首次下载时申请存储权限（`WRITE_EXTERNAL_STORAGE`，targetSdk 28 走 legacy 外部存储），授权后写入共享文件夹（自动建 `AuraASL/Download`）；拒绝授权则回退到应用专属下载目录，提示里写明完整路径。
- **下载实现（`browser/src/main/java/com/AuraASL/browser/DownloadCore.java` 纯 Java + `BrowserDownload.java` Android 胶水）**：后台线程（`aura-download`）用 `HttpURLConnection` GET，带当前页 Cookie（`CookieManager.getCookie`）与桌面 UA；手动跟随最多 5 次重定向，文件名优先取最后一跳 `Content-Disposition`（支持 `filename*` RFC 5987 中文名）→ 其次 `DownloadListener` 给的 `Content-Disposition` → 最后 URL 路径末段；清洗非法字符 / 限长 120 / 重名自动加 ` (1)`；先写 `.part` 再改名，失败或非 200 删除残留；支持 `data:` URL（base64 / 明文）下载；`blob:` 链接目前提示不支持。
- **提示**：开始下载显示文件名与大小（已知时），完成后 Toast 显示「下载完成：文件名 → Linux /mnt/phone/Download/（手机 AuraASL/Download/）」；失败显示原因（如 HTTP 404 / 超时）。
- **测试**：新增 `tools/browsertest/.../DownloadHostTest.java`（41 项断言）：Content-Disposition `filename` / `filename*` 中文、URL 末段文件名、非法字符清洗、长度截断、重名序号、HTTP 下载内容逐字节比对 + Cookie / UA 透传 + 进度回调 + `.part` 清理、302 重定向按最后一跳命名、URL 兜底、监听器 Content-Disposition 兜底、404 报错不留文件、`data:` base64 / 明文 / 带建议文件名、`blob:` 拒绝；`BrowserHostTest` 62 项 / `ExtensionHostTest` 187 项维持通过；`:desktop:assembleRelease` 通过，产物校验 versionCode 13 / 1.12 / `debuggable=0` / 同签名、清单含 READ_EXTERNAL_STORAGE / WRITE_EXTERNAL_STORAGE 与 `requestLegacyExternalStorage=true`、dex 含 `DownloadCore` / `BrowserDownload`。
- **版本与产物**：桌面升到 **1.12**（versionCode 13），`dist/auraasl-desktop-1.12.apk` 1173382 字节，SHA-256 `15a5a0022bd00728b81f308e9d9ba20346f36ac2912f583bfc7c081a182b8207`，同签名 `9a3c4075…07252c`，可直接覆盖 1.11；核心 1.35、终端 1.34、独立浏览器 1.1 未变，无需重装。
- **当前边界**：无真机环境——宿主单测与构建通过，真机首次下载的存储权限弹窗、实际保存路径与 WebView `DownloadListener` 触发（含 VS Code 站点按钮）需实机确认；`blob:` 下载不支持；不做系统通知栏进度与断点续传；下载绕过本地代理直连（不套用规则改写）。

## 1.47 — 2026-12-31（图形化 · 内嵌浏览器网络修复：桌面 1.11 修本地代理超时 / `net::ERR_SOCKET_NOT_CONNECTED`）

**修复桌面内嵌浏览器偶尔长时间超时、或报 `net::ERR_SOCKET_NOT_CONNECTED` 的问题（如打开 `https://code.visualstudio.com/`）：问题出在本地代理转发的几个边界条件上，叠加移动网络的地址解析 / 连接波动后表现为时好时坏。**

- **CONNECT 隧道丢缓冲（核心原因，已用单测复现）**：`LocalProxy` 读 CONNECT 请求头用的是 `BufferedInputStream`，旧代码建立隧道后改为 `client.getInputStream()` 重新取流，已经读进缓冲的首段字节（例如 WebView 与 CONNECT 同包发来的数据 / TLS ClientHello）被直接丢掉 → 上游一直等后续数据、WebView 一直等响应，表现为**卡住直到超时**；对端随后断开时 Chromium 又可能报 `ERR_SOCKET_NOT_CONNECTED`。现在改为沿同一个带缓冲的 `clientIn` 继续转发（`pipe(clientIn, upOut)`），不丢任何已读字节。
- **域名只连第一个地址、死等 15 秒**：旧代码 `new InetSocketAddress(host, port)` 只取系统返回的第一个地址；手机网络下同一域名常同时有 A / AAAA，先拿到 IPv6 但 IPv6 路由不通时会卡满 15 秒才失败（页面超时），而 Chromium 直连会做 IPv4/IPv6 回退。新增 `connectUpstream` / `resolveAll`：DNS 解析放独立线程池并设 6 秒超时；结果 **IPv4 优先**，逐地址连接（单地址 5 秒、总预算 15 秒），某个地址失败立刻换下一个；HTTP 明文代理与 HTTPS CONNECT 共用这一套连接逻辑。
- **WebView 锁定旧代理 / 代理生效时机**：Android WebView 会锁定创建时的代理配置，旧代码在 `BrowserCore.start()` 的 `setProxyOverride` 回调之前就创建窗口和 WebView；桌面 Activity 被系统重建（旧本地代理端口已关闭）后，新 WebView 可能仍指向旧端口或未走代理，表现为页面直接报网络错误。`EmbeddedBrowserController.open()` 改为等 `core.whenProxyReady(...)` 回调后再创建 `BrowserWindow` 与 WebView；期间点收起 / 被外部窗口顶掉也不会再弹出。
- **直连兜底**：`ProxySetup` 的 `ProxyConfig` 增加 `.addDirect()`——本地代理端口万一不可用（如端口已关、代理还没起来）时 WebView 自动回退直连，不再所有页面一起失败；正常时仍优先走本地代理，规则改写照常生效。
- **两类报错的含义**：`net::ERR_SOCKET_NOT_CONNECTED` 是 Chromium 网络错误 -15（"socket is not connected"）——在一个已经关闭 / 断开的连接上读写，常见于代理 / 网络把连接断掉后 Chromium 仍复用连接池里的旧连接；"超时" 则是代理连接上游或解析域名超过等待时间。前者瞬时、刷新可能恢复，后者通常等 15 秒左右才失败。这次把本地代理侧能控制的丢数据、单地址死等、旧代理端口三个根因都修了；`code.visualstudio.com` 等海外站点本身在国内网络偶发丢包 / 连接重置时仍可能失败，重试即可。
- **测试**：`tools/browsertest/.../BrowserHostTest.java` 新增 2 项（共 62 项）：`connectPipelined` 把 CONNECT 与隧道内首个 GET 拼在一次 write 发送，验证不丢缓冲（**旧版 LocalProxy 实测在此超时失败**，新版通过）；`connectAndGetHost("localhost", …)` 覆盖多地址解析 + IPv4 优先连接。`ExtensionHostTest`（187 项）全部通过；`:desktop:assembleRelease` 通过，产物校验 versionCode 12 / 1.11 / `debuggable=0` / 同签名，dex 含 `aura-dns` 与 `addDirect`。
- **版本与产物**：桌面升到 **1.11**（versionCode 12），`dist/auraasl-desktop-1.11.apk` 1166566 字节，SHA-256 `72b500cc2940a999e638d71c34557fab0e18484f8c0a15b25d1fb647ad96a21a`，同签名 `9a3c4075…07252c`，可直接覆盖 1.10；核心 1.35、终端 1.34、独立浏览器 1.1 未变，无需重装（独立浏览器只作为安卓测试壳，本次修复只打在桌面内嵌浏览器里）。
- **当前边界**：无真机环境——宿主单测与构建通过，实际手机网络下 `code.visualstudio.com` 的加载表现、桌面 Activity 重建后重新打开浏览器是否正常需实机确认；`ERR_SOCKET_NOT_CONNECTED` 若由运营商 / 上游站点主动断开连接引起，本地代理无法完全避免，刷新或稍后重试即可；浏览器仍不支持下载、弹出新窗口，HTTPS 仅 GET/HEAD 改写。

## 1.46 — 2026-12-31（图形化 · 图形应用：核心 1.35 + 桌面 1.10 支持 X11 图形程序 / VS Code 桌面窗口）

**同版本号 1.35 重建修复**：首次发布的 1.35 误用 release 变体构建，真机上打开会话立即显示 `[AuraASL] execve 失败: errno=2 path=/usr/local/bin/auraasl-init` /「会话已结束」（与 1.31 预发行版同因：release 变体下首进程启动流程失败）。现改用与 1.0–1.34 一致的 debug 变体重新构建核心 1.35（功能代码不变，构建串 `12:03:11`），并修正 `build.sh` 的 release 分支让核心 / 终端始终走 debug 变体；已装过首版 1.35 的直接覆盖安装即可，rootfs 无需重装。

**需要图形桌面的 Linux 应用（VS Code、GIMP 等）现在可以在 AuraASL 桌面的一个窗口里直接运行：rootfs 里用 Xvfb 虚拟显示 + x11vnc 转发，核心自带静态 aarch64 桥 `aura-x11` 把 RFB 画面分块推给桌面的外部像素窗口、把桌面触控与分体键盘回传成 RFB 指针 / 键盘事件；启动脚本 `aura-gui <命令>` 一键拉起整套环境。显示服务新增 `PIXELRECT` 局部更新，桌面像素窗口改成可变位图就地改写并直接缩放绘制，不再整帧 base64 / 重建缩放位图。**

- **显示服务 `PIXELRECT`（核心 1.35）**：`DisplayBridge` 新增 `PIXELRECT <id> <x> <y> <w> <h> <base64(rgba)>`——只能对已用 `PIXELS` 建过帧的像素窗口做局部更新；校验坐标 / 尺寸 / 窗口归属 / 越界 / 长度（`w*h*4`）/ base64，单次最多 131072 像素（512 KB RGBA，远低于 Binder 事务上限），成功回 `OK`，失败回中文 `ERR`；`CREATE PIXELS` 时按连接记录像素尺寸（断线 / 关窗清理），跨连接的局部更新、文本窗口、已关闭窗口一律拒绝。`IAuraDisplay.aidl` 新增 `setPixelsRect(int id, int x, int y, int width, int height, in byte[] rgba)`，核心 / 桌面 / 终端三份 AIDL 同步。
- **桌面像素窗口（桌面 1.10）**：`DeskWindows` 像素窗口新增 `int[] clientPixels` 帧缓存，`setClientPixels` 改为创建可变 `Bitmap`（`createBitmap(w,h,ARGB_8888)` + `setPixels`，原 `createBitmap(colors,…)` 是不可变位图，局部写会失败）；`setClientPixelsRect` 只把 RGBA 块写进缓存对应矩形并 `Bitmap.setPixels(…, x, y, w, h)`，删除整张缩放位图缓存 `clientScaled`，绘制直接用 `drawBitmap(bitmap, srcRect, dstRect, null)` 让系统按目标矩形缩放——每次局部更新不再重建整帧位图。`DesktopDisplay` 覆写 `setPixelsRect` → `DesktopView.extSetPixelsRect`（post 到主线程）→ `DeskWindows.setClientPixelsRect`。
- **图形应用桥 `aura-x11`（核心 APK 自带静态 aarch64 可执行，`tools/aura-x11/aura-x11.c`）**：读 rootfs 里显示服务端口 → `HELLO` / `CREATE PIXELS <宽> <高> <标题>`；连接本机 `x11vnc` 的 RFB 3.8（无密码，仅 `127.0.0.1`），发 `SetPixelFormat`（32bpp / 24 depth / 小端 true-color，红 16 绿 8 蓝 0）与 `SetEncodings`（仅 Raw），请求增量 `FramebufferUpdate`，把 Raw 矩形按 256×256 分块转 RGBA 后用 `PIXELRECT` 推送（含首帧整屏）；反向读显示服务 `INPUT`：指针按下 / 移动 / 抬起与按钮掩码转 `PointerEvent`，单个字符按 Unicode keysym、键名（Enter / Backspace / Left…）按 X keysym、Ctrl+X / Shift+X / Alt+X 组合键拆成“修饰键按下 → 键 → 修饰键抬起”发 `KeyEvent`；收到桌面 `CLOSED` 或任一端断开即退出 0。不依赖 Android API，可在宿主 gcc 编译做协议测试。
- **启动脚本 `aura-gui`（`tools/aura-x11/aura-gui.sh`，安装到 `/usr/local/bin/aura-gui`）**：用法 `aura-gui [--size WxH] [--title 标题] [--scale N] [--no-install] <命令> [参数…]`，默认 1280×800（宽 240..2560、高 180..1600、总像素 ≤ 200 万）。首次运行检测 `Xvfb` / `x11vnc`，缺失时提示用 `apt-get install -y --no-install-recommends xvfb x11vnc x11-xkb-utils xkb-data x11-xserver-utils` 自动安装（`--no-install` 或非交互时只提示退出）；选空闲 X 显示号 20..59 与 VNC 端口 5901..5959（每个实例独立）；`setsid` 启动应用，对 `code / code-insiders / codium / cursor / electron / google-chrome / chromium` 等 Electron / Chromium 应用自动追加 `--no-sandbox --disable-gpu --disable-dev-shm-usage` 与 `--force-device-scale-factor=2`（`--scale` 可调，`1` 关闭缩放，Xvfb 下软件渲染）；窗口关闭（桥收到 `CLOSED`）或应用退出即结束应用进程组并清理 Xvfb / x11vnc；日志在 `/tmp/aura-gui-*`。
- **核心自动部署（1.35）**：`RootfsManager.ensureRuntimeFiles` 末尾调 `ensureGuiBridge()`，把 APK assets 里的 `aura-x11` 与 `aura-gui` 安装到 rootfs 的 `/usr/local/bin/`（带版本标记文件 `.aura-x11.ver` / `.aura-gui.ver`，内容版本 + SDK_INT 变化才覆盖，`chmod 0755`）。升级核心后启动核心 / 新建会话即自动就位，rootfs 无需重装。
- **使用方式**：在**桌面里的终端窗口**（桌面需保持在前台，显示服务才连着）运行例如 `cd ~ && aura-gui code .`；首个 `CREATE PIXELS` 像素窗口出现在桌面里，可拖动标题栏 / 最大化 / × 关闭，点按 = 鼠标左键，分体键盘字符与回车 / 退格 / 方向 / Ctrl 组合都会送进应用。VS Code 需自行在 rootfs 里安装 arm64 版（如从 `https://update.code.visualstudio.com/latest/linux-deb-arm64/stable` 下载 `.deb` 后 `apt install -y ./code.deb`，或配微软 apt 源），本版本不内置 VS Code。
- **版本与产物**：核心升到 **1.35**（versionCode 35），`dist/auraasl-core-1.35.apk` 约 1.01 MB（1056164 字节，debug 变体，assets 新增 `aura-x11` / `aura-gui`），SHA-256 `450bf154d2e2f05d183a1184d1b633d8983076ac0f981916d180d871021f2182`，构建串 `AuraASL/1.35 (built Dec 31 2026 12:03:11)`；桌面升到 **1.10**（versionCode 11），`dist/auraasl-desktop-1.10.apk` 约 1.2 MB，SHA-256 `824402553d92e61a6a20327442872d4c9b9a7004b73cc491bff0f81251f2be34`；同签名 `9a3c4075…07252c`，可直接覆盖 1.34 / 1.9。终端 1.34、独立浏览器 1.1 未变，无需重装。
- **测试**：`DisplayBridgeHostTest` 新增 12 项 `PIXELRECT` 用例（建帧后整块更新、应答与参数 `id|1,1|2x2|16`、越界 / 负坐标 / 长度不符 / 零尺寸 / 超 131072 像素、跨连接拒绝、已关闭窗口拒绝、文本窗口拒绝）；`tools/aura-x11/test_bridge.py` 用假显示服务 + 假 RFB 服务验证握手指令、256×256 分块、RGBA 颜色、指针 / 字符 / 键名 / Ctrl / Shift / Alt / 中文 keysym、`CLOSED` 退出；`tools/aura-x11/test_e2e_host.py` 在宿主用真实 Xvfb + x11vnc + `aura-gui` 脚本 + 桥 + ctypes 画的 X11 窗口跑通“画面像素到达、点击与按键被 X 收到、关窗后进程组清理”。`./gradlew :core:assembleDebug :desktop:assembleRelease` 通过（核心 AAR/APK 校验 `debuggable=1`、versionCode 35 / 1.35、四个 assets 与首版逐字节一致、同签名）；预览机重新编译运行，外部像素窗口预览图与 1.9 逐字节一致（渲染无回归）。
- **当前边界**：无真机环境——debug 变体核心构建、宿主协议单测、真实 Xvfb + x11vnc 端到端均已通过，但**在手机 rootfs 里 `apt` 装 Xvfb / x11vnc、启动 VS Code 的实际帧率与触控 / 分体键盘输入、Electron 在应用沙箱内的稳定性需实机验证**；需要先在 rootfs 里用 apt 安装 Xvfb / x11vnc（约数十 MB）；仅单指指针（无右键 / 滚轮映射），键盘走分体键盘（无系统输入法 / 无剪贴板共享 / 无声音）；软件渲染、无 GPU 加速，VS Code 默认 2 倍界面缩放可按 `--scale` 调；非 Electron 应用不会自动加参数；同时运行多个实例受显示号 20..59、VNC 端口 5901..5959 限制；桌面窗口关闭会结束应用，桌面退到后台时无法新建窗口。

## 1.45 — 2026-12-29（图形化 · 界面缩放：AuraASL 桌面 1.9 全桌面缩小一档，全局缩放 0.80）

**真机上整个桌面（顶栏、Dock、图标、窗口、文字、分体键盘、内嵌浏览器顶栏）比例偏大；1.9 起引入统一系数 `Ui.UI_SCALE = 0.80`：桌面实际界面密度 = 系统 density × 0.80，所有自绘 UI 仍按原来的 dp 设计稿计算，整体等比缩小约 20%。**

- **统一缩放入口**：`Ui` 新增 `UI_SCALE = 0.80f` 与 `Ui.scaledDensity(raw)`；只有三处读取系统密度的地方改为走它——`DesktopView` 的 `d`（顶栏 / Dock / 桌面图标 / 桌面窗口 / 概览 / 选词浮条 / 时钟字体 / 分体键盘全部由它派生）、`BrowserWindow` 的 `d`（内嵌浏览器顶栏、窗口圆角 / 阴影、窗口边界与最小尺寸）与 `EmbeddedBrowserController` 的 `d`（窗口边距 / 初始 740×… 尺寸 / 最小 320×190dp）。`DeskWindows`、`SplitKeyboard`、`KeyboardLayout`、`BrowserChromeLayout / Renderer`、`BrowserPreview` 都用传入的缩放后 `d` / `ui`，因此一处生效、全套跟随，无需逐个改常量。
- **哪些变小了**：顶栏高 40dp→32dp 基准（约 96px@3x）；Dock 宽 56dp→44.8dp、图标间距 46dp→36.8dp、地球仪等图标随之缩小；桌面图标与文字、窗口标题栏高与关闭按钮、终端 / 编辑器 / 文件网格字号与行高、分体键盘键帽（约 44×28dp → 35×22dp，面板高度同步变矮）、内嵌浏览器标签栏 / 工具栏 / 地址栏 / 按钮图标与起始页、外部像素 / 文本窗口、概览网格与选词浮条，全部按 0.80 等比缩小。
- **没变的**：内嵌浏览器的网页内容由真实 WebView 渲染，CSS 像素不乘本系数（电脑网页仍按 980px 排版缩进窗口）；独立浏览器 1.1、核心、终端版本与行为不变；桌面逻辑（点击 / 拖动 / 长按选词 / 滚轮 / 键盘锁存 / 窗口最大化等）全部沿用，命中矩形与绘制用同一个 `d` 同步缩放。
- **预览机与单测**：`tools/desktoppreview` 的 `PreviewMain` 传给 `Context` 的仍是系统原密度（3f / 2.75f 等），另用 `DesktopView.uiScale()` 算出界面密度 `d` 供自身坐标与断言使用，避免二次缩放；重渲染 `dist/desktop-preview/` 全部 35 张图并核对 01 桌面 / 02 终端 / 03 键盘 / 04 输入 / 08 概览 / 30 浏览器起始页 / 32 扩展管理 / 35 键盘+浏览器紧凑窗口：无重叠、无裁切。
- **版本与产物**：桌面升到 **1.9**（versionCode 10），`dist/auraasl-desktop-1.9.apk` 约 1.2 MB，SHA-256 `4f557c5d2421824157944c9796675ee9e13e76738162e5721e655b1c7f5629a1`，同签名 `9a3c4075…07252c` 可覆盖安装 1.8。
- **当前边界**：0.80 是按预览机观感定的，真机若仍偏大 / 偏小，只需改 `Ui.UI_SCALE` 一个常量后重构建；分体键盘键帽随之变小（约 35×22dp），若觉得打字太挤可单独让键盘不参与缩放（待反馈再调）；本次无真机，缩小后的实际观感与触控命中需实机确认。

## 1.44 — 2026-12-29（图形化 · 电脑网页：AuraASL 桌面 1.8 内嵌浏览器默认按电脑版网页加载）

**修正 1.7 内嵌浏览器默认显示手机网页的问题：WebView 默认 User-Agent 是手机版（`Linux; Android …; Mobile Safari`），站点因此返回手机页面；1.8 起每个标签改用桌面 Linux Chrome 的 UA（沿用内核实际的 Chrome 版本号），配合宽视口 + 整页缩放，并把 `navigator.userAgentData.mobile / platform` 切成桌面，默认看到的就是电脑网页。**

- **桌面 UA**：新增纯 Java 类 `BrowserDesktopMode`——`desktopUserAgent(defaultUa)` 用正则 `Chrome/([0-9]+(?:\.[0-9]+)*)` 从 `WebSettings.getDefaultUserAgent()` 取内核 Chrome 版本，拼成 `Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/<版本> Safari/537.36`（不含 `Android` / `Mobile` / `wv` 标记）；默认 UA 为空、没有 `Chrome/` 或版本号为空时回退 `120.0.0.0`。`BrowserWindow.webSettings()` 在创建每个标签 WebView 时调用 `setUserAgentString(desktopUa())`，隐藏的扩展后台 WebView 也同步设置，保证扩展后台发出的请求与标签一致。
- **桌面视口**：标签 WebView 保持 `setUseWideViewPort(true)` + `setLoadWithOverviewMode(true)` + 缩放开关：桌面 UA 下没有 viewport meta 的站点按约 980px 电脑版宽度排版，再由概览模式等比缩进桌面窗口（窗口窄时整页可见，双指可放大）；响应式站点按设备宽度给出桌面布局。
- **客户端提示修正**：标签 WebView 创建后用 `WebViewCompat.addDocumentStartJavaScript(web, DESKTOP_JS, {"*"})` 在文档开始前注入小脚本，把 `navigator.userAgentData.mobile` 固定为 `false`、`platform` 固定为 `Linux x86_64`（不支持该特性时静默跳过），防止个别站点不看 UA 而靠 UA-CH / JS 仍判成手机；`navigator.userAgent` 随 `setUserAgentString` 已自动是桌面版。注入失败不影响页面加载。
- **范围**：只改桌面内嵌浏览器窗口；独立浏览器 1.1（安卓独立 UI 测试壳）仍用手机 UA（`BrowserActivity` 未改），核心 / 终端 / 浏览器版本不变。
- **版本与产物**：桌面升到 **1.8**（versionCode 9），`dist/auraasl-desktop-1.8.apk` 约 1.2 MB，SHA-256 `a84fa4eccd38dbfb6fe39372c8c9b466ca96e6950d1a6e3aa5d612b9e799ce79`，同签名 `9a3c4075…07252c` 可覆盖安装 1.7；顶栏与窗口交互未变，`dist/desktop-preview/` 35 张预览图无需重出。
- **测试**：`DesktopCoreTest` 追加 8 项桌面 UA 断言（Android 手机 UA → `X11; Linux x86_64` 头且保留 `Chrome/131.0.6778.39`、无 `Mobile` / `Android` / `wv`、空 UA 回退 120、无 Chrome 版本回退、`Chrome/` 空版本回退、桌面 JS 含 `userAgentData` / `mobile`）；`./gradlew :desktop:assembleRelease` 通过。
- **当前边界**：仍无真机，桌面 UA / 视口 / 注入脚本是否让常见站点（Bing、GitHub、B 站、百度等）稳定返回电脑版需在真机上看一眼；个别站点若在前端读 `maxTouchPoints` 或做 App 引导，仍可能给出带移动元素的自适应页；独立浏览器仍为手机网页。

## 1.43 — 2026-12-27（图形化 · 内嵌浏览器：AuraASL 桌面 1.7 把浏览器做成桌面里的 Chrome 风格窗口）

**浏览器不再跳出桌面去拉起独立 APK：桌面里新增一个与终端 / 文件同级的窗口，外壳是自绘的仿 Chrome 深色界面（标签栏、后退 / 前进 / 刷新、圆角地址栏、扩展、菜单、最小化 / 最大化 / 关闭），页面区是真实 Android WebView；本地代理改写与扩展兼容层内核由新增的 `browserlib` 模块与独立浏览器 APK 共用，桌面 APK 自带、约 1.2 MB。分体键盘展开时窗口自动压到键盘上方并切紧凑顶栏，键盘可直接编辑地址栏或向网页当前输入框打字。**

- **共享内核 `BrowserCore` + 新模块 `browserlib`**：`browser/src/main/java/.../BrowserCore.java` 抽出独立浏览器原来放在 `BrowserApp` 里的运行时——规则加载（回退 `default_rules.txt`）、`LocalProxy` 启动、`ProxySetup` 用 `ProxyController` 挂载本地代理、`ExtensionRuntime` / 扩展资源分发、规则读写（`reloadRules / saveRules / resetRules`）、`statusText()`、`attachExtensions(web, background)`、`shutdown()`；`BrowserApp` 变成只持有并启动 `core()` 的壳，`BrowserActivity / RulesActivity / ExtensionsActivity / BrowserWebViewClient` 全部改用它，独立浏览器 1.1 功能不变。新增 Android library 模块 `:browserlib`（`settings.gradle.kts` 注册，排在 `:browser` 前），`sourceSets` 直接复用 `browser/src/main/java` 与 `assets`，对外 `api("androidx.webkit:webkit:1.16.0")`；`desktop` 依赖 `implementation(project(":browserlib"))`，桌面 APK 从此自带代理 / 规则引擎 / 扩展兼容层资源，不再依赖外部 `com.AuraASL.browser` 包（`AndroidManifest.xml` 移除对它的 `<queries>`，补 `INTERNET` / `ACCESS_NETWORK_STATE` 与明文 `usesCleartextTraffic`）。
- **窗口怎么叠在 Canvas 桌面上**：`DesktopActivity` 根布局改为 `FrameLayout`：底层仍是自绘的 `DesktopView`，上层按需添加真实 View `BrowserWindow`（`FrameLayout`：顶部自绘 `BrowserChromeView` + 内容区真实 `WebView`）；`EmbeddedBrowserController` 实现 `DesktopBrowser` 与 `BrowserWindow.Host`，负责创建 / 打开 / 隐藏 / 销毁、`ACTION_OPEN_DOCUMENT` 选扩展包并回传（上限 32 MB，后台线程读流）、Toast、向桌面要键盘；`DesktopView` 新增 `setBrowser() / openBrowser()` 与 `topBarHeightPx() / dockRightPx() / keyboardOpen() / keyboardTopPx() / ensureKeyboard()`，浏览器窗口边界 = 顶栏下方 + Dock 右侧到屏幕右 / 下边留 8dp。
- **Chrome 风格顶栏（纯 Java 几何 + 自绘 + 触摸）**：`BrowserChromeLayout` 计算标签栏（普通 34dp / 紧凑 27dp）与工具栏（40dp / 35dp）以及所有命中矩形——最多 6 个标签（标签宽自适应，上限 172dp，太挤可缩到 26dp）、标签上的关闭 `×`、`+` 新建、窗口三键（最小化 / 最大化还原 / 关闭）、后退 / 前进 / 刷新（加载中变停止）、地址栏、拼图扩展按钮、`⋮` 菜单与 5 个下拉项（新建标签页 / 主页 / 扩展管理 / 规则编辑 / 关闭窗口）；`BrowserChromeRenderer` 按深色 Chrome 配色绘制：站点首字母色块 + 标题（超长省略）、当前标签浅色底、地址栏锁形图标与占位「搜索或输入网址」、编辑态蓝色描边 / 全选高亮 / 光标、扩展按钮蓝点（有启用扩展时）、加载进度条；`BrowserChromeView` 处理触摸：点按命中、按住标签移动超过 10dp 或拖顶栏空白即拖动窗口（回调总位移给 `BrowserWindow.moveWindowBy`）。
- **多标签与导航 `BrowserWindow`**：每个标签一个独立 `WebView`（JS / DOM Storage / 宽视口 / 缩放 / 媒体手势 / 安全浏览；`BrowserWebViewClient` 子类接管内置页与协议校验，非 `http/https/about/data/blob/javascript` 协议提示不支持）；切标签时旧标签 `onPause` + 隐藏、新标签显示 + `onResume`，同步扩展的当前标签并收起地址编辑 / 菜单；关闭最后一个标签即关窗；首次打开显示内置起始页（`https://aura-start.invalid/`，Aura logo、搜索框、Bing / example.com / httpbin / 扩展管理 / 规则编辑 5 个快捷块）；隐藏的 1×1 后台 `WebView` 承载扩展后台页（`ExtensionRuntime.BG_URL`）。标签标题来自 `onReceivedTitle`，加载进度来自 `onProgressChanged`。
- **地址栏 + 分体键盘**：点地址栏进入编辑态（全选当前 URL，请求桌面**自动展开分体键盘**，不弹系统输入法）；`DesktopView` 在浏览器可见时把 `SplitKeyboard.Sink` 的 `onChar / onFunction` 优先交给 `browser.handleChar / handleFunction`：编辑态下字符插入（含 `·` 等映射）、退格 / 删除 / 左右 / Home / End / 空格 / 回车 / Esc，`Ctrl+A / C / X / V` 全选 / 复制 / 剪切 / 粘贴（系统剪贴板），`Ctrl+L` 聚焦地址栏、`Ctrl+R` 刷新、`Ctrl+T` 新标签、`Ctrl+W` 关标签；回车用 `BrowserUrl.normalize()` 归一化——空忽略、`http(s)://` 与 `about:` / `aura-start:` / `https://aura.internal` 保持、含空格或不含点号转 `https://cn.bing.com/search?q=…`（参数转义）、其余补 `https://`；提交后收起地址编辑并收起键盘。
- **分体键盘直接给网页打字**：点网页时让 `WebView` 不弹系统输入法（触摸即收起地址编辑，获焦后立即隐藏 IME），之后键盘字符经 `evaluateJavascript` 注入 `document.activeElement`：派发可取消 `keydown`、用原生 setter 改 `input / textarea` 值并 `setSelectionRange`、派发 `InputEvent('input', {inputType:'insertText', data})`、`keyup`；`contentEditable` 用 `execCommand('insertText')`；功能键映射 Backspace / Delete / Enter（`<input>` 自动提交表单、`<textarea>` 换行）/ Tab（表单下一个焦点）/ Esc（失焦）/ 方向键（编辑态移动光标，否则页面滚动）/ Home / End（行首尾或滚到顶底）/ PageUp / PageDown（约 82% 视口）。
- **键盘让位与窗口管理**：键盘展开时 `DesktopView` 调 `browser.fitAboveKeyboard(true)` → `BrowserWindow.setKeyboardOpen(true, panelTop)`：首次记住 `preFitRect`，窗口贴到面板顶部上方 4dp 并强制切紧凑顶栏（`compactForced`），收起恢复原矩形（最大化状态恢复铺满），重复调用只更新；适配态禁止拖动与最大化；展开下拉菜单前若处于强制紧凑会先请桌面收起键盘恢复窗口，避免菜单被窗口下沿裁掉。`DesktopView` 的 `onSizeChanged` 同步通知 `onDesktopResized` 重算边界；窗口自身支持 `normalizeRect`（最小 240×90dp、夹在边界内）、拖动（最大化时先从手指处缩回普通尺寸再跟随）、最大化 / 还原、最小化到 Dock（`hide()`，窗口与内核保留，地球仪图标亮橙色运行点）、关闭（销毁所有标签 WebView、后台页、停本地代理）。
- **桌面联动**：点被浏览器压住的 Canvas 窗口 / 标题栏 / 桌面图标、打开概览、创建外部窗口时先隐藏浏览器；Dock / 概览点浏览器调 `openBrowser()`，再次点按隐藏的浏览器会重新显示；返回键顺序：概览 → 选区 → 键盘 → 浏览器（先关菜单 → 退地址编辑 → 网页后退，都没有才隐藏窗口）→ 文件窗口上一级 → 最上层窗口；退出桌面时 `destroy()` 释放内核。
- **内置页面 `https://aura.internal`**：`BrowserInternalPages` 生成与原独立 Activity 等价的页面——`/extensions` 扩展管理（选择扩展包 / 安装示例扩展 / 每个扩展的启用开关 / 卸载（带 confirm）/ 版本 / MV / ID / 内容脚本数 / 后台 / DNR / 权限，顶部提示）；`/rules` 规则编辑（textarea 预填当前规则、保存即热更新、语法错误中文提示、恢复默认、下方状态文本含代理与扩展状态）；`/confirm-install` 安装确认（列出名称、版本、ID、权限后再安装）；`/action?op=install|sample|toggle|remove|confirmInstall|saveRules|resetRules` 由 `BrowserWindow.shouldOverrideUrlLoading` 拦截处理；`/action` 在 `shouldInterceptRequest` 放行给导航层，其余 `aura.internal` 请求直接返回生成内容，不走网络。
- **版本与产物**：桌面升到 **1.7**（versionCode 8），`dist/auraasl-desktop-1.7.apk` 约 1.2 MB（含 `default_rules.txt`、`ext_runner.js`、`ext_shim.js`），SHA-256 `c94549661e00860c754faccc169ba72ab98e8be92cc1770cc5b35762ed883d95`，同签名 `9a3c4075…07252c` 可覆盖安装 1.6；核心 / 终端 / 浏览器版本不变（独立浏览器 1.1 也无需重装，仅作为安卓独立 UI 测试壳保留）。
- **测试与预览**：`DesktopCoreTest` 追加内嵌浏览器用例——`BrowserUrl.normalize` 7 项（自动补 https、保留 http / 内部页、空格与无点号转搜索、空返回 null、参数转义）+ `BrowserChromeLayout` 在 360 / 420 / 700 / 1000dp 宽 × 1 / 2 / 4 / 6 标签 × 普通 / 紧凑下：总高正确、标签在栏内互不重叠、`+` 在窗口三键左且不压标签、三窗口键不重叠且在窗内、导航三键不重叠、地址栏在刷新与扩展之间且宽 > 60dp、扩展 / 菜单不压地址栏、5 个菜单项在窗内不重叠、各类命中准确、紧凑顶栏比普通矮 8dp 以上；`./gradlew :desktop:assembleRelease` 通过。`tools/desktoppreview` 新增 `BrowserPreview`（复用真实 `BrowserChromeLayout / BrowserChromeRenderer` 先画顶栏，页面区用模拟绘制）输出 6 张新图：`30-browser-start`（起始页）、`31-browser-example`（两个标签 + 示例扩展徽标）、`32-browser-extensions`（扩展管理）、`33-browser-rules`（规则编辑）、`34-browser-address`（地址栏编辑态）、`35-browser-keyboard`（键盘展开时窗口贴合键盘上方 + 紧凑顶栏），`dist/desktop-preview/` 共 35 张。
- **当前边界**：无真机环境——release 编译、宿主 JVM 单测与预览机渲染已通过，但**分体键盘向网页注入输入、地址栏编辑、多标签切换、扩展安装与本地代理改写是否在真机 WebView 上全部生效需实机验证**；WebView 是真实 View，桌面截屏 / 预览工具只能画顶栏与模拟页面，截不到网页本身；不支持弹出新窗口（未开启多窗口支持，`target=_blank` 可能无响应）与下载；HTTPS 仍只改写 GET/HEAD（不启用 MITM）；扩展兼容层仍为 1.1 的同一子集（popup / options 仅当页面、`scripting` / `tabs.sendMessage` / 阻塞式 `webRequest` / 动态规则未实现）；内置页 `aura.internal` 仅浏览器窗口内部可达。

## 1.42 — 2026-12-27（图形化 · 浏览器接入：AuraASL 桌面 1.6 的 Dock / 概览可直接打开浏览器）

**把 1.41 的 AuraASL 浏览器接进桌面：Dock 新增第 6 个应用「浏览器」（手绘地球仪图标），点按即启动独立浏览器 APK，未安装时给出中文提示；概览页应用网格也扩为 6 个。**

- **Dock / 概览入口**：`DeskWindows` 新增 `APP_BROWSER = 6` 与 `APP_COUNT = 6`，`NAMES` 追加「浏览器」；`DesktopView` 把 Dock 应用数从 5 增到 6（网格按钮下标顺延），Dock 高度随 `dockPitch` 自适应仍在顶栏与屏幕底部之间；概览页应用网格由 5 列改为 6 列自动居中（`overviewIconAt` 命中同步），点击浏览器图标与点击 Dock 图标走同一入口。
- **启动与安装检测**：`DesktopView.launchBrowser()` 用显式组件 `com.AuraASL.browser / com.AuraASL.browser.BrowserActivity`（`ACTION_MAIN` + `CATEGORY_LAUNCHER` + `FLAG_ACTIVITY_NEW_TASK`）启动浏览器，按返回键回到桌面；每秒 `refreshBrowserInstalled()` 用 `PackageManager.resolveActivity` 检测是否安装——已安装时 Dock 浏览器图标显示橙色运行点，未安装时点按提示「未安装 AuraASL 浏览器，请先安装 auraasl-browser-1.1.apk」。`AndroidManifest.xml` 的 `<queries>` 增加 `com.AuraASL.browser`（Android 11+ 包可见性）。
- **图标**：`Icons.browser()` 用 Canvas 手绘蓝色地球仪（圆形海洋 + 高光 + 白色球面轮廓 / 经线椭圆 / 上下纬线弧），不引入位图资源，任意尺寸清晰。
- **版本与产物**：桌面升到 **1.6**（versionCode 7，`com.AuraASL.desktop`），`dist/auraasl-desktop-1.6.apk` 约 82 KB，同签名 `9a3c4075…07252c` 可覆盖安装 1.5；核心 / 终端 / 浏览器版本不变（无需重装）。`dist/desktop-preview/` 29 张预览图重新生成（Dock 多了浏览器图标、概览为 6 列）。
- **测试**：`DesktopCoreTest` 通过；`tools/desktoppreview` 预览桩补充 `Intent / Context.startActivity / PackageManager.resolveActivity / Path.addOval`，渲染 01 桌面与 08 概览确认 6 图标一列排布不越界、文字不重叠；`:desktop:assembleRelease` 构建通过。
- **当前边界**：本步是「桌面入口 + 拉起独立浏览器」，浏览器仍以独立 Activity 全屏运行（有自己的地址栏与系统输入法），不是画在桌面 Canvas 里的窗口；后续若要做成桌面内窗口，需要把 WebView 作为真实 View 叠在桌面窗口区域并接管分体键盘输入。

## 1.41 — 2026-12-27（浏览器 · 第二步：AuraASL 浏览器 1.1 扩展兼容层，支持安装 Chrome / Firefox 扩展包）

**独立浏览器内置 WebExtensions 兼容层：可安装 `.zip / .crx / .xpi` 扩展包，在隔离世界注入内容脚本、隐藏后台 WebView 承载 background / service_worker，提供 `chrome.*` 基础 API 桥接，并把扩展的 `declarativeNetRequest` 规则接入本地代理与 HTTPS 拦截，与内置文本规则一起生效。**

- **扩展包解析与安全校验 `ExtensionPackage`（纯 Java）**：支持 ZIP / XPI 与 CRX2 / CRX3（自动跳过 CRX 头定位 ZIP）；限制条目数 4000、单文件 8 MB、解压总量 48 MB；拒绝 `..`、绝对路径等不安全条目；自动剥掉包内多余的单层目录；读取 `manifest.json` 与 `_locales/<default_locale>/messages.json`（`__MSG_key__` 本地化，键名不区分大小写）。
- **Manifest 解析 `ExtensionManifest`（MV2 / MV3 子集）**：`name / version / description / permissions / optional_permissions / host_permissions`（`permissions` 里的主机匹配也归入主机权限）；`content_scripts`（`matches / exclude_matches / js / css / run_at`（document_start / end / idle）/ `all_frames`）；`background`（MV2 `scripts / page`、MV3 `service_worker`、`type: module` 识别）；`action / browser_action / page_action`；`options_ui / options_page`；`declarative_net_request.rule_resources`；`web_accessible_resources`（MV2 字符串数组 / MV3 对象数组）；按 `key` 或名称计算稳定的 Chrome 风格 32 位扩展 ID。
- **本地扩展存储 `ExtensionStore`**：安装到应用私有目录 `extensions/<id>/`（先写临时目录再替换，避免半装状态）；记录启用状态、安装时间、来源文件名；支持列表、查找、启用 / 停用、卸载（递归删除）、按扩展读写的 `storage` 数据；启动时容错加载，损坏的扩展单条跳过不拖垮其他扩展。
- **DNR 网络规则引擎 `ExtensionNetwork`（纯 Java）**：解析静态规则文件（支持 `[ {...}, {...} ]` 数组与 `{"rules":[...]}` 包装）；动作 `block / allow / allowAllRequests / redirect`（`url`、`extensionPath`、`regexSubstitution`）/ `modifyHeaders`（`requestHeaders / responseHeaders` 的 `set / append / remove`）；条件 `urlFilter`（`*` 通配、`|` 开头结尾锚定、`||` 域名锚定、`^` 分隔符）、`regexFilter`、`requestDomains / excludedRequestDomains`、`initiatorDomains / excludedInitiatorDomains`、`domainType`（firstParty / thirdParty）、`resourceTypes / excludedResourceTypes`、`requestMethods / excludedRequestMethods`、`priority`；allow 优先于 block，高优先级改写低优先级，规则按扩展聚合，跨扩展时按优先级与顺序合并请求 / 响应头操作与重定向；`isRegexSupported` 校验非法正则，忽略 `tabIds` / `queryTransform` / `upgradeScheme` 等暂不支持字段。
- **接入本地代理与 HTTPS 拦截**：`LocalProxy` 的明文 HTTP 与 CONNECT 主机拦截在原有文本规则之前先过扩展 DNR（扩展 `block` → 403、`redirect` → 302 Location、`extensionPath` 映射为 `https://aura-extension.invalid/<扩展ID>/<路径>`），`modifyHeaders` 合并到请求 / 响应头；`BrowserWebViewClient` 的 HTTPS GET/HEAD 重发同样应用扩展的 DNR，并把扩展重定向 / 状态码 / 响应头改写带回。内容脚本注入、`web_accessible_resources` 与扩展页面通过 `ExtensionResourceHandler` 在虚拟域名 `aura-extension.invalid` 提供（仅已启用扩展、校验路径不越界、按扩展声明决定是否对外开放），`ExtensionRuntime` 在每页 `document_start` 组装注入包。
- **隔离世界 JS shim `assets/ext_shim.js` + `assets/ext_runner.js`**：内容脚本运行在每扩展独立的隔离世界（AndroidX WebKit 1.16.0 `addWebMessageListener` + `addJavaScriptOnEvent` / `WebViewCompat` 隔离世界注入），通过原生 `auraNative` 桥对象请求，扩展代码接触不到桥本身；`ext_runner.js` 负责 API 请求 / 回复、`eval` 执行下发脚本、消息投递与事件派发。
  - `chrome.runtime`：`id / getURL / getManifest / lastError / sendMessage / onMessage / onInstalled / onStartup`（同时把 `browser.*` 指到同一对象，Firefox 风格 Promise 与 Chrome 风格回调都接受：不传回调返回 Promise，传回调走 `lastError`）。
  - `chrome.storage.local / sync`：`get`（`null` / 字符串 / 数组 / 带默认值的对象）、`set`、`remove`、`clear`、`onChanged`（返回 `oldValue / newValue` 变更集）；数据由原生 `ExtensionStorage` 按扩展持久化。
  - `chrome.tabs`：`query`（当前活动标签）、`get`、`create`、`update`（仅单个前台标签，`tabs.create / update` 打开 `http(s)` 或扩展页面）；`tabs.sendMessage` 暂不支持并返回明确错误。
  - `chrome.action / browserAction`：`setBadgeText / setTitle / setBadgeBackgroundColor` 原生记录（扩展管理页可查）；`runtime.openOptionsPage`、`runtime.getPlatformInfo` 可用。
  - `chrome.i18n`：`getMessage(name, substitutions)` 读取 `_locales` 默认语言消息并替换 `$1..$n`，`getUILanguage / getAcceptLanguages` 返回中文环境；`chrome.permissions` 提供 `contains / request / remove`（`request` 一律拒绝，不动态提权）。
  - 未实现的 API 返回明确中文错误（`不支持的 API：xxx（AuraASL 扩展兼容层 1.1）` / `scripting.* 暂不支持（AuraASL 1.1）`），不会静默挂起；`chrome.browserAction` 为 `action` 的 MV2 别名。
- **扩展管理页 `ExtensionsActivity`（浏览器工具栏「扩展」进入）**：系统文件选择器选 `.zip / .crx / .xpi`（单包上限 32 MB），安装前弹窗列出扩展名、版本、权限与主机范围并提示「扩展会在隔离世界运行、按 DNR 改写网络请求，请只安装可信来源」；列表显示启用开关、版本、权限摘要、DNR 规则数与注入 / API 调用计数；支持停用 / 启用、卸载；一键「安装示例扩展」；同时显示当前代理与隔离注入能力状态。
- **内置示例扩展 `SampleExtension`（MV3）**：`rules.json` 对 `https://example.com/*` 的主文档 `modifyHeaders` 加 `X-Aura-Sample: 1`，`content.js` 在页面右下角显示「AuraASL 示例扩展已注入 · 后台回复 pong」徽标（向 `background` 的 `serviceWorker` 发消息收回复），用于验证「内容脚本 + 隔离世界 + 后台消息 + DNR」全链路。
- **浏览器界面接入**：`BrowserActivity` 在工具栏新增「扩展」入口；同时挂载主 WebView 的隔离世界桥、隐藏后台 WebView（`aura-extension.invalid/_bg`，承载所有扩展的 serviceWorker / 后台页消息）与 `ExtensionResourceHandler`；页面加载 / 标题变化同步活动标签给 `tabs` API；扩展配置版本变化后回到前台自动重挂并提示「扩展配置已更新，刷新当前页后生效」；退出时清理。
- **依赖与版本**：浏览器升到 **1.1**（versionCode 2），`androidx.webkit:webkit` 由 1.12.1 升到 **1.16.0**（隔离世界注入与消息桥需要），`AndroidManifest.xml` 新增 `ExtensionsActivity`；`dist/auraasl-browser-1.1.apk` 约 1.1 MB，同签名 `9a3c4075…07252c`，可覆盖安装 1.0。
- **测试**：新增 `tools/browsertest/src/com/AuraASL/browser/ExtensionHostTest.java`（已接入 `build.sh`）：`MiniJson` 解析 / 序列化、manifest MV2 / MV3 字段与本地化、扩展 ID 稳定计算、ZIP 打包解析 / CRX 头 / 路径穿越拒绝 / 超大条目拒绝、扩展存储安装 / 停用 / 启用 / 卸载 / 持久化、`storage` 助手（get/set/remove/clear/diff 旧值新值）、DNR 全条件与动作（urlFilter 通配 / 锚定 / 域名锚定 / 正则 / 域 / 资源类型 / 方法 / 优先级 / allow 优先 / 跨扩展合并 / 非法正则）、示例扩展全链路、`LocalProxy` 联合 DNR（改请求头 / 响应头 / block / redirect / extensionPath 重定向）；`ExtensionHostTest OK (187 checks)`。另保留 `BrowserHostTest`（58 项断言）全部通过；`./gradlew :browser:assembleRelease` 通过并产出 1.1 APK。
- **当前边界**：扩展页（`popup / options`）暂不作为可交互页面打开、`scripting` / `tabs.sendMessage` / `webRequest` 阻塞式 API / `permissions.request` 动态提权未实现；MV3 Service Worker 以隐藏后台页承载、无独立生命周期与休眠唤醒；`declarativeNetRequest` 不支持动态规则与 `queryTransform / upgradeScheme / tabIds`；HTTPS 改写仍只覆盖 GET/HEAD（不启用 MITM）。

## 1.40 — 2026-12-27（浏览器 · 第一步：独立 AuraASL 浏览器 1.0，本地代理 + WebView 响应拦截）

**新增独立应用「AuraASL 浏览器」（`com.AuraASL.browser`）：系统 WebView + 进程内本地代理双管齐下——明文 HTTP 改请求头 / 响应头 / 状态码 / 正文，HTTPS GET/HEAD 由 WebView 拦截按正常证书校验重发后改写返回内容；启动时自动把 WebView 指到 `127.0.0.1` 随机端口，规则可在应用内编辑并立即生效。**

- **新模块 `browser/`（独立 APK，包名 `com.AuraASL.browser`，minSdk 26，targetSdk 28，同签名可与其他 AuraASL 应用并列安装）**：依赖 `androidx.webkit:webkit:1.12.1`（首次启用 AndroidX，`gradle.properties` 开启 `android.useAndroidX=true`，`settings.gradle.kts` 加入 `:browser`）；地址栏 / 前进后退 / 刷新 / 规则页 + 全屏 WebView，支持 `http(s)` 外部 Intent 打开链接、搜索词自动走 Bing、深色界面。
- **规则引擎 `RuleEngine`（纯 Java，宿主机可单测）**：可读文本规则
  ```
  rule 名称
    match *://example.com/*        # 通配符，* 匹配任意字符，不区分大小写
    request X-Aura = 1            # 改写请求头，值留空删除
    response X-Aura-Resp = 1      # 改写响应头，值留空删除
    replace 查找 => 替换           # 文本响应正文替换（支持 \n \t \\）
    status 404                    # 改写状态码
    block                         # 直接拦截（403）
  end
  ```
  后出现的规则覆盖同名头；`replace` 按顺序追加；缺少 `match` / 格式错误在保存前报中文行号错误；`block` 优先于其他改写。默认规则 `assets/default_rules.txt` 附带 httpbin 示例（注入 `X-Aura-Client` 请求头、把正文里的 Herman Melville 改成 AuraASL Browser）与注释版广告拦截 / 去 CSP 模板。
- **进程内本地代理 `LocalProxy`（纯 Java，仅绑定 `127.0.0.1` 随机端口）**：
  - **明文 HTTP**：解析绝对 URI 请求，支持 `GET/POST/任意方法`；转发前删除 `Proxy-Connection` / `Proxy-Authorization`、注入规则请求头；请求体支持 `Content-Length` 与 `Transfer-Encoding: chunked`（解出后统一按 `Content-Length` 重发，空体也清掉 chunked 避免上游挂起）；响应命中规则时缓冲：gzip / deflate 自动解压后做文本正文替换并移除 `Content-Encoding`、重算 `Content-Length`，改写状态码 / 响应头，`br` 等不支持的编码安全退回原样；未命中正文改写时按原编码流式透传（流式 / chunked 不破坏）。命中 `block` 返回 403「Blocked by AuraASL」。
  - **HTTPS `CONNECT`**：只做主机级 `block` 判定（命中直接 403，不连接目标），其余建立双向 TCP 隧道透传（不改写隧道内字节，TLS 端到端仍由 WebView 正常校验）；处理 IPv6 `[::1]:443` 目标；连接上限 / 超时 / 大响应均受控。
  - 运行计数：HTTP / CONNECT / 改写 / 拦截次数，规则页实时显示代理状态与计数。
- **WebView 自动挂代理 `ProxySetup`**：用 AndroidX `ProxyController.setProxyOverride()` 把本进程 WebView 指到 `http://127.0.0.1:<port>`（不修改系统设置、不影响其他应用）；等待生效回调后再加载首页，6 秒未回调或系统 WebView 不支持 `PROXY_OVERRIDE` 时降级直连（HTTPS 拦截仍可用）并在界面提示。默认不启用 MITM、不信任用户 CA，`network_security_config` 仅信任系统根 CA，`onReceivedSslError` 一律取消并提示，不降低默认 TLS 安全。
- **HTTPS GET/HEAD 重发改写 `BrowserWebViewClient.shouldInterceptRequest`**：命中规则的 HTTPS GET/HEAD 用应用内 `HttpURLConnection`（`Proxy.NO_PROXY`，系统正常证书校验）重发：合并 WebView 请求头（过滤 `Host/Connection/Content-Length/Transfer-Encoding/Accept-Encoding` 等受限头、缺 UA 时补系统 WebView 默认 UA）、带入 `CookieManager` 的 Cookie 并写回 `Set-Cookie`；响应支持状态码 / 响应头改写、`gzip/deflate` 解码与文本正文替换、重算长度；`block` 直接返回 403 拦截页；超过 4 MB 或异常时返回 `null` 交回 WebView 原样加载；不跟随重定向（交给 WebView，后续跳转目标再次按规则拦截）。
- **规则管理与生效**：规则页（`RulesActivity`）显示代理状态、监听端口与计数，可编辑整份规则文本；保存时先语法校验，通过后 `SharedPreferences` 持久化并热更新 `LocalProxy` 与拦截层，失败提示行号；支持恢复默认规则。
- **版本与产物**：`dist/auraasl-browser-1.0.apk`（`com.AuraASL.browser` 1.0，versionCode 1，约 903 KB，同签名 `9a3c4075…07252c` 可与其他应用共存）；`dist/auraasl-browser.apk` 为最新构建副本；核心 / 终端 / 桌面版本不变。`build.sh` 接入 `:browser:assembleDebug|Release` 与宿主单测。
- **测试**：新增 `tools/browsertest/`（`BrowserHostTest`，已接入 `build.sh`，58 项断言）：规则解析 / 合并 / 覆盖 / 删除头 / 空值 / 校验错误，gzip 解码与正文替换，真实回环 `HttpServer` + `LocalProxy` 覆盖 GET 改请求头 / 响应头、POST 请求体透传、gzip 响应解压改写并重算长度、状态码改写、删除请求 / 响应头、block 403、CONNECT 隧道透传与 CONNECT 拦截 403、计数；`BrowserHostTest OK (58 checks)`。
- **当前边界（下一阶段再接扩展系统）**：本版是独立浏览器 + 规则改写的最小闭环，尚未接入 Chrome/Firefox 扩展加载、`chrome.*` API 桥接与隐藏后台页；HTTPS 的 POST 请求体、WebSocket / SSE / 视频流改写，以及本地 CA 的 MITM 高级开关尚未启用（需用户显式安装设备专属 CA 后另行开放）。

## 1.39 — 2026-12-27（图形化 · 第六步：AuraASL 桌面 1.5 补全分体键盘、缩小键帽）

**分体键盘从 42 键补全为 64 键完整 QWERTY，键帽明显变小，键盘面板只占屏幕下方约一半高度。**

- **补全为 64 键（每半 7 列 × 5 行）**：
  - 左半 31 键：`Esc 1 2 3 4 5 -` / `Tab Q W E R T [` / `Ctrl A S D F G ]` / `Shift Z X C V B` + 反斜杠 / `Alt` + 反引号 + 空格；
  - 右半 33 键：`6 7 8 9 0 = Del` / `Y U I O P ; '` / `H J K L , . /` / `N M ← ↑ ↓ →` / `Home End PgUp PgDn 退格 回车`。
- **完整符号与 Shift 上档**：数字行与符号键支持 `Shift` 出 `! @ # $ % ^ & * ( ) _ + { } | : " < > ? ~`；Shift 锁存时键帽直接预览对应的上档字符（`1` 显示 `!`、`;` 显示 `:` 等），松手恢复；字母仍显示大写键帽。
- **Alt 与导航键**：新增 `Alt` 锁存——终端发 Meta（`ESC` 前缀）、外部客户窗口发 `Alt+X`、编辑器退回普通输入；新增 `Home / End / PgUp / PgDn`——终端发 `ESC[H / ESC[F / ESC[5~ / ESC[6~`、外部窗口发 `Home / End / PageUp / PageDown`、编辑器 Home/End 跳到当前行首 / 行尾（`TextBuffer.moveLineStart / moveLineEnd`）。
- **键帽缩小、面板变矮**：键盘面板高度从屏幕 57% 降到 47%（`KeyboardLayout.compute`），外边距 10→8dp、内边距 7→6dp、键距 4→3.5dp，键帽圆角 8→6dp、面板圆角 22→16dp；2400×1080@3x 下普通键由约 64×37dp 缩到约 44×28dp，Esc/Tab/Ctrl/Shift 等不再占半行宽；键盘展开时终端可见条带相应变高。
- **版本与产物**：桌面 **1.5**（versionCode 6，`com.AuraASL.desktop`），核心 / 终端仍为 1.34（未改动，不用重装）；`dist/auraasl-desktop-1.5.apk` 约 100 KB，同签名可覆盖安装。
- **测试**：`DesktopCoreTest` 更新为 64 键（左 31 / 右 33）、校验全部数字 / 符号键存在、Alt/Home/End/PgUp/PgDn 存在、Shift 上档字符（`!`/`%`/`)`/`_`/`+`/`{`/`}`/`|`/`"`/`<`/`>`/`~`）、Home/End 行首行尾，以及 2400×1080 下键帽缩到 56×31dp 以内；`tools/desktoppreview/` 重新渲染 03 / 04 / 11 等键盘截图，`dist/desktop-preview/` 29 张同步更新。

## 1.38 — 2026-12-27（图形化 · 第五步：显示服务，向客户程序开放窗口接口 + AuraASL 桌面 1.4）

**桌面渲染留在本机，核心把窗口能力开放出去：rootfs 里的任意程序（以及同签名的 Android 应用）都能让桌面给它开真实窗口、推文本或像素帧、收回触控 / 键盘输入。**

- **新增 AIDL（三个模块副本同步）**：
  - `IAuraDisplay`（显示服务，由桌面实现）：`createWindow(client, title, width, height, kind, IAuraInputCallback)` / `setTitle` / `setText`（整块 UTF-8 文本）/ `setPixels(id, w, h, rgba)`（RGBA_8888 字节序）/ `closeWindow` / `closeAll`；`KIND_TEXT=0` 等宽文本网格（width/height 为列 / 行），`KIND_PIXELS=1` 像素帧（width/height 为客户像素尺寸）。
  - `IAuraInputCallback`（客户程序实现，经核心回传）：`onInput(windowId, type, x, y, text)`（`INPUT_POINTER_DOWN/MOVE/UP` 坐标为客户坐标、`INPUT_KEY` 的 text 为字符或键名 `Backspace/Delete/Tab/Enter/Escape/Left/Right/Up/Down/Ctrl+X`）与 `onClosed(windowId)`。
  - `IAuraCore` 末尾追加 `registerDisplay(IAuraDisplay, protocolVersion)`、`getDisplay()`、`displayPort()`；同签名的 Android 应用绑定核心后可直接 `getDisplay()` 让桌面开窗。
- **核心显示桥 `DisplayBridge`（1.34，纯 Java 可在宿主 JVM 跑）**：核心启动时在 `127.0.0.1` 监听随机端口（`ServerSocket(0)`），并把端口写进 rootfs 的 `run/aura/display.port`、`tmp/.aura-display-port`、`tmp/aura-display.port`；rootfs 内程序用文本行协议（UTF-8，每行一条，base64 载荷）：
  - 客户端 → 核心：`HELLO [name]` → `OK aura-display 1`、`PING` → `PONG`、`CREATE TEXT <cols> <rows> <title>` / `CREATE PIXELS <w> <h> <title>` → `OK <id>`、`TITLE <id> ...`、`TEXT <id> <base64>`、`PIXELS <id> <w> <h> <base64(rgba)>`、`CLOSE <id>`（均 `OK`）；失败 `ERR <原因>`。
  - 核心 → 客户端（异步事件，可能夹在应答之间）：`INPUT <id> <type> <x> <y> <base64(text)>`、`CLOSED <id>`。
  - 校验与边界：单行上限 12 MB、单帧最多 2,000,000 像素、文本最多 1 MB（UTF-8 字符）、文本窗口 1..1000 列 × 1..400 行、像素帧长度必须等于 w×h×4；窗口 id 按连接归属，别的连接不能改 / 关；连接断开自动关闭它创建的窗口；桌面重连时先把旧桌面遗留的窗口从客户端清掉并主动发 `CLOSED <id>` 通知，再 `closeAll` 旧服务；桌面未注册时 `CREATE` 返回「桌面未运行：请先打开 AuraASL 桌面」。
- **桌面 1.4（渲染与输入都在本机）**：
  - `DesktopDisplay` 实现 `IAuraDisplay.Stub`；`CoreDisplayService` 绑定核心并 `registerDisplay(display, 1)`，核心断开自动清掉外部窗口并在 2.5 秒后重试，退出桌面解绑。
  - `DesktopView` / `DeskWindows` 新增外部客户窗口（`APP_CLIENT`）：文本窗口按列行定尺寸，等宽网格绘制（超出行列裁剪）；像素窗口按客户尺寸等比缩放居中铺满屏幕内可用区域（`Bitmap.createScaledBitmap`，缓存缩放结果）；标题栏显示「标题 — 客户端名」，右上角 × 关闭并回调 `onClosed`。
  - 交互回传：点按 / 按住拖动客户内容区换算成客户坐标（文本窗口为字符格列 / 行，像素窗口为像素坐标并限制在帧内）→ `onInput(POINTER_DOWN/MOVE/UP)`；拖动标题栏照常移动窗口；分体键盘字符 / 退格 / Del / Tab / 回车 / 方向键 / Esc / Ctrl+字母 转成字符或键名发给当前外部窗口；点按外部窗口获得输入焦点；双指滚轮不干扰客户窗口。
- **rootfs 示例客户端 `aura-display`（静态 aarch64，新增 `tools/aura-display/aura-display.c`）**：核心每次运行期自动部署到 `/usr/local/bin/aura-display`（asset 分发，带版本标记）；端口依次取 `-p/--port`、环境变量 `AURA_DISPLAY_PORT`、上面三个端口文件；`aura-display text [列] [行] [标题]` 开文本窗口并推送示例文本，`aura-display pixels [宽] [高] [标题]` 推一帧渐变 + 彩条测试图，`aura-display listen` 只打印事件；收到 `INPUT`/`CLOSED` 打印 `[event] ...`，Ctrl+C 退出即由核心关窗。
- **版本与产物**：核心 / 终端 **1.34**（versionCode 34，构建串 `AuraASL/1.34 (built Dec 27 2026 06:49:39)`，核心 APK 约 728 KB，含新 AIDL 与静态客户端 asset）；桌面 **1.4**（versionCode 5，`com.AuraASL.desktop`，约 97 KB）；三个 APK 同签名（`9a3c4075…07252c`）可覆盖安装。
- **修复**：`registerDisplay` 替换旧桌面时原先只从归属表删除旧窗口、未通知客户端，客户端会一直等待；现主动补发 `CLOSED <id>`（宿主单测发现并覆盖）。
- **测试**：新增 `tools/displaybridge-test/`（真实 TCP 回环 + 真实行协议 + 假 `IAuraDisplay`，已接入 `build.sh`）：HELLO/PING/未知命令、未注册桌面报错、TEXT/PIXELS/TITLE 参数与 base64 校验、像素长度校验、跨连接拒绝、指针 / 按键 / 关闭事件异步转发、客户端主动 CLOSE、重复 CLOSE 报错、断线自动清理窗口、桌面重连通知旧窗口并接管新窗口、shutdown 后端口关闭；`tools/desktoppreview/` 新增 4 张图（像素窗口、拖动标题栏、文本网格窗口、点 × 关闭后），`dist/desktop-preview/` 共 29 张。

## 1.37 — 2026-12-27（图形化 · 第四步：AuraASL 桌面 1.3 文件应用接入核心 rootfs）

**桌面「文件」不再是写死的假目录：直接浏览 AuraASL 核心的 Ubuntu rootfs 家目录、子目录与手机共享文件夹，点文本文件进编辑器打开、改完保存写回 rootfs。**

- **核心新增文件接口（IAuraCore 末尾追加，三个模块 AIDL 同步一致）**：`listGuestDir(path)` / `readGuestFile(path, maxBytes)` / `writeGuestFile(path, text)`，在核心进程里直接读写 rootfs，以简单行协议返回（自动转义文件名、区分文本 / 二进制、标记截断）；无权限或未安装 rootfs 返回可读错误。
- **安全边界（core 的 `GuestFiles`）**：访客路径先词法归一化并拒绝 NUL；再经 `getCanonicalPath` 做 chroot 式包含检查，绝对符号链接逃出 rootfs 一律拒绝；`/mnt/phone`、`/sdcard` 与 native `path.c` 一致映射到手机「内部存储/AuraASL」和整个内部存储；写文件限制 1 MB、读文本最多 512 KB。
- **主目录骨架**：`RootfsManager` 在运行期自动给 `/root` 补齐 `Desktop / Documents / Downloads / Music / Pictures / Videos` 与 `.local/share/Trash/files`（已存在不动）；桌面「文件」主目录还会显示虚拟条目「共享文件夹」→ `/mnt/phone`（不往 rootfs 放符号链接，避免 guest 内核不二次翻译链接导致终端里看到空目录）；老 rootfs 首次打开文件也会补上。
- **桌面文件窗口（纯 Canvas 自绘，复用现有触控 / 双指滚轮）**：路径条显示「主目录 / 子路径 / 共享文件夹 / 根目录」与项目数（读取中 / 读取失败）；4 列网格展示真实条目（文件夹 / 折角文档图标 + 文件名 + 大小，名称过长省略、隐藏点文件），有「上一级」和目录滚动条；点文件夹进入、点路径条或按返回键回上一级（最终可浏览到 `/` 的 bin/boot/etc/usr…）、读取失败点按重试。
- **打开与保存文本**：点文本文件（≤ 512 KB）读入内置文本编辑器，标题与顶部显示文件名 / 路径，右上角「保存」按钮调 `writeGuestFile` 写回 rootfs 并提示「已保存 文件名（大小）」；二进制文件、超大文件给出轻提示。
- **异步与生命周期**：`CoreFileService` 绑定核心 AIDL，连接前请求排队、单后台线程执行 Binder 调用、8 秒连接超时、回调切回界面线程（`Host.runOnUi`）；关闭文件窗口丢弃过期回调，退出桌面解绑并停止线程；预览用内存假实现 `FakeFileService`，核心侧逻辑另有宿主 JVM 测试。
- **版本与产物**：桌面 **1.3**（versionCode 4，包名不变 `com.AuraASL.desktop`），核心 / 终端仍为 1.33（核心 APK 含新 AIDL 方法，需一并覆盖安装）；三个 APK 同签名（`9a3c4075…07252c`）；`dist/auraasl-desktop-1.3.apk` 约 86 KB，`dist/auraasl-core.apk` 同步更新。
- **测试**：`DesktopCoreTest` 新增 `TextBuffer.setText`、`GuestFileProto` 行协议解析（目录 / 转义文件名 / 错误透传 / 文本截断 / 二进制 / 保存结果）；新增 `tools/guestfiles-test/` 宿主 JVM 直接验证 `GuestFiles`（主目录骨架、共享文件夹映射、/sdcard、越界符号链接拒绝、读写、截断、二进制、NUL）；`tools/desktoppreview/` 新增 6 张效果图（主目录、Downloads、打开 notes.txt、保存提示、共享文件夹、根文件系统），`dist/desktop-preview/` 同步 25 张。

## 1.36 — 2026-12-27（图形化 · 第三步：AuraASL 桌面 1.2 终端长按选词 / 复制）

**终端窗口里的文字可以选中复制了：长按选词 → 拖动扩展选区 → 点「复制」进系统剪贴板。**

- **长按选词**：在终端内容区长按约 0.42 秒（与图标长按同一时长）会轻震一下并选中按点所在的**词**（连续的可见字符；`auraasl@auraasl-phone:~$` 这类整段路径/提示符算一个词；点在空白上则选中那一格；宽字符按主格对齐）；手指不抬起直接拖动，选区另一端跟手，支持往上 / 往下跨行并越过起点反向选择；松手后选区保留并浮出操作条。
- **选区高亮**：半透明橙色（`0x55E95420`）覆盖选中的格子，保留原有文字颜色与 ANSI 背景；选区按「文档行号 + 列」锚定（0 = 最早保留的回滚行），新输出刷新、双指滚轮回滚、键盘展开改变行数都不会让选区漂移错位。
- **浮动操作条**：「复制」「全选」「取消」三键深色圆角浮条，复制为橙色主按钮；优先浮在选区上方，上方放不下就放到下方，并随选区位置水平居中、限制在窗口内。点「复制」把选区写进系统剪贴板（`ClipboardManager` / `ClipData.newPlainText`）并在屏幕下方提示「已复制 N 个字符」；点「全选」选中整段终端内容（含 3000 行回滚，复制时自动去掉首尾空行）；点「取消」、点别处或按返回键都会清除选区。
- **文本拼装细节**：按行拼接，去掉每行行尾空格、跳过宽字符占位格（CJK 不重复/不乱码）、去掉整体首尾空行，保留行首缩进；区内的配色、反显、隐藏等属性不影响取字。
- **模拟器接口**：`TerminalEmulator` 新增 `copyDocLine(doc, cols, out)` 与 `docCharAt(doc, col)`，统一按文档行号读取历史缓冲与当前屏幕（备用屏同样适用）。
- **版本与产物**：桌面 **1.2**（versionCode 3，包名不变 `com.AuraASL.desktop`），核心 / 终端仍为 1.33；三个 APK 同签名（`9a3c4075…07252c`）可覆盖安装；`dist/auraasl-desktop-1.2.apk` 约 75 KB（含 arm64 native 与签名块）。
- **测试**：`DesktopCoreTest` 增加文档行读取校验（回滚首行 / 屏幕首行与快照一致 / 越界补空格）；`tools/desktoppreview/` 新增长按选词、拖动跨行扩展、复制（校验剪贴板内容为 `hello auraasl\nauraasl@auraasl-p`）、全选（校验整段 82 字符并去行尾空格）、取消五张效果图，`dist/desktop-preview/` 同步 19 张。

## 1.35 — 2026-12-27（图形化 · 第二步：AuraASL 桌面 1.1 终端接入核心 PTY）

**桌面里的「终端」不再是演示命令集：绑定 AuraASL 核心、直接读写真实 PTY，跑的是 Ubuntu 的 bash / apt / vim。**

- **接入核心服务**：桌面模块新增 AIDL（`IAuraCore` / `IPrepareCallback` / `SessionHandle`）、`CoreClient` 与 `SessionHandle`，清单声明 `com.auraasl.core.permission.BIND_CORE`（与核心同签名即可绑定）；点 Dock「终端」时绑定核心，后台线程调用 `openSession("/usr/local/bin/auraasl-init", env, cols, rows)` 建会话（与「AuraASL 终端」同一协议：`COLORTERM=truecolor`、`TERM=xterm-256color`、`PS1`），拿到跨进程 PTY master fd。
- **真实终端渲染**：桌面内置一份 xterm 子集模拟器（256 色、SGR 粗体/下划线/反显/隐藏、备用屏、UTF-8、3000 行回滚缓冲）；窗口按内容区像素大小计算列行，按等宽网格逐格绘制，橙色块状光标；沿用 Ubuntu 紫底（`#300A24`）浅字；右侧橙色滚动条显示回滚位置。
- **输入直通 PTY**：可见字符 / 空格 / 回车（CR）/ 退格（0x7F）/ Tab / Del（`ESC[3~`）/ 方向键（`ESC[A/B/C/D`）/ Esc / Ctrl+字母（Ctrl+C=0x03、Ctrl+L=0x0C、Ctrl+D=0x04…）全部发给真实 shell；vim / htop / apt 等全屏程序可用（备用屏 + 光标定位 + 颜色）。
- **回滚与窗口尺寸**：双指滚轮按行翻阅历史输出，打字时自动回到底部；键盘展开把窗口顶部压缩成矮条带时，自动把新列行数通过 `ioctl(TIOCSWINSZ)` 同步给 PTY（桌面自带 `lib/auraasldesktop.so`，`Pty.nativeResize`），避免程序按旧列数排版折行错位。
- **会话生命周期**：每个终端窗口一个独立 PTY 会话；关闭窗口或退出桌面即关闭本地 master fd，并让核心 `closeSession` 回收进程树；核心未安装或 rootfs 未就绪时窗口内直接显示原因（「无法绑定核心服务…」「核心尚未安装 Ubuntu 24.04 rootfs…」）；会话中途结束会在终端末尾追加 `[AuraASL] 会话已结束`。
- **版本与产物**：桌面 **1.1**（versionCode 2，包名不变 `com.AuraASL.desktop`），核心 / 终端仍为 1.33；三个 APK 同签名（`9a3c4075…07252c`）可覆盖安装；`dist/auraasl-desktop-1.1.apk` 约 125 KB（含 arm64 native 与签名块）。
- **测试**：`DesktopCoreTest`（纯 JVM）改为校验终端会话契约 —— 按窗口尺寸只创建一次后端、输出进入模拟器并定位光标、多行输出形成回滚历史、双指按行滚动 / 输入回底、resize 转发后端且不重开会话、关闭释放、连接失败状态与标题；`tools/desktoppreview/` 新增内存桩 `FakeTerminalBackend`（彩色提示符 / `help` 长输出）验证真彩色渲染、回滚与滚动条，`dist/desktop-preview/` 同步 14 张效果图。

## 1.34 — 2026-12-26（图形化 · 第一步：AuraASL 桌面 1.0）

**新增独立应用 `AuraASL 桌面`（包名 `com.AuraASL.desktop`）：手机横屏的仿 Ubuntu 24.04 GNOME 图形桌面，含直接触控（点按 / 长按拖图标 / 双指滚轮）与左右半透明分体键盘。**

- **桌面壳（纯 Canvas 自绘，零 UI 三方库，约 80 KB）**：
  - 横屏锁定 + 沉浸全屏（隐藏状态栏 / 导航栏），`sensorLandscape` 支持正反横屏。
  - 仿 Ubuntu：茄子紫渐变壁纸（右下橙色光晕 + 同心圆环）、顶栏（活动 / 居中日期时间 / Wi-Fi、音量、电量百分比 + 实际电量 / 右上角「键盘」按钮）、左侧 Dock（文件、终端、文本编辑器、设置、关于 + 显示应用程序九宫格，运行中应用带橙色指示点与悬停提示）、桌面图标（主目录、回收站）。
  - 「活动」或九宫格进入应用概览：暗色遮罩 + 搜索框 + 5 个应用大图标。
- **直接触控（不显示鼠标指针）**：单指轻点 = 左键（点 Dock / 桌面图标 / 窗口按钮 / 文件网格 / 设置开关）；单指按住标题栏拖动窗口（带边界约束）；点击置顶、× 关闭；文本控件里的光标为橙色块状。
- **长按拖动桌面图标**：按住图标约 0.4 秒拿起（放大浮起 + 轻震），跟手拖动、限制在 Dock 右侧区域，松手吸附整数像素并写入 SharedPreferences 记住位置。
- **双指滚轮**：两指上下滑动滚动最上层窗口（终端历史 / 编辑器 / 文件网格，平滑像素滚动），右侧显示橙色滚动条；新输出 / 输入自动回到底部跟随。
- **右上角「键盘」按钮 + 半透明分体键盘**：
  - 按下后左右两块半透明玻璃面板从屏幕两侧滑出（`ValueAnimator` 减速动画），按钮变橙色「收起」；再按一次收起回到鼠标桌面。
  - 共 42 键：左半 Esc/Tab/Ctrl、QWERT、ASDFG、Shift + ZXCVB、空格；右半 Del + 方向键、YUIOP、HJKL;、NM,./、退格 + 回车；支持双指同时按（每指独立跟踪，滑出键帽即取消）、Shift / Ctrl 点按锁存、按下橙色高亮。
  - 键盘展开时当前文本窗口自动顶到键盘上方的可见条带（避让左侧 Dock，终端/编辑器切紧凑排版），收起后还原原来位置大小。
- **内置应用**：文件（7 项目录网格可选）、终端（演示，未接核心 PTY：`help/ls/pwd/cd/whoami/uname/date/echo/cat/clear/about`、↑↓ 历史、Ctrl+C/L）、文本编辑器（光标插入/退格/Del/左右移动、软折行、自动滚到光标）、设置（分体键盘拨动开关）、关于；终端 / 编辑器 / 文件支持双指滚轮滚动。
- **返回键逐层退出**：概览 → 键盘 → 顶层窗口 → 退出。
- **测试与工具**：
  - `desktop/src/test/java/com/AuraASL/desktop/DesktopCoreTest.java`（纯 JVM）：4 种分辨率下分体键盘几何（不重叠/在面板内/缝隙不命中/左右对称）、字符映射、文本缓冲、迷你终端，已接入 `build.sh`。
  - `tools/desktoppreview/`：宿主端“截图机”，用最小 Android Canvas 兼容层直接运行真实 `DesktopView`，逐状态输出 PNG（`dist/desktop-preview/`，含长按拖图标与双指滚轮滚动），无真机也能核对界面。
  - `build.sh` 现在同时构建三个 APK：`auraasl-core.apk`、`auraasl-shell.apk`、`auraasl-desktop.apk`。

## 1.33 — 2026-12-26

**性能优化（第二轮）：seccomp 参数门控减少停点、exec 计划整块写入、干净路径快通道、终端输出与绘制快速路径。**

**同版本号 1.33 重建修复（原 1.33 预发行版打不开 bash）**：

- 现象：会话能启动，但 `init: bash 没起来，改用内置 shell。`，随后 `init: read(0) 失败 errno=5`、界面「会话已结束」。
- 根因 1（seccomp 门控叶漏放行未登记号）：`seccomp_filter.c` 的门控叶把 `JEQ nr` 的**不匹配**分支也指向了叶尾的 `RET else`。对 `else_action=TRACE` 的 `mknodat(33)` 叶，未登记号 31（`ioprio_get`）、32（`flock`）落入该叶时拿到 `SECCOMP_RET_TRACE` 而不是 `ALLOW`，`seccomp_audit()` 必然判「未登记号没放行」失败并把整套退回全量 ptrace。
  - 修复：门控叶末尾增加一条 `RET ALLOW`，`JEQ nr` 不匹配直接跳到它（单门控 6→7 条、双门控 9→10 条）；`test_seccomp_filter` 补测门控旁未登记号（31/32/34/197/199/299/301 及真内核 999/1999）必须 ALLOW。
- 根因 2（全量 ptrace 模式 exec 后入口/出口错位）：退回全量 ptrace 后，`PTRACE_EVENT_EXEC` 停点被当成取代了 `execve` 的出口停，`handle_event` 把 `stage` 清 0；实际内核在 EXEC 事件解除后还会补一个 `execve` 的 syscall-exit 停，于是该 tid 从此每次入口停都不翻译、出口停反而跑 `entry_stop`，延迟的 `exit_stop`（如 `K_GETUID`/`K_READLINK`）把下一个 syscall 的 x0 改成 0 或返回长度（fd/dirfd/指针被踩坏），bash 无法启动。
  - 修复：全量 ptrace 模式下改用 Linux 5.3+ 的 `PTRACE_GET_SYSCALL_INFO` 由内核报告入口/出口（老内核仍退回 `stage` 交替），EXEC 事件保持 `stage=1` 等 execve 自己的出口停；新增 `core/src/test/test_syscall_stage.c`（已接入 `build.sh`）验证 EXEC 后序列不错位。
- 两个 APK 签名不变（`9a3c4075…07252c`），可直接覆盖安装；版本号仍为 1.33（versionCode 33）。

- seccomp-bpf 参数门控（`seccomp_filter.h/.c` 扩展）：
  - 规则支持 1～2 个参数条件（`(args[i] & mask) == val`）：命中给动作，未命中走 `else`（`ALLOW` 或 `TRACE`），仍保持按 syscall 号二分。
  - `socket(AF_NETLINK, *, NETLINK_AUDIT)` 由内核直接返回 `EAFNOSUPPORT`；其余 socket（普通 IPv4/IPv6/Unix 等）直接 `ALLOW`，**完全不再产生 ptrace 停点**。
  - `mknodat` 字符/块设备节点由内核直接返回 0；普通文件/FIFO/socket 才 `TRACE` 走原逻辑。
  - 判定树生成改用子树大小排序（较小的子树放近侧，避免 8 位跳转偏移溢出失败）；启动时逐条用解释器自检（命中、门控零参数侧、未登记 syscall 必须 ALLOW、错架构 KILL），自检失败自动退回全量 ptrace，成功打印规则数与 BPF 指令数。
- 监管线程热路径：
  - 忙等自旋窗口 1ms → 250µs，空转时每 8 圈才取一次时钟；没有子进程（`ECHILD`）立即退出自旋；日志增加自旋计数，并把 `模式=` 放回第 4 字段（终端诊断摘要不再丢模式）。
  - 入口停点只在 x0..x8 有变化时才 `SETREGSET`（原来比较全部 31 个通用寄存器）；`path_arg_dfd` 去掉 19 项 switch。
- 路径翻译热路径（`path.c`）：
  - 新增 `clean_abs_len()` 快通道：没有 `//`、`/./`、`/../`、尾随 `/` 的绝对路径直接拼 `rootfs + 原路径`，跳过 `wpath_canon` 的两遍全路径拷贝与 `strcmp`；`wpath_translate_at` 合并重复的 `strlen(rootfs)`。
  - `wpath_redirect()` 按路径第二个字符 `switch` 分派，`/usr`、`/etc`、`/home`、`/var`、`/lib`、`/bin` 等一次 default 返回；`/proc`、`/dev` 拼接改用 `join_dir_file` / `join3`。
  - `wpath_detranslate()` 共享目录还原改原地 `memmove`。
- tracee 内存批量读写（`mem.c`）：
  - 新增 `wmem_readstrs()`：一次 `process_vm_readv` 多组 iovec 读最多 256 个字符串（按页截断，槽内必须有 NUL，否则整批返回 0 由调用方回退逐个读）。
  - 新增 `wmem_place_blob()`：把字符串池一次 `process_vm_writev` 写进 tracee 栈；`wmem_ptrs()` 把指针数组和结尾 NULL 合并为一次写入。
  - `handle_exec` 的 argv：指针数组一次读出后，字符串按 16 串/批（每槽 2KB）批量读，超长/跨页时退回逐个读；最多 255 个参数。
  - `handle_two_paths`（`renameat`/`renameat2`/`linkat`）：两个路径合并成一次批量读、一次批量写。
- exec 计划（`elf.c`）：
  - 新增 `probe_exec()`：一次 `open+fstat+read` 同时判定 shebang、ELF 头、程序头表和 `PT_INTERP`（原来一条 exec 探测最多 5 次 open）；宿主路径（`/system` 等）仍只 `stat` 一次、不读文件。
  - `--library-path` 的翻译结果按 `g_cfg.rootfs` 缓存，同一 rootfs 下每条 exec 省掉 7 次路径翻译。
  - 动态/脚本计划里的所有 argv 字符串连同要执行的真实路径拼成一块字符串池一次写入，超 48KB 自动回退逐串写入；`exec_plan` 新增 `path_addr` 避免再写一次路径。
- 终端（Java）：
  - `TerminalEmulator.feed()` 快速路径：GROUND 状态下整段吞掉可打印 ASCII，按行成批写 cell，语义与逐字节 `putChar` 完全一致（含 `cx==cols` 待折行与自动滚屏）。
  - `TerminalView.drawRow()`：文本绘制改用复用 `char[]` 缓冲的 `drawText(char[],…)`，不再每段 `StringBuilder` + `String`；跳过纯空白段并裁掉行尾空格（有下划线/删除线时保留）；Paint 状态缓存，属性没变不再跨 JNI 调 setter；光标字符复用单字符缓冲。
- 测试与基准：
  - 新增 `core/src/test/test_mem.c`（批量读指针/字符串、跨页与超长回退、字符串池写回、指针数组一次写）。
  - 新增 `core/src/test/test_elf.c`（用宿主自身动态 ELF 构造假 rootfs：动态 ELF、脚本嵌套 ld.so、缺失解释器静态分支、超长 argv 回退、libpath 缓存）。
  - `test_seccomp_filter.c` 新增门控用例、门控旁未登记号必须 ALLOW 的用例与真内核验证；`test_path.c` 新增干净路径 17 个特例、5000 条随机路径校验与 detranslate 原地改写；`SnapshotTest` 新增整块与逐字节喂入一致性、5 列待折行测试；`bench_layers.c` 新增第 4 层 exec argv 批量读写基准（12 个字符串：读 3.20→1.47 µs/批，写 3.07→0.28 µs/批）；新增 `test_syscall_stage.c` 覆盖全量 ptrace 的 EXEC 后入口/出口判定。
  - 两个 APK 签名不变，可直接覆盖安装。

## 1.32 — 2026-12-24

**性能优化：seccomp 过滤改为二分查找、能直接给出结果的系统调用不再进入 ptrace；exec 参数批量读取；路径翻译热路径去掉多余格式化。**

- seccomp-bpf 过滤器重写（新增 `seccomp_filter.c/.h`）：
  - 判定从**逐条线性比较**改为按 syscall 号**二分查找**。过滤器在 guest 的每一次系统调用上都会执行（包括不拦截的 `read`/`write`/`futex`），以前这些调用要把翻译表 54 条比较全部走完（约 59 条 BPF 指令），现在最多 6 次 JGT + 1 次 JEQ（约 11 条），内核侧过滤开销降到约 1/5。
  - `K_FAKE0`（`mount`/`chroot`/`setuid`/`setgroups`/`fchownat`/`fchown` 等 18 条）语义本来就是"丢弃这次调用并返回 0"，改为用 `SECCOMP_RET_ERRNO|0` 由内核直接返回 0，**不再产生 ptrace 停点**（此前每条是 入口+出口 两个停点）。dpkg 解包每个文件的 `fchownat`、脚本里的 `setuid` 都直接省掉。
  - `fake_root` 打开时 `getuid`/`geteuid`/`getgid`/`getegid` 同样由内核直接返回 0，零停点。
  - 其余翻译表内的调用仍返回 `SECCOMP_RET_TRACE` 交给监管线程；`seccomp` 不可用时照旧退回全量 ptrace 模式。
- `exec` 参数读取：`argv` 指针数组改为 `wmem_read_ptrs()` 用 `process_vm_readv` 一次读一段（每页最多 2KB），不再每个指针一次系统调用；命令行长、脚本/exec 密集的场景（dpkg postinst、npm 生命周期脚本）少了一串监管线程往返。
- 路径翻译热路径：
  - `wpath_canon()` 结尾的 `snprintf("%s")` 换成 `memcpy`，少一次格式解析。
  - `/proc` 精确重定向表先按 `/proc/` 后第一个字符快筛，`/proc/self/status`、`/proc/self/maps` 这类高频路径不再逐个 `strcmp` 9 条表项。
- 测试：新增 `core/src/test/test_seccomp_filter.c`（解释器逐条核对生成树、覆盖错架构 KILL / 未登记 ALLOW / 重复号 / 容量不足，并真的装进内核验证 `getuid`→0、`openat`→ENOSYS、无关调用放行）；`test_path`、`SnapshotTest`、SIGSYS 兜底、监管唤醒、审计 socket 测试全部通过。两个 APK 签名不变。

---

## 1.31 — 2026-12-20

**修复打开软键盘时误报「会话已结束」，同时修复预发行版 1.31 打开终端即退出（code=127）的问题，并补全会话启动诊断。** 1.31 曾作为预发行版发布过一次，该预发行版打开终端会立即显示「会话已结束」，现已用同版本号 1.31 重新构建替换；已安装预发行版的设备可直接覆盖安装。

- 修复「打开输入法后显示会话已结束」（终端模拟器越界）：
  - 根因：`gh auth login` 等交互式程序（survey 库）会用 `ESC 7` 保存光标位置、重绘时用 `ESC 8` 恢复。软键盘弹出后终端从几十行缩到十来行，模拟器只钳了当前光标，没钳保存的位置；恢复时把光标放回已不存在的行，下一次打印就 `ArrayIndexOutOfBoundsException`，读线程把它当成会话结束。会话本身其实还活着。
  - `resize()` 同步钳制保存光标 `savedX/savedY`；`ESC 8` / `CSI u` 恢复时也重新钳制。
  - `putChar` / `lineFeed` / 滚动区 / 插入删除行 / 清行清屏 / 字符插删全部加越界保护；`CSI 6n` 光标位置报告的列不再超过终端宽度。
  - 新增 `repair()`，解析异常后把光标、保存位置、滚动区拉回合法范围。
  - 读线程与模拟器解耦：只有 PTY `read()` 真正失败/断开才判定会话结束；模拟器解析抛异常只记日志并 `repair()`，继续读，界面不再误报。
  - 终端页 `configChanges` 补上 `keyboard|navigation`，避免部分 ROM 弹出输入法时重建 Activity 丢掉会话。
  - 终端测试新增「缩小后恢复旧光标」「随机尺寸变化 + 转义序列 4000 步」回归用例。
- 修复预发行版打开终端立即退出（`进程退出, code=127`，PTY 0 字节输出）：
  - 原因：预发行版是首个用 **release 变体** 构建发布的版本（1.0～1.30 均为 debug 变体，`debuggable=true`），首进程启动流程在 release 变体下失败。现改回与 1.0～1.30 完全一致的构建方式（debug 变体）。
- 新增会话启动诊断（若再出现 127，截图即可看出原因）：
  - `session.c`：子进程 `execve` 失败时把 `errno` 和目标路径写到 PTY（`[AuraASL] execve 失败: errno=… path=…`），不再静默 `_exit(127)`；fork 前把首进程命令写进核心日志。
  - `super.c`：`exec` 拦截时若读取 tracee 路径失败、或目标不存在/不可执行（stat 失败），写出原因与 errno。
  - `CoreService`：开会话前把最终使用的命令、rootfs 路径、共享文件夹状态写入核心日志；命令文件存在但没有执行位时自动补回 `0755`，不可用则记录原因并退回 `/bin/bash`。
  - 终端「会话结束」时贴出的核心日志从末 8 行扩展到末 12 行。
- 回归：`test_path`、`SnapshotTest`、seccomp 翻译表体检全部通过；两个 APK 签名不变。

---

## 1.30 — 2026-12-19

**手机共享文件夹：把「内部存储/AuraASL」直接变成一个本地文件夹，与 Linux 双向实时直通。**

- 新增手机共享目录映射（真实目录直通，不复制、不占双份空间）：
  - 手机 `内部存储/AuraASL` ↔ Linux `/mnt/phone`（专用交换文件夹）。
  - 手机整个 `内部存储`（`/storage/emulated/0`）↔ Linux `/sdcard`、`/mnt/sdcard`、`/storage/emulated/0`、`/storage/self/primary`，可直接读写 Downloads、DCIM 等。
- 路径翻译层新增外部目录映射，并把 `..` 按 guest 虚拟根钳制：`/mnt/phone/../../etc` 只会到 rootfs 的 `/etc`，不会逃到宿主根；`openat(dirfd, "..")` 在共享目录/内部存储里也按 guest 语义解析，`pwd` 在共享文件夹里显示 `/mnt/phone`。
- 核心界面新增「手机共享文件夹（内部存储/AuraASL）」按钮；首次打开会说明并请求一次存储权限（`READ/WRITE_EXTERNAL_STORAGE`，本应用 targetSdk 28 走 legacy external storage），状态区显示共享文件夹路径。未授权不影响其他功能，此时 `/mnt/phone`、`/sdcard` 只是 rootfs 里的空目录。
- Linux `/proc/mounts` 中增加 `/mnt/phone` 与 `/sdcard` 的挂载记录。
- SAF `RootfsProvider` 补上 `copyDocument()` 与 `FLAG_SUPPORTS_COPY` / `FLAG_SUPPORTS_MOVE`，系统「文件」里可以像本地文件夹一样复制/移动文件或整个目录进出「AuraASL Linux 根目录」。

---

## 1.29 — 2026-12-19

**修复从旧版 WSL1 迁移后 npm 全局命令丢失（如 `codebuddy: command not found`）。**

- **保留已有 `/root/.bashrc`**：1.28 在导入/补全后处理时无条件重写 `.bashrc`，把用户写进去的 nvm、npm 自定义前缀 PATH 覆盖掉了，包还在但命令找不到。现在已存在的 `.bashrc` 原样保留，只把旧提示符 `@wsl1` 迁移为 `@auraasl`，缺少 `/usr/local/bin` 时补一条 PATH；仅当文件不存在时才写默认内容。
- **新增「补回旧版缺少的文件（npm 等）」**：只从旧版 WSL1 拉取 `/usr/local`、`/usr/lib/node_modules`、`/usr/bin`、`/etc/profile.d`、`/etc/bash.bashrc`、`/root/.bashrc`、`/root/.profile`、`/root/.npmrc`、`/root/.npm-global`、`/root/.nvm`、`/root/.local`、`/opt`、`/home`，**合并**进当前 rootfs（同名文件覆盖，不删除其他文件），无需再传整包、无需腾出 2 GB 空间。旧版 WSL1 核心（`com.wsl1.core`）保留即可使用。
- **严格校验 tar 结束块**：旧解包器把 tar 流 EOF 当正常结束；旧环境打包中途异常退出时，截断的归档会被当作成功导入，导致体积最大的 `node_modules` 缺失或 `/usr/local/bin/codebuddy` 变成悬空链接。现在缺少 tar 结束零块会明确报「tar 数据不完整」。
- 新增内部接口 `repairLegacy` / `RootfsManager.mergeFromStream()`，`TarExtractor.extract(..., merge)` 支持合并模式。

## 1.28 — 2026-12-19

**旧环境导入改为流式解压，修复 478 MB 传完后报 `ENOENT`。**

- 去掉中间文件：PTY → base64 解码 → 管道 → `TarExtractor` 直接流式解压进 rootfs，不再先写 `cache/legacy-wsl1-import.tar.gz` 再复制一份到 `files/`（原先两份拷贝近 1 GB，系统清理缓存后源文件消失，下一步即 `ENOENT`）。
- 启动导入时删除 1.26/1.27 可能遗留在 cache 里的大文件，归还空间。
- 传输与解压两条线程的进度回调串行化，进度不乱序（同时显示「已接收 xx MB」与「已解包 xx MB」）。
- 空间不足时给出明确提示（剩余 < 1.5 GB 时事先提醒，`ENOSPC` 时显示当前剩余 MB）。

## 1.27 — 2026-12-18

**修复「从旧版 WSL1 导入旧环境」卡在「正在打开旧环境会话…」。**

- 不再先开交互式 bash 再往 PTY 写命令；直接把打包脚本作为 `openSession` 的参数传给 `/bin/bash --norc --noprofile -c "echo __AURA_BEGIN__; tar … | gzip -1 | base64; echo __AURA_END__"`，会话建立后立即执行并退出。
- 绑定（15 秒）、`isReady`（10 秒）、`openSession`（25 秒）、`closeSession`（2 秒）全部加超时；打开后 60 秒内收不到 `__AURA_BEGIN__` 判失败，接收空闲超时 180 秒。
- `openSession` 超时会自动取回旧核心 `logTail` 作为诊断，调用 `killBackgroundProcesses` 后重新绑定并重试一次；仍失败时附带旧核心最后的日志。
- 导入期间持有 `PARTIAL_WAKE_LOCK` 并保持屏幕常亮。
- 接收端改为 `available()` 轮询 + 超时，不再因阻塞 `readLine()` 卡死；只接收两个哨兵行之间的纯 base64 行。

## 1.26 — 2026-12-18

**独立包名 `com.auraasl.*`，新增「从旧版 WSL1 导入旧环境」。**

- 应用 ID / 命名空间、AIDL（`IWslCore` → `IAuraCore`）、签名级权限 `com.auraasl.core.permission.BIND_CORE`、SAF authority `com.auraasl.core.files`、原生库 `libauraaslcore.so` / `libauraaslshell.so` 全部切到新包名，可与旧版 WSL1 并存。
- rootfs 内部路径同步更名：`.auraasl`、`/usr/local/bin/auraasl-init`、`auraasl-boot.sh`、`99auraasl*`、`.auraasl-init.ver`、账号 `auraasl_<uid>` / `auraasl_g<gid>`；`cleanupLegacyNames()` 清理旧的 `wsl1-init`、`*.wsl1` profile 与旧账号名，避免覆盖新提示符。
- 新增 `LegacyImporter`：保留旧版 `com.wsl1.core` 的 AIDL 兼容层，以同签名权限绑定旧核心服务并打开旧会话，在旧环境里 `tar -cf - … | gzip -1 | base64`，经 PTY 传回新应用后解包安装。
- 主界面新增「从旧版 WSL1 导入旧环境」按钮与确认对话框。

## 1.25 — 2026-12-18

**项目更名 AuraASL（Aura Android Subsystem of Linux）。**

- 界面文案、应用名（`AuraASL 核心` / `AuraASL 终端`）、副标题、日志前缀与 tag 改为 AuraASL；本版仍沿用旧包名 `com.wsl1.*` 以便覆盖安装。
- guest 身份更新：主机名 `auraasl`、`uname -r = 6.8.0-auraasl-android`、`uname -v` 含 `(AuraASL)`、提示符 `root@auraasl:~#`、`/proc/version`、`/etc/hostname`、`/etc/hosts`。
- `migrateBrand()` 只迁移仍为旧默认值的 hostname / PS1 等，不覆盖用户自定义内容。

## 1.24 — 2026-12-18

**卡死诊断增强（不改变翻译行为）。**

- 卡住转储按线程组压缩：每个进程只列主线程一行（pid、线程数、会话、state、wchan、系统调用、tracer、CPU 时间），其余线程按（state、wchan、syscall）合并计数；补上 `clone3`（435）。
- 修复 `ld.so` 下进程名解析：跳过 `ld.so --library-path`、`--argv0` 的取值，显示真正程序名（node / bash 等）。
- 终端诊断缓冲区扩大（日志 tail 26 行，诊断输出 1800 → 2600 字符 / 24 行）。

## 1.23 — 2026-12-18

**修复翻译层「npm 与 rm 看到的路径不一致」。**

- 动态 ELF 的 `argv[0]` 泄漏真实 rootfs 路径：改为用 glibc `ld.so --argv0 <虚拟 argv0>` 启动（自动探测 `ld.so` 是否支持；脚本解释器同样处理），程序内看到的 `argv[0]`、`process.argv`、报错信息统一为虚拟路径。
- `openat(dirfd, "..")` 等带 `dirfd` 的 `..` 相对路径改为按 dirfd 实际目录解析，并把 `..` 钳制在 rootfs 根内；`openat` / `openat2` / `newfstatat` / `statx` / `faccessat` / `unlinkat` / `mkdirat` / `fchmodat` / `utimensat` / `inotify_add_watch` / `fchownat` / `mknodat` / `readlinkat` / `renameat(2)` / `linkat` / `symlinkat` / `execveat` 均按各自的 dirfd 翻译。
- 修复 `fts` / `rm -rf` 因 dev/ino 校验失败误报 `ENOENT`；`renameat` / `linkat` 两侧相对路径补齐翻译。
- 新增 `dirfd relative` 测试用例；自检探针新增「动态程序 argv[0]」「openat(dirfd, "..")」两项检查（探针版本升到 10）。

---

## 早期版本（1.0 – 1.22）

| 版本 | 日期 | 主要内容 |
| --- | --- | --- |
| 1.0 | 2026-12-12 | 最初四个同日构建：初始版、诊断入口修正（diag）、修复 `fork → exec` 双重 SIGSTOP 死锁导致 apt 永久 0% [Working]（fix）、`chown` 族调用假成功返回 0（perm） |
| 1.2 | 2026-12-12 | 修复 SIGCHLD 唤醒失效（ppoll 等待，每停点不再卡 1 秒）；版本串可核对 |
| 1.3 | 2026-12-12 | 诊断增加收发字节统计、exec argv 日志；bash 加 `-i` |
| 1.4 | 2026-12-12 | 启动参数改 `/bin/bash -i`，增加 `echo hi` 快速自检 |
| 1.5 – 1.6 | 2026-12-12 | 确认写、回显、读、渲染四条通路正常，问题定位在 guest shell 本身不执行、不出提示符 |
| 1.7 | 2026-12-12 | 引入静态链接探针 `/usr/local/bin/wsl1-init` 作为会话首进程，绕过 guest 动态链接环境获取硬诊断 |
| 1.8 | 2026-12-12 | 定位真因：`ld.so` 拿到虚拟路径时落到 Android 自带静态 mksh 上。改用真实路径 + `--library-path` 启动，Ubuntu bash 正常起来 |
| 1.9 | 2026-12-13 | 修复 1.8 中 `chown` 假成功实现多写代码引入的回归 |
| 1.10 | 2026-12-13 | 修复真实路径被翻译层二次翻译的问题 |
| 1.11 | 2026-12-13 | 关闭排障模式，界面回归正常终端 |
| 1.12 | 2026-12-13 | 处理 Android 应用沙箱不允许 `link()` 的限制 |
| 1.13 | 2026-12-13 | 修复 `groupadd` 打不开审计 socket 而直接退出的问题 |
| 1.14 | 2026-12-13 | 合并带上 1.13 的审计 socket 修复 |
| 1.15 | 2026-12-13 | 修复打开核心 APK 卡在「检查中…」触发 ANR |
| 1.16 | 2026-12-13 | 修复 `groupadd` 报 `lock file already used (nlink: 1)` |
| 1.17 | 2026-12-13 | 修复 npm 报 `ENOENT: no such file or directory, lstat '/data'` |
| 1.18 | 2026-12-13 | 尝试关闭作业控制，消除 `[n]+ Stopped / Done` 提示 |
| 1.19 | 2026-12-15 | 改用 `/etc/wsl1.bashrc` + `--rcfile` 关闭作业控制 |
| 1.20 | 2026-12-15 | 发现 1.19 的 rcfile 在真机上没被 bash 读取，调整实现 |
| 1.21 | 2026-12-15 | 定位 rc 文件里的 `set +m` 会被 bash 自己覆盖，改用 `PROMPT_COMMAND` 关闭作业控制 |
| 1.22 | 2026-12-15 | 新增 SAF `RootfsProvider`，在系统文件管理器里挂载 AuraASL Linux 根目录 |

> 说明：版本号从 1.0 直接到 1.2，没有 1.1 的发布产物。各版本安装说明与 APK 均保留在 `dist/` 与全部版本归档中。

---

## 升级与迁移提示

1. 两个 APK（核心 + 终端）都需要安装，同签名可直接覆盖；核心必须与终端同版本。
2. 从旧版 WSL1（`com.wsl1.core`）迁到 AuraASL：**先保留旧版不要卸载** → 安装新版两个 APK → 打开「AuraASL 核心」点「从旧版 WSL1 导入旧环境」→ 完成后进入「AuraASL 终端」验证软件与数据，再决定是否卸载旧版。
3. 如果已经用 1.28 或更早版本导入过、发现 `codebuddy` 等 npm 全局命令丢失：升级到 1.29 后点「补回旧版缺少的文件（npm 等）」，再完全退出并重开终端（已打开的 bash 不会重读 `.bashrc`）。
4. 导入旧环境需要腾出足够存储空间：旧 rootfs 压缩包约 478 MB，解包后通常占 1.2 GB 以上，建议至少预留 2 GB。补全模式只拉取关键目录，不占整包空间。
5. 1.30 起在「AuraASL 核心」授权存储权限后即可使用手机共享文件夹：手机 `内部存储/AuraASL` 就是 Linux 的 `/mnt/phone`，`/sdcard` 是全部内部存储；手机共享存储为 FUSE，程序/脚本请先拷到 `/root` 再 `chmod +x` 运行。
