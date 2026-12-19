#!/data/data/com.termux/files/usr/bin/bash
set -e
PROJECT=~/Live/android
if [ ! -d "$PROJECT" ]; then PROJECT=$(cd "$(dirname "$0")" && pwd); fi
cd "$PROJECT"
ANDROID_JAR=$(find ~ /data/data/com.termux/files/usr /opt "$ANDROID_HOME" "$ANDROID_SDK_ROOT" -name android.jar 2>/dev/null | head -n1)
if [ -z "$ANDROID_JAR" ] && [ -n "$ANDROID_HOME" ]; then
  ANDROID_JAR=$(ls -1 "$ANDROID_HOME"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n1)
fi
if [ -z "$ANDROID_JAR" ]; then echo "android.jar не найден"; exit 1; fi
echo "android.jar: $ANDROID_JAR"
if [ -n "$ANDROID_HOME" ]; then
  BT=$(ls -d "$ANDROID_HOME"/build-tools/* 2>/dev/null | sort -V | tail -n1)
  if [ -n "$BT" ]; then export PATH="$BT:$PATH"; fi
fi
AAPT2=$(command -v aapt2 || true); D8=$(command -v d8 || true); ZIPALIGN=$(command -v zipalign || true)
APKSIGNER=$(command -v apksigner || true); JAVAC=$(command -v javac || true); KEYTOOL=$(command -v keytool || true)
[ -z "$JAVAC" ] && echo "javac не найден" && exit 1
[ -z "$AAPT2" ] && echo "aapt2 не найден" && exit 1
[ -z "$D8" ] && echo "d8 не найден" && exit 1
[ -z "$ZIPALIGN" ] && echo "zipalign не найден" && exit 1
[ -z "$APKSIGNER" ] && echo "apksigner не найден" && exit 1
[ -z "$KEYTOOL" ] && echo "keytool не найден" && exit 1
rm -rf build && mkdir -p build/classes build/dex
echo "Компиляция Java..."
"$JAVAC" -source 8 -target 8 -classpath "$ANDROID_JAR" -d build/classes app/src/main/java/com/livemirror/app/*.java
echo "Dex (d8)..."
"$D8" --lib "$ANDROID_JAR" --output build/dex $(find build/classes -name '*.class')
echo "Сборка APK (aapt2)..."
"$AAPT2" link -o build/base.apk -I "$ANDROID_JAR" --manifest app/src/main/AndroidManifest.xml --min-sdk-version 26 --target-sdk-version 34 -A app/src/main/assets
echo "Добавление classes.dex..."
cd build/dex && zip -j ../base.apk classes.dex && cd ../..
echo "Выравнивание..."
"$ZIPALIGN" -f 4 build/base.apk build/aligned.apk
if [ ! -f build/keystore.jks ]; then
  "$KEYTOOL" -genkeypair -keystore build/keystore.jks -alias app -keyalg RSA -keysize 2048 -validity 10000 -storepass 123456 -keypass 123456 -dname "CN=LiveMirror"
fi
echo "Подпись APK..."
"$APKSIGNER" sign --ks build/keystore.jks --ks-pass pass:123456 --key-pass pass:123456 --min-sdk-version 26 --out build/LiveMirror.apk build/aligned.apk
echo "Готово: $PROJECT/build/LiveMirror.apk"
