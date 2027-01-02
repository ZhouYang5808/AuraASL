#!/usr/bin/env bash
#
# 一键构建四个 APK（核心 / 终端 / 桌面 / 浏览器）。
#   ./build.sh            构建 debug 版（默认）
#   ./build.sh release    构建 release 版（用同一个 debug key 签名，方便自签安装）
#
set -euo pipefail
cd "$(dirname "$0")"

VARIANT="${1:-debug}"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"

need() { command -v "$1" >/dev/null 2>&1 || { echo "缺少依赖：$1"; exit 1; }; }
need java

if [ -z "$SDK" ]; then
  for c in "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" /opt/android-sdk; do
    [ -d "$c" ] && SDK="$c" && break
  done
fi
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  cat <<'EOF'
找不到 Android SDK。请任选一种方式：

  A. 用 Android Studio 打开本工程，它会自动装好 SDK/NDK；
  B. 命令行安装：
     export ANDROID_SDK_ROOT=$HOME/android-sdk
     mkdir -p $ANDROID_SDK_ROOT/cmdline-tools
     curl -LO https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
     unzip commandlinetools-linux-*.zip -d $ANDROID_SDK_ROOT/cmdline-tools
     mv $ANDROID_SDK_ROOT/cmdline-tools/cmdline-tools $ANDROID_SDK_ROOT/cmdline-tools/latest
     yes | $ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager --licenses
     $ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager \
        "platform-tools" "platforms;android-34" "build-tools;34.0.0" "ndk;26.1.10909125" "cmake;3.22.1"
EOF
  exit 1
fi

echo "SDK = $SDK"
echo "sdk.dir=$SDK" > local.properties

# CMake：优先用 SDK 自带的，其次用系统 cmake
if [ -x "$SDK/cmake/3.22.1/bin/cmake" ]; then
  echo "cmake.dir=$SDK/cmake/3.22.1" >> local.properties
elif command -v cmake >/dev/null 2>&1; then
  echo "cmake.dir=$(dirname "$(dirname "$(command -v cmake)")")" >> local.properties
fi

GRADLE="${GRADLE:-./gradlew}"
[ -x "$GRADLE" ] || GRADLE="gradle"

echo "==> 编译 native 单元测试并运行"
if command -v gcc >/dev/null 2>&1; then
  gcc -O1 -I core/src/main/cpp core/src/main/cpp/path.c core/src/test/test_path.c -o /tmp/auraasl_test_path
  /tmp/auraasl_test_path

  # 审计 socket：shadow 的 groupadd/useradd 开 NETLINK_AUDIT 被沙箱拒绝后
  # 直接 abort，apt 解包时 postinst 全挂（exit 82）。这里守常数与 errno 集合
  gcc -O1 -Wall -I core/src/main/cpp core/src/test/test_audit.c -o /tmp/auraasl_test_audit
  /tmp/auraasl_test_audit

  # 监管线程唤醒机制（SIGCHLD 处理器 + self-pipe + 非阻塞 waitpid）
  # 这是"终端一直空白"的根因所在，用 4 个不屏蔽 SIGCHLD 的线程模拟 ART
  gcc -O1 -pthread core/src/test/test_supervisor_wake.c -o /tmp/auraasl_test_wake
  timeout 30 /tmp/auraasl_test_wake

  # 应用层 seccomp 的 SIGSYS 兜底：Android 白名单外的 syscall 会被 TRAP 成 SIGSYS，
  # glibc 启动时的 rseq / set_robust_list 正好中招（这一版"exec 后被信号 31 杀掉"的根因）
  gcc -O1 -Wall core/src/test/test_seccomp_sigsys.c -o /tmp/auraasl_test_sigsys
  set +e
  timeout 30 /tmp/auraasl_test_sigsys
  SIGSYS_RC=$?
  set -e
  if [ "$SIGSYS_RC" -eq 77 ]; then
    echo "（跳过：当前环境不允许 ptrace / seccomp）"
  elif [ "$SIGSYS_RC" -ne 0 ]; then
    echo "SIGSYS 兜底测试失败（rc=$SIGSYS_RC）"
    exit "$SIGSYS_RC"
  fi

  # seccomp 过滤器（1.32）：二分查找 + K_FAKE0/getuid 内核直接返回，生成之后
  # 既要过解释器逐条核对，也要真的装进内核跑一遍
  gcc -O1 -Wall -Wextra -I core/src/main/cpp \
      core/src/main/cpp/seccomp_filter.c core/src/test/test_seccomp_filter.c \
      -o /tmp/auraasl_test_secf
  timeout 30 /tmp/auraasl_test_secf

  # 全量 ptrace 模式的入口/出口判定（1.33 修复）：EXEC 事件后内核仍会补
  # execve 的出口停，必须用 PTRACE_GET_SYSCALL_INFO 分清，不能靠 stage 交替
  gcc -O1 -Wall -Wextra core/src/test/test_syscall_stage.c -o /tmp/auraasl_test_stage
  set +e
  timeout 30 /tmp/auraasl_test_stage
  STAGE_RC=$?
  set -e
  if [ "$STAGE_RC" -eq 77 ]; then
    echo "（跳过：当前环境不允许 ptrace）"
  elif [ "$STAGE_RC" -ne 0 ]; then
    echo "全量 ptrace 入口/出口判定测试失败（rc=$STAGE_RC）"
    exit "$STAGE_RC"
  fi

  # tracee 内存批量读写（1.33）：argv 指针数组 / 多串一次 readv、字符串池一次 writev
  gcc -O1 -Wall -Wextra -DWSL1_HOSTTEST -I core/src/main/cpp \
      core/src/main/cpp/mem.c core/src/test/test_mem.c -o /tmp/auraasl_test_mem
  set +e
  timeout 30 /tmp/auraasl_test_mem
  MEM_RC=$?
  set -e
  if [ "$MEM_RC" -eq 77 ]; then
    echo "（跳过：当前环境不允许 ptrace）"
  elif [ "$MEM_RC" -ne 0 ]; then
    echo "内存批量读写测试失败（rc=$MEM_RC）"
    exit "$MEM_RC"
  fi

  # exec 计划（1.33）：一次 open 探测、字符串池一次写入、脚本嵌套 ld.so、
  # 超长 argv 回退；用宿主自己的动态 ELF 构造假 rootfs，不依赖交叉编译器
  gcc -O1 -Wall -Wextra -DWSL1_HOSTTEST -I core/src/main/cpp \
      core/src/main/cpp/elf.c core/src/main/cpp/path.c core/src/main/cpp/mem.c \
      core/src/test/test_elf.c -o /tmp/auraasl_test_elf
  timeout 30 /tmp/auraasl_test_elf

  # 分层基准（只打印，不作为构建门禁）：读串与状态查找两层的单次成本
  gcc -O2 -DWSL1_HOSTTEST -I core/src/main/cpp \
      core/src/main/cpp/mem.c core/src/test/bench_layers.c -o /tmp/auraasl_bench
  set +e
  timeout 60 /tmp/auraasl_bench
  set -e

  # 图形应用桥（1.35）：假显示服务 + 假 RFB 服务，验证分块像素 / 指针键盘转换 / CLOSED 退出
  if command -v python3 >/dev/null 2>&1; then
    gcc -O1 -Wall -Wextra tools/aura-x11/aura-x11.c -o /tmp/auraasl_x11_bridge
    timeout 60 python3 tools/aura-x11/test_bridge.py /tmp/auraasl_x11_bridge
    # 端到端（可选）：真实 Xvfb + x11vnc + 桥 + 假显示服务 + 真 X11 窗口，验证画面 / 输入 / 关闭
    if command -v Xvfb >/dev/null 2>&1 && command -v x11vnc >/dev/null 2>&1; then
      timeout 90 python3 tools/aura-x11/test_e2e_host.py /tmp/auraasl_x11_bridge
    fi
  fi
else
  echo "跳过 native 测试（没有 gcc）"
fi

# 终端快照（绘制在锁外进行）+ 回滚定位：纯 Java，不需要 Android 运行时
if command -v javac >/dev/null 2>&1; then
  rm -rf /tmp/auraasl_termtest && mkdir -p /tmp/auraasl_termtest
  javac -d /tmp/auraasl_termtest -sourcepath shell/src/main/java \
        tools/termtest/com/auraasl/shell/SnapshotTest.java
  java -cp /tmp/auraasl_termtest com.auraasl.shell.SnapshotTest

  # 桌面（1.34 图形化第一步）：分体键盘几何 / 文本缓冲 / 迷你终端，纯逻辑单测
  rm -rf /tmp/auraasl_desktoptest && mkdir -p /tmp/auraasl_desktoptest
  javac -encoding UTF-8 -d /tmp/auraasl_desktoptest -sourcepath "desktop/src/main/java:tools/desktoppreview/src" \
        desktop/src/test/java/com/AuraASL/desktop/DesktopCoreTest.java
  java -cp /tmp/auraasl_desktoptest com.AuraASL.desktop.DesktopCoreTest

  # 浏览器（1.0）：规则引擎 / gzip 解码改写 / 本地 HTTP 代理（含 POST 与 CONNECT 隧道），纯 Java 宿主单测
  rm -rf /tmp/auraasl_browsertest && mkdir -p /tmp/auraasl_browsertest
  javac -encoding UTF-8 -d /tmp/auraasl_browsertest \
        -sourcepath "browser/src/main/java:tools/browsertest/src" \
        browser/src/main/java/com/AuraASL/browser/RuleEngine.java \
        browser/src/main/java/com/AuraASL/browser/HttpRewrite.java \
        browser/src/main/java/com/AuraASL/browser/LocalProxy.java \
        tools/browsertest/src/com/AuraASL/browser/BrowserHostTest.java
  timeout 90 java -cp /tmp/auraasl_browsertest com.AuraASL.browser.BrowserHostTest

  # 浏览器下载（桌面 1.12）：文件名解析 / 清洗 / 重名 / HTTP 重定向 / data: URL，纯 Java 宿主单测
  rm -rf /tmp/auraasl_dltest && mkdir -p /tmp/auraasl_dltest
  javac -encoding UTF-8 -d /tmp/auraasl_dltest \
        -sourcepath "browser/src/main/java:tools/browsertest/src" \
        browser/src/main/java/com/AuraASL/browser/DownloadCore.java \
        tools/browsertest/src/com/AuraASL/browser/DownloadHostTest.java
  timeout 90 java -cp /tmp/auraasl_dltest com.AuraASL.browser.DownloadHostTest

  # 浏览器扩展兼容层（1.1）：manifest 解析 / 扩展包安全校验 / 存储 / DNR 规则合并 / 示例扩展 / 代理联合 DNR
  rm -rf /tmp/auraasl_exthosttest && mkdir -p /tmp/auraasl_exthosttest
  javac -encoding UTF-8 -d /tmp/auraasl_exthosttest \
        -sourcepath "browser/src/main/java:tools/browsertest/src" \
        browser/src/main/java/com/AuraASL/browser/MiniJson.java \
        browser/src/main/java/com/AuraASL/browser/ExtensionManifest.java \
        browser/src/main/java/com/AuraASL/browser/ExtensionPackage.java \
        browser/src/main/java/com/AuraASL/browser/ExtensionStore.java \
        browser/src/main/java/com/AuraASL/browser/ExtensionNetwork.java \
        browser/src/main/java/com/AuraASL/browser/ExtensionPolicy.java \
        browser/src/main/java/com/AuraASL/browser/ExtensionStorage.java \
        browser/src/main/java/com/AuraASL/browser/SampleExtension.java \
        browser/src/main/java/com/AuraASL/browser/RuleEngine.java \
        browser/src/main/java/com/AuraASL/browser/HttpRewrite.java \
        browser/src/main/java/com/AuraASL/browser/LocalProxy.java \
        tools/browsertest/src/com/AuraASL/browser/ExtensionHostTest.java
  timeout 90 java -cp /tmp/auraasl_exthosttest com.AuraASL.browser.ExtensionHostTest

  # 核心文件接口（GuestFiles）：rootfs / 共享文件夹映射 / 越界保护 / 读写，宿主 JVM 直接跑
  rm -rf /tmp/auraasl_guestftest && mkdir -p /tmp/auraasl_guestftest
  javac -encoding UTF-8 -d /tmp/auraasl_guestftest \
        -sourcepath "tools/desktoppreview/src:core/src/main/java:tools/guestfiles-test/src" \
        tools/guestfiles-test/src/com/auraasl/core/SharedFolders.java \
        tools/guestfiles-test/src/com/auraasl/core/GuestFilesHostTest.java \
        core/src/main/java/com/auraasl/core/GuestFiles.java
  java -cp /tmp/auraasl_guestftest com.auraasl.core.GuestFilesHostTest

  # 核心显示桥（1.34）：真实 TCP 回环 + 行协议，验证桌面注册 / 窗口 / 像素 / 输入转发 / 重连清理
  rm -rf /tmp/auraasl_displaytest && mkdir -p /tmp/auraasl_displaytest
  javac -encoding UTF-8 -d /tmp/auraasl_displaytest \
        -sourcepath tools/displaybridge-test/src \
        core/src/main/java/com/auraasl/core/DisplayBridge.java \
        tools/displaybridge-test/src/com/auraasl/core/IAuraDisplay.java \
        tools/displaybridge-test/src/com/auraasl/core/IAuraInputCallback.java \
        tools/displaybridge-test/src/com/auraasl/core/DisplayBridgeHostTest.java
  timeout 60 java -cp /tmp/auraasl_displaytest com.auraasl.core.DisplayBridgeHostTest

  # 宿主端“截图机”：用最小 Android Canvas 兼容层直接跑真实 DesktopView，
  # 输出桌面 / 终端 / 分体键盘等状态图，核对布局（没有真机也能看效果）
  rm -rf /tmp/auraasl_deskprev && mkdir -p /tmp/auraasl_deskprev/classes /tmp/auraasl_deskprev/out
  DSRC="tools/desktoppreview/src"
  DMAIN="desktop/src/main/java/com/AuraASL/desktop"
  javac -encoding UTF-8 -nowarn -d /tmp/auraasl_deskprev/classes -sourcepath "$DSRC:$DMAIN" \
        "$DSRC/com/auraasl/preview/PreviewMain.java" \
        "$DMAIN/KeyboardLayout.java" "$DMAIN/TextBuffer.java" \
        "$DMAIN/TerminalEmulator.java" "$DMAIN/TerminalBackend.java" "$DMAIN/TerminalSession.java" \
        "$DMAIN/GuestFileService.java" "$DMAIN/GuestFileProto.java" \
        "$DMAIN/Ui.java" "$DMAIN/Icons.java" "$DMAIN/Wallpaper.java" \
        "$DMAIN/DebPackage.java" "$DMAIN/ClipboardText.java" "$DMAIN/StallDiag.java" \
        "$DMAIN/SplitKeyboard.java" "$DMAIN/DeskWindows.java" "$DMAIN/DesktopView.java" \
        "$DMAIN/ExternalInput.java" "$DMAIN/DesktopBrowser.java" "$DMAIN/BrowserChromeLayout.java" \
        "$DMAIN/BrowserChromeRenderer.java" "$DMAIN/BrowserUrl.java" \
        "$DSRC/com/AuraASL/desktop/BrowserPreview.java"
  java -Djava.awt.headless=true -cp /tmp/auraasl_deskprev/classes \
        com.auraasl.preview.PreviewMain /tmp/auraasl_deskprev/out | tail -n 1
fi

# ---------------- syscall 翻译表体检 ----------------
# 1.9 的"整层打穿"只有一个原因：super.c 里手写了 `__NR_lchown 56`，而 aarch64
# 的 56 是 openat。所有 open() 变成"假成功返回 fd 0"，ld.so 打不开 libc，
# /system/bin/sh 直接 Bad file descriptor，探针的 stdin 被 close 掉。
# 这里用编译器自己的宏转储把整张表核一遍：宏必须真实存在、不许撞号、
# 地基调用的号必须对得上。查不过就别构建。
echo "==> syscall 翻译表体检"
NDK_DIR=$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1 || true)
INIT_CC=""
[ -n "$NDK_DIR" ] && INIT_CC=$(ls "$NDK_DIR"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android2[0-9]-clang 2>/dev/null | sort -V | tail -1 || true)
if [ -n "$INIT_CC" ] && command -v python3 >/dev/null 2>&1; then
  "$INIT_CC" -dM -E -include asm/unistd.h - </dev/null > /tmp/auraasl_nr.dump
  python3 tools/check_syscalls.py /tmp/auraasl_nr.dump core/src/main/cpp/super.c
else
  echo "!! 找不到 NDK clang 或 python3，跳过翻译表体检（构建产物不可信）"
fi

# stat / statx 结构体偏移门禁。
# super.c 的 K_STATNLINK 往 tracee 的 statbuf 里按固定偏移写 st_nlink=2
# （shadow 的锁文件靠 nlink==2 判断"我真的拿到锁了"，而 Android 不给
# file:link，我们只能用复制代替）。偏移错了不会有任何报错，只会把别的
# 字段写坏，然后在真机上表现成一个完全不相干的错误。用编译器钉死。
if [ -n "$INIT_CC" ]; then
  echo "==> 检查 stat / statx 结构体偏移"
  "$INIT_CC" -c -Wall core/src/test/test_statlayout.c -o /tmp/auraasl_statlayout.o
  echo "    st_nlink@20 / stx_nlink@16 OK"
fi

# 会话第一进程：静态 aarch64 探针。必须每次构建都重新生成，
# 否则 assets 里躺着的可能是几个版本前的二进制（这次就是栽在这上面：
# 1.7 的探针因为 PT_TLS 对齐只有 8，bionic 的 __libc_init 一启动就 abort，
# 屏幕上连一个字节都留不下，而源码看着完全正常）。
echo "==> 编译静态探针（tools/auraasl-init）"
if [ -n "$INIT_CC" ]; then
  "$INIT_CC" -static -O2 -Wall -Wextra \
      tools/auraasl-init/auraasl-init.c tools/auraasl-init/tls_pad.S \
      -o core/src/main/assets/auraasl-init
  "$(dirname "$INIT_CC")/llvm-strip" core/src/main/assets/auraasl-init
  # 显示服务示例客户端（1.34）：rootfs 里跑 aura-display text|pixels 就能让桌面开窗
  "$INIT_CC" -static -O2 -Wall -Wextra tools/aura-display/aura-display.c \
      -o core/src/main/assets/aura-display
  "$(dirname "$INIT_CC")/llvm-strip" core/src/main/assets/aura-display
  # 图形应用支持（1.35）：aura-x11 桥（RFB ↔ 显示服务）+ aura-gui 启动脚本
  "$INIT_CC" -static -O2 -Wall -Wextra tools/aura-x11/aura-x11.c \
      -o core/src/main/assets/aura-x11
  "$(dirname "$INIT_CC")/llvm-strip" core/src/main/assets/aura-x11
  cp tools/aura-x11/aura-gui.sh core/src/main/assets/aura-gui
  cp tools/aura-x11/aura-code.sh core/src/main/assets/aura-code
  chmod 755 core/src/main/assets/aura-code
  chmod 755 core/src/main/assets/aura-gui
  TLS_ALIGN=$(readelf -lW core/src/main/assets/auraasl-init | awk '/TLS/{print $NF}' | head -1)
  echo "    $(du -h core/src/main/assets/auraasl-init | cut -f1)  PT_TLS align=$TLS_ALIGN"
  # bionic 硬性要求 aarch64 的 PT_TLS 对齐 >= 64，错了直接在真机 abort
  case "$TLS_ALIGN" in
    0x40|0x1000|0x4000|0x10000) : ;;
    *) echo "静态探针的 PT_TLS 对齐是 $TLS_ALIGN（要求 >= 0x40），真机上会 abort"; exit 1 ;;
  esac
else
  echo "    跳过（找不到 NDK clang），沿用现有 assets/auraasl-init"
fi

echo "==> 构建 $VARIANT"
# 强制刷新 __DATE__ / __TIME__：核心版本串里带编译时间，靠它才能确认
# 手机上装的是不是刚构建的这一版（增量编译不会重编没改动的文件）
touch core/src/main/cpp/jni.c core/src/main/cpp/super.c
if [ "$VARIANT" = "release" ]; then
  # 核心 / 终端始终用 debug 变体：release 变体（debuggable=false）下会话第一进程
  # execve /usr/local/bin/auraasl-init 会返回 ENOENT（1.31 预发行版与 1.35 首次构建
  # 都踩过）。桌面 / 浏览器用 release 变体（与历史发布一致）。
  "$GRADLE" --no-daemon :core:assembleDebug :shell:assembleDebug :desktop:assembleRelease :browser:assembleRelease
  OUT_CORE=core/build/outputs/apk/debug/core-debug.apk
  OUT_SHELL=shell/build/outputs/apk/debug/shell-debug.apk
  OUT_DESKTOP=desktop/build/outputs/apk/release/desktop-release.apk
  OUT_BROWSER=browser/build/outputs/apk/release/browser-release.apk
else
  "$GRADLE" --no-daemon :core:assembleDebug :shell:assembleDebug :desktop:assembleDebug :browser:assembleDebug
  OUT_CORE=core/build/outputs/apk/debug/core-debug.apk
  OUT_SHELL=shell/build/outputs/apk/debug/shell-debug.apk
  OUT_DESKTOP=desktop/build/outputs/apk/debug/desktop-debug.apk
  OUT_BROWSER=browser/build/outputs/apk/debug/browser-debug.apk
fi

mkdir -p dist
cp "$OUT_CORE"  dist/auraasl-core.apk
cp "$OUT_SHELL" dist/auraasl-shell.apk
cp "$OUT_DESKTOP" dist/auraasl-desktop.apk
cp "$OUT_BROWSER" dist/auraasl-browser.apk

echo
echo "完成："
ls -lh dist/*.apk
echo
echo "安装顺序（包必须同签名，release 版沿用 debug key）："
echo "  adb install -r dist/auraasl-core.apk"
echo "  adb install -r dist/auraasl-shell.apk"
echo "  adb install -r dist/auraasl-desktop.apk"
echo "  adb install -r dist/auraasl-browser.apk"
