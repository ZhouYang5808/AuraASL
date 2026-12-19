# AuraASL

> Aura Android Subsystem of Linux

在 Android 14 上跑一个 **Ubuntu 24.04 LTS (arm64)** 子系统。拆成两个 APK：

| APK | 包名 | 角色 |
|---|---|---|
| **AuraASL 核心** | `com.auraasl.core` | 前台服务 + ptrace 监管器：把 Linux 系统调用翻译成 Android 能执行的语义；管理 rootfs 与 PTY |
| **AuraASL 终端** | `com.auraasl.shell` | 终端模拟器：通过 AIDL 拿到跨进程的 PTY master fd，直接读写 |

两个包用同一签名，靠 `signature` 级权限互相认证；运行期没有任何全局可写 socket 或文件暴露给别的应用。

---

## 1. 先说清楚「syscall 翻译」在 Android 上意味着什么

WSL1 在 Windows 上必须做 syscall 翻译，因为 Windows 内核不是 Linux —— `lxcore.sys` 把 `open()`/`fork()` 这套 ABI 重写成 NT 系统调用。

**Android 的内核就是 Linux**，`/proc/version` 上面写的是 `6.x.y-android`，`aarch64` 的 syscall 号跟 Ubuntu 完全一致。所以在这里「翻译」不是 ABI 层面的翻译，而是补上 Android 缺的三样东西：

1. **命名空间**：应用没有 `chroot` 权限，绝对路径 `/etc/passwd` 会落到宿主的 `/etc/passwd`。→ 用 `ptrace` 逐 syscall 改写路径参数，等于在用户态造了一个 chroot。
2. **语义仿真**：`mount()`、`chown()`、`setuid()`、`uname()` 在应用沙箱里要么被 SELinux 拒绝、要么没有意义。→ 拦截并给出「看起来成功」的结果（fakeroot），否则 `dpkg` / `apt` 根本跑不下去。
3. **设备与伪文件桥接**：rootfs 里的 `/proc`、`/sys`、`/dev` 是空的，而 Android 的真实 `/proc` 对应用又只开放一部分。→ 把 `/proc`、`/sys`、`/dev` 穿透到真实节点，再把少数关键文件（`/proc/version`、`/proc/cpuinfo`、`/proc/mounts`、`/proc/meminfo`…）替换成我们合成的版本。
4. **执行链**：ELF 的 `PT_INTERP`（`/lib/ld-linux-aarch64.so.1`）和 `#!` 的 shebang 都是绝对路径，内核会在**真实根**里打开它们，必然 `ENOENT`。→ 拦截 `execve`，自己按内核语义重新拼 argv，直接 exec 解释器。

这些活跟 WSL1 在 `lxcore.sys` 里做的属于同一类工程：**syscall 重定向 + 语义仿真 + 文件系统视图重建**，只是宿主内核从 NT 换成了 Linux。

### 具体翻译表

| Linux syscall / 资源 | Android 上的问题 | 本项目的处理 |
|---|---|---|
| `openat` `statx` `newfstatat` `readlinkat` `chdir` `mkdirat` `unlinkat` `renameat` `linkat` `utimensat` `truncate` … | 绝对路径落在宿主根 | 入口改写 `rootfs + path`，词法规范化并夹紧在 rootfs 内 |
| `symlinkat` | 绝对目标会被内核按真实根解析 | 把绝对目标就地改成相对目标 |
| `execve` `execveat` | `PT_INTERP` / shebang 绝对路径打不开 | 动态 ELF → 直接 exec `ld-linux-aarch64.so.1 --library-path … prog`；脚本 → 手工展开 shebang；静态 ELF → 原样 exec |
| `readlink` `readlinkat` `getcwd` | 返回宿主真实路径 | 出口把 rootfs 前缀剥掉（反翻译） |
| `uname` | 显示 Android 内核 | 出口改写为 `Linux 6.8.0-auraasl-android aarch64` |
| `getuid` `geteuid` `getgid` `getegid` | 返回 app uid（如 10234） | 出口改成 `0`（fakeroot） |
| `chown` `fchownat` `setuid` `setgid` `setgroups` `setresuid` … | 无权限，`EPERM` | 假装成功，返回 0 |
| `mount` `umount2` `chroot` `pivot_root` `reboot` | `EPERM` | 假装成功 |
| `/proc/version` `/proc/cpuinfo` `/proc/meminfo` `/proc/filesystems` `/proc/mounts` `/proc/self/mountinfo` | 被 Android 裁剪 / 不可读 | 重定向到 `<rootfs>/.auraasl/*` 下的合成文件 |
| `/proc` `/sys` `/dev` 其余节点 | rootfs 里是空目录 | 穿透到真机节点（`/dev/null`、`/dev/pts/*`、`/proc/self/fd/*` 都能用） |
| `/dev/shm` | 真机上不存在 | 指到 rootfs 内的可写目录 |
| PTY / `ioctl(TIOCGWINSZ)` | — | 真 PTY，内核直接支持；窗口大小通过 `TIOCSWINSZ` 同步 |
| DNS | rootfs 里没有可用 `resolv.conf` | 从 `ConnectivityManager` 取当前网络 DNS 写进 `/etc/resolv.conf` |

---

## 2. 架构

```
┌──────────────────────── AuraASL 终端 (com.auraasl.shell) ────────────────────────┐
│  TerminalView ── TerminalEmulator (VT100/xterm 子集, 256 色, 备用屏, 回滚) │
│         │  bytes                                                          │
│         ▼                                                                 │
│   PTY master fd ◄──── AIDL: SessionHandle{id, ParcelFileDescriptor} ───┐   │
└───────────────────────────────────────────────────────────────────────│───┘
                                                                        │
┌──────────────────────── AuraASL 核心 (com.auraasl.core, :core 进程) ─────────│───┐
│  CoreService (前台服务, signature 权限)                                 │   │
│    └─ RootfsManager: 下载/解包/修补 Ubuntu 24.04 arm64 rootfs           │   │
│    └─ Native.startSession() ──► 请求队列（不 fork）                     │   │
│                                     │                                   │   │
│                              ┌──────▼──────────────────────────────┐    │   │
│                              │ 监管线程 (super.c) —— 唯一 tracer    │    │   │
│                              │ poll(self-pipe) + waitpid(WNOHANG)  │    │   │
│                              │  ├ 收到请求: posix_openpt+fork+exec  │    │   │
│                              │  └ 收到 SIGCHLD: waitpid 收割停点    │    │   │
│                              │ seccomp 只放行关心的 syscall 进来    │    │   │
│                              │  入口: 改写路径 / 替换 exec / 假返回 │    │   │
│                              │  出口: 修返回值 / 反翻译 / uname     │    │   │
│                              └──────┬──────────────────────────────┘    │   │
│                                     │ ptrace                          │   │
│                              ┌──────▼──────────────────────────────┐    │   │
│                              │ bash → apt → dpkg → … (Ubuntu ELF)  │    │   │
│                              │ 全部跑在 <files>/rootfs 里           │    │   │
│                              └─────────────────────────────────────┘    │   │
└─────────────────────────────────────────────────────────────────────────┘
```

### 关键实现点

**tracer 必须和 fork 在同一个线程**：Linux 的 ptrace 归属是线程而不是进程。`PTRACE_TRACEME` 之后，只有真正调用 `fork()` 的那个线程能 `wait` 到这个子进程，别的线程 `waitpid` 直接 `ECHILD`。所以 `openSession` 不自己 fork，而是把请求塞进队列、由监管线程统一 `fork + wait`。这一条决定整个子系统是不是「活着」。

**监管线程用 self-pipe 等停点（不是 `signalfd`）**：它同时要处理「新会话请求」和「syscall 停点」。阻塞 `waitpid` 收不到请求，轮询又会让每个 syscall 慢几十毫秒。

`signalfd` 看起来最合适，但**在这里是错的**：`signalfd` 要求 `SIGCHLD` 在进程的每个线程里都被阻塞，而我们活在 ART 进程里 —— 几十个 Java 线程都没阻塞它，内核会把 `SIGCHLD` 投给它们，默认动作是「忽略」，`signalfd` 一个事件也收不到。上一版就死在这：子进程停在第一个 syscall 上，没人恢复，终端永远空白。

现在改成 `SIGCHLD` 处理器往 self-pipe 写一个字节（`write` 是 async-signal-safe 的，谁收到都算数），监管线程 `poll(pipe)` 醒来后非阻塞 `waitpid(WNOHANG)` 整批收割（一次最多 64 个），再回去看 spawn 队列。`test_supervisor_wake.c` 专门用一个「4 个不屏蔽 SIGCHLD 的线程」复现 ART 环境，验证这条路不会丢唤醒。

**栈上临时区（不是 arena）**：翻译后的路径要写回被跟踪进程的地址空间。早期做法是在 tracee 里 `mmap` 一块「竞技场」，但那要求 tracee 恰好停在可注入的位置，并且每次 `execve` 后地址空间被换掉、必须抢在新程序第一个 syscall 之前重建 —— 而重建本身又需要注入 syscall，很容易踩掉正在处理的那次调用。现在改成直接写 tracee 的栈：`sp` 下方（red zone 之外）本来就是未使用区域，在 syscall 入口停点上写入，内核执行该调用时一定读得到。每次入口停点重置游标，不碰 tracee 的映射布局，也没有 exec 后重建的问题。改写失败时直接拒绝这次 syscall（返回 `EACCES`），**绝不回落到真实根**。

**seccomp-bpf 只拦关心的调用**：子进程 exec 前装一个 filter，只有 `g_spec` 表里的 syscall（`openat`/`statx`/`execve`/`uname`…）返回 `SECCOMP_RET_TRACE`，其余全部 `ALLOW`。于是 `read`/`write`/`mmap`/`brk`/`futex` 这些高频调用**完全不产生停点**，`apt` 的速度才接近原生。需要出口修正的（`getuid`/`uname`/`getcwd`/`readlinkat`/`mount`）才用 `PTRACE_SYSCALL` 多停一次，其余都是 `PTRACE_CONT` 一把过。自动 attach 的子进程不会继承 ptrace 选项，所以要在它那个 `SIGSTOP` 停点上重设 `PTRACE_O_TRACESECCOMP`，否则 filter 里的 `RET_TRACE` 会直接变成 `ENOSYS`。

**多线程**：`PTRACE_O_TRACECLONE/FORK/VFORK` 全开，单监管线程统一收割。`execve` 的出口停会被 `PTRACE_EVENT_EXEC` 取代，所以那里要手动把状态机归零。

**fd 所有权**：master fd 由 Java 侧的 `ParcelFileDescriptor` 持有，`dup()` 一份交给客户端；关闭会话时先 `SIGHUP` 子进程，再关 master，slave 端立刻 `EIO`。

---

## 3. 构建

```bash
./build.sh            # debug
./build.sh release    # release（沿用同一个 debug key 签名，方便自签安装）
```

依赖：JDK 17+、Android SDK（platform 34 / build-tools 34.0.0）、NDK `26.1.10909125`、CMake ≥ 3.18。
`build.sh` 会先跑两遍 host 侧测试（`test_path.c` 验证路径翻译，`test_supervisor_wake.c` 验证监管线程唤醒），再编两个 APK，产物在 `dist/`。

用 Android Studio 直接 `Open` 这个目录也可以（wrapper 已带，Gradle 8.9 + AGP 8.5.2）。

产物：

```
dist/wsl1-core.apk     ~68 KB
dist/wsl1-shell.apk    ~66 KB
```

## 4. 使用

1. 装两个 APK（顺序无所谓，但两个必须是同一签名）：
   ```bash
   adb install -r dist/wsl1-core.apk
   adb install -r dist/wsl1-shell.apk
   ```
2. 打开 **AuraASL 核心** → 「安装 / 修复 Ubuntu 24.04 (ARM64)」。
   默认从清华镜像下载 `ubuntu-base-24.04.5-base-arm64.tar.gz`（约 30MB），失败自动切中科大 / 官方源。
   也可以点「从本地 tar.gz 导入」用自己准备的 Ubuntu base rootfs 离线安装。
3. 打开 **AuraASL 终端** → 「打开 Ubuntu 终端」，得到 `root@auraasl:~#`。
   终端页顶部有一条状态栏（`已连接 · 等待 shell 输出…` → `运行中 · /bin/bash · 会话 N`），
   截图时能直接看出当前处在哪一步。
4. 需要装包时先 `apt update`，再 `apt install <pkg>`（fakeroot 让 dpkg 以为自己有 root）。

终端页**允许截屏 / 录屏**：`TerminalActivity` 在 `onCreate` 里主动
`clearFlags(FLAG_SECURE)`，并在 Android 13+ 上 `setRecentsScreenshotEnabled(true)`。
本应用没有任何需要防截屏的内容，之前看起来像「私密页」（截图全黑）是因为
终端一直在等一个永远不会来的字节，整页就是纯黑 —— 根因在上面的 4.4 节。

### 验证状态

已经在本仓库的构建环境里验证过的：

* 两个 APK 都能干净构建（Android SDK 34 / NDK 26.1 / CMake，arm64-v8a）
* 清单正确：`minSdk 26`、`targetSdk 28`、`compileSdk 34`；核心服务的 `signature` 权限、`:core` 独立进程
* 两个 APK 的签名证书 SHA-256 一致，signature 级权限可互相认证
* `libauraaslcore.so` / `libauraaslshell.so` 已按 arm64-v8a 打进包并会被解压到 `nativeLibraryDir`
* 路径翻译层（`path.c`）的 host 单元测试全绿：绝对/相对/`..` 夹紧、`/proc` `/sys` `/dev` 穿透、伪文件重定向（含 `/proc/sys`）、反翻译、符号链接相对化
* native 七个编译单元在 NDK 26.1 / arm64-v8a 下零 warning 编译并链接
* 监管线程唤醒机制（`test_supervisor_wake.c`）：用 4 个「不屏蔽 SIGCHLD 的线程」模拟 ART 环境，
  验证「SIGCHLD 处理器写 self-pipe + 非阻塞 waitpid」能完整走完 `SIGSTOP → exec → exit`；
  同一场景下 `signalfd` 版本 3 秒内毫无反应（就是上一版卡死的直接证据）
* 应用层 seccomp 的 SIGSYS 兜底（`test_seccomp_sigsys.c`）：叠加一个 `RET_TRAP` 过滤器模拟 Android 白名单，
  验证 tracer 能把 `SIGSYS` 改写成 `-ENOSYS` 并让 guest 继续运行（这一版「exec 后被信号 31 杀掉」的根因）
* 分层基准（`bench_layers.c`，每次构建打印）：读 tracee 字符串 0.25 us/次（1 次 `process_vm_readv`）、
  线程状态查找 0.001 us/次；旧实现在「字符串贴页尾」时返回 -1（放弃翻译），已被基准钉住
* 终端快照与回滚定位（`tools/termtest/SnapshotTest.java`）：纯 JVM 跑，校验 `snapshot()` 的行映射、
  光标位置、回滚 5 行后首行与 `historyLine()` 一致
* 终端列数：字号改 dp 后按 `1080px / (density × 13 × 0.6)` 计算，density 3.5 时约 39 列，
  触发自适应后落到 46 列；旧写法 `scaledDensity × 14`（fontScale 1.3）算出 28 列 —— 与截图完全一致
* 访客系统补丁进包：`mirrors.tuna.tsinghua.edu.cn/ubuntu-ports`、`ForceIPv4`、
  `99auraasl-network` 均在 `classes.dex` 中；`ensureGuestTweaks()` 走 `writeIfChanged()`，
  文件没变时一个字节都不写

**没有**在这台机器上验证过的（构建环境是 x86_64，没有 arm64 设备）：

* 真机上的 ptrace 行为：`PTRACE_EVENT_SECCOMP` 停点、`PTRACE_EVENT_EXEC`、自动 attach 子进程的选项继承
* 各厂商 ROM 的 SELinux 差异（是否允许 `posix_openpt`、`process_vm_readv`、`seccomp`）
* `apt`/`dpkg` 的完整跑通

换句话说：**代码是按可运行的标准写的、能构建、能安装，但第一次上真机需要按第 6 节看日志**。


### 这一版：把每个停点的成本压到最低

先算清楚一次「路径 syscall」在 tracer 里到底花在哪。seccomp 模式下，一次 `openat` 会产生：

```
waitpid（拿到停点）
  → PTRACE_GETREGSET     读寄存器（x8=syscall 号，以及路径指针）
  → process_vm_readv     读 tracee 里的路径字符串
  → 翻译（纯 CPU，约 0.2 us）
  → process_vm_writev    把翻译后的路径写回 tracee 栈
  → PTRACE_SETREGSET     改 x0
  → PTRACE_CONT          放行
```

每一行都是一次陷入内核；`GETREGSET`/`SETREGSET`/`CONT` 还带着 ptrace 的额外检查。
**固有成本压不下去，能压的只有"多做的那几次"**，这一版逐条砍：

| 位置 | 原来 | 现在 | 收益 |
|---|---|---|---|
| `mem.c` 读路径字符串 | 一次读 128 字节，读不满就判定失败 | 按页对齐、接受短读，读到 NUL 即成功 | **改掉一个功能缺陷**（见下），往返次数固定为 1 |
| `mem.c` 栈上临时区 | 每次 `wmem_scratch_reset()` 里再 `GETREGSET` 一次拿 `sp`，再 `process_vm_readv` 探一字节确认可写 | 直接用入口停点已经读到的 `sp`；不探测，写失败就是失败 | 每个停点少 2 次陷入 |
| `super.c` 回写寄存器 | 不管改没改都 `SETREGSET` | 先 `memcmp` 整个 `pt_regs`，没变就不写 | `/proc`、`/dev` 穿透和相对路径都省 2 次上下文切换 |
| `super.c` 等待下一个停点 | 处理完一个就 `poll` 睡下去，等 `SIGCHLD`→管道→唤醒→`read` | 处理完先 `waitpid(WNOHANG)` 自旋最多 200 次，把这一串突发停点一口气收完，真闲下来再睡 | 突发输出时省掉每一次的"睡眠→信号→唤醒"整圈 |
| `super.c` 高频日志 | 每次 `exec`、每个进程退出都写 logcat（一次十几微秒 + 抢锁） | 前 20 条全打，之后每 100/200 条打一条 | apt 这种上千次 exec 的场景省几十到上百毫秒 |
| `super.c` 状态/规格查找 | 每停点线性扫 4096 槽 + 40 多条规格表 | 直接映射缓存命中 + 按 syscall 号下标取值 | 每个停点省 ~0.1 us（不是大头，但不该白花） |
| `path.c` 重定向分派 | 每条路径依次 `strcmp` 9 条重定向表 + 4 次前缀比较，命中才 `snprintf` 拼接 | 先看第 2 个字符，`/usr` `/etc` `/home` 一次比较就返回；拼接改 `memcpy` | 省掉每条路径十几次字符串比较（绝对值小，但不该白花） |

「读路径字符串」那条顺带修掉了一个**功能性缺陷**：旧实现一次读 128 字节，只要路径后面紧跟着
未映射页（栈顶的 `argv`/`env`、堆块尾部都是这样），`process_vm_readv` 就返回短读，
旧代码把短读当成"读不到"，于是**这条路径完全没有被翻译**，直接以真实根去访问 —— 表现是
莫名其妙 `No such file`。新实现按页对齐读，短读说明这一页到头了，字符串必然已经在里面结束。

设备上的数字直接看**状态栏**（每 5 秒刷新一次）或者日志：

```
运行中 · 会话 1 · 18342 停点/秒 · 9.4 us/停点 · seccomp-bpf
```

日志里是完整的一行：

```
性能：18342 停点/秒，11020 次路径改写/秒，9.4 us/停点，模式=seccomp-bpf      ← 示例数值
```

* **`模式=全量 ptrace`** 说明这个 ROM 上 `seccomp` 没装上，每个 syscall 都要停两次（连 `read`/`write` 都停），
  慢一个数量级就来自这里，不是翻译逻辑的问题；
* **`us/停点`** 超过 30 就说明有东西在拖后腿（日志刷屏、`/proc` 读串、或 CPU 被限频）；
* **`停点/秒`** 是当前负载：`ls -l /usr/bin` 这种量级在几千到几万，`apt install` 更高；
  拿它乘 `us/停点` 就是监管线程吃掉的 CPU 比例，接近 100% 说明瓶颈确实在这层。

### 这一版：`apt-get update` 卡在 `Get:1` 不动 / 日志只剩一条

两个互不相关的缺陷叠在一起，表现却很像"程序挂了"：

**1. 终端一屏只有 28 列**（`TerminalView`）

字号用的是 `scaledDensity * 14`（也就是 sp），会跟随系统「字体大小 / 显示大小」放大。
用户把字体调大后，字号从 13sp 变成 17sp，1080px 宽的屏只剩 28 列：

```
E: The package cache file is        ← 28 字符就折行
corrupted
```

后果是连锁的：apt 每行 80 列的输出被折成三行，几百行日志几秒把回滚缓冲冲干净 ——
屏幕看起来就是"只剩最后一条"；而且 `openSession()` 里还写着 `Math.max(40, cols)`，
PTY 告诉 apt "你有 40 列"、终端按 28 列折行，每一行都被错位截断。

修法是终端字号改用 **dp（物理尺寸）**，并且保证一屏至少 **46 列**（字号最多降到 10.5dp）；
`openSession()` 直接使用视图算出来的列数，不再自己加下限。

**2. apt 源指向 `ports.ubuntu.com`**（`RootfsManager`）

arm64 的 ubuntu-base 默认源是 `http://ports.ubuntu.com/ubuntu-ports`。国内直连的典型表现
就是截图里那行：TCP 连上了、Content-Length 报出来了（`[256 kB]`），然后再也不回数据。
apt 默认 http 超时是 **120 秒**，所以看起来就是"卡住不动，Ctrl+C 才有反应"。

现在 `writeRuntimeFiles()` 每次开会话前都会幂等地改写访客系统：

| 文件 | 内容 |
|---|---|
| `etc/apt/sources.list.d/ubuntu.sources` | 清华 `ubuntu-ports`（http，不依赖 ca-certificates） |
| `etc/apt/sources.list` | 清空（否则老源与 deb822 源并存，每次 update 都要去官方源超时一遍） |
| `etc/apt/apt.conf.d/99auraasl-network` | `Timeout 15`、`Retries 1`、`ForceIPv4 true`（国内到镜像站的 IPv6 常黑洞） |
| `var/cache/apt/*pkgcache.bin` | 小于 64KB 的视为被 Ctrl+C 打断的半截文件，直接删掉重建（正常是几十 MB） |

DNS 也修了：开了「私人 DNS」的 ROM，`getDnsServers()` 返回 `127.0.0.1`，
写进 rootfs 后访客里的 glibc 一个包都解析不了，apt 会卡在 connect 上。现在会过滤回环地址，
没有可用 DNS 时回退到 `223.5.5.5` / `119.29.29.29`（原来用的 `8.8.8.8` 在部分网络下是黑洞）。

**3. 顺手加的诊断**

状态栏在输出停了 12 秒后会变成 `已 12 秒无输出 · 2 停点/秒 · seccomp-bpf`。
这个组合能直接区分两种卡法：停点/秒还很高 = 真的卡在系统调用；接近 0 = 进程在等外部事件（网络）。



## 4. 已知限制（都是设计取舍，不是 bug 没修）

| 限制 | 原因 | 影响 |
| **targetSdk = 28** | Android 10 起 SELinux 对 `untrusted_app_29+` 禁止 exec 应用私有目录里的文件（W^X）。AuraASL 必须从 rootfs exec Ubuntu 的 ELF。targetSdk ≤ 28 落在 `untrusted_app_27` 域，仍然允许（Termux 同款做法） | 不能在 Google Play 上架；侧载完全正常；Android 14 上可安装运行 |
| 没有真正的 root | 应用无法 `setuid`/`mount` | 全部是用户态仿真。`chown` 只改「看起来的」owner，`ls -l` 显示的属主是假的 |
| 作业控制是最小实现 | 组停（`SIGTSTP`/`SIGTTIN`/`SIGTTOU`）用 `PTRACE_SYSCALL(0)` 保持停止、`SIGCONT` 恢复；没有 `PTRACE_LISTEN` 的精确语义 | `Ctrl-Z` + `fg`/`bg`/`jobs` 可用；`kill -STOP` 也生效 |
| 绝对符号链接 | 内核解析符号链接用真实根 | 解包时会把 rootfs 里已有的绝对链接改成相对；运行期 `symlink()` 被拦截后同样改写 |
| `mknod` 只仿真设备节点 | 应用没有 `CAP_MKNOD` | FIFO/socket 正常创建；`mknod ... c 1 3` 返回成功但不建文件（`/dev/null` 之类本来就走真机节点） |
| `/proc/sys` 是仿真文件树 | Android 上真节点只读 | `sysctl -w` / `sysctl -a` 不再报错，读到的 `vm.swappiness` 等是预设值，**不真的改内核参数** |
| 32 位 | `aarch64` only | 不支持 armeabi-v7a；rootfs 也是 arm64 |

## 5. 调试

```bash
adb logcat -s wsl1:* wsl1-core:*
```

* `wsl1` —— native 层（会话、arena、exec 计划）
* `wsl1-core` —— Java 服务层（rootfs、会话创建）
* `wsl1-shell` —— 终端层

监管器默认只打关键日志，`Native.startSession(..., verbose=1, ...)` 打开后会逐 syscall 打印（非常吵，只在排查时用）。

## 6. 目录

```
core/                                   AuraASL 核心 APK
  src/test/                              host 侧单测（路径翻译 / 监管器唤醒）
  src/main/aidl/com/wsl1/core/          IAuraCore / IPrepareCallback / SessionHandle
  src/main/java/com/wsl1/core/
    CoreService.java                    前台服务 + AIDL 实现
    RootfsManager.java                  下载 / 解包 / 修补 / 运行期伪文件
    TarExtractor.java                   极简 tar 解包（ustar + GNU longname + pax）
    Native.java                         JNI 入口
  src/main/cpp/
    wsl1.h                              结构体与接口
    path.c                              命名空间翻译（可单独在 host 上测试）
    mem.c                               tracee 内存读写 + 栈上临时区
    log.c                               logcat + 进程内日志环形缓冲区
    elf.c                               PT_INTERP / shebang 解析，exec 计划构造
    super.c                             ptrace 监管主循环 + syscall 表 + seccomp filter
    session.c                           spawn 请求队列 / PTY / fork / 会话生命周期
    jni.c                               JNI 绑定
  src/test/test_path.c                  host 侧单元测试：路径翻译
  src/test/test_supervisor_wake.c       host 侧回归测试：监管线程唤醒（模拟 ART 线程抢 SIGCHLD）

shell/                                  AuraASL 终端 APK
  src/main/java/com/wsl1/shell/
    TerminalActivity.java               会话生命周期 + 底部功能键
    TerminalView.java                   渲染 / 输入 / 回滚
    TerminalEmulator.java               VT100/xterm 子集解析
    CoreClient.java                     AIDL 绑定
    Pty.java                            窗口大小 ioctl
  src/main/cpp/pty.c
```
