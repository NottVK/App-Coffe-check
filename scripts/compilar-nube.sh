#!/usr/bin/env bash
# Compila el APK que se publica en https://agrovision.sbs/descargas.
#
# La app solo acepta modelos firmados con la clave del servidor al que habla. gradle.properties trae la
# clave de otro entorno, así que aquí se indican la dirección Y la clave de la nube, y se comprueba la
# firma del modelo publicado antes de dar el APK por bueno. Sin esa pareja la app no instala el modelo.
set -euo pipefail
cd "$(dirname "$0")/.."

API="https://agrovision.sbs/api/"
# Clave PÚBLICA del servidor (la privada vive solo en su .env, MODEL_SIGNING_PRIVATE_KEY)
CLAVE="Hax+3pXLIVedKf+X+MPza50KJjizC4dWM/M5nKcunzw="

node scripts/verificar-firma.js "$API" "$CLAVE"

./gradlew :app:assembleDebug verifyPublishedIdentity \
    -Pagrovision.api.baseUrlDebug="$API" \
    -Pagrovision.model.signingPublicKeyBase64="$CLAVE"

echo "APK: app/build/outputs/apk/debug/app-debug.apk"
