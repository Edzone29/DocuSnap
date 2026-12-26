#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BUILD_DIR="$SCRIPT_DIR/build"
SDK_JAR="$SCRIPT_DIR/sdk/android.jar"
KEYSTORE="$SCRIPT_DIR/docusnap-debug.keystore"
OUT_APK="$APP_ROOT/DocuSnap.apk"

echo "[1/6] Preparing build directories & bundling offline web assets..."
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/assets"

for f in index.html styles.css db.js exporters.js ocr-local.js app.js manifest.json sw.js icon.svg; do
  cp "$APP_ROOT/$f" "$BUILD_DIR/assets/$f"
done
mkdir -p "$BUILD_DIR/assets/vendor"
cp -r "$APP_ROOT/vendor/tesseract" "$BUILD_DIR/assets/vendor/tesseract"

echo "[2/6] Compiling Android resources with aapt2..."
aapt2 compile --dir "$SCRIPT_DIR/res" -o "$BUILD_DIR/compiled/res.zip"

echo "[3/6] Linking resources & manifest into base APK..."
aapt2 link \
  -o "$BUILD_DIR/base.apk" \
  -I "$SDK_JAR" \
  --manifest "$SCRIPT_DIR/AndroidManifest.xml" \
  --java "$BUILD_DIR/gen" \
  -A "$BUILD_DIR/assets" \
  -0 gz \
  -0 wasm \
  --auto-add-overlay \
  "$BUILD_DIR/compiled/res.zip"

JDK_HOME="${JAVA_HOME:-$PREFIX/lib/jvm/java-17-openjdk}"
if [ -d "$JDK_HOME/bin" ]; then
  export JAVA_HOME="$JDK_HOME"
  export PATH="$JDK_HOME/bin:$PATH"
fi

echo "[4/6] Compiling Java sources with javac..."
javac -source 8 -target 8 \
  -bootclasspath "$SDK_JAR" \
  -d "$BUILD_DIR/classes" \
  "$BUILD_DIR/gen/com/docusnap/app/R.java" \
  "$SCRIPT_DIR/src/com/docusnap/app/MainActivity.java"

echo "[5/6] Converting bytecode to classes.dex with d8..."
d8 --lib "$SDK_JAR" --output "$BUILD_DIR" $(find "$BUILD_DIR/classes" -name "*.class")

# Add classes.dex to base.apk using Python zipfile (zero extra zip dependency)
python -c "
import zipfile, shutil
shutil.copy('$BUILD_DIR/base.apk', '$BUILD_DIR/unsigned.apk')
with zipfile.ZipFile('$BUILD_DIR/unsigned.apk', 'a', compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write('$BUILD_DIR/classes.dex', 'classes.dex')
"

echo "[6/6] Signing APK with apksigner..."
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias docusnap \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=DocuSnap, OU=Offline, O=DocuSnap, L=Local, ST=Local, C=US"
fi

apksigner sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias docusnap \
  --out "$OUT_APK" \
  "$BUILD_DIR/unsigned.apk"

apksigner verify --verbose "$OUT_APK" | head -n 10
ls -lh "$OUT_APK"
echo "BUILD COMPLETE: $OUT_APK"
