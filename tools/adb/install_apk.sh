#!/usr/bin/env bash
# tools/adb/install_apk.sh
# -----------------------------------------------------------------------------
# Instala el APK debug del proyecto en el Google TV, lo actualiza (-r) y arranca
# la actividad principal del receptor.
#
# Uso:
#   tools/adb/install_apk.sh                    # APK debug por defecto
#   tools/adb/install_apk.sh ruta/al/app.apk
#
# Variables opcionales:
#   SERIAL          serial ADB (o ANDROID_SERIAL)
#   ADB             binario adb ($ANDROID_HOME/platform-tools/adb)
#   APP_ID          applicationId debug (por defecto com.airplay.tv.debug)
#   MAIN_ACTIVITY   actividad a arrancar (por defecto com.airplay.tv.app.MainActivity)
#   APK             ruta del APK (alternativa al primer argumento)
#
# Seguridad: solo instala/actualiza la app del proyecto y la arranca. No
# desinstala apps del sistema, no borra datos y no modifica ajustes del TV.
# -----------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd -P)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
SERIAL="${SERIAL:-${ANDROID_SERIAL:-}}"
if [ -z "$SERIAL" ]; then
    echo "ERROR: define SERIAL (o ANDROID_SERIAL) con el serial ADB del dispositivo." >&2
    exit 2
fi
APP_ID="${APP_ID:-com.airplay.tv.debug}"
MAIN_ACTIVITY="${MAIN_ACTIVITY:-com.airplay.tv.app.MainActivity}"
APK="${1:-${APK:-$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk}}"

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "ERROR: no se encuentra adb en '$ADB'. Define ADB o ANDROID_HOME." >&2
    exit 2
fi
if [[ ! -f "$APK" ]]; then
    echo "ERROR: no existe el APK '$APK'. Compílalo antes con tools/mac/build_apk.sh." >&2
    exit 3
fi
if ! "$ADB" devices 2>/dev/null | awk -v s="$SERIAL" '$1==s && $2=="device" {found=1} END {exit found?0:1}'; then
    echo "ERROR: el dispositivo '$SERIAL' no está conectado/autorizado." >&2
    "$ADB" devices -l >&2 || true
    exit 4
fi

echo "==> Instalando ${APK#"$ROOT_DIR"/} en $SERIAL"
"$ADB" -s "$SERIAL" install -r -g "$APK"

echo "==> Revisando que el paquete $APP_ID está instalado"
"$ADB" -s "$SERIAL" shell pm path "$APP_ID"

echo "==> Arrancando la actividad $APP_ID/$MAIN_ACTIVITY"
"$ADB" -s "$SERIAL" shell am start -n "$APP_ID/$MAIN_ACTIVITY"

sleep 2
echo "==> Estado de la app"
"$ADB" -s "$SERIAL" shell "pidof -s $APP_ID; dumpsys window 2>/dev/null | grep -m1 mCurrentFocus" || true
"$ADB" -s "$SERIAL" shell "dumpsys package $APP_ID 2>/dev/null | grep -E 'versionName|versionCode|lastUpdateTime' | head -3" || true

echo "==> Puerto 7000 en el TV"
"$ADB" -s "$SERIAL" shell "netstat -tln 2>/dev/null | grep -E '[:.]7000'" || true

echo
echo "OK: APK instalado y actividad lanzada."
echo "  Si el receptor no anuncia Bonjour, revisa: tools/adb/logcat.sh --dump"
