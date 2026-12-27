#!/usr/bin/env bash
# Сборка APK без Android Studio и Gradle (Ubuntu / Debian / WSL):
#   sudo apt install openjdk-17-jdk aapt apksigner zipalign dalvik-exchange aidl android-sdk-platform-23
#   ./build.sh
set -euo pipefail
cd "$(dirname "$0")"

ANDROID_JAR=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
KEYSTORE=${KEYSTORE:-$HOME/.taskmanager.keystore}
STOREPASS=${STOREPASS:-taskmanager}
VERSION_CODE=1
VERSION_NAME=1.0
OUT=build/TaskManager.apk

rm -rf build
mkdir -p build/aidl build/classes

FRAMEWORK_AIDL=${FRAMEWORK_AIDL:-$(dirname "$ANDROID_JAR")/framework.aidl}
for f in $(find third_party/shizuku/aidl -name '*.aidl'); do
    aidl -p"$FRAMEWORK_AIDL" -Ithird_party/shizuku/aidl -obuild/aidl "$f"
done

aapt package -f -M AndroidManifest.xml -S res -A assets -I "$ANDROID_JAR" -F build/unsigned.apk \
    --min-sdk-version 26 --target-sdk-version 34 \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

javac -nowarn -encoding utf-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -d build/classes \
    $(find src third_party/shizuku/java build/aidl compat -name '*.java')
rm -rf build/classes/androidx   # заглушки аннотаций нужны только компилятору

dalvik-exchange --dex --min-sdk-version=26 --output=build/classes.dex build/classes
(cd build && aapt add unsigned.apk classes.dex >/dev/null)

zipalign -f -p 4 build/unsigned.apk build/aligned.apk

if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$STOREPASS" -keypass "$STOREPASS" \
        -alias app -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Task Manager"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$STOREPASS" --min-sdk-version 26 --out "$OUT" build/aligned.apk
apksigner verify "$OUT"
echo "Готово: $OUT"
