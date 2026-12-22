#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# 「バックカントリー」ビルドスクリプト
# Gradle も AndroidX も使わない。aapt2 + javac + d8 だけで APK を作る。
#
# 必要なもの:
#   - JDK 17（JAVA_HOME、または tools/jdk に配置）
#   - Android SDK platform 35 / build-tools 35.0.0
#     （ANDROID_SDK_ROOT、または tools/android-sdk に配置）
set -euo pipefail
cd "$(dirname "$0")"

if [ -z "${JAVA_HOME:-}" ] && [ -x tools/jdk/bin/java ]; then
  JAVA_HOME="$PWD/tools/jdk"
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export JAVA_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
fi

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$PWD/tools/android-sdk}}"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
BUILD_TOOLS="$SDK/build-tools/35.0.0"

for f in "$ANDROID_JAR" "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" \
         "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/apksigner"; do
  if [ ! -e "$f" ]; then
    echo "見つかりません: $f" >&2
    echo "JDK 17 と Android SDK (platform 35 / build-tools 35.0.0) を用意してください。" >&2
    exit 1
  fi
done

rm -rf build
mkdir -p build/gen build/classes build/dex dist

echo "== リソースをコンパイル =="
"$BUILD_TOOLS/aapt2" compile --dir app/src/main/res -o build/compiled.zip

echo "== リンク =="
"$BUILD_TOOLS/aapt2" link \
  -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  --version-code 1 \
  --version-name 0.1-test1 \
  build/compiled.zip

echo "== Java をコンパイル =="
find app/src/main/java build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$ANDROID_JAR" \
  -classpath "$ANDROID_JAR" \
  -d build/classes \
  @build/sources.txt

echo "== DEX 化 =="
find build/classes -name '*.class' > build/classes.txt
# shellcheck disable=SC2046
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 26 \
  --output build/dex $(cat build/classes.txt)

(cd build/dex && zip -q ../unsigned.apk classes.dex)

echo "== zipalign + 署名（デバッグキー） =="
"$BUILD_TOOLS/zipalign" -p -f 4 build/unsigned.apk build/aligned.apk

if [ ! -f debug.keystore ]; then
  keytool -genkeypair -v \
    -keystore debug.keystore \
    -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=Android Debug,O=BC,C=JP" > /dev/null
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks debug.keystore \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out dist/bc.apk \
  build/aligned.apk

echo "== 検証 =="
"$BUILD_TOOLS/apksigner" verify --verbose dist/bc.apk
"$BUILD_TOOLS/aapt2" dump badging dist/bc.apk | sed -n '1,5p'
echo "-- 権限一覧（何も出ないのが正解） --"
"$BUILD_TOOLS/aapt2" dump permissions dist/bc.apk || true
echo "-- ここまで --"
ls -lh dist/bc.apk
echo "完成: dist/bc.apk"
