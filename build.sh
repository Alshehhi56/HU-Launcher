#!/usr/bin/env bash
# Builds HULauncher.apk on Linux without Gradle: aapt2 + javac + d8 + zipalign + apksigner.
# Mirrors build.ps1. Uses newest build-tools + platform under $ANDROID_SDK_ROOT/$ANDROID_HOME.
set -euo pipefail

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
[ -n "$SDK" ] && [ -d "$SDK" ] || { echo "Android SDK not found: set ANDROID_SDK_ROOT"; exit 1; }
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"; BT="${BT%/}"
JAR="$(ls "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)"
echo "build-tools: $BT"
echo "android.jar: $JAR"

rm -rf build
mkdir -p build/classes build/dex build/flat build/gen

# Resources (+ generated R.java)
"$BT/aapt2" compile --dir res -o build/flat
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml --java build/gen -o build/unsigned.apk build/flat/*.flat

# Code
find src build/gen -name '*.java' > build/srcs.txt
javac -nowarn -Xlint:-options --release 8 -classpath "$JAR" -encoding UTF-8 -d build/classes @build/srcs.txt
jar cf build/classes.jar -C build/classes .
"$BT/d8" --release --min-api 24 --lib "$JAR" --output build/dex build/classes.jar

# Add classes.dex to the apk at its root
zip -qj build/unsigned.apk build/dex/classes.dex
"$BT/zipalign" -p -f 4 build/unsigned.apk build/aligned.apk

# Reuse one signing key so updates install over each other (restored from secret in CI).
if [ ! -f signing.keystore ]; then
  keytool -genkeypair -keystore signing.keystore -storetype PKCS12 -storepass android -keypass android \
    -alias app -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Dev"
fi
"$BT/apksigner" sign --ks signing.keystore --ks-pass pass:android --ks-key-alias app --out HULauncher.apk build/aligned.apk
echo "Built HULauncher.apk"
ls -l HULauncher.apk
