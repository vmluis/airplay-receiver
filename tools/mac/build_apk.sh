#!/usr/bin/env bash
# tools/mac/build_apk.sh
# -----------------------------------------------------------------------------
# Compila los APK de debug y release del proyecto con el toolchain instalado y
# verifica el SHA-256 de los artefactos. Escribe docs/generated/BUILD_REPORT.txt.
#
# Uso:
#   tools/mac/build_apk.sh
#
# Variables opcionales:
#   JAVA_HOME    JDK a usar (por defecto /opt/homebrew/opt/openjdk@21/.../Home)
#   ANDROID_HOME SDK de Android (por defecto ~/Library/Android/sdk)
#   GRADLE_BIN   gradle (por defecto ~/tools/gradle-9.6.0/bin/gradle)
#   TARGETS      tareas Gradle (por defecto "assembleDebug assembleRelease")
#   OUT_FILE     informe de build (por defecto docs/generated/BUILD_REPORT.txt)
#
# Ejemplos:
#   tools/mac/build_apk.sh                         # debug + release
#   tools/mac/build_apk.sh --check                 # solo valida el toolchain (no compila)
#   TARGETS=assembleDebug tools/mac/build_apk.sh   # solo debug (humo rápido)
# -----------------------------------------------------------------------------
set -euo pipefail

CHECK_ONLY=0
[[ "${1:-}" == "--check" ]] && CHECK_ONLY=1

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd -P)"
OUT_DIR="$ROOT_DIR/docs/generated"
OUT_FILE="${OUT_FILE:-$OUT_DIR/BUILD_REPORT.txt}"
mkdir -p "$OUT_DIR"

DEFAULT_JAVA_HOME="/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
JAVA_HOME="${JAVA_HOME:-$DEFAULT_JAVA_HOME}"
export JAVA_HOME
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_HOME
GRADLE_BIN="${GRADLE_BIN:-$HOME/tools/gradle-9.6.0/bin/gradle}"
TARGETS="${TARGETS:-assembleDebug assembleRelease}"
NOW="$(date '+%Y-%m-%d %H:%M:%S %Z')"

fail() {
    echo "ERROR: $*" >&2
    exit 1
}

[[ -x "$JAVA_HOME/bin/java" ]] || fail "JAVA_HOME no válido: $JAVA_HOME (¿falta el JDK 21?)"
[[ -x "$GRADLE_BIN" ]] || fail "No se encuentra gradle ejecutable en '$GRADLE_BIN'"
[[ -d "$ANDROID_HOME" ]] || fail "ANDROID_HOME no válido: $ANDROID_HOME"
[[ -f "$ROOT_DIR/settings.gradle.kts" ]] || fail "No parece un proyecto Gradle: $ROOT_DIR"
[[ -f "$ROOT_DIR/local.properties" ]] || echo "AVISO: no existe local.properties; Gradle usará ANDROID_HOME." >&2

java_version="$("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
gradle_version="$("$GRADLE_BIN" --version 2>&1 | awk '/^Gradle /{print $2; exit}')"

if (( CHECK_ONLY == 1 )); then
    echo "==> Comprobación del toolchain (sin compilar)"
    echo "    JAVA_HOME:    $JAVA_HOME"
    echo "    Java:         $java_version"
    echo "    GRADLE_BIN:   $GRADLE_BIN"
    echo "    Gradle:       $gradle_version"
    echo "    ANDROID_HOME: $ANDROID_HOME"
    echo "    Proyecto:     $ROOT_DIR"
    echo "    TARGETS:      $TARGETS"
    sdk_platforms="$(ls -1 "$ANDROID_HOME/platforms" 2>/dev/null | paste -sd ',' - || true)"
    sdk_ndk="$(ls -1 "$ANDROID_HOME/ndk" 2>/dev/null | paste -sd ',' - || true)"
    echo "    platforms:    ${sdk_platforms:-?}"
    echo "    ndk:          ${sdk_ndk:-?}"
    echo "OK: toolchain válido. Ejecuta sin --check para compilar."
    exit 0
fi

{
    echo "###############################################################################"
    echo "# INFORME DE BUILD — AirPlay Receiver Ultimate"
    echo "# Generado por tools/mac/build_apk.sh"
    echo "# Fecha: $NOW"
    echo "# Raíz: $ROOT_DIR"
    echo "# JAVA_HOME: $JAVA_HOME"
    echo "# Java: $java_version"
    echo "# Gradle: $gradle_version ($GRADLE_BIN)"
    echo "# ANDROID_HOME: $ANDROID_HOME"
    echo "# Tareas: $TARGETS"
    echo "###############################################################################"
} > "$OUT_FILE"

cd "$ROOT_DIR"

# Limpieza de artefactos previos para que el SHA-256 corresponda a este build.
rm -f app/build/outputs/apk/debug/*.apk app/build/outputs/apk/release/*.apk 2>/dev/null || true

build_failed=0
for target in $TARGETS; do
    echo
    echo "==> Gradle :$target"
    {
        echo
        echo "===== GRADLE $target ====="
        echo "\$ $GRADLE_BIN $target --console=plain"
    } >> "$OUT_FILE"
    if "$GRADLE_BIN" "$target" --console=plain >> "$OUT_FILE" 2>&1; then
        echo "   OK: $target"
        echo "RESULTADO: OK" >> "$OUT_FILE"
    else
        echo "   FALLÓ: $target (ver $OUT_FILE)" >&2
        echo "RESULTADO: FALLÓ" >> "$OUT_FILE"
        build_failed=1
    fi
done

# Inventario + hashes de los APK generados.
{
    echo
    echo "===== ARTEFACTOS ====="
} >> "$OUT_FILE"
found_any=0
for apk in \
    "$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk" \
    "$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"; do
    if [[ -f "$apk" ]]; then
        found_any=1
        size_bytes="$(wc -c < "$apk" | tr -d ' ')"
        sha256="$(shasum -a 256 "$apk" | awk '{print $1}')"
        mtime="$(date -r "$apk" '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null || echo '?')"
        {
            echo
            echo "APK: ${apk#"$ROOT_DIR"/}"
            echo "  tamaño: $size_bytes bytes"
            echo "  mtime:  $mtime"
            echo "  sha256: $sha256"
        } >> "$OUT_FILE"
        printf 'APK %-40s %10s bytes  sha256=%s\n' "${apk#"$ROOT_DIR"/}" "$size_bytes" "$sha256"
    fi
done
if (( found_any == 0 )); then
    echo "AVISO: no se encontró ningún APK; revisa $OUT_FILE" >&2
    echo "RESULTADO GLOBAL: SIN ARTEFACTOS" >> "$OUT_FILE"
fi

{
    echo
    echo "===== RESULTADO GLOBAL ====="
    if (( build_failed == 0 && found_any == 1 )); then
        echo "OK: todos los targets compilaron y los APK se generaron."
    else
        echo "CON ERRORES: revisa el log completo de Gradle más arriba."
    fi
} >> "$OUT_FILE"

if (( build_failed != 0 )); then
    echo "Build con errores. Informe: $OUT_FILE" >&2
    exit 1
fi

echo
echo "Build completado. Informe: $OUT_FILE"
