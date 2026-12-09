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
KS=${KS_PATH:-$ROOT/lcdc.keystore}   # 本仓不含密钥，构建请指到 ~/.lcdc/keys/licheng-data-center.keystore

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
# 解 onnxruntime aar（设备端 OCR 依赖）
ORT=$ROOT/vendor/onnxruntime-android.aar
if [ -f "$ORT" ]; then
  rm -rf "$B/ort"; mkdir -p "$B/ort"
  unzip -q -o "$ORT" -d "$B/ort"
  ORT_CP="$B/ort/classes.jar"
else
  ORT_CP=""
  echo "!! 缺 vendor/onnxruntime-android.aar，OCR 将编译失败"
fi
find "$APP/java" -name "*.java" > "$B/srcs.txt"
find "$B/gen" -name "R.java" >> "$B/srcs.txt"
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -classpath "$PLAT${ORT_CP:+:$ORT_CP}" \
  -d "$B/classes" @"$B/srcs.txt" > "$B/javac.log" 2>&1 || { grep -E "error:" "$B/javac.log" | head -8; echo "javac 失败"; exit 1; }

echo "[4/6] d8"
find "$B/classes" -name "*.class" > "$B/classes.txt"
"$BT/d8" --lib "$PLAT" --min-api 26 --output "$B/dex" @"$B/classes.txt" ${ORT_CP:+"$ORT_CP"} > /dev/null

echo "[5/6] 打包 dex + so + zipalign"
cd "$B/dex" && cp classes.dex "$B/classes.dex" && cd "$B"
zip -q -u base.apk classes.dex
if [ -d "$B/ort/jni/arm64-v8a" ]; then
  mkdir -p "$B/lib/arm64-v8a"
  cp "$B"/ort/jni/arm64-v8a/*.so "$B/lib/arm64-v8a/"
  cd "$B" && zip -q -u base.apk lib/arm64-v8a/libonnxruntime.so lib/arm64-v8a/libonnxruntime4j_jni.so
  echo "   已打入 lib/arm64-v8a"
fi
cd "$B"
"$BT/zipalign" -f -p 4 base.apk aligned.apk

echo "[6/6] 签名"
# 本仓不含 keystore，缺文件即失败（密钥在私有 licheng-keys，勿在此生成）
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:${KS_PASS:?KS_PASS 未设置} --key-pass pass:${KEY_PASS:-$KS_PASS} \
  --out "$ROOT/lcdc-agent.apk" aligned.apk
"$BT/apksigner" verify --print-certs "$ROOT/lcdc-agent.apk" | head -3

ls -lh "$ROOT/lcdc-agent.apk"
echo "OK -> $ROOT/lcdc-agent.apk"
