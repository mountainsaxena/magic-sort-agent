#!/bin/bash
# Manual APK build — no Gradle (daemon broken in sandbox, see AGENTS.md).
# aapt2 compile/link -> kotlinc -> d8 -> zip dex -> zipalign -> apksigner.
set -e
set -o pipefail

export JAVA_HOME=~/jdk17
export PATH=~/jdk17/bin:$PATH

APP=~/workspace/magic-sort-agent
OUT=/tmp/magic-sort-build
KOTLINC=~/workspace/tools/kotlinc/bin/kotlinc
BT=~/android-sdk/build-tools/34.0.0
ANDROID_JAR=~/android-sdk/platforms/android-34/android.jar
STDLIB=~/workspace/tools/kotlinc/lib/kotlin-stdlib.jar

rm -rf "$OUT"
mkdir -p "$OUT/compiled_res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== 1. aapt2 compile"
"$BT/aapt2" compile --dir "$APP/app/src/main/res" -o "$OUT/compiled_res.zip"

echo "== 2. aapt2 link"
"$BT/aapt2" link -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$APP/app/src/main/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 68 \
  --version-name "0.68" \
  "$OUT/compiled_res.zip"

echo "== 2b. generate RelayConfig from hidden secret (gitignored)"
python3 - <<'PYEOF'
import json, os
secret_path = os.path.expanduser("~/workspace/magic-sort-agent/relay/.relay-secret.json")
url, token = "", ""
if os.path.exists(secret_path):
    d = json.load(open(secret_path)); url, token = d.get("url",""), d.get("token","")
out = os.path.expanduser("~/workspace/magic-sort-agent/app/src/main/java/com/sonam/magicsortagent/RelayConfig.kt")
open(out, "w").write(
    "package com.sonam.magicsortagent\n\n"
    "/** GENERATED at build time from relay/.relay-secret.json — do not commit. */\n"
    "object RelayConfig {\n"
    f'    const val URL = "{url}"\n'
    f'    const val TOKEN = "{token}"\n'
    "}\n")
print("   relay configured:", bool(url and token))
PYEOF

echo "== 3. kotlinc (solver + app)"
"$KOTLINC" "$APP/solver/Solver.kt" \
  $(find "$APP/app/src/main/java" "$OUT/gen" -name "*.kt" -o -name "*.java") \
  -cp "$ANDROID_JAR:$STDLIB" -d "$OUT/classes" -jvm-target 17 -no-stdlib -no-reflect
CLASS_COUNT=$(find "$OUT/classes" -name '*.class' | wc -l)
echo "   classes: $CLASS_COUNT"
if [ "$CLASS_COUNT" -eq 0 ]; then echo "KOTLINC FAILED"; exit 1; fi

echo "== 4. d8"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name "*.class") "$STDLIB"
ls -la "$OUT/dex"

echo "== 5. add classes.dex"
cp "$OUT/base.apk" "$OUT/app.apk"
(cd "$OUT/dex" && zip -q "$OUT/app.apk" classes.dex)

echo "== 6. zipalign"
"$BT/zipalign" -f 4 "$OUT/app.apk" "$OUT/app-aligned.apk"

echo "== 7. sign (persistent debug key in project, gitignored)"
KEYSTORE="$APP/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias androiddebugkey \
    -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=Android Debug,O=Android,C=US" 2>/dev/null
fi
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$APP/magicsortagent68.apk" "$OUT/app-aligned.apk"

echo "== 8. verify"
"$BT/apksigner" verify --print-certs "$APP/magicsortagent68.apk" > /tmp/apksigner-verify.txt && head -2 /tmp/apksigner-verify.txt
"$BT/aapt2" dump badging "$APP/magicsortagent68.apk" > /tmp/aapt-badging.txt && head -3 /tmp/aapt-badging.txt
ls -la "$APP/magicsortagent68.apk"
echo BUILD_OK
