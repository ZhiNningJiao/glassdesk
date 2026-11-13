#!/usr/bin/env bash
# 不用 Gradle：aapt2 → javac → d8 → zip → zipalign → apksigner
# 用法: ./build.sh [install]
set -euo pipefail
cd "$(dirname "$0")"

TOOLS=/d/tools
JDK=$(ls -d $TOOLS/jdk/jdk-17*)
BT=$TOOLS/android-sdk/build-tools/36.0.0
JAR=$TOOLS/android-sdk/platforms/android-36/android.jar
export JAVA_HOME="$(cygpath -w "$JDK")"
export PATH="$JDK/bin:$PATH"
W() { cygpath -w "$1"; }

rm -rf out && mkdir -p out/res out/gen out/classes out/dex

"$BT/aapt2.exe" compile --dir res -o out/res/compiled.zip
"$BT/aapt2.exe" link -o out/base.apk -I "$(W $JAR)" --manifest AndroidManifest.xml \
    --java out/gen out/res/compiled.zip --auto-add-overlay

LIBS=$(for j in libs/*.jar; do printf ';%s' "$(W $j)"; done)
javac -encoding UTF-8 --release 17 -nowarn -classpath "$(W $JAR)$LIBS" -d out/classes \
    $(find src out/gen -name '*.java')

cmd //c "$(W $BT/d8.bat)" --release --min-api 34 --lib "$(W $JAR)" --output "$(W out/dex)" \
    $(find out/classes -name '*.class' | while read f; do cygpath -w "$f"; done) \
    $(for j in libs/*.jar; do W $j; done) > /dev/null

python - <<'EOF'
import zipfile, shutil
shutil.copy('out/base.apk', 'out/unsigned.apk')
with zipfile.ZipFile('out/unsigned.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('out/dex/classes.dex', 'classes.dex')
EOF

"$BT/zipalign.exe" -f -p 4 out/unsigned.apk out/aligned.apk

KS=$HOME/.glassdesk-debug.keystore
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$(W $KS)" -storepass android -keypass android -alias debug \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=GlassDesk Debug" > /dev/null 2>&1
fi
cmd //c "$(W $BT/apksigner.bat)" sign --ks "$(W $KS)" --ks-pass pass:android --key-pass pass:android \
    --out "$(W out/glassdesk.apk)" "$(W out/aligned.apk)"
ls -la out/glassdesk.apk

if [ "${1:-}" = "install" ]; then
  adb -s "${GLASSDESK_SERIAL:-192.0.2.14:5555}" install -r out/glassdesk.apk
fi
