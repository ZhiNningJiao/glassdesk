#!/usr/bin/env bash
# 恢复 GlassDesk 的增强模式（手机重启后要跑一次）：
# 打开手机本机的 adb 端口 5555（adb tcpip 模式）。GlassDesk 自己连 127.0.0.1:5555 跑修窗口的命令，
# 它的钥匙已经被手机记住，所以不会再弹「允许 USB 调试」。手机不重启，这个端口就一直开着（插拔眼镜也不影响）。
#
# 用法：手机用数据线连 Mac（开着 USB 调试），在 glassdesk 目录跑
#   tools/enhance.sh
# 连着好几台设备时用 GLASSDESK_SERIAL=<序列号> 指定。
set -euo pipefail
ADB=${ADB:-$(command -v adb 2>/dev/null || echo "$HOME/Library/Android/sdk/platform-tools/adb")}
[ -x "$ADB" ] || { echo "找不到 adb（装 Android SDK platform-tools，或用 ADB=<路径> 指定）" >&2; exit 1; }

S=${GLASSDESK_SERIAL:-}
if [ -z "$S" ]; then
  # 优先 USB（序列号里没有冒号），其次已经无线连着的
  S=$("$ADB" devices | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')
  [ -n "$S" ] || S=$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1; exit}')
fi
[ -n "$S" ] || { echo "没找到手机：用数据线连上 Mac，手机上允许 USB 调试后再跑" >&2; exit 1; }

echo "手机 $S：打开本机 adb 端口 5555"
"$ADB" -s "$S" tcpip 5555
sleep 3
case "$S" in *:*) "$ADB" connect "$S" >/dev/null 2>&1 || true ;; esac
"$ADB" -s "$S" wait-for-device
# 让 GlassDesk 马上重新查一次端口（不等 30 秒）；只是刷新，不改任何设置
"$ADB" -s "$S" shell am broadcast -a io.local.glassdesk.ADBCHECK >/dev/null 2>&1 || true
echo "好了：增强模式恢复（GlassDesk 主页会显示「✅ 已开启（本机 adb）」）。数据线可以拔了。"
