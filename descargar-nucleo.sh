#!/usr/bin/env bash
# Descarga el núcleo vice_x64 de libretro desde su origen oficial
# (buildbot de libretro) para compilar el Explorador CSDb Android.
# LencioAsimov, con la ayuda de Muse.
#
# El núcleo NO se versiona en este repo: es GPLv2 e incluye las
# ROMs del C64, propiedad de Commodore y no libres. Cada cual lo
# descarga de su origen oficial para uso personal; el APK resultante
# es para sideload, no para redistribuir (ver README).
set -euo pipefail
cd "$(dirname "$0")"

BASE="https://buildbot.libretro.com/nightly/android/latest"
mkdir -p nativo/v7a

echo "Descargando vice_x64 (arm64-v8a)..."
curl -fL "$BASE/arm64-v8a/vice_x64_libretro_android.so.zip" -o /tmp/vice-arm64.zip
unzip -o -q /tmp/vice-arm64.zip -d nativo/

echo "Descargando vice_x64 (armeabi-v7a)..."
curl -fL "$BASE/armeabi-v7a/vice_x64_libretro_android.so.zip" -o /tmp/vice-v7a.zip
unzip -o -q /tmp/vice-v7a.zip -d nativo/v7a/

ls -lh nativo/vice_x64_libretro_android.so nativo/v7a/vice_x64_libretro_android.so
echo "Núcleo listo. Ahora: ./build.sh"
