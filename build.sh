#!/usr/bin/env bash
# 不用 Gradle：aapt2 → javac → d8 → zip → zipalign → apksigner
# 用法: ./build.sh [install]
# Mac 和 Windows（Git Bash）都能跑。可用环境变量覆盖：
#   GLASSDESK_TOOLS   Windows 上放 SDK 和 JDK 的目录（默认 /d/tools）
#   ANDROID_HOME      SDK 目录（Mac 默认 ~/Library/Android/sdk，Windows 默认 $GLASSDESK_TOOLS/android-sdk）
#   JAVA_HOME         JDK 17+（Mac 默认 Homebrew openjdk@17，Windows 默认 $TOOLS/jdk/jdk-17*）
#   BUILD_TOOLS       build-tools 版本（默认取已装的最高版本）
#   PLATFORM          编译用的 android.jar 版本（默认 android-36）
#   GLASSDESK_SERIAL  install 时的 adb 序列号（不设就要求只连着一台设备）
set -euo pipefail
shopt -s nullglob          # libs/ 里没有 jar 时 libs/*.jar 展开成空
cd "$(dirname "$0")"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) WIN=1 ;;
  *) WIN=0 ;;
esac

if [ $WIN = 1 ]; then
  TOOLS=${GLASSDESK_TOOLS:-/d/tools}
  SDK=${ANDROID_HOME:-$TOOLS/android-sdk}
  JDK=${JAVA_HOME:-$(ls -d $TOOLS/jdk/jdk-17* | tail -1)}
  JDK=$(cygpath -u "$JDK")
  export JAVA_HOME="$(cygpath -w "$JDK")"
  W() { cygpath -w "$1"; }
  SEP=';'; EXE=.exe; PY=python
  run_bat() { local b=$1; shift; cmd //c "$(W "$BT/$b.bat")" "$@"; }
else
  SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
  JDK=${JAVA_HOME:-$(brew --prefix openjdk@17 2>/dev/null || true)}
  [ -d "$JDK/libexec/openjdk.jdk/Contents/Home" ] && JDK=$JDK/libexec/openjdk.jdk/Contents/Home
  export JAVA_HOME="$JDK"
  W() { printf '%s' "$1"; }
  SEP=':'; EXE=; PY=python3
  run_bat() { local b=$1; shift; "$BT/$b" "$@"; }
fi
export PATH="$JDK/bin:$PATH"

BT=$SDK/build-tools/${BUILD_TOOLS:-$(ls "$SDK/build-tools" | sort -V | tail -1)}
JAR=$SDK/platforms/${PLATFORM:-android-36}/android.jar
for f in "$JDK/bin/javac" "$BT/aapt2$EXE" "$JAR"; do
  [ -e "$f" ] || [ -e "$f.exe" ] || { echo "缺少 $f，检查 JAVA_HOME / ANDROID_HOME / BUILD_TOOLS / PLATFORM" >&2; exit 1; }
done
echo "JDK=$JDK  build-tools=$(basename "$BT")  platform=$(basename "$(dirname "$JAR")")"

rm -rf out && mkdir -p out/res out/gen out/classes out/dex

"$BT/aapt2$EXE" compile --dir res -o out/res/compiled.zip
"$BT/aapt2$EXE" link -o out/base.apk -I "$(W $JAR)" --manifest AndroidManifest.xml \
    --java out/gen out/res/compiled.zip --auto-add-overlay

LIBS=$(for j in libs/*.jar; do printf '%s%s' "$SEP" "$(W $j)"; done)
javac -encoding UTF-8 --release 17 -nowarn -classpath "$(W $JAR)$LIBS" -d out/classes \
    $(find src out/gen -name '*.java')

run_bat d8 --release --min-api 34 --lib "$(W $JAR)" --output "$(W out/dex)" \
    $(find out/classes -name '*.class' | while read f; do W "$f"; echo; done) \
    $(for j in libs/*.jar; do W $j; echo; done) > /dev/null

$PY - <<'EOF'
import zipfile, shutil
shutil.copy('out/base.apk', 'out/unsigned.apk')
with zipfile.ZipFile('out/unsigned.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('out/dex/classes.dex', 'classes.dex')
EOF

"$BT/zipalign$EXE" -f -p 4 out/unsigned.apk out/aligned.apk

KS=$HOME/.glassdesk-debug.keystore
if [ ! -f "$KS" ]; then
  echo "没有签名钥匙 $KS：新生成的钥匙和手机上已装的签名不一样，装不上去（得先卸载旧版）。" >&2
  keytool -genkeypair -keystore "$(W $KS)" -storepass android -keypass android -alias debug \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=GlassDesk Debug" > /dev/null 2>&1
fi
run_bat apksigner sign --ks "$(W $KS)" --ks-pass pass:android --key-pass pass:android \
    --out "$(W out/glassdesk.apk)" "$(W out/aligned.apk)"
ls -la out/glassdesk.apk

if [ "${1:-}" = "install" ]; then
  ADB=$(command -v adb || echo "$SDK/platform-tools/adb$EXE")
  if [ -n "${GLASSDESK_SERIAL:-}" ]; then
    "$ADB" -s "$GLASSDESK_SERIAL" install -r out/glassdesk.apk
  else
    "$ADB" install -r out/glassdesk.apk
  fi
fi
