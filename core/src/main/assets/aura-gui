#!/bin/sh
# aura-gui —— AuraASL 图形应用启动器（1.35）
#
# 在 Xvfb 虚拟显示里运行 Linux 图形程序（VS Code 等），再通过 aura-x11 桥把画面和输入
# 接到 AuraASL 桌面的一个窗口里。每个应用实例各用一套独立的虚拟显示 / VNC 端口。
#
# 用法: aura-gui [选项] <命令> [参数...]

set -u

SIZE="1280x800"
TITLE=""
SCALE=""
SCALE_SET=0
NO_INSTALL=0
XVFB_PID=""
VNC_PID=""
APP_PID=""
BRIDGE_PID=""
USE_SETSID=0
DISP=""
W=""
H=""

usage() {
    cat <<'EOF'
用法: aura-gui [选项] <命令> [参数...]
  在 Xvfb 虚拟显示里运行 Linux 图形程序，并以桌面窗口的形式显示在 AuraASL 桌面。

选项:
  --size WxH     虚拟屏幕分辨率（默认 1280x800，宽高不超过 200 万像素）
  --title 标题   桌面窗口标题（默认取命令名）
  --scale N      给 Electron / Chromium 类应用追加 --force-device-scale-factor=N
                 （默认 2，让 1280x800 下的界面不至于太小；传 1 关闭缩放）
  --no-install   缺少 Xvfb / x11vnc 时不询问自动安装
  -h, --help     显示本帮助

示例:
  aura-gui code .                          # 在桌面窗口里打开 VS Code（当前目录）
  aura-gui --size 1024x640 --title GIMP gimp
  aura-gui --scale 1.5 code                # 界面更小、能放更多内容

首次使用需要在 rootfs 里安装 Xvfb 与 x11vnc（脚本会提示用 apt 自动安装）。
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --size)
            [ $# -ge 2 ] || { echo "aura-gui: --size 缺少参数" >&2; exit 2; }
            SIZE="$2"; shift 2 ;;
        --size=*)
            SIZE="${1#*=}"; shift ;;
        --title)
            [ $# -ge 2 ] || { echo "aura-gui: --title 缺少参数" >&2; exit 2; }
            TITLE="$2"; shift 2 ;;
        --title=*)
            TITLE="${1#*=}"; shift ;;
        --scale)
            [ $# -ge 2 ] || { echo "aura-gui: --scale 缺少参数" >&2; exit 2; }
            SCALE="$2"; SCALE_SET=1; shift 2 ;;
        --scale=*)
            SCALE="${1#*=}"; SCALE_SET=1; shift ;;
        --no-install)
            NO_INSTALL=1; shift ;;
        -h|--help)
            usage; exit 0 ;;
        --)
            shift; break ;;
        -*)
            echo "aura-gui: 未知选项 $1" >&2
            usage >&2
            exit 2 ;;
        *)
            break ;;
    esac
done

if [ $# -lt 1 ]; then
    usage >&2
    exit 2
fi

W="${SIZE%x*}"
H="${SIZE#*x}"
case "$W" in ''|*[!0-9]*) W="";; esac
case "$H" in ''|*[!0-9]*) H="";; esac
if [ -z "$W" ] || [ -z "$H" ] || [ "$W" -lt 240 ] || [ "$H" -lt 180 ] \
   || [ "$W" -gt 2560 ] || [ "$H" -gt 1600 ] || [ $((W * H)) -gt 2000000 ]; then
    echo "aura-gui: 分辨率必须是 宽x高（如 1280x800），宽 240..2560、高 180..1600、总像素不超过 200 万" >&2
    exit 2
fi

CMD="$1"
shift
BASE="$(basename "$CMD")"
[ -n "$TITLE" ] || TITLE="$BASE"

case "$BASE" in
    code|code-insiders|code-oss|codium|cursor|electron|google-chrome|google-chrome-stable|chromium|chromium-browser)
        IS_ELECTRON=1 ;;
    *)
        IS_ELECTRON=0 ;;
esac

# 脚本目录里找 aura-x11 桥
SELF_DIR="$(dirname "$0")"
BRIDGE="$SELF_DIR/aura-x11"
[ -x "$BRIDGE" ] || BRIDGE="/usr/local/bin/aura-x11"

cleanup() {
    trap - INT TERM HUP
    if [ -n "$BRIDGE_PID" ]; then
        kill "$BRIDGE_PID" 2>/dev/null || true
    fi
    if [ -n "$APP_PID" ]; then
        if [ "$USE_SETSID" = 1 ]; then
            kill -s TERM -- "-$APP_PID" 2>/dev/null || kill -s TERM -- "$APP_PID" 2>/dev/null || true
        else
            kill -s TERM -- "$APP_PID" 2>/dev/null || true
        fi
        i=0
        while [ $i -lt 20 ] && kill -0 "$APP_PID" 2>/dev/null; do
            sleep 0.1
            i=$((i + 1))
        done
        if [ "$USE_SETSID" = 1 ]; then
            kill -s KILL -- "-$APP_PID" 2>/dev/null || true
        fi
        kill -s KILL -- "$APP_PID" 2>/dev/null || true
    fi
    if [ -n "$VNC_PID" ]; then
        kill "$VNC_PID" 2>/dev/null || true
    fi
    if [ -n "$XVFB_PID" ]; then
        kill "$XVFB_PID" 2>/dev/null || true
    fi
    wait 2>/dev/null || true
}

show_tail() {
    [ -f "$1" ] || return 0
    echo "--- $1 末尾 ---" >&2
    tail -n 12 "$1" >&2 2>/dev/null || true
}

fail() {
    echo "aura-gui: $1" >&2
    cleanup
    exit "${2:-1}"
}

trap 'cleanup; exit 130' INT TERM HUP

# ---------- 依赖：Xvfb + x11vnc ----------
need=""
if ! command -v Xvfb >/dev/null 2>&1 || ! command -v x11vnc >/dev/null 2>&1; then
    need=1
fi
if [ -n "$need" ]; then
    if [ "$NO_INSTALL" = 1 ] || [ ! -t 0 ]; then
        echo "aura-gui: 缺少 Xvfb 或 x11vnc，请先运行：" >&2
        echo "  apt-get update && apt-get install -y --no-install-recommends xvfb x11vnc x11-xkb-utils xkb-data" >&2
        exit 3
    fi
    echo "aura-gui: 运行图形程序需要 Xvfb（虚拟显示）与 x11vnc（画面转发），当前未安装。"
    printf "现在用 apt 自动安装？[Y/n] "
    read -r ans || ans=""
    case "$ans" in
        n|N|no|NO) echo "已取消（可手动安装 xvfb、x11vnc 后再运行）"; exit 3 ;;
    esac
    echo "aura-gui: 正在 apt-get update / install xvfb x11vnc …"
    if ! apt-get update -qq; then
        echo "aura-gui: apt-get update 失败，请检查网络与 /etc/apt/sources.list.d/ubuntu.sources" >&2
        exit 4
    fi
    if ! DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
            xvfb x11vnc x11-xkb-utils xkb-data x11-xserver-utils; then
        echo "aura-gui: 安装 xvfb / x11vnc 失败" >&2
        exit 4
    fi
    if ! command -v Xvfb >/dev/null 2>&1 || ! command -v x11vnc >/dev/null 2>&1; then
        echo "aura-gui: 安装后仍找不到 Xvfb / x11vnc" >&2
        exit 4
    fi
fi

# ---------- 空闲显示号 ----------
mkdir -p /tmp/.X11-unix 2>/dev/null || true
chmod 1777 /tmp/.X11-unix 2>/dev/null || true
n=20
while [ $n -lt 60 ]; do
    if [ ! -e "/tmp/.X11-unix/X$n" ] && [ ! -e "/tmp/.X$n-lock" ]; then
        DISP="$n"
        break
    fi
    n=$((n + 1))
done
[ -n "$DISP" ] || { echo "aura-gui: 找不到空闲的 X 显示号（20..59 都被占用）" >&2; exit 5; }

# ---------- 启动 Xvfb ----------
XVFB_LOG="/tmp/aura-gui-xvfb-$DISP.log"
Xvfb ":$DISP" -screen 0 "${W}x${H}x24" -nolisten tcp -br -ac -noreset -dpi 96 >"$XVFB_LOG" 2>&1 &
XVFB_PID=$!
i=0
while [ $i -lt 60 ]; do
    [ -S "/tmp/.X11-unix/X$DISP" ] && break
    if ! kill -0 "$XVFB_PID" 2>/dev/null; then
        show_tail "$XVFB_LOG"
        fail "Xvfb 启动失败" 5
    fi
    sleep 0.1
    i=$((i + 1))
done
[ -S "/tmp/.X11-unix/X$DISP" ] || { show_tail "$XVFB_LOG"; fail "Xvfb 没有创建 X 套接字" 5; }

# 根窗口背景刷成深灰（有 xsetroot 才做，避免默认全黑）
if command -v xsetroot >/dev/null 2>&1; then
    DISPLAY=":$DISP" xsetroot -solid '#202124' >/dev/null 2>&1 || true
fi

# ---------- 启动 x11vnc（只监听 127.0.0.1、无密码） ----------
VNC_LOG="/tmp/aura-gui-x11vnc-$DISP.log"
VNC_PORT=""
p=5901
while [ $p -lt 5960 ]; do
    x11vnc -display ":$DISP" -rfbport "$p" -localhost -nopw -forever -shared \
        -wait 12 -defer 20 -quiet -o "$VNC_LOG" >/dev/null 2>&1 &
    VNC_PID=$!
    sleep 0.4
    if kill -0 "$VNC_PID" 2>/dev/null; then
        VNC_PORT="$p"
        break
    fi
    kill "$VNC_PID" 2>/dev/null || true
    VNC_PID=""
    p=$((p + 1))
done
[ -n "$VNC_PORT" ] || { show_tail "$VNC_LOG"; fail "x11vnc 启动失败（5901..5959 都不可用）" 5; }

# ---------- 运行环境 ----------
export DISPLAY=":$DISP"
UID_NUM="$(id -u 2>/dev/null || echo 0)"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/aura-runtime-$UID_NUM}"
mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null || true
chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null || true
export LIBGL_ALWAYS_SOFTWARE=1
export ELECTRON_OZONE_PLATFORM_HINT=x11
export NO_AT_BRIDGE=1

# VS Code 系列（1.40）：官方 /usr/share/code/bin/code 只是启动器——用 ELECTRON_RUN_AS_NODE
# 跑 cli.js，再由 cli.js 派生真正的 Electron 主进程。这里必须补两件事，否则窗口出不来：
#  1) 加 --wait：不加的话启动器派生完主进程就退出，aura-gui 会误判“应用已退出”把
#     Xvfb / x11vnc 一并清掉，主进程跟着死，桌面里什么窗口都没有；
#  2) root 下没有 --user-data-dir 时补 /root/.vscode：bin/code 的 root 检查会直接拒绝启动。
case "$BASE" in
    code|code-insiders|code-oss|codium|cursor)
        HAS_WAIT=0
        HAS_UD=0
        for a in "$@"; do
            case "$a" in
                --wait) HAS_WAIT=1 ;;
                --user-data-dir|--user-data-dir=*) HAS_UD=1 ;;
            esac
        done
        [ "$HAS_WAIT" = 1 ] || set -- --wait "$@"
        if [ "$HAS_UD" = 0 ] && [ "$UID_NUM" = 0 ]; then
            set -- --user-data-dir=/root/.vscode "$@"
        fi
        ;;
esac

# Electron / Chromium 类应用：假 root 下必须 --no-sandbox，Xvfb 下用软件渲染并放大界面
if [ "$IS_ELECTRON" = 1 ]; then
    if [ "$SCALE_SET" = 0 ]; then
        SCALE=2
    fi
    if [ -n "$SCALE" ] && [ "$SCALE" != "0" ] && [ "$SCALE" != "1" ]; then
        set -- "--force-device-scale-factor=$SCALE" "$@"
    fi
    set -- "--no-sandbox" "--disable-gpu" "--disable-dev-shm-usage" "$@"
fi

command -v setsid >/dev/null 2>&1 && USE_SETSID=1

APP_LOG="/tmp/aura-gui-app-$DISP.log"
if [ "$USE_SETSID" = 1 ]; then
    setsid "$CMD" "$@" >"$APP_LOG" 2>&1 &
else
    "$CMD" "$@" >"$APP_LOG" 2>&1 &
fi
APP_PID=$!

echo "aura-gui: 显示 :$DISP（${W}x${H}）  VNC 127.0.0.1:$VNC_PORT  应用 $BASE (pid $APP_PID)"
echo "aura-gui: 应用日志 $APP_LOG"

# 稍等片刻确认应用没有立刻退出（缺库 / 参数错时在这里就能看到日志末尾）
sleep 0.8
if ! kill -0 "$APP_PID" 2>/dev/null; then
    show_tail "$APP_LOG"
    fail "$BASE 启动后立即退出（可能是缺少依赖库或参数不对）" 6
fi

# ---------- 启动桥：桌面窗口 ----------
BRIDGE_LOG="/tmp/aura-gui-bridge-$DISP.log"
if [ ! -x "$BRIDGE" ]; then
    fail "找不到 $BRIDGE（核心 rootfs 资产未安装）" 7
fi
"$BRIDGE" --width "$W" --height "$H" --vnc-port "$VNC_PORT" --title "$TITLE" --name "$BASE" \
    >"$BRIDGE_LOG" 2>&1 &
BRIDGE_PID=$!
sleep 0.5
if ! kill -0 "$BRIDGE_PID" 2>/dev/null; then
    show_tail "$BRIDGE_LOG"
    fail "无法连接 AuraASL 桌面显示服务（请先在手机上打开桌面）" 8
fi

# ---------- 等待：桌面窗口关闭（桥退出）或应用退出 ----------
while kill -0 "$BRIDGE_PID" 2>/dev/null && kill -0 "$APP_PID" 2>/dev/null; do
    sleep 0.5
done

if ! kill -0 "$BRIDGE_PID" 2>/dev/null; then
    echo "aura-gui: 桌面窗口已关闭，结束 $BASE"
else
    echo "aura-gui: $BASE 已退出"
    # 应用比窗口先退（崩溃 / 缺库 / 参数错）：把日志末尾打出来，方便截图定位
    show_tail "$APP_LOG"
fi
cleanup
exit 0
