#!/usr/bin/env bash
# 增强模式的自建助手（Shizuku 在 ColorOS 16 上拒绝授权）。手机重启后要再 start 一次。
# 用法: tools/shell-helper.sh start|stop|status      环境变量 GLASSDESK_SERIAL 选设备
# 助手以 shell 身份常驻，只执行 GlassDesk 写进它私有目录「信箱」里的白名单命令（见 ShellHelper.java）。
set -euo pipefail
ADB=$(command -v adb || echo "$HOME/Library/Android/sdk/platform-tools/adb")
a() { if [ -n "${GLASSDESK_SERIAL:-}" ]; then "$ADB" -s "$GLASSDESK_SERIAL" "$@"; else "$ADB" "$@"; fi; }
DIR=/sdcard/Android/data/io.local.glassdesk/files/shell
status() {
  local beat now
  beat=$(a shell "cat $DIR/helper.alive 2>/dev/null" | tr -d '\r')
  now=$(a shell 'date +%s%3N' | tr -d '\r')
  if [ -n "$beat" ] && [ $((now - beat)) -lt 10000 ]; then echo "助手在运行（$(( (now - beat) / 1000 )) 秒前心跳）"; else echo "助手没在运行"; return 1; fi
}
case "${1:-status}" in
  start)
    a shell "touch $DIR/helper.stop" 2>/dev/null || true; sleep 1          # 先停掉旧的（装了新版要重启助手）
    APK=$(a shell pm path io.local.glassdesk | head -1 | sed 's/package://' | tr -d '\r')
    a shell "mkdir -p $DIR; rm -f $DIR/helper.stop; CLASSPATH=$APK setsid nohup app_process /system/bin io.local.glassdesk.ShellHelper $DIR > /data/local/tmp/glassdesk-helper.log 2>&1 < /dev/null &"
    sleep 4; status ;;
  stop) a shell "touch $DIR/helper.stop"; sleep 1; echo "已通知助手退出" ;;
  status) status ;;
  *) sed -n '2,4p' "$0"; exit 2 ;;
esac
