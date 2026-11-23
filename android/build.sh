#!/usr/bin/env bash
# Сборка APK без Gradle: только инструменты Android SDK.
# Использование:  bash android/build.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-/opt/android-sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
OUT="$HERE/build"
APK="$HERE/home-lan-monitor.apk"

[ -x "$BT/aapt2" ] || { echo "Нет aapt2 в $BT"; exit 1; }
[ -f "$PLATFORM" ] || { echo "Нет android.jar: $PLATFORM"; exit 1; }
command -v javac >/dev/null || { echo "Нет javac"; exit 1; }

echo "== 1/8. Значки приложения =="
python3 "$HERE/tools/make_android_icons.py"

echo "== 2/8. Веб-интерфейс в assets =="
rm -rf "$HERE/assets/web"
mkdir -p "$HERE/assets"
cp -r "$HERE/../web" "$HERE/assets/web"
rm -f "$HERE/assets/web/sw.js"          # service worker внутри приложения не нужен

echo "== 3/8. Компиляция ресурсов (aapt2 compile) =="
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"
"$BT/aapt2" compile --dir "$HERE/res" -o "$OUT/res.zip"

echo "== 4/8. Сборка приложения (aapt2 link) =="
"$BT/aapt2" link -o "$OUT/base.apk" \
    -I "$PLATFORM" \
    --manifest "$HERE/AndroidManifest.xml" \
    "$OUT/res.zip" \
    -A "$HERE/assets" \
    --java "$OUT/gen" \
    --no-version-vectors

echo "== 5/8. Компиляция Java =="
find "$HERE/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
    -bootclasspath "$PLATFORM" -cp "$PLATFORM" \
    -d "$OUT/classes" @"$OUT/sources.txt"

echo "== 6/8. Компиляция в DEX (d8) =="
find "$OUT/classes" -name '*.class' -print0 \
    | xargs -0 "$BT/d8" --lib "$PLATFORM" --min-api 26 --output "$OUT/dex"

echo "== 7/8. Упаковка APK =="
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk" <<'PY'
import shutil, sys, zipfile
src, dex, out = sys.argv[1:4]
shutil.copyfile(src, out)
with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
PY

echo "== 8/8. Выравнивание и подпись =="
"$BT/zipalign" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KS="$HOME/.android/debug.keystore"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$APK" "$OUT/aligned.apk"

echo
echo "Готово: $APK"
ls -la "$APK"
