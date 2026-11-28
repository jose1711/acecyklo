#!/bin/sh
# Builds AceCyklo.apk. Needs: JDK, aapt, dx (dalvik-exchange), zipalign, apksigner
# and android.jar for API 10 (Android 2.3) in the ANDROID_JAR variable.
set -e
cd "$(dirname "$0")"
ANDROID_JAR=${ANDROID_JAR:-../sdk10/android.jar}
DX=${DX:-dalvik-exchange}
rm -rf build gen && mkdir -p build/classes gen

aapt package -f -m -M AndroidManifest.xml -S res -I "$ANDROID_JAR" -J gen -F build/app.unsigned.apk
javac -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 \
  -bootclasspath "$ANDROID_JAR" -d build/classes gen/sk/acecyklo/R.java src/sk/acecyklo/*.java
$DX --dex --output=build/classes.dex build/classes
(cd build && aapt add app.unsigned.apk classes.dex >/dev/null)
zipalign -f 4 build/app.unsigned.apk build/app.aligned.apk

if [ ! -f acecyklo.keystore ]; then
  keytool -genkeypair -keystore acecyklo.keystore -storepass acecyklo -keypass acecyklo \
    -alias acecyklo -keyalg RSA -keysize 2048 -sigalg SHA1withRSA -validity 20000 -dname "CN=AceCyklo" >/dev/null 2>&1
fi
apksigner sign --ks acecyklo.keystore --ks-pass pass:acecyklo --key-pass pass:acecyklo \
  --min-sdk-version 8 --out AceCyklo.apk build/app.aligned.apk
ls -l AceCyklo.apk
