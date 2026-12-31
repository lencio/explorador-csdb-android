#!/usr/bin/env bash
# Compila y firma el APK del Explorador CSDb para Android.
# LencioAsimov, con la ayuda de Muse.
#
# Sin Gradle: aapt2 (recursos, manifiesto y assets), javac, d8,
# zipalign y apksigner. Necesita un JDK 17+, el SDK de Android
# (build-tools 35.0.1 y plataforma android-35) y el NDK, indicados
# con JAVA_HOME, ANDROID_HOME y ANDROID_NDK_HOME. Antes hay que
# descargar el núcleo con ./descargar-nucleo.sh (ver README).
#
# La clave de firma (explorador-release.jks + clave-firma.txt, 600)
# se crea la primera vez y HAY QUE CONSERVARLA fuera de cualquier
# repo: las actualizaciones deben firmarse con la misma clave o
# Android no las instalará encima. No subirla a GitHub jamás.
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:?Indica JAVA_HOME (JDK 17+)}"
SDK="${ANDROID_HOME:?Indica ANDROID_HOME (SDK de Android)}"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
BUILD_TOOLS="$SDK/build-tools/35.0.1"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"

for nucleo in nativo/vice_x64_libretro_android.so \
        nativo/v7a/vice_x64_libretro_android.so; do
    if [ ! -e "$nucleo" ]; then
        echo "Falta $nucleo; ejecuta antes ./descargar-nucleo.sh" >&2
        exit 1
    fi
done

for herramienta in "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" \
        "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/apksigner" "$ANDROID_JAR" \
        "$JAVA_HOME/bin/javac" "$JAVA_HOME/bin/keytool"; do
    if [ ! -e "$herramienta" ]; then
        echo "Falta $herramienta; revisa JDK/SDK (ver README)." >&2
        exit 1
    fi
done

echo "== 1. Recursos, manifiesto y assets (aapt2) =="
rm -rf build
mkdir -p build/clases build/dex build/gen
"$BUILD_TOOLS/aapt2" compile --dir res -o build/recursos.zip
"$BUILD_TOOLS/aapt2" link \
    -o build/sin-firmar.apk \
    -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --java build/gen \
    -A assets \
    --min-sdk-version 26 \
    --target-sdk-version 35 \
    --version-code 45 \
    --version-name 0.45 \
    build/recursos.zip

echo "== 2. Código Java (javac) =="
find src build/gen -name '*.java' > build/fuentes.txt
javac -encoding UTF-8 -source 17 -target 17 \
    -classpath "$ANDROID_JAR" \
    -d build/clases \
    @build/fuentes.txt

echo "== 3. Bytecode Android (d8) =="
# shellcheck disable=SC2046
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 26 \
    --output build/dex $(find build/clases -name '*.class')

cp build/sin-firmar.apk build/con-dex.apk
zip -j -q build/con-dex.apk build/dex/classes.dex

echo "== 3b. Núcleo nativo arm64 (0.37) =="
# Frontend JNI propio compilado con el NDK + núcleo vice_x64
# oficial de libretro para arm64 (descargado del buildbot, ver
# README: GPL/ROMs, APK solo sideload). Van en lib/arm64-v8a/.
NDK="${ANDROID_NDK_HOME:?Indica ANDROID_NDK_HOME (NDK de Android)}"
CLANG="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
# Van ambas ABIs: hay móviles con Android de 32 bits (armeabi-v7a)
# incluso con procesador de 64 bits, medido en el móvil de pruebas.
mkdir -p build/lib/arm64-v8a build/lib/armeabi-v7a
"$CLANG" -O2 -shared -fPIC -Wall -o build/lib/arm64-v8a/libfrontend.so \
    nativo/frontend.c -ldl -llog -lm
cp nativo/vice_x64_libretro_android.so \
    build/lib/arm64-v8a/libvice_x64_libretro_android.so
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi26-clang" \
    -O2 -shared -fPIC -Wall -o build/lib/armeabi-v7a/libfrontend.so \
    nativo/frontend.c -ldl -llog -lm
cp nativo/v7a/vice_x64_libretro_android.so \
    build/lib/armeabi-v7a/libvice_x64_libretro_android.so
(cd build && zip -q -0 -r con-dex.apk lib)
"$BUILD_TOOLS/zipalign" -P 16 -f 4 build/con-dex.apk build/alineado.apk

echo "== 4. Firma =="
if [ ! -f explorador-release.jks ]; then
    echo "Creando la clave de firma propia de esta app (solo esta vez)..."
    contrasena="$(openssl rand -base64 24)"
    printf '%s\n%s\n' "$contrasena" "$contrasena" > clave-firma.txt
    unset contrasena
    chmod 600 clave-firma.txt
    keytool -genkeypair \
        -keystore explorador-release.jks \
        -alias explorador \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass:file clave-firma.txt \
        -keypass:file clave-firma.txt \
        -dname "CN=LencioAsimov, O=Explorador CSDb, C=ES" >/dev/null
    chmod 600 explorador-release.jks
fi

"$BUILD_TOOLS/apksigner" sign \
    --ks explorador-release.jks \
    --ks-key-alias explorador \
    --ks-pass file:clave-firma.txt \
    --key-pass file:clave-firma.txt \
    --out explorador-csdb.apk \
    build/alineado.apk

echo "== Verificación =="
"$BUILD_TOOLS/apksigner" verify --verbose explorador-csdb.apk | head -5
"$BUILD_TOOLS/aapt2" dump badging explorador-csdb.apk > build/badging.txt
grep -E "^(package|sdkVersion|targetSdkVersion|uses-permission|application-label:)" \
    build/badging.txt
sha256sum explorador-csdb.apk
ls -lh explorador-csdb.apk
echo "APK listo: $(pwd)/explorador-csdb.apk"
