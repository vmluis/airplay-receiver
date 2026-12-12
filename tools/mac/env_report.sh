#!/usr/bin/env bash
# tools/mac/env_report.sh
# -----------------------------------------------------------------------------
# Genera un informe del entorno macOS de desarrollo del proyecto
# "AirPlay Receiver Ultimate" y lo escribe en docs/generated/ENV_REPORT.txt.
#
# Solo LEE información del sistema: no instala, no modifica configuración.
# Uso:
#   tools/mac/env_report.sh
#
# Variables opcionales:
#   OUT_FILE   ruta de salida (por defecto docs/generated/ENV_REPORT.txt)
#   ADB        binario adb a usar (por defecto ANDROID_HOME/platform-tools/adb)
#   GRADLE_BIN binario gradle (por defecto ~/tools/gradle-9.6.0/bin/gradle)
# -----------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd -P)"
OUT_DIR="$ROOT_DIR/docs/generated"
OUT_FILE="${OUT_FILE:-$OUT_DIR/ENV_REPORT.txt}"
mkdir -p "$OUT_DIR"

ANDROID_HOME_DEFAULT="$HOME/Library/Android/sdk"
ANDROID_HOME="${ANDROID_HOME:-$ANDROID_HOME_DEFAULT}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
GRADLE_BIN="${GRADLE_BIN:-$HOME/tools/gradle-9.6.0/bin/gradle}"
JAVA_HOME_DEFAULT="/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
JAVA_HOME_EFFECTIVE="${JAVA_HOME:-$JAVA_HOME_DEFAULT}"

NOW="$(date '+%Y-%m-%d %H:%M:%S %Z')"
: > "$OUT_FILE"

section() {
    printf '\n===== %s =====\n' "$1" >> "$OUT_FILE"
}

capture() {
    # capture "<etiqueta>" <comando...>
    local label="$1"
    shift
    printf '\n--- %s ---\n' "$label" >> "$OUT_FILE"
    "$@" >> "$OUT_FILE" 2>&1 || printf '(comando falló o no disponible: %s)\n' "$*" >> "$OUT_FILE"
}

capture_shell() {
    # capture_shell "<etiqueta>" "<comando bash>"
    local label="$1"
    local cmd="$2"
    printf '\n--- %s ---\n' "$label" >> "$OUT_FILE"
    bash -c "$cmd" >> "$OUT_FILE" 2>&1 || printf '(comando falló o no disponible)\n' >> "$OUT_FILE"
}

hostname_value="$(hostname 2>/dev/null || echo desconocido)"
{
    echo "###############################################################################"
    echo "# INFORME DE ENTORNO macOS — AirPlay Receiver Ultimate"
    echo "# Generado por tools/mac/env_report.sh"
    echo "# Fecha: $NOW"
    echo "# Host: $hostname_value"
    echo "# Raíz del proyecto: $ROOT_DIR"
    echo "# Nota: este informe es de solo lectura; no modifica el sistema."
    echo "###############################################################################"
} >> "$OUT_FILE"

# ------------------------------------------------------------------ sistema
section "SISTEMA OPERATIVO"
capture_shell "sw_vers" 'sw_vers'
capture_shell "uname -a" 'uname -a'
capture_shell "arquitectura" 'arch'
capture_shell "kernel / SIP" 'sysctl -n kern.osproductversion kern.osversion 2>/dev/null; csrutil status 2>/dev/null || true'

section "HARDWARE"
capture_shell "system_profiler SPHardwareDataType" 'system_profiler SPHardwareDataType 2>/dev/null'
capture_shell "sysctl CPU/RAM" 'sysctl -n hw.model hw.ncpu hw.memsize hw.optional.arm64 2>/dev/null'
capture_shell "pantalla (SPDisplaysDataType)" 'system_profiler SPDisplaysDataType 2>/dev/null | head -40'
capture_shell "disco" 'df -h /System/Volumes/Data / 2>/dev/null'
capture_shell "energía" 'pmset -g batt 2>/dev/null || true'

# ------------------------------------------------------------------ toolchain
section "JAVA / JDK"
capture_shell "JAVA_HOME efectivo" "echo \"\$JAVA_HOME_EFFECTIVE\""
capture_shell "/usr/libexec/java_home -V" '/usr/libexec/java_home -V 2>&1 || true'
capture_shell "java -version" 'java -version 2>&1 || true'
capture_shell "javac -version" 'javac -version 2>&1 || true'
capture_shell "lanzador de Gradle (JVM)" "\"$JAVA_HOME_EFFECTIVE/bin/java\" -version 2>&1 || true"

section "ANDROID SDK / ADB"
capture_shell "ANDROID_HOME" "echo \"\$ANDROID_HOME\""
capture_shell "contenido del SDK" "ls -1 \"\$ANDROID_HOME\" 2>/dev/null || true"
capture_shell "platforms" "ls -1 \"\$ANDROID_HOME/platforms\" 2>/dev/null || true"
capture_shell "build-tools" "ls -1 \"\$ANDROID_HOME/build-tools\" 2>/dev/null || true"
capture_shell "ndk" "ls -1 \"\$ANDROID_HOME/ndk\" 2>/dev/null || true"
capture_shell "adb version" "\"$ADB\" version 2>&1 || true"
capture_shell "adb devices -l" "\"$ADB\" devices -l 2>&1 || true"

section "GRADLE"
capture_shell "gradle --version" "\"$GRADLE_BIN\" --version 2>&1 || true"
capture_shell "wrapper del proyecto" "ls -la \"\$ROOT_DIR/gradle/wrapper\" 2>/dev/null || true; cat \"\$ROOT_DIR/gradle/wrapper/gradle-wrapper.properties\" 2>/dev/null || true"
capture_shell "gradle.properties" "cat \"\$ROOT_DIR/gradle.properties\" 2>/dev/null || true"

section "COMPILACIÓN NATIVA"
capture_shell "xcode-select" 'xcode-select -p 2>&1 || true'
capture_shell "SDK macOS" 'xcrun --show-sdk-path 2>/dev/null; xcrun --show-sdk-version 2>/dev/null || true'
capture_shell "clang" 'clang --version 2>&1 | head -3 || true'
capture_shell "swift" 'swift --version 2>&1 | head -3 || true'
capture_shell "cmake" 'cmake --version 2>&1 | head -2 || true'
capture_shell "ninja" 'ninja --version 2>&1 || true'
capture_shell "make" 'make --version 2>&1 | head -2 || true'

section "FFMPEG / UTILIDADES DE MEDIOS"
capture_shell "ffmpeg -version" 'ffmpeg -version 2>&1 | head -4 || true'
capture_shell "ffmpeg hwaccels" 'ffmpeg -hide_banner -hwaccels 2>&1 || true'
capture_shell "ffmpeg VideoToolbox/AudioToolbox" "ffmpeg -hide_banner -encoders 2>/dev/null | grep -Ei 'videotoolbox|audiotoolbox' | head -8 || true"
capture_shell "ffprobe" 'ffprobe -version 2>&1 | head -2 || true'
capture_shell "scrcpy" 'scrcpy --version 2>&1 | head -5 || true'

section "BONJOUR / mDNS"
capture_shell "dns-sd -V" 'dns-sd -V 2>&1 | head -3 || true'
capture_shell "mDNSResponder" 'ps aux 2>/dev/null | grep -i "[m]DNSResponder" | head -2 || true'

section "OTRAS HERRAMIENTAS"
capture_shell "Homebrew" 'brew --version 2>&1 | head -2 || true; brew --prefix 2>/dev/null || true'
capture_shell "git" 'git --version 2>&1 || true'
capture_shell "python3" 'python3 --version 2>&1; which python3 2>/dev/null || true'
capture_shell "node/npm/pnpm" 'node --version 2>&1 || true; npm --version 2>&1 || true; pnpm --version 2>&1 || true'
capture_shell "curl" 'curl --version 2>&1 | head -2 || true'
capture_shell "herramientas básicas" 'which timeout shasum unzip 2>/dev/null || true'

# ------------------------------------------------------------------ red
section "RED"
capture_shell "interfaces" 'ifconfig -l 2>/dev/null || true'
capture_shell "en0" 'ifconfig en0 2>/dev/null | head -12 || true'
capture_shell "ruta por defecto" 'netstat -rn -f inet 2>/dev/null | head -8 || true'
capture_shell "DHCP/SSID (en0)" 'ipconfig getsummary en0 2>/dev/null | grep -E "SSID|Router|yiaddr|netmask" | head -8 || true'
capture_shell "servicios AirPlay visibles (3 s)" 'timeout 3 dns-sd -B _airplay._tcp local 2>&1 | head -12 || true'

# ------------------------------------------------------------------ proyecto
section "PROYECTO"
capture_shell "módulos Gradle" "grep -n 'include(' \"\$ROOT_DIR/settings.gradle.kts\" 2>/dev/null || true"
capture_shell "APK de debug" "ls -la \"\$ROOT_DIR/app/build/outputs/apk/debug/\" 2>/dev/null || true"
capture_shell "dispositivo conectado por adb" "\"$ADB\" devices -l 2>&1 || true"

section "NOTAS"
cat >> "$OUT_FILE" <<'EOF'
- Informe de solo lectura: ningún comando de este script instala, reinicia ni
  modifica el sistema ni el dispositivo Android TV.
- Si alguna herramienta no aparece, se documenta como "(comando falló o no
  disponible)" y el resto del informe continúa.
- Para volver a generarlo: tools/mac/env_report.sh
EOF

echo "Informe de entorno generado: $OUT_FILE"
echo "  líneas: $(wc -l < "$OUT_FILE" | tr -d ' ')"
