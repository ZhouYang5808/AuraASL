#!/bin/sh
# AuraASL 1.40：`code` 图形启动包装（核心自动部署到 /usr/local/bin/code，PATH 里排在 /usr/bin 前）
#
# VS Code 是图形程序：没有 DISPLAY 时直接跑 /usr/share/code/bin/code 只会派生主进程然后静默退出。
# 这里把“打开窗口”的调用自动交给 aura-gui（Xvfb 虚拟显示 + x11vnc + aura-x11 桥，在 AuraASL
# 桌面里开一个像素窗口）；--help / --version 这类命令行查询照常直通真 CLI，不拉起图形环境。
# aura-gui 内部设置好 DISPLAY 后再调用 code 时，本包装看到 DISPLAY 已设置就直接放行。

for a in "$@"; do
  case "$a" in
    -h|--help|-v|--version|--status|--list-extensions|--install-extension|--uninstall-extension|--update-extensions|--show-versions|--locate-shell-integration-path|--locate-extension)
      exec /usr/bin/code "$@" ;;
  esac
done
if [ ! -x /usr/bin/code ]; then
  echo "code: 还没有安装 VS Code（/usr/bin/code 不存在）。请先在桌面文件管理器里点 code_..._arm64.deb →「用终端安装」。" >&2
  exit 127
fi
if [ -z "$DISPLAY" ] && [ -x /usr/local/bin/aura-gui ]; then
  exec /usr/local/bin/aura-gui code "$@"
fi
exec /usr/bin/code "$@"
