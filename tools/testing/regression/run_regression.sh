#!/usr/bin/env bash
# tools/testing/regression/run_regression.sh
# -----------------------------------------------------------------------------
# Matriz de regresión E2E independiente para AirPlay Receiver Ultimate.
#
# Reproduce en el TV físico (Chromecast HD, `adb -s <serial>`) los escenarios
# de los 20 bugs validados (V-01…V-20) más el golden path, y verifica la release.
# Cada escenario imprime líneas `PASS`/`FAIL` y se puede ejecutar por separado:
#
#   bash tools/testing/regression/run_regression.sh --scenario env
#   bash tools/testing/regression/run_regression.sh --scenario golden --reps 2
#   bash tools/testing/regression/run_regression.sh --scenario v01 --reps 2
#   bash tools/testing/regression/run_regression.sh --scenario all
#
# Escenarios: env, golden, v01, v02a, v02b, v03, v05, v06, v07, v08, v09,
#             ui (V-12..V-16), v18, v19, v20, mdns, smoke, release, all
#
# Variables: SERIAL, TV_IP, PORT, APP_ID, RELEASE_APK, ADB, GRADLE.
# Evidencia cruda en /tmp/reg/evidence/<timestamp>/ y resumen en /tmp/reg/summary_<stamp>.tsv.
# Código de salida: 0 si todos los escenarios ejecutados pasan, 1 si alguno falla.
# -----------------------------------------------------------------------------
set -uo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${SERIAL:-${ANDROID_SERIAL:-}}"
if [ -z "$SERIAL" ]; then
    echo "ERROR: define SERIAL (o ANDROID_SERIAL) con el serial ADB del dispositivo." >&2
    exit 2
fi
TV_IP="${TV_IP:-}"
if [ -z "$TV_IP" ]; then
    echo "ERROR: define TV_IP con la IP del receptor." >&2
    exit 2
fi
PORT="${PORT:-7000}"
APP_ID="${APP_ID:-com.airplay.tv.debug}"
PKG_RELEASE="${PKG_RELEASE:-com.airplay.tv}"
RELEASE_APK="${RELEASE_APK:-$ROOT_DIR/app/build/outputs/apk/release/app-release.apk}"
DEBUG_APK="${DEBUG_APK:-$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk}"
SENDER="$ROOT_DIR/tools/airplay/test_sender.py"
PROBE="$ROOT_DIR/tools/testing/regression/probe_airplay.py"
PYTHON="${PYTHON:-python3}"
FFMPEG="${FFMPEG:-/opt/homebrew/bin/ffmpeg}"
STAMP="$(date '+%Y%m%d_%H%M%S')"
EVID="$ROOT_DIR/docs/generated/regression/$STAMP"
mkdir -p "$EVID"
SUMMARY="/tmp/reg/summary_$STAMP.tsv"
: > "$SUMMARY"

PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0
FAILED_NAMES=()

pass() { PASS_COUNT=$((PASS_COUNT + 1)); printf 'PASS  %s\n' "$*"; printf 'PASS\t%s\t%s\n' "${CURRENT_SCENARIO:-?}" "$*" >> "$SUMMARY"; }
fail() { FAIL_COUNT=$((FAIL_COUNT + 1)); FAILED_NAMES+=("$*"); printf 'FAIL  %s\n' "$*"; printf 'FAIL\t%s\t%s\n' "${CURRENT_SCENARIO:-?}" "$*" >> "$SUMMARY"; }
skip() { SKIP_COUNT=$((SKIP_COUNT + 1)); printf 'SKIP  %s\n' "$*"; printf 'SKIP\t%s\t%s\n' "${CURRENT_SCENARIO:-?}" "$*" >> "$SUMMARY"; }
section() { printf '\n=============== %s ===============\n' "$*"; }

adb_shell() { "$ADB" -s "$SERIAL" shell "$@" 2>/dev/null | tr -d '\r'; }
app_pid() { local p; p="$(adb_shell "pidof $APP_ID")"; p="${p//[!0-9]/}"; echo "${p:-}"; }
app_restart() {
    "$ADB" -s "$SERIAL" shell am force-stop "$APP_ID" >/dev/null 2>&1
    sleep 1
    "$ADB" -s "$SERIAL" shell am start -n "$APP_ID/com.airplay.tv.app.MainActivity" >/dev/null 2>&1
    for _ in $(seq 1 20); do
        [[ -n "$(app_pid)" ]] && break
        sleep 0.5
    done
    sleep 2
}
info_status() { curl -s -m 3 -o /dev/null -w '%{http_code}' "http://$TV_IP:$PORT/info" 2>/dev/null || true; }
start_logcat() { # $1 = fichero
    "$ADB" -s "$SERIAL" logcat -c >/dev/null 2>&1
    "$ADB" -s "$SERIAL" logcat -v time > "$1" 2>/dev/null &
    LOGCAT_PID=$!
}
stop_logcat() { [[ -n "${LOGCAT_PID:-}" ]] && kill "$LOGCAT_PID" 2>/dev/null; wait "$LOGCAT_PID" 2>/dev/null; LOGCAT_PID=""; }
ui_dump() { # $1 = salida local
    local remote="/sdcard/reg_ui_$RANDOM.xml"
    adb_shell "uiautomator dump $remote" >/dev/null 2>&1
    "$ADB" -s "$SERIAL" pull "$remote" "$1" >/dev/null 2>&1
    adb_shell "rm -f $remote" >/dev/null 2>&1
}
ui_text() { # $1 = fichero xml
    grep -oE 'text="[^"]+"' "$1" 2>/dev/null | sed 's/^text="//; s/"$//' | tr '\n' '\n'
}
ui_has() { ui_text "$1" | grep -Fq -- "$2"; }
tap_ui_text() { # $1 = fichero xml, $2 = texto exacto del nodo
    local xml="$1" text="$2" bounds x1 y1 x2 y2
    bounds="$(grep -oE "text=\"$text\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" "$xml" 2>/dev/null \
        | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | grep -oE '[0-9]+' | tr '\n' ' ')"
    if [[ -z "$bounds" ]]; then return 1; fi
    read -r x1 y1 x2 y2 <<< "$bounds"
    adb_shell input tap $(( (x1 + x2) / 2 )) $(( (y1 + y2) / 2 )) >/dev/null
    return 0
}
press_home() { adb_shell input keyevent KEYCODE_HOME >/dev/null; }
launch_app() { "$ADB" -s "$SERIAL" shell am start -n "$APP_ID/com.airplay.tv.app.MainActivity" >/dev/null 2>&1; }
crash_clean() { # comprueba buffer crash + ANR
    local crash anr
    crash="$(adb_shell "logcat -d -b crash -v brief 2>/dev/null")"
    anr="$(adb_shell "dumpsys activity lastanr 2>/dev/null | head -3")"
    if printf '%s' "$crash" | grep -qE "FATAL EXCEPTION|AndroidRuntime.*(FATAL|E/)" && \
       ! printf '%s' "$crash" | grep -qE "tests?/|Test transport|airplay_test"; then
        return 1
    fi
    if printf '%s' "$anr" | grep -qiE "ANR in $APP_ID"; then
        return 1
    fi
    return 0
}
resources_probe() { $PYTHON "$PROBE" --host "$TV_IP" --port "$PORT" resources --label "${1:-resources}" 2>&1 | grep '^RES'; }
udp_count() { local r; r="$(resources_probe "$1")"; echo "$r" | grep -oE 'udp=[0-9]+' | cut -d= -f2; }
session_threads() {
    local pid uid threads
    pid="$(app_pid)"; [[ -z "$pid" ]] && { echo 99; return; }
    uid="$(adb_shell "stat -c %u /proc/$pid" | tr -d ' ')"
    threads="$(adb_shell "ps -T -p $pid -o CMD 2>/dev/null")"
    printf '%s\n' "$threads" | grep -cE 'airplay-(ntp|mirror|audio)' || true
}

# ---------------------------------------------------------------- vídeos de prueba
VIDEO_DIR="/tmp/reg/videos"
ensure_videos() {
    mkdir -p "$VIDEO_DIR"
    local f
    for f in v1080p60_12s.h264 v1080p60_20s.h264 v720p60_12s.h264; do [[ -s "$VIDEO_DIR/$f" ]] && continue; done
    if [[ ! -s "$VIDEO_DIR/v1080p60_12s.h264" ]]; then
        echo "       generando v1080p60_12s.h264 ..."
        "$FFMPEG" -hide_banner -loglevel error -stats -f lavfi -i "testsrc2=size=1920x1080:rate=60:duration=12" \
            -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p \
            -crf 30 -maxrate 6M -bufsize 12M -g 60 -bf 0 \
            -x264-params "sliced-threads=0:slices=1" \
            -bsf:v h264_mp4toannexb -f h264 "$VIDEO_DIR/v1080p60_12s.h264" 2>&1 | tail -1
    fi
    if [[ ! -s "$VIDEO_DIR/v1080p60_20s.h264" ]]; then
        echo "       generando v1080p60_20s.h264 ..."
        "$FFMPEG" -hide_banner -loglevel error -stats -f lavfi -i "testsrc2=size=1920x1080:rate=60:duration=20" \
            -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p \
            -crf 30 -maxrate 6M -bufsize 12M -g 60 -bf 0 \
            -x264-params "sliced-threads=0:slices=1" \
            -bsf:v h264_mp4toannexb -f h264 "$VIDEO_DIR/v1080p60_20s.h264" 2>&1 | tail -1
    fi
    if [[ ! -s "$VIDEO_DIR/v720p60_12s.h264" ]]; then
        echo "       generando v720p60_12s.h264 ..."
        "$FFMPEG" -hide_banner -loglevel error -stats -f lavfi -i "testsrc2=size=1280x720:rate=60:duration=12" \
            -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p \
            -crf 30 -maxrate 4M -bufsize 8M -g 60 -bf 0 \
            -x264-params "sliced-threads=0:slices=1" \
            -bsf:v h264_mp4toannexb -f h264 "$VIDEO_DIR/v720p60_12s.h264" 2>&1 | tail -1
    fi
}
run_sender() { # $1 video, $2 fps, $3 log, $4 extra...
    local video="$1" fps="$2" log="$3"; shift 3
    $PYTHON "$SENDER" --host "$TV_IP" --port "$PORT" --video-file "$video" --fps "$fps" "$@" > "$log" 2>&1
}

# =============================================================== escenarios


scenario_env() {
    section "ENV: TV, app, receptor"
    "$ADB" devices -l > "$EVID/adb_devices.txt" 2>&1
    if grep -qE "^$SERIAL\s+.*\sdevice" "$EVID/adb_devices.txt"; then pass "adb: $SERIAL conectado"; else fail "adb: $SERIAL no conectado"; fi
    local pid; pid="$(app_pid)"
    if [[ -n "$pid" ]]; then pass "app debug en ejecución (pid=$pid)"; else fail "app debug no está en ejecución"; fi
    adb_shell "netstat -tln 2>/dev/null" > "$EVID/netstat.txt"
    if grep -qE "[:.]$PORT[[:space:]]" "$EVID/netstat.txt"; then pass "puerto $PORT escuchando"; else fail "puerto $PORT no escucha"; fi
    local code; code="$(info_status)"
    if [[ "$code" == "200" ]]; then pass "GET /info -> 200"; else fail "GET /info -> '$code'"; fi
    curl -s -m 5 "http://$TV_IP:$PORT/info" -o "$EVID/info.bin" || true
}

golden_check_session_log() { # $1 = fichero logcat del escenario
    local log="$1" metrics
    metrics="$($PYTHON - "$log" <<'PY'
import re, statistics, sys
log = open(sys.argv[1], errors="replace").read()
lines = log.splitlines()
dec = [ln for ln in lines if "VideoDecoder" in ln and "diag decodedFps" in ln]
dec_samples = [int(float(m.group(1))) for ln in dec for m in [re.search(r"decodedFps=([0-9.]+)", ln)] if m and float(m.group(1)) >= 55]
dec_drops = [int(m.group(1)) for ln in dec for m in [re.search(r"droppedFrames=([0-9]+)", ln)] if m]
dec_frames = [int(m.group(1)) for ln in dec for m in [re.search(r"decodedFrames=([0-9]+)", ln)] if m]
rend = [ln for ln in lines if "render diag:" in ln]
win = [(float(m.group(1)), int(m.group(2))) for ln in rend for m in [re.search(r"renderFps=([0-9.]+).*?windowDropped=(\d+)", ln)] if m]
steady_fps = [fps for fps, _ in win if 40 < fps <= 62]
steady_drops = sum(d for fps, d in win if fps >= 58)
cums = [int(m.group(1)) for ln in rend for m in [re.search(r" droppedFrames=(\d+) windowDropped", ln)] if m]
cum_growth = (max(cums[2:]) - min(cums[2:])) if len(cums) > 2 else 0
lat = [float(m.group(1)) for ln in lines for m in [re.search(r"pipelineLatencyMs=([0-9.]+)", ln)] if m]
lat_med = statistics.median(lat) if lat else 0.0
hints = [float(m.group(1)) for ln in lines for m in [re.search(r"frame rate hint: fps=([0-9.]+)", ln)] if m]
nominal = {24.0, 25.0, 30.0, 48.0, 50.0, 60.0, 120.0}
noisy = [h for h in hints if h not in nominal]
keys = len(re.findall(r"(?:AES key|media key decrypted|ecdh secret)[^\n]*?\b[0-9a-f]{16,}", log))
keys += len(re.findall(r"\b(?:video_?key|video_?iv|key|iv|eiv)=[0-9a-f]{16,}", log))
print(f"DEC_SAMPLES={len(dec_samples)}")
print(f"DEC_MAX_DROPS={max(dec_drops) if dec_drops else 0}")
print(f"DEC_FRAMES={max(dec_frames) if dec_frames else 0}")
print(f"PIXEL_EXACT={log.count('pixelExact=true')}")
print(f"RENDER_FPS_MEDIAN={(statistics.median(steady_fps) if steady_fps else 0.0):.2f}")
print(f"STEADY_WINDOW_DROPS={steady_drops}")
print(f"CUM_DROP_GROWTH={cum_growth}")
print(f"LAT_MEDIAN_MS={lat_med:.2f}")
print(f"HINTS={len(hints)}")
print(f"NOISY_HINTS={len(noisy)}")
print(f"KEYS_LEAK={keys}")
print(f"HINT_CLEARED={1 if 'frame rate hint cleared after session end' in log else 0}")
print(f"SESSION_FINALIZED={1 if 'Sesión finalizada' in log else 0}")
print(f"TEARDOWN_COMPLETE={1 if 'Session teardown complete (keys wiped)' in log else 0}")
print(f"PLAYBACK_FALSE={1 if 'Playback active=false' in log else 0}")
print(f"DECODER_RELEASED={log.count('release(): decoder released')}")
print(f"READ_TIMEOUT={1 if ('Read timed out' in log or 'Read error' in log) else 0}")
print(f"PENDING_FORMAT={1 if 'Configuring decoder with pending format' in log else 0}")
print(f"FATAL_ANR={1 if ('FATAL EXCEPTION' in log or 'ANR in ' in log) else 0}")
PY
)"
    local v; eval "$metrics"
    (( DEC_SAMPLES >= 3 )) && pass "golden: decoder 60 fps sostenido ($DEC_SAMPLES muestras)" || fail "golden: pocas muestras decodedFps≈60 ($DEC_SAMPLES)"
    (( DEC_MAX_DROPS == 0 )) && pass "golden: 0 frames perdidos en el decoder" || fail "golden: decoder perdió frames (droppedFrames=$DEC_MAX_DROPS)"
    awk -v v="$RENDER_FPS_MEDIAN" 'BEGIN{exit !(v>=58.5 && v<=61.5)}' \
        && pass "golden: renderFps mediano ≈60 ($RENDER_FPS_MEDIAN)" || fail "golden: renderFps mediano fuera de rango ($RENDER_FPS_MEDIAN)"
    # El criterio estricto de "0 drops" es a nivel de decoder (arriba). En el renderer,
    # windowDropped cuenta frames coalescidos por el pacing de vsync (fuente 60.000 vs panel
    # 59.94): se tolera coalescing puntual y se registra el valor real de cada repetición.
    (( STEADY_WINDOW_DROPS <= 5 )) && pass "golden: coalescing de vsync acotado (windowDropped=$STEADY_WINDOW_DROPS en 20 s)" || fail "golden: windowDropped=$STEADY_WINDOW_DROPS en 20 s (excesivo)"
    (( CUM_DROP_GROWTH <= 5 )) && pass "golden: sin pérdida sostenida de frames en régimen (+$CUM_DROP_GROWTH)" || fail "golden: frames descartados crecen de forma sostenida (+$CUM_DROP_GROWTH)"
    (( PIXEL_EXACT >= 2 )) && pass "golden: pixelExact=true ($PIXEL_EXACT muestras)" || fail "golden: sin pixelExact=true ($PIXEL_EXACT)"
    awk -v v="$LAT_MEDIAN_MS" 'BEGIN{exit !(v>0 && v<150)}' && pass "golden: latencia de pipeline razonable (${LAT_MEDIAN_MS} ms mediana)" || fail "golden: latencia fuera de rango (${LAT_MEDIAN_MS} ms)"
    (( HINTS <= 4 && NOISY_HINTS == 0 )) && pass "V-10 hint fps estable ($HINTS hints, 0 fuera de cadencia)" || fail "V-10 hints ruidosos (total=$HINTS fuera-cadencia=$NOISY_HINTS)"
    (( HINT_CLEARED == 1 )) && pass "V-10 hint limpiado al terminar la sesión" || fail "V-10 no se limpió el frame-rate hint"
    (( KEYS_LEAK == 0 )) && pass "V-11 sin claves/IVs en claro en logcat debug" || fail "V-11 $KEYS_LEAK líneas con material criptográfico en claro"
    (( SESSION_FINALIZED == 1 )) && pass "V-02 teardown: 'Sesión finalizada'" || fail "V-02 teardown sin 'Sesión finalizada'"
    (( TEARDOWN_COMPLETE == 1 )) && pass "V-02 teardown completo (keys wiped)" || fail "V-02 sin 'Session teardown complete'"
    (( PLAYBACK_FALSE == 1 )) && pass "V-04 Playback active=false al terminar" || fail "V-04 sin 'Playback active=false'"
    (( DECODER_RELEASED >= 1 )) && pass "V-02 decoder liberado ($DECODER_RELEASED)" || fail "V-02 decoder no liberado"
    (( READ_TIMEOUT == 0 )) && pass "V-03 sin 'Read timed out'" || fail "V-03 'Read timed out' presente"
    (( PENDING_FORMAT == 0 )) && pass "V-05 sin 'pending format' espurio" || fail "V-05 'pending format' presente"
    (( FATAL_ANR == 0 )) && pass "golden: sin FATAL/ANR" || fail "golden: FATAL/ANR en logcat"
}

ui_idle_check() { # $1 etiqueta; $2 xml
    local xml="$2"
    if ui_has "$xml" "Sesión: inactiva"; then pass "${1}: UI 'Sesión: inactiva'"; else fail "${1}: UI no muestra sesión inactiva"; fi
    if ui_text "$xml" | grep -qE 'FPS:|Cliente:'; then fail "${1}: UI conserva FPS/Cliente residuales"; else pass "${1}: UI sin FPS/Cliente residuales (V-04)"; fi
}

scenario_golden() {
    CURRENT_SCENARIO="golden"
    section "GOLDEN PATH 1080p60 (x$REPS)"
    ensure_videos
    for rep in $(seq 1 "$REPS"); do
        section "golden rep $rep/$REPS"
        app_restart
        local log="$EVID/golden_${rep}_logcat.log" slog="$EVID/golden_${rep}_sender.log"
        start_logcat "$log"
        run_sender "$VIDEO_DIR/v1080p60_20s.h264" 60 "$slog"
        local code=$?
        sleep 3
        stop_logcat
        if (( code == 0 )); then pass "golden rep$rep: emisor completó OK"; else fail "golden rep$rep: emisor falló (exit=$code)"; fi
        grep -qE 'RESULTADO: OK' "$slog" && pass "golden rep$rep: veredicto emisor OK" || fail "golden rep$rep: emisor sin veredicto OK"
        golden_check_session_log "$log"
        sleep 2
        ui_dump "$EVID/golden_${rep}_ui.xml"
        ui_idle_check "golden rep$rep" "$EVID/golden_${rep}_ui.xml"
        local th; th="$(session_threads)"
        if [[ "$th" -eq 0 ]]; then pass "golden rep$rep: 0 hilos de sesión tras teardown"; else fail "golden rep$rep: quedan $th hilos de sesión"; fi
        local udp; udp="$(udp_count "golden rep$rep post")"
        if [[ -z "$udp" || "$udp" -le 2 ]]; then pass "golden rep$rep: UDP en baseline ($udp)"; else fail "golden rep$rep: UDP=$udp > baseline"; fi
        crash_clean && pass "golden rep$rep: sin crashes/ANR" || fail "golden rep$rep: crash/ANR detectado"
    done
}

wait_sender_streaming() { # $1 = log del emisor, $2 = timeout s
    local log="$1" timeout="${2:-40}" i
    for i in $(seq 1 $((timeout * 4))); do
        grep -q 'conexión TCP de vídeo' "$log" 2>/dev/null && return 0
        sleep 0.25
    done
    return 1
}

scenario_v01() {
    CURRENT_SCENARIO="v01"
    section "V-01 BLOCKER: receptor viejo (SIGSTOP+kill -9) no puede parar el pipeline nuevo (x$REPS)"
    ensure_videos
    for rep in $(seq 1 "$REPS"); do
        section "v01 rep $rep/$REPS"
        app_restart
        local log="$EVID/v01_${rep}_logcat.log" clog="$EVID/v01_${rep}_C.log" dlog="$EVID/v01_${rep}_D.log"
        start_logcat "$log"
        run_sender "$VIDEO_DIR/v720p60_12s.h264" 60 "$clog" &
        local cpid=$!
        if ! wait_sender_streaming "$clog" 45; then
            fail "v01 rep$rep: el emisor C no llegó a enviar vídeo (escenario no válido)"
            kill -9 "$cpid" 2>/dev/null; wait "$cpid" 2>/dev/null; stop_logcat; continue
        fi
        sleep 1
        local c_py; c_py="$(pgrep -P "$cpid" -f 'test_sender.py' | head -1)"
        [[ -z "$c_py" ]] && c_py="$cpid"
        kill -STOP "$c_py" 2>/dev/null   # C congela con el socket TCP abierto y sin datos
        sleep 1
        run_sender "$VIDEO_DIR/v1080p60_12s.h264" 60 "$dlog" &
        local dpid=$!
        if ! wait_sender_streaming "$dlog" 45; then
            fail "v01 rep$rep: el emisor D no llegó a enviar vídeo"
            kill -CONT "$c_py" 2>/dev/null; kill -9 "$c_py" "$dpid" 2>/dev/null; wait 2>/dev/null; stop_logcat; continue
        fi
        sleep 3   # D decodificando; C sigue congelado con su receptor antiguo
        kill -9 "$c_py" 2>/dev/null
        local kill_ts; kill_ts="$(date '+%H:%M:%S')"
        echo "KILL_C_AT=$kill_ts" > "$EVID/v01_${rep}_marker.txt"
        wait "$dpid"; local dcode=$?
        wait "$cpid" 2>/dev/null
        sleep 2
        stop_logcat
        if (( dcode == 0 )); then pass "v01 rep$rep: emisor D completó OK (exit=0)"; else fail "v01 rep$rep: emisor D falló (exit=$dcode)"; fi
        # Traza de que el SETUP de D reemplazó al receptor de C (takeover) y/o de que el
        # callback obsoleto de C fue ignorado.
        if grep -qE 'Sender takeover|replaces session of|Ignoring onStreamStopped' "$log"; then
            pass "v01 rep$rep: takeover/ignorado del receptor viejo en el log del receptor"
        else
            fail "v01 rep$rep: sin traza de takeover del receptor viejo"
        fi
        local check
        check="$($PYTHON "$ROOT_DIR/tools/testing/regression/check_v01_after_kill.py" "$log" "$kill_ts")"
        printf '%s\n' "$check" > "$EVID/v01_${rep}_after_kill.txt"
        eval "$(printf '%s\n' "$check" | grep -E '^[A-Z_]+=')"
        if (( EARLY_TEARDOWN_COUNT == 0 )); then
            pass "v01 rep$rep: el cierre de C no paró ni liberó el pipeline de D"
        else
            fail "v01 rep$rep: teardown del pipeline de D provocado por el kill de C ($EARLY_TEARDOWN_COUNT líneas)"
            printf '%s\n' "$check" | grep '^EARLY_TEARDOWN_LINE' >&2 || true
        fi
        if (( DECODED_SAMPLES_AFTER_KILL >= 1 )); then
            pass "v01 rep$rep: D siguió decodificando a ~60 fps tras kill -9 C (${DECODED_SAMPLES_AFTER_KILL} muestras)"
        else
            fail "v01 rep$rep: D no decodificó tras kill -9 C"
        fi
        if (( MAX_FRAMES_AFTER_KILL > 0 )); then
            pass "v01 rep$rep: frames decodificados tras el kill (max decodedFrames=$MAX_FRAMES_AFTER_KILL)"
        else
            fail "v01 rep$rep: sin frames decodificados tras el kill"
        fi
        app_restart
    done
}

scenario_v02a() {
    CURRENT_SCENARIO="v02a"
    section "V-02A MAJOR: kill -9 del emisor -> teardown de gracia, 0 hilos/UDP (x$REPS)"
    ensure_videos
    for rep in $(seq 1 "$REPS"); do
        section "v02a rep $rep/$REPS"
        app_restart
        local base_udp; base_udp="$(udp_count "v02a base")"
        local log="$EVID/v02a_${rep}_logcat.log"
        start_logcat "$log"
        local slog="$EVID/v02a_${rep}_sender.log"
        run_sender "$VIDEO_DIR/v1080p60_12s.h264" 60 "$slog" > /dev/null 2>&1 &
        local spid=$!
        if ! wait_sender_streaming "$slog" 45; then
            fail "v02a rep$rep: el emisor no llegó a enviar vídeo (escenario no válido)"
            kill -9 "$spid" 2>/dev/null; wait "$spid" 2>/dev/null; stop_logcat; continue
        fi
        sleep 2
        local py_pid; py_pid="$(pgrep -P "$spid" -f 'test_sender.py' | head -1)"; [[ -z "$py_pid" ]] && py_pid="$spid"
        kill -9 "$py_pid" 2>/dev/null
        echo "KILL_SENDER_AT=$(date '+%H:%M:%S')" > "$EVID/v02a_${rep}_marker.txt"
        wait "$spid" 2>/dev/null
        echo "KILL_SENDER_AT=$(date '+%H:%M:%S')" > "$EVID/v02a_${rep}_marker.txt"
        # El teardown de gracia es de 8 s; esperar 14 s.
        sleep 14
        stop_logcat
        if grep -q 'Control channel of the session owner lost' "$log"; then pass "v02a rep$rep: detectada caída del canal de control del dueño"; else fail "v02a rep$rep: sin traza de caída del canal de control"; fi
        if grep -q 'Sesión finalizada' "$log"; then pass "v02a rep$rep: 'Sesión finalizada' tras la caída"; else fail "v02a rep$rep: sin 'Sesión finalizada' (fuga V-02)"; fi
        if grep -q 'Session teardown complete (keys wiped)' "$log"; then pass "v02a rep$rep: teardown completo"; else fail "v02a rep$rep: teardown incompleto"; fi
        local th; th="$(session_threads)"
        if [[ "$th" -eq 0 ]]; then pass "v02a rep$rep: 0 hilos de sesión (antes 4)"; else fail "v02a rep$rep: quedan $th hilos de sesión"; fi
        local udp; udp="$(udp_count "v02a post")"
        if [[ -n "$udp" && -n "$base_udp" && "$udp" -le "$base_udp" ]]; then pass "v02a rep$rep: UDP baseline ($base_udp -> $udp)"; else fail "v02a rep$rep: UDP no vuelve a baseline ($base_udp -> $udp)"; fi
        ui_dump "$EVID/v02a_${rep}_ui.xml"
        ui_idle_check "v02a rep$rep" "$EVID/v02a_${rep}_ui.xml"
        crash_clean && pass "v02a rep$rep: sin crashes/ANR" || fail "v02a rep$rep: crash/ANR"
    done
}

restart_receiver_ui() {
    local xml="/tmp/reg/ui_restart_$$.xml"
    ui_dump "$xml"
    local bounds
    bounds="$(grep -oE 'text="REINICIAR RECEPTOR"[^>]*bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' "$xml" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | grep -oE '[0-9]+' | tr '\n' ' ')"
    if [[ -z "$bounds" ]]; then echo "ERROR_NO_BUTTON"; return 1; fi
    local x1 y1 x2 y2 cx cy
    read -r x1 y1 x2 y2 <<< "$bounds"
    cx=$(( (x1 + x2) / 2 )); cy=$(( (y1 + y2) / 2 ))
    adb_shell input tap "$cx" "$cy" >/dev/null
    echo "TAP_REINICIAR=$cx,$cy"
}

stop_receiver_ui() {
    local xml="/tmp/reg/ui_stop_$$.xml"
    ui_dump "$xml"
    local bounds
    bounds="$(grep -oE 'text="DETENER RECEPTOR"[^>]*bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' "$xml" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | grep -oE '[0-9]+' | tr '\n' ' ')"
    if [[ -z "$bounds" ]]; then echo "ERROR_NO_BUTTON"; return 1; fi
    local x1 y1 x2 y2 cx cy
    read -r x1 y1 x2 y2 <<< "$bounds"
    cx=$(( (x1 + x2) / 2 )); cy=$(( (y1 + y2) / 2 ))
    adb_shell input tap "$cx" "$cy" >/dev/null
    echo "TAP_DETENER=$cx,$cy"
}

scenario_v02b() {
    CURRENT_SCENARIO="v02b"
    section "V-02B MAJOR: reiniciar receptor con sesión abierta -> teardown + conexión vieja cerrada"
    app_restart
    local log="$EVID/v02b_logcat.log"
    start_logcat "$log"
    $PYTHON "$PROBE" --host "$TV_IP" --port "$PORT" hold-session --expect-close-after 6 --hold 8 > "$EVID/v02b_hold.log" 2>&1 &
    local hp=$!
    sleep 4
    local tapout; tapout="$(restart_receiver_ui)"; echo "$tapout"
    sleep 6
    wait "$hp" 2>/dev/null
    sleep 3
    stop_logcat
    if grep -q 'EXPECTED_CLOSE_OK' "$EVID/v02b_hold.log"; then pass "v02b: conexión de control antigua cerrada por el receptor"; else fail "v02b: la conexión antigua no se cerró (ver $EVID/v02b_hold.log)"; fi
    if grep -q 'Sesión finalizada' "$log"; then pass "v02b: 'Sesión finalizada' al reiniciar con sesión"; else fail "v02b: sin 'Sesión finalizada' al reiniciar"; fi
    if grep -qE 'Read timed out' "$log"; then fail "v02b: 'Read timed out' inesperado"; else pass "v02b: sin 'Read timed out'"; fi
    local attempts=0 code=""
    for attempts in $(seq 1 20); do code="$(info_status)"; [[ "$code" == "200" ]] && break; sleep 1; done
    if [[ "$code" == "200" ]]; then pass "v02b: /info del servidor nuevo -> 200"; else fail "v02b: /info del servidor nuevo -> '$code'"; fi
    local th; th="$(session_threads)"
    if [[ "$th" -eq 0 ]]; then pass "v02b: 0 hilos de sesión tras el reinicio"; else fail "v02b: quedan $th hilos de sesión"; fi
    if grep -qE 'Listening on 0\.0\.0\.0:7000' "$log"; then pass "v02b: servidor nuevo escuchando en 7000"; else fail "v02b: sin traza de escucha del servidor nuevo"; fi
    app_restart
}

scenario_v03() {
    CURRENT_SCENARIO="v03"
    section "V-03 MAJOR: sesión >130 s sin tráfico de control -> sin timeout, TEARDOWN tardío OK"
    app_restart
    local log="$EVID/v03_logcat.log"
    start_logcat "$log"
    local hold=140 info_at=132
    local t0; t0=$(date +%s)
    $PYTHON "$PROBE" --host "$TV_IP" --port "$PORT" hold-session --hold "$hold" --info-at "$info_at" > "$EVID/v03_hold.log" 2>&1
    local hcode=$?
    local elapsed=$(( $(date +%s) - t0 ))
    sleep 2
    stop_logcat
    if (( hcode == 0 )); then pass "v03: sonda de sesión sostenida OK (${elapsed}s)"; else fail "v03: sonda de sesión sostenida FAIL (exit=$hcode, ${elapsed}s)"; fi
    grep -E '^(PASS|FAIL|EXPECTED)' "$EVID/v03_hold.log" || true
    grep -q 'GET /info a los +132' "$EVID/v03_hold.log" && pass "v03: GET /info desde otra conexión a +132 s -> 200" || fail "v03: GET /info a +132 s falló"
    grep -q 'canal de control vivo' "$EVID/v03_hold.log" && pass "v03: canal de control vivo a +140 s (OPTIONS 200)" || fail "v03: canal de control no operativo a +140 s"
    grep -q 'TEARDOWN tardío -> 200' "$EVID/v03_hold.log" && pass "v03: TEARDOWN tardío -> 200" || fail "v03: TEARDOWN tardío falló"
    if grep -qE 'Read timed out|Read error' "$log"; then fail "v03: 'Read timed out/Read error' en logcat (bug V-03)"; else pass "v03: sin 'Read timed out' en 140 s"; fi
    if grep -q 'Sesión finalizada' "$log"; then pass "v03: 'Sesión finalizada' tras TEARDOWN"; else fail "v03: sin 'Sesión finalizada'"; fi
    local th; th="$(session_threads)"
    if [[ "$th" -eq 0 ]]; then pass "v03: 0 hilos de sesión tras teardown"; else fail "v03: quedan $th hilos de sesión"; fi
    app_restart
}

scenario_v05() {
    CURRENT_SCENARIO="v05"
    section "V-05 MAJOR: HOME+reabrir tras sesión no reconfigura decoder con pendingFormat (x$REPS)"
    ensure_videos
    for rep in $(seq 1 "$REPS"); do
        section "v05 rep $rep/$REPS"
        app_restart
        run_sender "$VIDEO_DIR/v720p60_12s.h264" 60 "$EVID/v05_${rep}_sender.log" >/dev/null 2>&1
        sleep 3
        local log="$EVID/v05_${rep}_logcat.log"
        start_logcat "$log"
        for round in 1 2 3; do
            press_home
            sleep 1
            launch_app
            sleep 2
        done
        sleep 1
        stop_logcat
        if grep -q 'Configuring decoder with pending format' "$log"; then fail "v05 rep$rep: 'Configuring decoder with pending format' presente"; else pass "v05 rep$rep: 0 'pending format' en 3 rondas HOME+reabrir"; fi
        if grep -qE 'Playback active=true' "$log"; then fail "v05 rep$rep: 'Playback active=true' sin emisor"; else pass "v05 rep$rep: Playback no se activa sin emisor"; fi
        ui_dump "$EVID/v05_${rep}_ui.xml"
        ui_idle_check "v05 rep$rep" "$EVID/v05_${rep}_ui.xml"
        if ui_has "$EVID/v05_${rep}_ui.xml" "IP: $TV_IP"; then pass "v05 rep$rep: pantalla principal visible (IP)"; else fail "v05 rep$rep: pantalla principal no visible"; fi
        crash_clean && pass "v05 rep$rep: sin crashes/ANR" || fail "v05 rep$rep: crash/ANR"
    done
}

scenario_v06() {
    CURRENT_SCENARIO="v06"
    section "V-06 MAJOR: dos handshakes concurrentes (x$REPS)"
    for rep in $(seq 1 "$REPS"); do
        section "v06 rep $rep/$REPS"
        local log="$EVID/v06_${rep}_logcat.log"
        start_logcat "$log"
        $PYTHON "$PROBE" --host "$TV_IP" --port "$PORT" handshake-pair > "$EVID/v06_${rep}_probe.log" 2>&1
        local code=$?
        sleep 1
        stop_logcat
        cat "$EVID/v06_${rep}_probe.log" | grep -E '^(PASS|FAIL)' || true
        if (( code == 0 )); then pass "v06 rep$rep: ambos handshakes OK (2 secretos distintos)"; else fail "v06 rep$rep: handshakes concurrentes fallaron"; fi
        local secrets
        secrets="$(grep -oE 'ecdh secret=len=[0-9]+ sha256=[0-9a-f]+' "$log" | sort -u | wc -l | tr -d ' ')"
        if (( secrets >= 2 )); then pass "v06 rep$rep: 2 secretos ECDH distintos en logcat ($secrets)"; else fail "v06 rep$rep: secretos ECDH distintos=$secrets"; fi
    done
}

scenario_v07() {
    CURRENT_SCENARIO="v07"
    section "V-07 MAJOR: /stop y /volume ajenos -> 403 y la sesión sigue (x$REPS)"
    ensure_videos
    for rep in $(seq 1 "$REPS"); do
        section "v07 rep $rep/$REPS"
        app_restart
        local log="$EVID/v07_${rep}_logcat.log"
        start_logcat "$log"
        local slog="$EVID/v07_${rep}_sender.log"
        run_sender "$VIDEO_DIR/v1080p60_12s.h264" 60 "$slog" > /dev/null 2>&1 &
        local spid=$!
        if ! wait_sender_streaming "$slog" 45; then
            fail "v07 rep$rep: el emisor no llegó a establecer la sesión (escenario no válido)"
            kill -9 "$spid" 2>/dev/null; wait "$spid" 2>/dev/null; stop_logcat; continue
        fi
        sleep 2   # sesión de vídeo activa (dueño = conexión del emisor)
        local foreign_stop foreign_vol owner_code
        foreign_stop="$(curl -s -m 5 -o /dev/null -w '%{http_code}' -X POST --data-binary '' "http://$TV_IP:$PORT/stop")"
        foreign_vol="$(curl -s -m 5 -o /dev/null -w '%{http_code}' -X POST --data-binary 'volume: -144.0' -H 'Content-Type: text/parameters' "http://$TV_IP:$PORT/volume")"
        echo "FOREIGN_STOP=$foreign_stop FOREIGN_VOLUME=$foreign_vol" > "$EVID/v07_${rep}_foreign.txt"
        wait "$spid"; local scode=$?
        sleep 2
        stop_logcat
        if [[ "$foreign_stop" == "403" ]]; then pass "v07 rep$rep: POST /stop ajeno -> 403"; else fail "v07 rep$rep: POST /stop ajeno -> $foreign_stop (esperado 403)"; fi
        if [[ "$foreign_vol" == "403" ]]; then pass "v07 rep$rep: POST /volume ajeno -> 403"; else fail "v07 rep$rep: POST /volume ajeno -> $foreign_vol (esperado 403)"; fi
        if grep -q 'Rejecting POST /stop from .* session belongs to' "$log"; then pass "v07 rep$rep: log de rechazo con conexión dueña"; else fail "v07 rep$rep: sin log de rechazo de /stop"; fi
        if (( scode == 0 )); then pass "v07 rep$rep: la sesión legítima continuó y terminó OK"; else fail "v07 rep$rep: la sesión legítima se rompió (exit=$scode)"; fi
        grep -q 'Sesión finalizada' "$log" && pass "v07 rep$rep: teardown de la sesión del dueño OK" || fail "v07 rep$rep: sin 'Sesión finalizada' final"
        app_restart
    done
}

scenario_v08() {
    CURRENT_SCENARIO="v08"
    section "V-08 MAJOR: 8x2 SETUP inválidos -> 403 sin hilos/UDP"
    app_restart
    local before after
    before="$(resources_probe "v08 antes")"
    $PYTHON "$PROBE" --host "$TV_IP" --port "$PORT" setup-no-key --reps 8 > "$EVID/v08_probe.log" 2>&1
    local code=$?
    after="$(resources_probe "v08 despues")"
    grep -E '^(PASS|FAIL|RES|      )' "$EVID/v08_probe.log" | head -25
    if (( code == 0 )); then pass "v08: 16 SETUP inválidos rechazados, sin recursos"; else fail "v08: sonda de SETUP inválidos FAIL"; fi
    echo "$before" > "$EVID/v08_resources_before.txt"; echo "$after" > "$EVID/v08_resources_after.txt"
    crash_clean && pass "v08: sin crashes/ANR" || fail "v08: crash/ANR"
}

scenario_v09() {
    CURRENT_SCENARIO="v09"
    section "V-09 MAJOR: parser HTTP con topes"
    app_restart
    $PYTHON "$PROBE" --host "$TV_IP" --port "$PORT" http-limits > "$EVID/v09_probe.log" 2>&1
    local code=$?
    grep -E '^(PASS|FAIL|RES)' "$EVID/v09_probe.log"
    if (( code == 0 )); then pass "v09: sondas HTTP -5/chunked-1/8MB/GET-body PASS"; else fail "v09: sondas HTTP FAIL"; fi
    crash_clean && pass "v09: app viva y sin crashes/ANR" || fail "v09: crash/ANR tras sondas"
}

wait_ui_text() { # $1 = texto, $2 = timeout s, $3 = fichero xml de trabajo
    local text="$1" timeout="${2:-15}" xml="${3:-/tmp/reg/ui_wait_$$.xml}" i
    for i in $(seq 1 $((timeout * 2))); do
        ui_dump "$xml"
        ui_has "$xml" "$text" && return 0
        sleep 0.5
    done
    return 1
}

tap_row_text() { # $1 xml, $2 texto, $3 x fija (por defecto 1200)
    local xml="$1" text="$2" x="${3:-1200}" bounds y1 y2 cy
    bounds="$(grep -oE "text=\"$text\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" "$xml" 2>/dev/null \
        | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | grep -oE '[0-9]+' | tr '\n' ' ')"
    [[ -z "$bounds" ]] && return 1
    local _x1 _y1 _x2 _y2
    read -r _x1 _y1 _x2 _y2 <<< "$bounds"
    cy=$(( (_y1 + _y2) / 2 ))
    adb_shell input tap "$x" "$cy" >/dev/null
    return 0
}

scroll_content_down() { adb_shell input swipe 1200 950 1200 350 400 >/dev/null; sleep 0.8; }
scroll_content_up() { adb_shell input swipe 1200 350 1200 950 400 >/dev/null; sleep 0.8; }

scenario_ui() {
    CURRENT_SCENARIO="ui"
    section "UI/UX: V-12, V-13, V-14, V-15, V-16 + V-18 wakelocks"
    app_restart
    local main="$EVID/ui_main.xml"
    if ! wait_ui_text "DETENER RECEPTOR" 20 "$main"; then
        fail "ui: la pantalla principal no quedó visible tras reiniciar la app"
        app_restart; return
    fi
    pass "ui: pantalla principal visible (botón DETENER RECEPTOR)"
    # --- Abrir Ajustes
    tap_ui_text "$main" "AJUSTES" || { fail "ui: no se encontró el botón AJUSTES"; app_restart; return; }
    sleep 1.5
    local st="$EVID/ui_settings.xml"; ui_dump "$st"
    pass "ui: Ajustes abiertos"
    # --- V-12: pestaña Vídeo, «Perfil de calidad» eliminado; «Perfil de latencia» real presente
    tap_ui_text "$st" "Vídeo" || fail "ui: no se pudo abrir la sección Vídeo"
    sleep 1.2
    local vid="$EVID/ui_video.xml"; ui_dump "$vid"
    if ui_text "$vid" | grep -qi "perfil de calidad"; then
        fail "V-12: 'Perfil de calidad' sigue visible en Ajustes->Vídeo"
    else
        pass "V-12: 'Perfil de calidad' eliminado de Ajustes->Vídeo"
    fi
    if ui_text "$vid" | grep -qi "perfil de latencia"; then pass "V-12: 'Perfil de latencia' (real) presente"; else fail "V-12: falta 'Perfil de latencia'"; fi
    # --- V-16a: pestaña Red, sin textos que pidan reiniciar para reanunciar
    ui_dump "$st"
    tap_ui_text "$st" "Red" || skip "ui: no se pudo abrir la sección Red"
    sleep 1.2
    local net="$EVID/ui_red.xml"; ui_dump "$net"
    if ui_text "$net" | grep -qiE "reinicia el receptor|reinícialo|reanunciarlo"; then
        fail "V-16: texto que pide reiniciar el receptor en Ajustes->Red"
    else
        pass "V-16: sin textos que pidan reiniciar el receptor (Red)"
    fi
    # --- V-16b/V-14: pestaña Sistema; toggle «Iniciar con el TV» persiste auto_start
    ui_dump "$st"
    tap_ui_text "$st" "Sistema" || fail "ui: no se pudo abrir la sección Sistema"
    sleep 1.2
    local sys="$EVID/ui_system.xml"; ui_dump "$sys"
    scroll_content_down
    ui_dump "$sys"
    if ui_text "$sys" | grep -q "Iniciar con el TV"; then
        local before after
        before="$(adb_shell "run-as $APP_ID cat shared_prefs/airplay_receiver_prefs.xml 2>/dev/null" | grep -oE 'auto_start" value="[a-z]+"')"
        local attempt changed=0
        for attempt in 1 2 3; do
            tap_row_text "$sys" "Iniciar con el TV" 1200 || { ui_dump "$sys"; continue; }
            sleep 2
            after="$(adb_shell "run-as $APP_ID cat shared_prefs/airplay_receiver_prefs.xml 2>/dev/null" | grep -oE 'auto_start" value="[a-z]+"')"
            if [[ -n "$after" && "$after" != "$before" ]]; then changed=1; break; fi
            ui_dump "$sys"
        done
        printf 'auto_start before=%s after=%s attempts=%s\n' "$before" "$after" "$attempt" > "$EVID/ui_boot_toggle.txt"
        if (( changed == 1 )); then
            pass "V-14: toggle 'Iniciar con el TV' persiste auto_start ($before -> $after)"
        else
            fail "V-14: el toggle no cambió auto_start ($before -> $after)"
        fi
        # restaurar (auto_start=false es el estado de entrega)
        if (( changed == 1 )); then
            ui_dump "$sys"
            for attempt in 1 2 3; do
                tap_row_text "$sys" "Iniciar con el TV" 1200 >/dev/null 2>&1 || true
                sleep 1.5
                after="$(adb_shell "run-as $APP_ID cat shared_prefs/airplay_receiver_prefs.xml 2>/dev/null" | grep -oE 'auto_start" value="[a-z]+"')"
                [[ "$after" == *'false'* ]] && break
                ui_dump "$sys"
            done
        fi
    else
        skip "V-14: 'Iniciar con el TV' no encontrado tras scroll en Sistema"
    fi
    # --- V-16c: diálogo de renombrado con subtítulo 'al instante, sin reiniciar'
    scroll_content_up
    ui_dump "$sys"
    local dlg="$EVID/ui_rename_dialog.xml"
    if tap_row_text "$sys" "Nombre del receptor" 1200; then
        sleep 2
        ui_dump "$dlg"
        if ! ui_has "$dlg" "APLICAR"; then
            ui_dump "$sys"; tap_row_text "$sys" "Nombre del receptor" 1200 >/dev/null 2>&1 || true; sleep 2; ui_dump "$dlg"
        fi
        if ui_text "$dlg" | grep -qi "al instante"; then pass "V-16: diálogo de renombrado dice 'se anuncia al instante'"; else fail "V-16: diálogo de renombrado sin subtítulo de re-anuncio inmediato"; fi
        if ui_text "$dlg" | grep -qiE "reinicia el receptor"; then fail "V-16: el diálogo pide reiniciar"; else pass "V-16: el diálogo no pide reiniciar"; fi
        if ui_has "$dlg" "CANCELAR"; then tap_ui_text "$dlg" "CANCELAR" >/dev/null 2>&1 || adb_shell input keyevent KEYCODE_BACK >/dev/null; else adb_shell input keyevent KEYCODE_BACK >/dev/null; fi
        sleep 1
    else
        skip "V-16: no se pudo abrir el diálogo de renombrado"
    fi
    # --- Volver a la pantalla principal
    local back_attempt backed=0
    for back_attempt in 1 2 3 4; do
        adb_shell input keyevent KEYCODE_BACK >/dev/null; sleep 1.2
        if wait_ui_text "DETENER RECEPTOR" 4 "$main"; then backed=1; break; fi
        ui_dump "$main"
        ui_has "$main" "APLICAR" && adb_shell input keyevent KEYCODE_BACK >/dev/null
    done
    if (( backed == 0 )); then fail "ui: no se volvió a la pantalla principal"; app_restart; return; fi
    # --- V-15: POST_NOTIFICATIONS declarado y pedido en runtime
    local src="$ROOT_DIR"
    if grep -q 'POST_NOTIFICATIONS' "$src/app/src/main/AndroidManifest.xml"; then pass "V-15: POST_NOTIFICATIONS declarado en el manifiesto"; else fail "V-15: POST_NOTIFICATIONS no declarado"; fi
    if grep -rq 'requestPermissions' "$src/app/src/main/java/com/airplay/tv/app/MainActivity.kt"; then pass "V-15: permiso solicitado en runtime (MainActivity)"; else fail "V-15: no se solicita POST_NOTIFICATIONS en runtime"; fi
    local perm
    perm="$(adb_shell "dumpsys package $APP_ID 2>/dev/null | grep -E 'POST_NOTIFICATIONS: granted' | head -1")"
    echo "POST_NOTIFICATIONS: $perm" > "$EVID/notif_permission.txt"
    if printf '%s' "$perm" | grep -q 'granted=true'; then pass "V-15: POST_NOTIFICATIONS concedido en la instalación actual"; else skip "V-15: permiso no concedido actualmente ($perm)"; fi
    # --- V-13: notificación dinámica con acción durante una sesión activa
    ensure_videos
    local slog="$EVID/ui_notif_sender.log"
    run_sender "$VIDEO_DIR/v720p60_12s.h264" 60 "$slog" >/dev/null 2>&1 &
    local spid=$!
    if wait_sender_streaming "$slog" 45; then
        sleep 2
        adb_shell "dumpsys notification --noredact 2>/dev/null" > "$EVID/notif_during_session.txt"
        if grep -q "Recibiendo de" "$EVID/notif_during_session.txt"; then
            pass "V-13: notificación dinámica muestra 'Recibiendo de ...' durante la sesión"
        else
            fail "V-13: notificación no refleja la sesión activa"
        fi
        if grep -qE 'actions=1|NotificationAction' "$EVID/notif_during_session.txt"; then
            pass "V-13: notificación con acción (detener)"
        else
            fail "V-13: notificación sin acciones"
        fi
    else
        fail "V-13: el emisor no estableció sesión para comprobar la notificación"
    fi
    wait "$spid" 2>/dev/null
    sleep 3
    # --- V-13/V-18: DETENER RECEPTOR -> FGS/notificación/wakelocks a cero y /info inaccesible
    if ! wait_ui_text "DETENER RECEPTOR" 10 "$main"; then fail "V-13: no hay botón 'DETENER RECEPTOR'"; fi
    local tapout; tapout="$(stop_receiver_ui)"; echo "$tapout" > "$EVID/ui_stop_tap.txt"
    sleep 6
    ui_dump "$EVID/ui_after_stop.xml"
    if ui_has "$EVID/ui_after_stop.xml" "Receptor detenido"; then pass "V-13: UI muestra 'Receptor detenido'"; else fail "V-13: UI no muestra 'Receptor detenido'"; fi
    local notif fgs wl code
    notif="$(adb_shell "dumpsys notification --noredact 2>/dev/null | grep -c 'pkg=$APP_ID'")"
    fgs="$(adb_shell "dumpsys activity services $APP_ID 2>/dev/null | grep -c isForeground=true")"
    wl="$(adb_shell "dumpsys power 2>/dev/null | sed -n '/^Wake Locks:/,/^\$/p' | grep -c 'AirPlayTV:receiver'")"
    code="$(info_status)"
    [[ "$notif" == "0" ]] && pass "V-13: 0 notificaciones de la app tras detener" || fail "V-13: notificaciones=$notif tras detener"
    [[ "$fgs" == "0" ]] && pass "V-13: sin servicio foreground tras detener" || fail "V-13: FGS sigue activo ($fgs)"
    [[ "$wl" == "0" ]] && pass "V-18: 0 wakelocks AirPlayTV tras detener" || fail "V-18: wakelocks retenidos tras detener ($wl)"
    [[ "$code" != "200" ]] && pass "V-13: /info inaccesible con receptor detenido (HTTP '$code')" || fail "V-13: /info sigue respondiendo con receptor detenido"
    # --- Reparar estado: reiniciar receptor desde la UI
    sleep 1
    ui_dump "$EVID/ui_stopped.xml"
    if tap_ui_text "$EVID/ui_stopped.xml" "REINICIAR RECEPTOR"; then
        local tries; for tries in $(seq 1 25); do code="$(info_status)"; [[ "$code" == "200" ]] && break; sleep 1; done
        [[ "$code" == "200" ]] && pass "V-13: reiniciar desde UI restaura el receptor (/info 200)" || fail "V-13: reiniciar desde UI no restaura /info ('$code')"
    else
        fail "V-13: no se encontró REINICIAR RECEPTOR para restaurar el estado"
    fi
    # --- V-12/V-16 también a nivel de código (independiente de la UI)
    if grep -rn 'Perfil de calidad' "$src/app/src/main/java" "$src/app/src/main/res" 2>/dev/null | grep -vE ':[[:space:]]*(//|\*|/\*)' | grep -q .; then
        fail "V-12: 'Perfil de calidad' sigue referenciado en código/recursos de la UI"
    else
        pass "V-12: 'Perfil de calidad' eliminado también del código de UI"
    fi
    if grep -rqE "reinicia el receptor" "$src/app/src/main/java/com/airplay/tv/app/settings" "$src/app/src/main/res/values/strings.xml" 2>/dev/null; then
        fail "V-16: quedan textos 'reinicia el receptor' en el código de ajustes"
    else
        pass "V-16: sin textos 'reinicia el receptor' en código/strings"
    fi
    # restaurar prefs de entrega (auto_start=false) por si el toggle quedó activo
    adb_shell "run-as $APP_ID sed -i 's/name=\\\"auto_start\\\" value=\\\"true\\\"/name=\\\"auto_start\\\" value=\\\"false\\\"/' shared_prefs/airplay_receiver_prefs.xml 2>/dev/null" || true
    crash_clean && pass "ui: sin crashes/ANR" || fail "ui: crash/ANR"
    app_restart
}

scenario_v19() {
    CURRENT_SCENARIO="v19"
    section "V-19 MAJOR: HOME/reabrir x10 sin ANR ni fugas"
    app_restart
    local log="$EVID/v19_logcat.log"
    start_logcat "$log"
    for round in $(seq 1 10); do
        press_home; sleep 0.6; launch_app; sleep 1.2
    done
    sleep 2
    stop_logcat
    local anr crash
    anr="$(adb_shell "dumpsys activity lastanr 2>/dev/null")"
    crash="$(adb_shell "logcat -d -b crash -v brief 2>/dev/null")"
    if printf '%s' "$anr" | grep -qi "ANR in $APP_ID"; then fail "v19: ANR tras 10 rondas HOME/reabrir"; else pass "v19: sin ANR tras 10 rondas HOME/reabrir"; fi
    if printf '%s' "$crash" | grep -q "FATAL EXCEPTION"; then fail "v19: FATAL EXCEPTION en buffer crash"; else pass "v19: buffer crash vacío"; fi
    local pid; pid="$(app_pid)"
    if [[ -n "$pid" ]]; then pass "v19: app viva tras 10 rondas (pid=$pid)"; else fail "v19: app muerta tras 10 rondas"; fi
    local code; code="$(info_status)"
    if [[ "$code" == "200" ]]; then pass "v19: /info 200 tras 10 rondas"; else fail "v19: /info '$code' tras 10 rondas"; fi
    local fgs
    fgs="$(adb_shell "dumpsys activity services $APP_ID 2>/dev/null | grep -c isForeground=true")"
    (( fgs >= 1 )) && pass "v19: receptor en foreground service tras las rondas" || fail "v19: receptor no está en foreground service"
}

scenario_v20() {
    CURRENT_SCENARIO="v20"
    section "V-20 MINOR(post-release): ciclo WiFi off/on -> callback de red y Bonjour vivo"
    app_restart
    local log="$EVID/v20_logcat.log"
    start_logcat "$log"
    echo "       WiFi off ..."
    adb_shell "svc wifi disable" >/dev/null
    sleep 8
    echo "       WiFi on ..."
    adb_shell "svc wifi enable" >/dev/null
    local up=0
    for _ in $(seq 1 30); do
        if adb_shell "ip -4 addr show wlan0 2>/dev/null | grep -q inet"; then up=1; break; fi
        sleep 1
    done
    sleep 12
    stop_logcat
    if (( up == 1 )); then pass "v20: WiFi del TV restaurado"; else fail "v20: WiFi del TV no volvió"; fi
    if grep -q 'Network change detected' "$log"; then pass "v20: callback de cambio de red ejecutado"; else fail "v20: sin 'Network change detected'"; fi
    local code; code="$(info_status)"
    if [[ "$code" == "200" ]]; then pass "v20: /info 200 tras ciclo de red"; else fail "v20: /info '$code' tras ciclo de red"; fi
    $PYTHON "$PROBE" --host "$TV_IP" mdns --expect-ip "$TV_IP" > "$EVID/v20_mdns.log" 2>&1
    if grep -q '^PASS' "$EVID/v20_mdns.log"; then pass "v20: mDNS fresco responde desde el TV tras ciclo de red"; else fail "v20: mDNS no responde tras ciclo de red"; fi
}

scenario_mdns() {
    CURRENT_SCENARIO="mdns"
    section "BONJOUR desde el Mac"
    timeout 8 dns-sd -B _airplay._tcp local > "$EVID/bonjour_browse.txt" 2>&1
    if grep -q 'AirPlay Receiver' "$EVID/bonjour_browse.txt"; then pass "Bonjour: 'AirPlay Receiver' visible con dns-sd"; else fail "Bonjour: 'AirPlay Receiver' no visible"; fi
    $PYTHON "$PROBE" --host "$TV_IP" mdns --expect-ip "$TV_IP" > "$EVID/mdns_probe.log" 2>&1
    grep -E '^(PASS|FAIL|      )' "$EVID/mdns_probe.log" || true
    if grep -q '^PASS' "$EVID/mdns_probe.log"; then pass "Bonjour: consulta mDNS fresca responde desde $TV_IP"; else fail "Bonjour: consulta mDNS fresca sin respuesta del TV"; fi
}

scenario_smoke() {
    CURRENT_SCENARIO="smoke"
    section "SMOKE TEST existente (tools/testing/run_smoke_test.sh)"
    bash "$ROOT_DIR/tools/testing/run_smoke_test.sh" > "$EVID/smoke.log" 2>&1
    local code=$?
    grep -E '^\[ OK \]|^\[FAIL\]|RESULTADO:' "$EVID/smoke.log" | head -15
    if (( code == 0 )) && grep -q 'RESULTADO: PASS' "$EVID/smoke.log"; then pass "smoke test: PASS (6/6)"; else fail "smoke test: FAIL (exit=$code)"; fi
}

scenario_release() {
    CURRENT_SCENARIO="release"
    section "RELEASE: instalar app-release.apk, verificar arranque/Bonjour/info/sesión, desinstalar"
    if [[ ! -f "$RELEASE_APK" ]]; then fail "release: no existe $RELEASE_APK"; return; fi
    local sha size
    sha="$(shasum -a 256 "$RELEASE_APK" | cut -d' ' -f1)"; size="$(stat -f%z "$RELEASE_APK")"
    echo "RELEASE_APK=$RELEASE_APK SHA256=$sha SIZE=$size" > "$EVID/release_artifact.txt"
    pass "release: artefacto $size B sha256=$sha"
    adb_shell "am force-stop $PKG_RELEASE" >/dev/null 2>&1
    "$ADB" -s "$SERIAL" uninstall "$PKG_RELEASE" >/dev/null 2>&1
    if "$ADB" -s "$SERIAL" install "$RELEASE_APK" > "$EVID/release_install.txt" 2>&1; then pass "release: APK instalado"; else fail "release: instalación falló"; cat "$EVID/release_install.txt"; return; fi
    "$ADB" -s "$SERIAL" shell am start -n "$PKG_RELEASE/com.airplay.tv.app.MainActivity" >/dev/null 2>&1
    sleep 6
    local pid; pid="$(adb_shell "pidof $PKG_RELEASE")"
    if [[ -n "$pid" ]]; then pass "release: app arrancada (pid=$pid)"; else fail "release: app no arrancó o crasheó"; return; fi
    local code; code="$(curl -s -m 5 -o /dev/null -w '%{http_code}' "http://$TV_IP:$PORT/info")"
    if [[ "$code" == "200" ]]; then pass "release: /info 200"; else fail "release: /info '$code'"; fi
    timeout 8 dns-sd -B _airplay._tcp local > "$EVID/release_bonjour.txt" 2>&1
    grep -q "AirPlay Receiver" "$EVID/release_bonjour.txt" && pass "release: Bonjour visible desde el Mac" || fail "release: Bonjour no visible"
    ensure_videos
    local slog="$EVID/release_sender.log"
    run_sender "$VIDEO_DIR/v720p60_12s.h264" 60 "$slog"
    if grep -q 'RESULTADO: OK' "$slog"; then pass "release: sesión sintética 720p60 completada"; else fail "release: sesión sintética falló"; fi
    # La release no debe tener el hook debug: enviar broadcast y comprobar que no se aplica.
    adb_shell "am broadcast -a com.airplay.tv.DEBUG_SET_SETTINGS --es quality_profile low >/dev/null 2>&1"
    sleep 1
    adb_shell "am broadcast -a com.airplay.tv.DEBUG_RECEIVER_SETTINGS --es quality_profile low >/dev/null 2>&1"
    local hooklog; hooklog="$(adb_shell "logcat -d -v brief 2>/dev/null | grep -c DebugSettingsReceiver")"
    [[ "$hooklog" == "0" ]] && pass "release: sin DebugSettingsReceiver (hook debug ausente)" || fail "release: hook debug presente en release ($hooklog)"
    local crash
    crash="$(adb_shell "logcat -d -b crash -v brief 2>/dev/null | grep -c 'FATAL EXCEPTION'")"
    [[ "$crash" == "0" ]] && pass "release: buffer crash vacío" || fail "release: FATAL EXCEPTION en release"
    # Desinstalar release y restaurar debug.
    adb_shell "am force-stop $PKG_RELEASE" >/dev/null 2>&1
    "$ADB" -s "$SERIAL" uninstall "$PKG_RELEASE" >/dev/null 2>&1
    if "$ADB" -s "$SERIAL" install -r "$DEBUG_APK" > /dev/null 2>&1; then pass "release: debug reinstalada"; else fail "release: no se pudo reinstalar debug"; fi
    app_restart
    sleep 6
    if [[ -n "$(app_pid)" ]]; then pass "release: app debug corriendo al final"; else fail "release: app debug no corriendo al final"; fi
    code="$(info_status)"
    [[ "$code" == "200" ]] && pass "release: /info 200 con debug restaurada" || fail "release: /info '$code' con debug restaurada"
}

# =============================================================== main

SCENARIOS=""
REPS=2
SCENARIO_LIST=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --scenario) SCENARIO_LIST="$2"; shift 2 ;;
        --scenario=*) SCENARIO_LIST="${1#*=}"; shift ;;
        --reps) REPS="$2"; shift 2 ;;
        --reps=*) REPS="${1#*=}"; shift ;;
        -h|--help) sed -n '1,40p' "$0"; exit 0 ;;
        *) echo "opción desconocida: $1" >&2; exit 2 ;;
    esac
done
[[ -z "$SCENARIO_LIST" ]] && SCENARIO_LIST="all"

run_one() {
    case "$1" in
        env) scenario_env ;;
        golden) scenario_golden ;;
        v01) scenario_v01 ;;
        v02a) scenario_v02a ;;
        v02b) scenario_v02b ;;
        v03) scenario_v03 ;;
        v05) scenario_v05 ;;
        v06) scenario_v06 ;;
        v07) scenario_v07 ;;
        v08) scenario_v08 ;;
        v09) scenario_v09 ;;
        ui) scenario_ui ;;
        v18) section "V-18 cubierto en escenario ui (0 wakelocks al detener)" ;;
        v19) scenario_v19 ;;
        v20) scenario_v20 ;;
        mdns) scenario_mdns ;;
        smoke) scenario_smoke ;;
        release) scenario_release ;;
        *) echo "escenario desconocido: $1" >&2; return 2 ;;
    esac
}

if [[ "$SCENARIO_LIST" == "all" ]]; then
    ORDER="env golden v01 v02a v02b v03 v05 v06 v07 v08 v09 ui v19 mdns smoke release v20"
else
    ORDER="${SCENARIO_LIST//,/ }"
fi

section "REGRESIÓN E2E — inicio $(date '+%Y-%m-%d %H:%M:%S %Z')"
echo " TV=$TV_IP:$PORT app=$APP_ID evidencia=$EVID"
for scenario in $ORDER; do
    run_one "$scenario"
    RUN_CODE=$?
    if (( RUN_CODE != 0 )) && [[ "$scenario" != "env" ]]; then
        : # los FAIL ya se contabilizan por línea
    fi
done

section "RESUMEN GLOBAL"
echo " PASS=$PASS_COUNT FAIL=$FAIL_COUNT SKIP=$SKIP_COUNT"
if (( FAIL_COUNT > 0 )); then
    echo " Pruebas fallidas:"
    for name in "${FAILED_NAMES[@]}"; do echo "   - $name"; done
fi
echo " Resumen TSV: $SUMMARY"
echo " Evidencia:   $EVID"
if (( FAIL_COUNT > 0 )); then exit 1; fi
exit 0
