#!/usr/bin/env bash
# tools/testing/run_smoke_test.sh
# -----------------------------------------------------------------------------
# Smoke test del receptor AirPlay en el Google TV.
#
# Comprueba:
#   1. Dispositivo ADB conectado y autorizado.
#   2. App del proyecto instalada.
#   3. App en ejecución (proceso vivo).
#   4. Servidor de control escuchando en el puerto 7000 del TV.
#   5. Anuncio Bonjour "_airplay._tcp" visible desde macOS (dns-sd, con timeout).
#   6. GET /info responde HTTP 200 con plist binario decodificable.
#
# Resultado: tabla + veredicto global en docs/TEST_RESULTS.md (sección automática
# entre marcadores) y copias de las salidas crudas en docs/generated/smoke/.
# Sale con código 0 si todo pasa, 1 si falla alguna comprobación, 2 si falta
# una herramienta imprescindible (adb).
#
# Uso:
#   tools/testing/run_smoke_test.sh
#   tools/testing/run_smoke_test.sh --verbose
#
# Variables opcionales:
#   SERIAL         serial ADB (o ANDROID_SERIAL)
#   ADB            binario adb ($ANDROID_HOME/platform-tools/adb)
#   APP_ID         applicationId debug (com.airplay.tv.debug)
#   PORT           puerto de control (7000)
#   TV_IP          IP del TV (si no se indica se detecta por adb)
#   RECEIVER_NAME  instancia Bonjour esperada ("AirPlay Receiver")
#   CURL/PYTHON3   binarios a usar si no están en PATH.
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
PORT="${PORT:-7000}"
RECEIVER_NAME="${RECEIVER_NAME:-AirPlay Receiver}"
CURL="${CURL:-$(command -v curl || true)}"
PYTHON3="${PYTHON3:-$(command -v python3 || true)}"
VERBOSE=0
[[ "${1:-}" == "--verbose" ]] && VERBOSE=1

TEST_RESULTS="$ROOT_DIR/docs/TEST_RESULTS.md"
GENERATED_DIR="$ROOT_DIR/docs/generated"
STAMP="$(date '+%Y%m%d_%H%M%S')"
NOW="$(date '+%Y-%m-%d %H:%M:%S %Z')"
RAW_DIR="$GENERATED_DIR/smoke/$STAMP"
mkdir -p "$RAW_DIR"
SECTION_FILE="$(mktemp "${TMPDIR:-/tmp}/smoke_section.XXXXXX")"
trap 'rm -f "$SECTION_FILE"' EXIT

PASS_COUNT=0
FAIL_COUNT=0
TOTAL_COUNT=0
declare -a ROW_NAMES=()
declare -a ROW_STATUS=()
declare -a ROW_DETAIL=()

pass() {
    local name="$1" detail="${2:-}"
    TOTAL_COUNT=$((TOTAL_COUNT + 1)); PASS_COUNT=$((PASS_COUNT + 1))
    ROW_NAMES+=("$name"); ROW_STATUS+=("PASS"); ROW_DETAIL+=("$detail")
    printf '[ OK ] %s\n' "$name"
    (( VERBOSE == 0 )) || printf '       %s\n' "$detail"
}
fail() {
    local name="$1" detail="${2:-}"
    TOTAL_COUNT=$((TOTAL_COUNT + 1)); FAIL_COUNT=$((FAIL_COUNT + 1))
    ROW_NAMES+=("$name"); ROW_STATUS+=("FAIL"); ROW_DETAIL+=("$detail")
    printf '[FAIL] %s\n' "$name"
    printf '       %s\n' "$detail"
}

echo "=============================================================="
echo " Smoke test — AirPlay Receiver Ultimate"
echo " Fecha: $NOW"
echo " Serial: $SERIAL   App: $APP_ID"
echo "=============================================================="

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "ERROR: adb no encontrado ($ADB). No se puede ejecutar el smoke test." >&2
    exit 2
fi

# ---------------------------------------------------------------- 1. dispositivo
set +e
devices_out="$("$ADB" devices -l 2>&1)"
device_line="$(printf '%s\n' "$devices_out" | awk -v s="$SERIAL" '$1==s {print; exit}')"
set -e
if printf '%s\n' "$device_line" | grep -q '[[:space:]]device[[:space:]]'; then
    pass "Dispositivo ADB conectado" "$device_line"
else
    fail "Dispositivo ADB conectado" "salida de 'adb devices -l': ${devices_out//$'\n'/ | }"
    echo "$devices_out" > "$RAW_DIR/adb_devices.txt"
fi

# ---------------------------------------------------------------- 2. app instalada
set +e
pm_path="$("$ADB" -s "$SERIAL" shell pm path "$APP_ID" 2>&1 | tr -d '\r')"
set -e
if printf '%s' "$pm_path" | grep -q '^package:'; then
    pass "App instalada ($APP_ID)" "$pm_path"
else
    fail "App instalada ($APP_ID)" "respuesta: ${pm_path:-<vacío>}"
fi

# ---------------------------------------------------------------- 3. app en ejecución
set +e
app_pid="$("$ADB" -s "$SERIAL" shell pidof -s "$APP_ID" 2>/dev/null | tr -d '\r')"
set -e
if [[ "$app_pid" =~ ^[0-9]+$ ]]; then
    pass "App en ejecución" "pid=$app_pid"
else
    fail "App en ejecución" "no hay proceso para $APP_ID (¿app cerrada o crash?)"
fi

# Metadatos de la app instalada (para el informe).
set +e
pkg_info="$("$ADB" -s "$SERIAL" shell "dumpsys package $APP_ID 2>/dev/null | grep -E 'versionName|versionCode|lastUpdateTime|firstInstallTime' | head -4" | tr -d '\r')"
device_model="$("$ADB" -s "$SERIAL" shell 'getprop ro.product.model; getprop ro.product.device' 2>/dev/null | tr -d '\r' | paste -sd ' ' -)"
set -e
echo "$pkg_info" > "$RAW_DIR/app_package.txt"

# ---------------------------------------------------------------- IP del TV
TV_IP="${TV_IP:-}"
if [[ -z "$TV_IP" ]]; then
    set +e
    TV_IP="$("$ADB" -s "$SERIAL" shell "ip -o -4 addr show wlan0 2>/dev/null | awk '{print \$4}' | cut -d/ -f1" 2>/dev/null | tr -d '\r' | head -1)"
    set -e
fi
if [[ -z "$TV_IP" ]]; then
    fail "IP del TV" "no se pudo detectar; define TV_IP"
    exit 1
fi
echo " IP del TV: $TV_IP   puerto: $PORT"
INFO_URL="http://$TV_IP:$PORT/info"

# ---------------------------------------------------------------- 4. puerto 7000
set +e
netstat_out="$("$ADB" -s "$SERIAL" shell 'netstat -tln 2>/dev/null' | tr -d '\r')"
port_line="$(printf '%s\n' "$netstat_out" | grep -E "[:.]${PORT}[[:space:]]" | head -1)"
set -e
echo "$netstat_out" > "$RAW_DIR/tv_netstat.txt"
if [[ -n "$port_line" ]]; then
    pass "Puerto $PORT escuchando en el TV" "$port_line"
else
    fail "Puerto $PORT escuchando en el TV" "no aparece :$PORT en 'netstat -tln'"
fi

# ---------------------------------------------------------------- 5. Bonjour
bonjour_ok=0
bonjour_detail=""
bonjour_txt=""
set +e
timeout 6 dns-sd -B _airplay._tcp local > "$RAW_DIR/bonjour_browse.txt" 2>&1
set -e
if grep -Fq -- "$RECEIVER_NAME" "$RAW_DIR/bonjour_browse.txt"; then
    bonjour_ok=1
    bonjour_detail="instancia '$RECEIVER_NAME' visible en _airplay._tcp"
    set +e
    timeout 6 dns-sd -L "$RECEIVER_NAME" _airplay._tcp local > "$RAW_DIR/bonjour_txt.txt" 2>&1
    set -e
    bonjour_txt="$(grep -m1 'features=' "$RAW_DIR/bonjour_txt.txt" || true)"
    if [[ -n "$bonjour_txt" ]]; then
        features="$(printf '%s' "$bonjour_txt" | sed -n 's/.*features=\([^ ]*\).*/\1/p')"
        bonjour_detail="$bonjour_detail · features=$features"
    fi
fi
if (( bonjour_ok == 1 )); then
    pass "Anuncio Bonjour _airplay._tcp visible desde macOS" "$bonjour_detail"
else
    fail "Anuncio Bonjour _airplay._tcp visible desde macOS" "no se encontró '$RECEIVER_NAME' (ver $RAW_DIR/bonjour_browse.txt)"
fi

# ---------------------------------------------------------------- 6. GET /info
info_ok=0
info_detail=""
body_file="$RAW_DIR/info_body.bin"
headers_file="$RAW_DIR/info_headers.txt"
http_code=""
if [[ -n "$CURL" ]]; then
    set +e
    http_code="$("$CURL" -sS -m 5 -D "$headers_file" -o "$body_file" -w '%{http_code}' "$INFO_URL" 2>"$RAW_DIR/info_curl_err.txt")"
    curl_exit=$?
    set -e
    if (( curl_exit != 0 )); then
        info_detail="curl falló (exit=$curl_exit): $(head -2 "$RAW_DIR/info_curl_err.txt" | paste -sd ' ' -)"
    fi
elif [[ -n "$PYTHON3" ]]; then
    set +e
    http_code="$("$PYTHON3" - "$INFO_URL" "$body_file" "$headers_file" <<'PY'
import sys, urllib.request
url, body_path, headers_path = sys.argv[1], sys.argv[2], sys.argv[3]
try:
    with urllib.request.urlopen(url, timeout=5) as resp:
        body = resp.read()
        open(body_path, "wb").write(body)
        with open(headers_path, "w") as fh:
            for k, v in resp.headers.items():
                fh.write(f"{k}: {v}\n")
        print(resp.status)
except Exception as exc:
    print("0")
    print(f"urllib error: {exc}", file=sys.stderr)
PY
)"
    set -e
else
    info_detail="ni curl ni python3 disponibles en el Mac"
fi

if [[ "$http_code" == "200" ]]; then
    body_size="$(wc -c < "$body_file" 2>/dev/null | tr -d ' ' || echo 0)"
    model="?"; features="?"; name="?"; parse_ok=0
    if [[ -n "$PYTHON3" ]]; then
        set +e
        parsed="$("$PYTHON3" - "$body_file" <<'PY'
import plistlib, sys
try:
    with open(sys.argv[1], "rb") as fh:
        data = plistlib.load(fh)
    print("ok")
    print(data.get("model", "?"))
    print(data.get("name", "?"))
    print(data.get("features", "?"))
except Exception:
    print("error")
PY
)"
        set -e
        if [[ "$(printf '%s\n' "$parsed" | head -1)" == "ok" ]]; then
            parse_ok=1
            model="$(printf '%s\n' "$parsed" | sed -n '2p')"
            name="$(printf '%s\n' "$parsed" | sed -n '3p')"
            features="$(printf '%s\n' "$parsed" | sed -n '4p')"
        fi
    else
        # Sin python3: comprobar la firma binaria del plist.
        sig="$(head -c 8 "$body_file" 2>/dev/null || true)"
        [[ "$sig" == "bplist00" ]] && parse_ok=1
    fi
    if (( parse_ok == 1 )) && (( body_size > 100 )); then
        info_ok=1
        info_detail="HTTP 200 · ${body_size} bytes · model=$model · name=$name · features=$features"
    else
        info_detail="HTTP 200 pero el cuerpo no es un plist binario válido (${body_size} bytes)"
    fi
else
    [[ -n "$info_detail" ]] || info_detail="código HTTP '${http_code:-?}' en $INFO_URL"
fi
if (( info_ok == 1 )); then
    pass "GET /info responde con plist válido" "$info_detail"
else
    fail "GET /info responde con plist válido" "$info_detail"
fi

# ---------------------------------------------------------------- informe Markdown
if (( FAIL_COUNT == 0 )); then
    GLOBAL="PASS"
else
    GLOBAL="FAIL"
fi

{
    echo '<!-- SMOKE-TEST:BEGIN -->'
    echo "## Smoke test automático — $NOW"
    echo
    echo "**Resultado global: \`$GLOBAL\`** ($PASS_COUNT/$TOTAL_COUNT comprobaciones OK)"
    echo
    echo "| # | Comprobación | Resultado | Detalle |"
    echo "|---|---|---|---|"
    local_i=0
    for local_i in "${!ROW_NAMES[@]}"; do
        status="${ROW_STATUS[$local_i]}"
        detail="${ROW_DETAIL[$local_i]//|/\\|}"
        echo "| $((local_i + 1)) | ${ROW_NAMES[$local_i]} | $status | $detail |"
    done
    echo
    echo "- Fecha: \`$NOW\`"
    echo "- Serial ADB: \`$SERIAL\`"
    echo "- TV: \`${device_model:-?}\` · IP \`$TV_IP\` · puerto \`$PORT\`"
    echo "- App: \`$APP_ID\`"
    if [[ -n "$pkg_info" ]]; then
        pkg_info_flat="$(printf '%s' "$pkg_info" | tr '\n' ' ' | tr -s ' ' | sed 's/^ //;s/ $//')"
        echo "- Paquete: $pkg_info_flat"
    fi
    echo "- Script: \`tools/testing/run_smoke_test.sh\` (solo lectura en el TV)"
    echo "- Salidas crudas: \`docs/generated/smoke/$STAMP/\`"
    echo '<!-- SMOKE-TEST:END -->'
} > "$SECTION_FILE"

if [[ -n "$PYTHON3" ]]; then
    "$PYTHON3" - "$TEST_RESULTS" "$SECTION_FILE" <<'PY'
import sys, pathlib
results_path = pathlib.Path(sys.argv[1])
section = pathlib.Path(sys.argv[2]).read_text()
begin, end = "<!-- SMOKE-TEST:BEGIN -->", "<!-- SMOKE-TEST:END -->"
if results_path.exists():
    text = results_path.read_text()
else:
    text = ("# Resultados de pruebas — AirPlay Receiver Ultimate\n\n"
            "> Este fichero contiene resultados reales de ejecución. La sección\n"
            "> marcada como automática la reescribe `tools/testing/run_smoke_test.sh`.\n\n")
if begin in text and end in text:
    pre = text.split(begin)[0]
    post = text.split(end, 1)[1]
    text = pre + section + post
else:
    if not text.endswith("\n"):
        text += "\n"
    text = text + "\n" + section + "\n"
results_path.write_text(text)
PY
else
    # Sin python3: reescribir el fichero completo con la sección automática.
    {
        echo "# Resultados de pruebas — AirPlay Receiver Ultimate"
        echo
        cat "$SECTION_FILE"
    } > "$TEST_RESULTS"
fi

echo
echo "=============================================================="
if [[ "$GLOBAL" == "PASS" ]]; then
    echo " RESULTADO: PASS ($PASS_COUNT/$TOTAL_COUNT comprobaciones)"
else
    echo " RESULTADO: FAIL ($FAIL_COUNT/$TOTAL_COUNT comprobaciones fallidas)"
fi
echo " Informe: ${TEST_RESULTS#"$ROOT_DIR"/}"
echo " Crudos:  ${RAW_DIR#"$ROOT_DIR"/}"
echo "=============================================================="

if (( FAIL_COUNT > 0 )); then
    exit 1
fi
exit 0
