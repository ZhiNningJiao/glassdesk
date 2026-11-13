#!/usr/bin/env bash
# 不用手拔插眼镜的开发小工具：眼镜插在手机上，通过 adb 让系统关掉/打开眼镜这块屏。
# 关掉和真拔出走同一条系统路径（眼镜屏消失，窗口被挪回手机），打开时不弹「是否开始投屏」。
#
# 用法: tools/glasses-sim.sh <命令> [参数]
#   status                 眼镜屏的逻辑 id、是否开着
#   unplug                 模拟拔出（disable-display）
#   plug                   模拟插入（enable-display）
#   open <pkg/activity> [displayId]  在眼镜屏（或指定屏）上打开 App（不指定尺寸，交给系统）
#   tasks [包名...]        列出任务：taskId 显示屏 窗口模式 尺寸 包名
#   shot <文件.png>        截眼镜画面
#   vplug [dpi] / vunplug  不插眼镜时用：开/关一块 1920x1080 的「模拟辅助显示屏」（默认 213 dpi，和眼镜一样）
#                          （开发者选项同名功能）。删掉它和拔眼镜一样会把窗口挪回手机，
#                          小窗同样会卡尺寸。手机息屏或锁屏时它不出画面、点不了。
# 环境变量: GLASSDESK_SERIAL（adb 序列号，例如 192.0.2.10:5555）
set -euo pipefail
ADB=$(command -v adb || echo "$HOME/Library/Android/sdk/platform-tools/adb")
a() { if [ -n "${GLASSDESK_SERIAL:-}" ]; then "$ADB" -s "$GLASSDESK_SERIAL" "$@"; else "$ADB" "$@"; fi; }
STATE=${TMPDIR:-/tmp}/glasses-sim.last-id

# 眼镜屏的逻辑 id：dumpsys display 里 uniqueId 是眼镜物理屏的那个 LogicalDisplay
phys_id() { a shell dumpsys SurfaceFlinger --display-id | grep -E 'XREAL' | grep -oE 'Display [0-9]+' | awk '{print $2}' | head -1; }
logical_id() {
  local p; p=$(phys_id); [ -n "$p" ] || return 1
  a shell dumpsys display | grep -oE "displayId [0-9]+, [^\"]*uniqueId \"local:$p\"" | grep -oE '^displayId [0-9]+' | awk '{print $2}' | head -1
}
enabled() { a shell dumpsys window displays | grep -qE "Display: mDisplayId=$1 "; }

cmd=${1:-status}; shift || true
case "$cmd" in
  status)
    p=$(phys_id || true)
    if [ -z "$p" ]; then echo "眼镜没插（SurfaceFlinger 里没有 XREAL）"; exit 1; fi
    id=$(logical_id || cat "$STATE" 2>/dev/null || true)
    if [ -n "$id" ] && enabled "$id"; then echo "眼镜屏 displayId=$id 已开（物理 id $p）"; else echo "眼镜插着但屏是关的（上次 id ${id:-?}，物理 id $p）"; fi ;;
  unplug)
    id=$(logical_id); echo "$id" > "$STATE"
    a shell cmd display disable-display "$id"; sleep 2
    enabled "$id" && { echo "关闭失败"; exit 1; } || echo "已模拟拔出 displayId=$id" ;;
  plug)
    id=$(logical_id 2>/dev/null || cat "$STATE")
    a shell cmd display enable-display "$id"
    for _ in 1 2 3 4 5 6 7 8 9 10; do enabled "$id" && break; sleep 1; done
    enabled "$id" && echo "已模拟插入 displayId=$id" || { echo "打开失败"; exit 1; } ;;
  open)
    id=${2:-$(logical_id)}; a shell am start --display "$id" -n "$1" | grep -v '^Starting' || true ;;
  tasks)
    pat=$(IFS='|'; echo "${*:-.}")
    a shell am stack list | awk -v pat="$pat" '
      /^RootTask id=/ { match($0, /displayId=[0-9]+/); disp=substr($0, RSTART+10, RLENGTH-10) }
      /mWindowingMode=/ && !mode_set { match($0, /mWindowingMode=[a-z-]+/); mode=substr($0, RSTART+15, RLENGTH-15); mode_set=1 }
      /^RootTask id=/ { mode_set=0 }
      /^  taskId=/ {
        match($0, /taskId=[0-9]+/); tid=substr($0, RSTART+7, RLENGTH-7)
        match($0, /: [^ ]+/); comp=substr($0, RSTART+2, RLENGTH-2); split(comp, c, "/")
        match($0, /bounds=\[[0-9,]+\]\[[0-9,]+\]/); b=substr($0, RSTART+7, RLENGTH-7)
        if (c[1] ~ pat) printf "%-6s display=%-2s %-10s %-22s %s\n", tid, disp, mode, b, c[1]
      }' ;;
  shot)
    a exec-out screencap -p -d "$(phys_id)" > "$1" && echo "已保存 $1" ;;
  vplug)
    a shell settings put global overlay_display_devices "1920x1080/${1:-213}"; sleep 3
    a shell dumpsys window displays | grep -oE 'mDisplayId=[0-9]+' | grep -v '=0$' | sed 's/mDisplayId=/模拟屏 displayId=/' ;;
  vunplug)
    a shell settings put global overlay_display_devices null; sleep 2; echo "模拟屏已删除" ;;
  fix-legacy)
    # 旧版 GlassDesk 用 setLaunchBounds(1920x1080) 开过的 App，系统记住了「占满整屏的小窗」这个尺寸；
    # 这种小窗的标题栏也横跨整屏，GlassDesk 认不出来。把它的小窗尺寸改回默认大小，系统就忘了那个尺寸。
    id=${1:-$(logical_id)}
    a shell dumpsys activity activities | awk -v d="#$id" '
      /^Display #/ { cur=$2 }
      cur==d && /^  \* Task\{.*mode=freeform/ { match($0, /#[0-9]+/); t=substr($0, RSTART+1, RLENGTH-1); want=1; next }
      want && /^    mBounds=Rect\(0, 0 - / { print t } { if ($0 !~ /^  \* Task/ && want && /^    mBounds/) want=0 }' |
    while read -r t; do a shell am task resize "$t" 36 36 1790 1023 && echo "task $t 的小窗尺寸改成默认大小"; done ;;
  *) sed -n '2,13p' "$0"; exit 2 ;;
esac
