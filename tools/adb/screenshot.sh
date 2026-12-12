#!/usr/bin/env bash
# tools/adb/screenshot.sh
# -----------------------------------------------------------------------------
# Captura la pantalla del Google TV (PNG) en docs/generated/screenshots/.
# Solo lectura: usa `adb exec-out screencap -p` (el PNG no se guarda en el TV).
#
# Uso:
#   tools/adb/screenshot.sh [etiqueta] [serial]
#
# Ejemplos:
#   tools/adb/screenshot.sh
#   tools/adb/screenshot.sh estado_receptor
#   tools/adb/screenshot.sh estado_receptor <serial>
# -----------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd -P)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
LABEL="${1:-tv}"
SERIAL="${2:-${SERIAL:-${ANDROID_SERIAL:-}}}"
if [ -z "$SERIAL" ]; then
    echo "ERROR: define SERIAL (o ANDROID_SERIAL) con el serial ADB del dispositivo." >&2
    exit 2
fi
OUT_DIR="${OUT_DIR:-$ROOT_DIR/docs/generated/screenshots}"
mkdir -p "$OUT_DIR"

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "ERROR: no se encuentra adb en '$ADB'. Define ADB o ANDROID_HOME." >&2
    exit 2
fi
if ! "$ADB" devices 2>/dev/null | awk -v s="$SERIAL" '$1==s && $2=="device" {found=1} END {exit found?0:1}'; then
    echo "ERROR: el dispositivo '$SERIAL' no está conectado/autorizado." >&2
    "$ADB" devices -l >&2 || true
    exit 3
fi

# Etiqueta segura para nombre de fichero.
SAFE_LABEL="$(printf '%s' "$LABEL" | tr -c 'A-Za-z0-9_.-' '_')"
STAMP="$(date '+%Y%m%d_%H%M%S')"
OUT_FILE="$OUT_DIR/${STAMP}_${SAFE_LABEL}.png"

tmp_file="$(mktemp "${TMPDIR:-/tmp}/tv_screenshot.XXXXXX")"
trap 'rm -f "$tmp_file"' EXIT

if ! "$ADB" -s "$SERIAL" exec-out screencap -p > "$tmp_file" 2>/dev/null; then
    echo "ERROR: falló 'adb exec-out screencap -p' (¿pantalla apagada o contenido protegido?)." >&2
    exit 4
fi

# Verificación básica de PNG (firma \x89PNG).
signature="$(head -c 8 "$tmp_file" | od -An -tx1 | tr -d ' \n')"
if [[ "$signature" != "89504e470d0a1a0a" ]]; then
    echo "ERROR: la salida no es un PNG válido (firma: $signature)." >&2
    exit 5
fi
size_bytes="$(wc -c < "$tmp_file" | tr -d ' ')"
if (( size_bytes < 1000 )); then
    echo "ERROR: PNG sospechosamente pequeño ($size_bytes bytes)." >&2
    exit 6
fi

mv "$tmp_file" "$OUT_FILE"
trap - EXIT

dimensions="$(file -b "$OUT_FILE" 2>/dev/null || true)"
echo "Captura guardada: $OUT_FILE"
echo "  tamaño: $size_bytes bytes"
echo "  formato: $dimensions"
