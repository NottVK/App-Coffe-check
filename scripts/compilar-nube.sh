#!/usr/bin/env bash
# Compila la versión de lanzamiento de Coffee Check contra https://agrovision.sbs:
#   - APK firmado, el que se publica en https://agrovision.sbs/descargas
#   - AAB firmado, el que se sube a Google Play
#
# Necesita keystore.properties (fuera del repositorio) con la llave de subida.
#
# La app solo acepta modelos firmados con la clave del servidor al que habla. gradle.properties trae la
# clave de otro entorno, así que aquí se indica la de la nube y se comprueba la firma del modelo
# publicado antes de compilar. Sin esa pareja la app no instala el modelo.
set -euo pipefail
cd "$(dirname "$0")/.."

API="https://agrovision.sbs/api/"
# Clave PÚBLICA del servidor (la privada vive solo en su .env, MODEL_SIGNING_PRIVATE_KEY)
CLAVE="Hax+3pXLIVedKf+X+MPza50KJjizC4dWM/M5nKcunzw="

[ -f keystore.properties ] || { echo "Falta keystore.properties con la llave de subida."; exit 1; }
node scripts/verificar-firma.js "$API" "$CLAVE"

# Reconstruyendo todo y sin caché: los valores de BuildConfig quedan incrustados en otras clases y una
# compilación incremental puede conservar la clave o la versión anteriores. (Sin "clean": en Windows
# algunos archivos de lint quedan bloqueados y no se pueden borrar.)
./gradlew :app:assembleRelease :app:bundleRelease --rerun-tasks --no-build-cache \
    -Pagrovision.model.signingPublicKeyBase64="$CLAVE"

echo "APK: app/build/outputs/apk/release/app-release.apk"
echo "AAB: app/build/outputs/bundle/release/app-release.aab"
