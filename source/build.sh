#!/bin/bash
# 手动构建链：aapt2 → javac → d8 → zipalign → apksigner（不依赖 Gradle）
set -e
export JAVA_HOME=$HOME/jdk
export PATH=$HOME/jdk/bin:$PATH
SDK=$HOME/android-sdk
BT=$SDK/build-tools/34.0.0
PLAT=$SDK/platforms/android-34/android.jar
ROOT=$(cd "$(dirname "$0")" && pwd)
APP=$ROOT/app
B=$ROOT/build
KS=$ROOT/lcdc.keystore

rm -rf "$B"; mkdir -p "$B/gen" "$B/classes" "$B/dex"

# 版本号自增：每次构建 +1，便于远程判断"到底装没装成"
MAN=$APP/AndroidManifest.xml
VC=$(grep -o 'android:versionCode="[0-9]*"' "$MAN" | head -1 | grep -o '[0-9]*')
VN=$(grep -o 'android:versionName="[^"]*"' "$MAN" | head -1 | sed 's/.*="//;s/"//')
NV=$((VC+1))
NVN="${VN%.*}.$(( ${VN##*.} + 1 ))"
sed -i "s/android:versionCode=\"$VC\"/android:versionCode=\"$NV\"/" "$MAN"
sed -i "s/android:versionName=\"$VN\"/android:versionName=\"$NVN\"/" "$MAN"
echo "[0/6] 版本 $VN($VC) -> $NVN($NV)"

echo "[1/6] aapt2 compile"
"$BT/aapt2" compile --dir "$APP/res" -o "$B/res.zip"

echo "[2/6] aapt2 link"
"$BT/aapt2" link -o "$B/base.apk" \
  -I "$PLAT" \
  --manifest "$APP/AndroidManifest.xml" \
  -A "$APP/assets" \
  --java "$B/gen" \
  -R "$B/res.zip" \
  --auto-add-overlay

echo "[3/6] javac"
# OCR 已裁掉（守护不做识别），不再解 onnxruntime aar

find "$APP/java" -name "*.java" > "$B/srcs.txt"
find "$B/gen" -name "R.java" >> "$B/srcs.txt"
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -classpath "$PLAT" \
  -d "$B/classes" @"$B/srcs.txt" > "$B/javac.log" 2>&1 || { grep -E "error:" "$B/javac.log" | head -8; echo "javac 失败"; exit 1; }

echo "[4/6] d8"
find "$B/classes" -name "*.class" > "$B/classes.txt"
"$BT/d8" --lib "$PLAT" --min-api 26 --output "$B/dex" @"$B/classes.txt" > /dev/null

echo "[5/6] 打包 dex + so + zipalign"
cd "$B/dex" && cp classes.dex "$B/classes.dex" && cd "$B"
zip -q -u base.apk classes.dex
cd "$B"
"$BT/zipalign" -f -p 4 base.apk aligned.apk

echo "[6/6] 签名"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias lcdc -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass lcdc123 -keypass lcdc123 \
    -dname "CN=Lcdc, OU=Agent, O=Lcdc, C=CN" > /dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:lcdc123 --key-pass pass:lcdc123 \
  --out "$ROOT/lcdc-agent.apk" aligned.apk
"$BT/apksigner" verify --print-certs "$ROOT/lcdc-agent.apk" | head -3

ls -lh "$ROOT/lcdc-agent.apk"
echo "OK -> $ROOT/lcdc-agent.apk"
