#!/usr/bin/env bash
# tools/adb/device_report.sh
# -----------------------------------------------------------------------------
# Informe del dispositivo Google TV (Chromecast HD) por ADB, en modo SOLO LECTURA.
# Escribe docs/generated/TV_REPORT.txt.
#
# Uso:
#   tools/adb/device_report.sh [serial]
#
# Variables opcionales:
#   SERIAL   serial ADB (o ANDROID_SERIAL); el primer argumento tiene prioridad.
#   ADB      binario adb (por defecto $ANDROID_HOME/platform-tools/adb).
#   OUT_FILE ruta del informe.
#
# Seguridad: solo getprop / dumpsys / wm / df / ip / netstat. No instala, no
# desinstala, no reinicia y no cambia ajustes del dispositivo.
# -----------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd -P)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
SERIAL="${1:-${SERIAL:-${ANDROID_SERIAL:-}}}"
if [ -z "$SERIAL" ]; then
    echo "ERROR: define SERIAL (o ANDROID_SERIAL) con el serial ADB del dispositivo." >&2
    exit 2
fi
OUT_DIR="$ROOT_DIR/docs/generated"
OUT_FILE="${OUT_FILE:-$OUT_DIR/TV_REPORT.txt}"
mkdir -p "$OUT_DIR"
NOW="$(date '+%Y-%m-%d %H:%M:%S %Z')"

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "ERROR: no se encuentra adb en '$ADB'. Define ADB o ANDROID_HOME." >&2
    exit 2
fi
if ! "$ADB" devices 2>/dev/null | awk -v s="$SERIAL" '$1==s && $2=="device" {found=1} END {exit found?0:1}'; then
    echo "ERROR: el dispositivo '$SERIAL' no está conectado/autorizado." >&2
    "$ADB" devices -l >&2 || true
    exit 3
fi

# Envoltorio con timeout para no colgar el informe si un dumpsys es lento.
adb_tv() { timeout 90 "$ADB" -s "$SERIAL" "$@"; }

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/tv_report.XXXXXX")"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT

section() { printf '\n===== %s =====\n' "$1" >> "$OUT_FILE"; }
capture() {
    local label="$1"
    shift
    printf '\n--- %s ---\n' "$label" >> "$OUT_FILE"
    "$@" >> "$OUT_FILE" 2>&1 || printf '(comando falló o no disponible: %s)\n' "$*" >> "$OUT_FILE"
}

: > "$OUT_FILE"
{
    echo "###############################################################################"
    echo "# INFORME DE DISPOSITIVO — Google TV / Chromecast HD"
    echo "# Generado por tools/adb/device_report.sh"
    echo "# Fecha: $NOW"
    echo "# Serial: $SERIAL"
    echo "# Nota: solo lecturas (getprop/dumpsys/wm/df/ip/netstat). Nada se modifica."
    echo "###############################################################################"
} >> "$OUT_FILE"

section "CONEXIÓN ADB"
capture "adb version" "$ADB" version
capture "adb devices -l" "$ADB" devices -l
capture_shell() {
    local label="$1"; local cmd="$2"
    printf '\n--- %s ---\n' "$label" >> "$OUT_FILE"
    bash -c "$cmd" >> "$OUT_FILE" 2>&1 || printf '(comando falló o no disponible)\n' >> "$OUT_FILE"
}
capture_shell "modelo/serial" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'getprop ro.product.model; getprop ro.product.device; getprop ro.serialno'"

section "IDENTIDAD / BUILD"
capture_shell "propiedades clave" "timeout 40 \"$ADB\" -s \"$SERIAL\" shell getprop > \"$TMP_DIR/getprop.txt\" 2>/dev/null; grep -E '^\\[(ro\\.(product|build|soc|hardware|boot)|sys\\.usb|persist\\.sys\\.locale|ro\\.serialno|ro\\.hardware|ro\\.board)' \"$TMP_DIR/getprop.txt\" | head -80"

section "CPU / KERNEL"
capture_shell "uname y kernel" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'uname -a; cat /proc/version'"
capture_shell "núcleos y frecuencia máxima" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'grep -c ^processor /proc/cpuinfo; cat /sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq 2>/dev/null; cat /sys/devices/system/cpu/online 2>/dev/null'"

section "MEMORIA"
capture_shell "meminfo" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'cat /proc/meminfo | head -12'"
capture_shell "dumpsys meminfo (resumen)" "timeout 60 \"$ADB\" -s \"$SERIAL\" shell 'dumpsys meminfo 2>/dev/null | grep -E \"Total RAM|Free RAM|Used RAM|Lost RAM|ZRAM\"'"

section "ALMACENAMIENTO"
capture_shell "df -h" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell df -h"

section "PANTALLA / HDMI"
capture_shell "wm size / density" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'wm size; wm density'"
capture_shell "display (filtrado)" "timeout 60 \"$ADB\" -s \"$SERIAL\" shell dumpsys display > \"$TMP_DIR/display.txt\" 2>/dev/null; grep -E 'DisplayDeviceInfo|DeviceProductInfo|real 1920|supportedModes|hdrCapabilities|mDisplayId' \"$TMP_DIR/display.txt\" | head -10"
capture_shell "SurfaceFlinger / GPU" "timeout 60 \"$ADB\" -s \"$SERIAL\" shell dumpsys SurfaceFlinger 2>/dev/null | grep -E 'GLES:|Vulkan|HDMI-A|pnpId|activeMode' | head -8"
capture_shell "HDMI control" "timeout 40 \"$ADB\" -s \"$SERIAL\" shell dumpsys hdmi_control 2>/dev/null | head -12"

section "CÓDECS MEDIACODEC"
decoder_summary() {
    awk '/^Decoder infos by media types:/{f=1;next} /^Encoder infos by media types:/{f=0} f' "$TMP_DIR/media_player.txt" \
        | awk '/^Media type /{mt=$3; gsub(/[^a-z0-9\/_-]/,"",mt)} /^  Decoder /{dec=$2; gsub(/"/,"",dec)} /hw-accelerated:/{gsub(/[^0-9]/,"",$2); print mt" | "dec" | hw="$2}' \
        | sort -u
}
capture_shell "tipos con decoder" "timeout 90 \"$ADB\" -s \"$SERIAL\" shell dumpsys media.player > \"$TMP_DIR/media_player.txt\" 2>/dev/null; grep -E \"^Media type '\" \"$TMP_DIR/media_player.txt\" | sed \"s/Media type //;s/://\" | sort -u"
capture "decoders por tipo (hw=1 hardware)" decoder_summary
capture_shell "AAC / ELD / ALAC / FLAC / OPUS (perfiles)" "grep -nE 'ELD|XHE|HE_PS|alac|flac|opus' \"$TMP_DIR/media_player.txt\" 2>/dev/null | head -20; echo -n 'coincidencias alac: '; grep -ic alac \"$TMP_DIR/media_player.txt\" 2>/dev/null || true"
capture_shell "dumpsys media.codec (no existe en este build)" "timeout 20 \"$ADB\" -s \"$SERIAL\" shell dumpsys media.codec 2>&1 | head -3"

section "RED"
capture_shell "interfaces/rutas" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'ip -o addr 2>/dev/null | head -12; ip route 2>/dev/null'"
capture_shell "WiFi" "timeout 45 \"$ADB\" -s \"$SERIAL\" shell dumpsys wifi 2>/dev/null | grep -m1 mWifiInfo"

section "ESTADO DE LA APP DEL PROYECTO"
capture_shell "paquete debug" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'pm path com.airplay.tv.debug 2>/dev/null; dumpsys package com.airplay.tv.debug 2>/dev/null | grep -E \"versionName|versionCode|lastUpdateTime\" | head -3'"
capture_shell "proceso y foco" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'pidof -s com.airplay.tv.debug 2>/dev/null; dumpsys window 2>/dev/null | grep -m1 mCurrentFocus'"
capture_shell "puerto 7000 en escucha" "timeout 30 \"$ADB\" -s \"$SERIAL\" shell 'netstat -tln 2>/dev/null | grep -E \"[:.]7000\"'"

section "NOTAS"
cat >> "$OUT_FILE" <<'EOF'
- Informe generado en modo solo lectura; no se ha modificado nada en el TV.
- Valores ausentes = comando no soportado en este firmware o servicio inexistente.
- El TV es un Chromecast HD (boreal, Android 14/API 34) con salida HDMI conectada
  a una capturadora MACROSILICON (ver docs/USB_CAPTURE_CARD_REPORT.md).
EOF

echo "Informe de dispositivo generado: $OUT_FILE"
echo "  líneas: $(wc -l < "$OUT_FILE" | tr -d ' ')"
