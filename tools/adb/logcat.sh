#!/usr/bin/env bash
# tools/adb/logcat.sh
# -----------------------------------------------------------------------------
# Captura logcat filtrado del receptor AirPlay a un fichero con marca de tiempo.
# Solo lectura en el dispositivo.
#
# Uso:
#   tools/adb/logcat.sh                # 10 s de captura en vivo -> docs/generated/logs/
#   tools/adb/logcat.sh 20             # 20 s en vivo
#   tools/adb/logcat.sh --dump         # vuelca el buffer actual y sale
#   tools/adb/logcat.sh --dump AirPlay # vuelca y filtra por una expresión
#
# Variables opcionales:
#   SERIAL  serial ADB (o ANDROID_SERIAL)
#   ADB     binario adb ($ANDROID_HOME/platform-tools/adb)
#   FILTER  expresión grep (por defecto AirPlay/|AndroidRuntime|FATAL)
#   OUT_DIR directorio de salida (por defecto docs/generated/logs)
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
OUT_DIR="${OUT_DIR:-$ROOT_DIR/docs/generated/logs}"
DEFAULT_FILTER='AirPlay/|AndroidRuntime|FATAL EXCEPTION'
FILTER="${FILTER:-$DEFAULT_FILTER}"

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "ERROR: no se encuentra adb en '$ADB'. Define ADB o ANDROID_HOME." >&2
    exit 2
fi
if ! "$ADB" devices 2>/dev/null | awk -v s="$SERIAL" '$1==s && $2=="device" {found=1} END {exit found?0:1}'; then
    echo "ERROR: el dispositivo '$SERIAL' no está conectado/autorizado." >&2
    "$ADB" devices -l >&2 || true
    exit 3
fi

mkdir -p "$OUT_DIR"
STAMP="$(date '+%Y%m%d_%H%M%S')"
MODE="live"
SECONDS_TO_CAPTURE=10
EXTRA_FILTER=""

parse_args() {
    local args=("$@")
    local i=0
    while (( i < ${#args[@]} )); do
        local arg="${args[$i]}"
        case "$arg" in
            --dump)
                MODE="dump"
                ;;
            --filter)
                i=$((i + 1))
                EXTRA_FILTER="${args[$i]:-}"
                ;;
            -h|--help)
                sed -n '2,25p' "${BASH_SOURCE[0]}"
                exit 0
                ;;
            *)
                if [[ "$arg" =~ ^[0-9]+$ ]]; then
                    SECONDS_TO_CAPTURE="$arg"
                else
                    EXTRA_FILTER="$arg"
                fi
                ;;
        esac
        i=$((i + 1))
    done
}

parse_args "$@"
GREP_EXPR="$FILTER"
if [[ -n "$EXTRA_FILTER" ]]; then
    GREP_EXPR="$EXTRA_FILTER"
fi

if [[ "$MODE" == "dump" ]]; then
    OUT_FILE="$OUT_DIR/logcat_dump_${STAMP}.txt"
    # El volcado completo puede ser grande: se filtra en el Mac.
    if ! "$ADB" -s "$SERIAL" logcat -d -v threadtime 2>&1 | grep -E --line-buffered "$GREP_EXPR" > "$OUT_FILE"; then
        : # grep devuelve 1 si no hay coincidencias; no es un error fatal
    fi
    if [[ ! -s "$OUT_FILE" ]]; then
        echo "(sin coincidencias para el filtro '$GREP_EXPR')" > "$OUT_FILE"
    fi
else
    OUT_FILE="$OUT_DIR/logcat_${STAMP}_${SECONDS_TO_CAPTURE}s.txt"
    # timeout corta la captura; el pipeline no debe abortar el script (Código 124).
    set +e
    timeout "$SECONDS_TO_CAPTURE" "$ADB" -s "$SERIAL" logcat -v threadtime 2>&1 \
        | grep -E --line-buffered "$GREP_EXPR" > "$OUT_FILE"
    set -e
    if [[ ! -s "$OUT_FILE" ]]; then
        {
            echo "# Captura de ${SECONDS_TO_CAPTURE}s sin líneas que coincidan con: $GREP_EXPR"
            echo "# ¿Está la app en ejecución y generando logs? Comprueba:"
            echo "#   adb -s $SERIAL shell pidof -s com.airplay.tv.debug"
        } > "$OUT_FILE"
    fi
fi

echo "Logcat capturado: $OUT_FILE"
echo "  líneas: $(wc -l < "$OUT_FILE" | tr -d ' ')"
[[ -s "$OUT_FILE" ]] && { echo "  primeras líneas:"; sed -n '1,8p' "$OUT_FILE"; }
