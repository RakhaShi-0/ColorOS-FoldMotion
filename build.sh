#!/usr/bin/env bash
set -euo pipefail

JAVA="${JAVA:-/data/user/0/com.agy/files/usr/lib/jvm/java-21-openjdk/bin/java}"
JAVAC="${JAVAC:-/data/user/0/com.agy/files/usr/lib/jvm/java-21-openjdk/bin/javac}"
D8_JAR="${D8_JAR:-/data/user/0/com.agy/files/usr/share/java/d8.jar}"
APKSIGNER_JAR="${APKSIGNER_JAR:-/data/user/0/com.agy/files/usr/share/java/apksigner.jar}"
ANDROID_JAR="${ANDROID_JAR:-/system/framework/framework-res.apk}"
KEYSTORE="${KEYSTORE:-}"
if [ -z "$KEYSTORE" ]; then
    if [ -f "../coloros_lab/build/debug.keystore" ]; then
        KEYSTORE="../coloros_lab/build/debug.keystore"
    elif [ -f "$HOME/.android/debug.keystore" ]; then
        KEYSTORE="$HOME/.android/debug.keystore"
    else
        KEYSTORE="build/debug.keystore"
    fi
fi
OUT_APK="build/FoldMotion_v1.0.6.apk"

mkdir -p build/lib/arm64-v8a build/classes build/dex
rm -rf build/classes/* build/dex/*

if [ ! -f "$KEYSTORE" ]; then
    echo "[0/5] Generating debug keystore at $KEYSTORE..."
    keytool -genkey -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
        -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

echo "[1/5] Compiling Rust native library (arm64-v8a)..."
rustc --crate-type cdylib -C opt-level=3 -C target-cpu=generic -C target-feature=+neon -C lto=fat -C codegen-units=1 -C strip=symbols -C panic=abort \
    -o build/lib/arm64-v8a/libfoldmotion_rs.so rust/lib.rs

echo "[2/5] Compiling Java sources..."
"$JAVAC" -source 11 -target 11 \
    -cp "build/stubs_out:../coloros_lab/build/stubs:../coloros_lab/build/stubs_out" \
    -d build/classes $(find src -name '*.java')

echo "[3/5] Converting classes to DEX..."
"$JAVA" -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 30 --output build/dex $(find build/classes -name '*.class')

echo "[4/5] Compiling resources & linking APK..."
aapt2 compile --dir res -o build/res_flat.zip
aapt2 link -o build/unsigned.apk -I "$ANDROID_JAR" --manifest AndroidManifest.xml -A assets build/res_flat.zip

python -c "
import zipfile
with zipfile.ZipFile('build/unsigned.apk', 'a') as z:
    z.write('build/dex/classes.dex', 'classes.dex', compress_type=zipfile.ZIP_DEFLATED)
    z.write('build/lib/arm64-v8a/libfoldmotion_rs.so', 'lib/arm64-v8a/libfoldmotion_rs.so', compress_type=zipfile.ZIP_STORED)
"

echo "[5/5] Signing APK -> $OUT_APK"
"$JAVA" -jar "$APKSIGNER_JAR" sign \
    --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --out "$OUT_APK" build/unsigned.apk

ls -lh "$OUT_APK"
