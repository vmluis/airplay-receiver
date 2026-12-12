#!/usr/bin/env bash
#
# run_receiver_test.sh — orquesta la prueba E2E del receptor AirPlay en el Google TV:
#
#   1. Comprueba adb y el dispositivo (serial en AIRPLAY_TV_SERIAL o ANDROID_SERIAL).
#   2. Fuerza la parada de la app de cast del TV (com.waxrain.airplayer) y de nuestro
#      receptor (com.airplay.tv.debug), arranca nuestro receptor (MainActivity) y espera
#      a que escuche en el puerto 7000.
#   3. Lanza tools/airplay/test_sender.py (emisor AirPlay sintético) contra el receptor.
#   4. Captura adb logcat filtrado (AirPlay/*, AndroidRuntime, excepciones) en
#      /tmp/airplay_test_log.txt y muestra un resumen con la evidencia clave,
#      incluyendo la comparación de las claves AES derivadas por el emisor con las que
#      el receptor imprime en logcat.
#
# Uso:
#   bash tools/airplay/run_receiver_test.sh
#   bash tools/airplay/run_receiver_test.sh --duration 10 --verbose
#   bash tools/airplay/run_receiver_test.sh --skip-pairing        # receptores sin pairing
#   bash tools/airplay/run_receiver_test.sh --no-restart          # app ya en ejecución
#   bash tools/airplay/run_receiver_test.sh -- --width 1280 --height 720
#
# Variables de entorno equivalentes a las opciones:
#   AIRPLAY_TV_SERIAL, AIRPLAY_HOST,
#   AIRPLAY_PORT (7000), AIRPLAY_APP_ID (com.airplay.tv.debug),
#   AIRPLAY_ACTIVITY (com.airplay.tv.debug/com.airplay.tv.app.MainActivity)
#
# Códigos de salida: 0 = prueba OK, 1 = fallo del emisor, 2 = fallo de orquestación/adb.
#
# Requisitos: adb en PATH (o ~/Library/Android/sdk/platform-tools/adb), python3, y que el
# APK debug del receptor esté instalado en el dispositivo. NO instala nada por sí mismo.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"
SENDER="${SCRIPT_DIR}/test_sender.py"

SERIAL="${AIRPLAY_TV_SERIAL:-${ANDROID_SERIAL:-}}"
if [ -z "$SERIAL" ]; then
    echo "ERROR: define SERIAL (o ANDROID_SERIAL) con el serial ADB del dispositivo." >&2
    exit 2
fi
TV_HOST="${AIRPLAY_HOST:-}"
if [ -z "$TV_HOST" ]; then
    echo "ERROR: define AIRPLAY_HOST con la IP del receptor." >&2
    exit 2
fi
TV_PORT="${AIRPLAY_PORT:-7000}"
APP_ID="${AIRPLAY_APP_ID:-com.airplay.tv.debug}"
ACTIVITY="${AIRPLAY_ACTIVITY:-com.airplay.tv.debug/com.airplay.tv.app.MainActivity}"
CAST_APP="com.waxrain.airplayer"
LOGFILE="/tmp/airplay_test_log.txt"
RAW_LOGFILE="/tmp/airplay_test_log_raw.txt"
ORCH_LOG="/tmp/airplay_test_orchestrator_$(date +%Y%m%d_%H%M%S).log"

DURATION=""
NO_RESTART=0
APP_START_WAIT=4
PORT_WAIT=15
EXTRA_ARGS=()
SENDER_LOG=""

mkdir -p "$(dirname "${LOGFILE}")"

log()      { printf '[run_receiver_test] %s\n' "$*"; }
log_file() { printf '[run_receiver_test] %s\n' "$*" >>"${ORCH_LOG}"; }
warn()     { printf '[run_receiver_test] AVISO: %s\n' "$*" >&2; }
die()      { printf '[run_receiver_test] ERROR: %s\n' "$*" >&2; exit 2; }

# ---------------------------------------------------------------- argumentos
while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --host)          TV_HOST="${2:?--host requiere valor}"; shift 2 ;;
    --port)          TV_PORT="${2:?--port requiere valor}"; shift 2 ;;
    --serial)        SERIAL="${2:?--serial requiere valor}"; shift 2 ;;
    --duration)      DURATION="${2:?--duration requiere valor}"; shift 2 ;;
    --activity)      ACTIVITY="${2:?--activity requiere valor}"; shift 2 ;;
    --app-id)        APP_ID="${2:?--app-id requiere valor}"; shift 2 ;;
    --wait)          APP_START_WAIT="${2:?--wait requiere valor}"; shift 2 ;;
    --no-restart)    NO_RESTART=1; shift ;;
    --verbose|-v)    EXTRA_ARGS+=("--verbose"); shift ;;
    --skip-pairing)  EXTRA_ARGS+=("--skip-pairing"); shift ;;
    --skip-video)    EXTRA_ARGS+=("--skip-video"); shift ;;
    --handshake-only) EXTRA_ARGS+=("--handshake-only"); shift ;;
    --)              shift; EXTRA_ARGS+=("$@"); break ;;
    -h|--help)
      sed -n '2,40p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *)
      EXTRA_ARGS+=("$1"); shift ;;
  esac
done

exec > >(tee -a "${ORCH_LOG}") 2>&1

log "log de orquestación: ${ORCH_LOG}"

# ---------------------------------------------------------------- preflight
command -v python3 >/dev/null 2>&1 || die "python3 no está en PATH"
[[ -f "${SENDER}" ]] || die "no existe ${SENDER}"
[[ -f "${SCRIPT_DIR}/libplayfair.dylib" ]] || die "falta ${SCRIPT_DIR}/libplayfair.dylib; ejecuta: bash tools/airplay/build_playfair_mac.sh"
command -v adb >/dev/null 2>&1 || die "adb no está en PATH"

log "comprobando dispositivo adb ${SERIAL}"
ADB_STATE="$(adb -s "${SERIAL}" get-state 2>/dev/null || true)"
[[ "${ADB_STATE}" == "device" ]] || die "el dispositivo ${SERIAL} no está 'device' (estado='${ADB_STATE}'). Revisa USB/wifi y 'adb devices'."

# Info del receptor instalado (para saber si el APK es el build con pairing/fp-setup).
APP_VERSION="$(adb -s "${SERIAL}" shell dumpsys package "${APP_ID}" 2>/dev/null | grep -E 'versionName=|versionCode=' | head -2 | tr -d '\r' | tr '\n' ' ' || true)"
APP_UPDATED="$(adb -s "${SERIAL}" shell dumpsys package "${APP_ID}" 2>/dev/null | grep -E 'lastUpdateTime=' | head -1 | tr -d '\r' || true)"
if [[ -z "${APP_VERSION}" ]]; then
  die "la app ${APP_ID} no está instalada en ${SERIAL}. Instala el APK: adb -s ${SERIAL} install -r app/build/outputs/apk/debug/app-debug.apk"
fi
log "receptor instalado: ${APP_VERSION}${APP_UPDATED:+ | ${APP_UPDATED}}"

# Resolver el componente de la actividad si el valor por defecto no existe.
resolve_activity() {
  local resolved
  resolved="$(adb -s "${SERIAL}" shell cmd package resolve-activity --brief "${APP_ID}" 2>/dev/null | tr -d '\r' | tail -n 1 || true)"
  if [[ "${resolved}" == */* ]]; then
    printf '%s' "${resolved}"
  else
    printf '%s' "${ACTIVITY}"
  fi
}
ACTIVITY="$(resolve_activity)"
log "actividad a lanzar: ${ACTIVITY}"

check_port() {
  python3 - "${TV_HOST}" "${TV_PORT}" <<'PY'
import socket, sys
host, port = sys.argv[1], int(sys.argv[2])
try:
    with socket.create_connection((host, port), timeout=3):
        pass
except OSError as exc:
    print(f"connect falló: {exc}", file=sys.stderr)
    sys.exit(1)
PY
}

log "comprobando conectividad con ${TV_HOST}:${TV_PORT} desde el Mac"
if check_port; then
  log "el receptor ya está escuchando en ${TV_PORT}"
elif [[ "${NO_RESTART}" -eq 1 ]]; then
  die "--no-restart y ${TV_HOST}:${TV_PORT} no acepta conexiones (¿app parada?)"
else
  warn "el receptor no está escuchando todavía (normal si se acaba de instalar/parar); se arrancará a continuación"
fi

# ---------------------------------------------------------------- logcat en segundo plano
: >"${RAW_LOGFILE}"
LOGCAT_PID=""
start_logcat() {
  # -T: sólo desde ahora (se toma la hora del propio dispositivo para no mezclar
  # líneas de sesiones anteriores). Android 14 lo soporta; si fallara, se reintenta
  # sin -T más abajo.
  local since=""
  since="$(adb -s "${SERIAL}" shell 'date "+%m-%d %H:%M:%S.000"' 2>/dev/null | tr -d '\r' || true)"
  log "capturando logcat del receptor -> ${RAW_LOGFILE} (desde ${since:-ahora})"
  if [[ -n "${since}" ]]; then
    adb -s "${SERIAL}" logcat -v threadtime -T "${since}" >"${RAW_LOGFILE}" 2>&1 &
  else
    adb -s "${SERIAL}" logcat -v threadtime >"${RAW_LOGFILE}" 2>&1 &
  fi
  LOGCAT_PID=$!
}
stop_logcat() {
  if [[ -n "${LOGCAT_PID}" ]] && kill -0 "${LOGCAT_PID}" 2>/dev/null; then
    kill "${LOGCAT_PID}" 2>/dev/null || true
    wait "${LOGCAT_PID}" 2>/dev/null || true
  fi
  LOGCAT_PID=""
}
trap 'stop_logcat' EXIT INT TERM

# ---------------------------------------------------------------- reinicio de la app
if [[ "${NO_RESTART}" -eq 1 ]]; then
  log "--no-restart: se usa la app que ya está en ejecución"
  start_logcat
else
  start_logcat
  log "forzando parada de la app de cast del TV (${CAST_APP}) y del receptor (${APP_ID})"
  adb -s "${SERIAL}" shell am force-stop "${CAST_APP}" >/dev/null 2>&1 || warn "no se pudo parar ${CAST_APP} (puede no estar instalada)"
  adb -s "${SERIAL}" shell am force-stop "${APP_ID}" >/dev/null 2>&1 || warn "no se pudo parar ${APP_ID}"
  sleep 1
  log "arrancando ${ACTIVITY}"
  adb -s "${SERIAL}" shell am start -W -n "${ACTIVITY}" >/dev/null 2>&1 || warn "am start devolvió error; se comprobará el proceso igualmente"
  log "esperando ${APP_START_WAIT}s a que la app arranque y abra el puerto ${TV_PORT}"
  sleep "${APP_START_WAIT}"
fi

# Esperar a que el proceso del receptor exista.
APP_PID="$(adb -s "${SERIAL}" shell pidof "${APP_ID}" 2>/dev/null | tr -d '\r' || true)"
if [[ -z "${APP_PID}" ]]; then
  stop_logcat
  log "ERROR: el proceso ${APP_ID} no está en ejecución tras el arranque"
  grep -E "AndroidRuntime|FATAL EXCEPTION|com\.airplay\.tv" "${RAW_LOGFILE}" | tail -30 >&2 || true
  exit 2
fi
log "proceso del receptor en ejecución (pid=${APP_PID})"

# Esperar a que el puerto 7000 acepte conexiones (la app puede tardar en arrancar el server).
PORT_OK=0
for attempt in $(seq 1 "${PORT_WAIT}"); do
  if python3 - "${TV_HOST}" "${TV_PORT}" <<'PY' >/dev/null 2>&1
import socket, sys
try:
    with socket.create_connection((sys.argv[1], int(sys.argv[2])), timeout=2):
        pass
except OSError:
    sys.exit(1)
PY
  then
    PORT_OK=1
    break
  fi
  sleep 1
done
if [[ "${PORT_OK}" -ne 1 ]]; then
  stop_logcat
  log "ERROR: ${TV_HOST}:${TV_PORT} no acepta conexiones tras ${PORT_WAIT}s"
  exit 2
fi
log "puerto ${TV_PORT} escuchando; iniciando la prueba E2E con el emisor sintético"

# ---------------------------------------------------------------- prueba real
SENDER_CMD=(python3 "${SENDER}" --host "${TV_HOST}" --port "${TV_PORT}")
if [[ -n "${DURATION}" ]]; then
  SENDER_CMD+=(--duration "${DURATION}")
fi
SENDER_CMD+=("${EXTRA_ARGS[@]}")

SENDER_LOG="$(mktemp "/tmp/airplay_sender_stdout.XXXXXX")"
set +e
"${SENDER_CMD[@]}" 2>&1 | tee "${SENDER_LOG}"
SENDER_EXIT="${PIPESTATUS[0]}"
set -e
sleep 1
stop_logcat

# Ruta del log interno del emisor (el script la imprime al principio).
SENDER_INTERNAL_LOG="$(grep -oE 'log completo en [^ ]+' "${SENDER_LOG}" | head -1 | awk '{print $4}')"

# ---------------------------------------------------------------- filtrado del logcat
# Se conservan las líneas de la app (tags "AirPlay/..."), crashes y ciclo de vida del
# proceso; el resto del logcat del sistema no aporta a esta prueba.
{
  echo "# logcat del receptor AirPlay - prueba E2E con emisor sintético"
  echo "# dispositivo: ${SERIAL} | app: ${APP_ID} | ${APP_VERSION}"
  echo "# fecha: $(date '+%Y-%m-%d %H:%M:%S') | emisor: ${SENDER_EXIT} (0=OK)"
  echo "#---------------------------------------------------------------------------"
  grep -E "AirPlay/|AndroidRuntime|FATAL EXCEPTION|ActivityManager.*(com\.airplay|Start proc)|ActivityTaskManager.*com\.airplay" "${RAW_LOGFILE}" || true
} >"${LOGFILE}"

# ---------------------------------------------------------------- resumen / evidencias
log ""
log "================= RESUMEN DE LA PRUEBA E2E ================="
if [[ "${SENDER_EXIT}" -eq 0 ]]; then
  log "RESULTADO EMISOR: OK (código 0)"
else
  log "RESULTADO EMISOR: FALLO (código ${SENDER_EXIT})"
fi
log "logcat filtrado: ${LOGFILE} ($(wc -l <"${LOGFILE}" | tr -d ' ') líneas)"
[[ -n "${SENDER_INTERNAL_LOG}" ]] && log "log interno del emisor: ${SENDER_INTERNAL_LOG}"

log ""
log "--- etapas del protocolo vistas en el receptor ---"
STAGE_LINES="$(grep -E "pair-setup|pair-verify|fp-setup|SETUP|RECORD|Mirroring video|Video stream listening|Sender connected|Video format|VideoDecoder|PlayFair|FairPlay" "${LOGFILE}" | tail -40 || true)"
if [[ -n "${STAGE_LINES}" ]]; then
  printf '%s\n' "${STAGE_LINES}"
else
  log "  (sin coincidencias en logcat; ¿el APK instalado incluye los endpoints nuevos?)"
fi

log ""
log "--- claves AES: emisor vs receptor ---"
compare_key() {
  local label="$1" hex="$2"
  [[ -z "${hex}" ]] && return 0
  if grep -qiF "${hex}" "${LOGFILE}"; then
    log "  ${label}: COINCIDE (${hex})"
  else
    log "  ${label}: NO aparece en logcat (${hex})"
  fi
}
if [[ -n "${SENDER_INTERNAL_LOG}" && -f "${SENDER_INTERNAL_LOG}" ]]; then
  # El resumen final del emisor imprime las claves con etiquetas estables.
  FP_KEY="$(grep -oE 'fairplay_key: [0-9a-f]+' "${SENDER_INTERNAL_LOG}" | awk '{print $2}' | head -1 || true)"
  AUDIO_KEY="$(grep -oE 'audio_key: [0-9a-f]+' "${SENDER_INTERNAL_LOG}" | awk '{print $2}' | head -1 || true)"
  VIDEO_KEY="$(grep -oE 'video_key: [0-9a-f]+' "${SENDER_INTERNAL_LOG}" | awk '{print $2}' | head -1 || true)"
  compare_key "clave FairPlay" "${FP_KEY}"
  compare_key "clave AES de audio" "${AUDIO_KEY}"
  compare_key "clave AES de vídeo" "${VIDEO_KEY}"
else
  log "  (no se pudo localizar el log interno del emisor; compara las claves a mano)"
fi

log ""
log "--- errores/excepciones detectados en el receptor ---"
ERROR_LINES="$(grep -E "INVALID|Exception|FATAL|ERROR|FALLO|denied|failed|Invalid" "${LOGFILE}" | grep -vE "statusFlags" | tail -15 || true)"
if [[ -n "${ERROR_LINES}" ]]; then
  printf '%s\n' "${ERROR_LINES}"
else
  log "  (ninguno)"
fi

log ""
log "--- veredicto ---"
if [[ "${SENDER_EXIT}" -eq 0 ]]; then
  log "La prueba E2E terminó OK: el emisor completó handshake/FairPlay/SETUP/RECORD/vídeo."
  log "Comprueba visualmente el TV (patrón testsrc2 con 'AIRPLAY TEST FRAME N') y/o el"
  log "video del MediaCodec en logcat (etapas 'Video format', 'VideoDecoder')."
  exit 0
fi
log "La prueba E2E FALLÓ en el emisor. Revisa las etapas listadas arriba y el detalle en"
log "${SENDER_INTERNAL_LOG:-${SENDER_LOG}}; el punto exacto de fallo está en el resumen del emisor."
exit 1
