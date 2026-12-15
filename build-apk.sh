#!/usr/bin/env bash
# Build MoKu APK without Gradle: aapt2 + javac + d8 + zipalign + apksigner.
# Requires: JDK 17 and Android SDK build-tools 35 + platform android-35.
# Point JAVA_HOME / ANDROID_SDK at your installs, or keep the defaults
# used in the BrandiQue workspace.
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:-$HOME/workspace/shaalix-app/tools/jdk}"
ANDROID_SDK="${ANDROID_SDK:-$HOME/workspace/shaalix-app/tools/android-sdk}"
BT="$ANDROID_SDK/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_SDK/platforms/android-35/android.jar"
KEYSTORE="tools/certs/moku.keystore"
OUT="MoKu-v1.9.0.apk"
WORK="build"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

rm -rf "$WORK"
mkdir -p "$WORK/res" "$WORK/gen" "$WORK/classes" "$WORK/dex"

# The launcher icon is stored in the repo as base64 text; restore the PNG.
if [ ! -f app/src/main/res/drawable/ic_launcher.png ]; then
  base64 -d app/src/main/res/drawable/ic_launcher.png.b64 \
    > app/src/main/res/drawable/ic_launcher.png
fi

# 1. Compile resources and link the APK skeleton (manifest + assets + icon)
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/res/res.zip"
"$BT/aapt2" link \
  -o "$WORK/moku-unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  -A app/src/main/assets \
  --java "$WORK/gen" \
  "$WORK/res/res.zip"

# 2. Compile Java sources (app + generated R class)
find app/src/main/java "$WORK/gen" -name "*.java" > "$WORK/sources.txt"
javac -encoding UTF-8 -source 17 -target 17 -cp "$ANDROID_JAR" \
  -d "$WORK/classes" @"$WORK/sources.txt"

# 3. Dex
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 \
  --output "$WORK/dex" $(find "$WORK/classes" -name "*.class")

# 4. Add classes.dex to the APK, align, sign
cp "$WORK/moku-unsigned.apk" "$WORK/moku-with-dex.apk"
(cd "$WORK/dex" && zip -q ../moku-with-dex.apk classes.dex)
"$BT/zipalign" -f 4 "$WORK/moku-with-dex.apk" "$WORK/moku-aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -keystore "$KEYSTORE" -alias moku \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass moku2026 -keypass moku2026 \
    -dname "CN=MoKu, O=BrandiQue Web Solutions, C=IN"
  echo "Generated signing keystore at $KEYSTORE (keep it safe, never commit it)"
fi

"$BT/apksigner" sign \
  --ks "$KEYSTORE" --ks-pass pass:moku2026 --key-pass pass:moku2026 \
  --out "$OUT" "$WORK/moku-aligned.apk"

"$BT/apksigner" verify "$OUT" && echo "Signature OK"
"$BT/aapt2" dump badging "$OUT" > "$WORK/badging.txt"
grep -E "^(package|application-label:)" "$WORK/badging.txt" || true
ls -lh "$OUT"
echo "APK ready: $OUT"
