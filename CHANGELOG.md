# AuraASL 更新日志

**AuraASL**（Aura Android Subsystem of Linux）是基于 Android 14 的 WSL1 风格 Linux 子系统：由 `AuraASL 核心`（ptrace + seccomp 翻译 aarch64 系统调用，在应用沙箱里模拟 chroot 运行 Ubuntu 24.04 LTS arm64 rootfs）与 `AuraASL 终端`（PTY 终端界面）两个 APK 组成。

- 最新版本：**1.32**（versionCode 32，构建串 `AuraASL/1.32 (built Dec 24 2026 21:06:56)`）
- 包名：`com.auraasl.core`（核心）/ `com.auraasl.shell`（终端）
- 签名 SHA-256：`9a3c4075193c55356bb6385044987a457144fcb9af946646437bbeec8e07252c`（所有版本同一签名，可直接覆盖安装）
- 包名沿革：1.24 及以前为 `com.wsl1.core` / `com.wsl1.shell`；1.25 更名 AuraASL 但仍用旧包名；**1.26 起独立为 `com.auraasl.*`**。新旧包名可同时安装，旧版 WSL1 核心保留时可用「从旧版 WSL1 导入旧环境」把旧 rootfs 迁移过来。

---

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
