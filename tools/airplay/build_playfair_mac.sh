#!/usr/bin/env bash
#
# build_playfair_mac.sh — compila la librería FairPlay v3 "playfair" vendorizada
# (third_party/playfair) como dylib nativa de macOS para poder invocarla desde
# Python (tools/airplay/test_sender.py) mediante ctypes.
#
# ¿Por qué hace falta?
#   El emisor sintético de pruebas genera un ekey de 72 bytes y necesita calcular
#   localmente la MISMA clave AES de 16 bytes que el receptor obtendrá al descifrar
#   ese ekey con playfair_decrypt(keymsg_164, ekey_72). Compilando aquí la misma
#   implementación C que usa el receptor (vía JNI en :protocol), el emisor puede
#   conocer de antemano la clave de sesión y así construir/cifrar el vídeo igual
#   que lo haría un emisor Apple real. No se implementa DRM ni se descifra
#   contenido protegido: sólo se "desenvuelve" la clave AES que el propio emisor
#   elige y transmite (ver third_party/playfair/README.md).
#
# Salida:
#   tools/airplay/libplayfair.dylib
#
# Uso:
#   bash tools/airplay/build_playfair_mac.sh          # compila y verifica
#   bash tools/airplay/build_playfair_mac.sh --check  # solo verifica un artefacto ya existente
#
# Requisitos: macOS con Xcode Command Line Tools (clang, nm). No instala nada.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"
PLAYFAIR_SRC="${ROOT_DIR}/third_party/playfair"
OUT_DYLIB="${SCRIPT_DIR}/libplayfair.dylib"
CHECK_ONLY=0

if [[ "${1:-}" == "--check" ]]; then
  CHECK_ONLY=1
  shift
fi

if [[ "$#" -gt 0 ]]; then
  echo "ERROR: argumentos no reconocidos: $*" >&2
  echo "Uso: $0 [--check]" >&2
  exit 2
fi

log()  { printf '[build_playfair] %s\n' "$*"; }
fail() { printf '[build_playfair] ERROR: %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- comprobaciones
[[ -d "${PLAYFAIR_SRC}" ]] || fail "no existe ${PLAYFAIR_SRC}"
command -v clang >/dev/null 2>&1 || fail "clang no está en PATH (instala Xcode Command Line Tools: xcode-select --install)"
command -v nm   >/dev/null 2>&1 || fail "nm no está en PATH (Xcode Command Line Tools)"

SOURCES=(
  "${PLAYFAIR_SRC}/playfair.c"
  "${PLAYFAIR_SRC}/omg_hax.c"
  "${PLAYFAIR_SRC}/hand_garble.c"
  "${PLAYFAIR_SRC}/modified_md5.c"
  "${PLAYFAIR_SRC}/sap_hash.c"
)
for src in "${SOURCES[@]}"; do
  [[ -f "${src}" ]] || fail "falta el fuente ${src}"
done

# La implementación vendorizada contiene mucho ruido de compilación (código
# reverse-engineered); se mantienen los mismos flags que usa el CMake del APK
# (:protocol/src/main/cpp/CMakeLists.txt) para no convertirlo en un error.
CC="${CC:-clang}"
ARCH_FLAG=()
case "$(uname -m)" in
  arm64)  ARCH_FLAG=(-arch arm64) ;;
  x86_64) ARCH_FLAG=(-arch x86_64) ;;
esac

if [[ "${CHECK_ONLY}" -eq 0 ]]; then
  tmp_out="$(mktemp "/tmp/libplayfair.XXXXXX.dylib")"
  trap 'rm -f "${tmp_out}"' EXIT

  log "compilando ${#SOURCES[@]} fuentes de ${PLAYFAIR_SRC} -> ${OUT_DYLIB}"
  # shellcheck disable=SC2086  # ARCH_FLAG puede ir vacío (arquitecturas no Apple)
  "${CC}" -dynamiclib -fPIC -O2 -std=c11 "${ARCH_FLAG[@]}" \
    -Wno-unused-variable -Wno-unused-function -Wno-int-conversion \
    -Wno-incompatible-pointer-types -Wno-pointer-sign -Wno-parentheses \
    -Wno-shift-count-overflow -Wno-unknown-warning-option \
    -I "${PLAYFAIR_SRC}" \
    -o "${tmp_out}" "${SOURCES[@]}"

  mkdir -p "${SCRIPT_DIR}"
  mv -f "${tmp_out}" "${OUT_DYLIB}"
  trap - EXIT
  chmod 755 "${OUT_DYLIB}"
fi

[[ -f "${OUT_DYLIB}" ]] || fail "no existe ${OUT_DYLIB}; ejecuta sin --check para compilarlo"

# ---------------------------------------------------------------- verificación
log "verificando el símbolo playfair_decrypt con nm"
NM_OUT="$(nm -g "${OUT_DYLIB}" 2>/dev/null || true)"
if ! grep -Eq '(^|[[:space:]])[TtS] _playfair_decrypt$' <<<"${NM_OUT}"; then
  echo "--- nm -g ${OUT_DYLIB} (filtrado) ---" >&2
  grep -i playfair <<<"${NM_OUT}" >&2 || true
  fail "el dylib no exporta el símbolo playfair_decrypt"
fi

# Comprobación funcional rápida: dos llamadas con la misma entrada deben dar el
# mismo resultado de 16 bytes y un ekey distinto debe cambiar la salida. Esto
# sólo verifica que la librería está operativa, no valida la máquina FairPlay
# (el contraste real es el receptor: imprime en logcat la clave que él deriva).
if command -v python3 >/dev/null 2>&1; then
  log "smoke test ctypes de playfair_decrypt"
  python3 - "${OUT_DYLIB}" <<'PY'
import ctypes, sys

path = sys.argv[1]
lib = ctypes.CDLL(path)
fn = lib.playfair_decrypt
fn.restype = None

def decrypt(keymsg: bytes, ekey: bytes) -> bytes:
    assert len(keymsg) == 164 and len(ekey) == 72
    m = (ctypes.c_ubyte * 164).from_buffer_copy(keymsg)
    c = (ctypes.c_ubyte * 72).from_buffer_copy(ekey)
    out = (ctypes.c_ubyte * 16)()
    fn(m, c, out)
    return bytes(out)

# Cabecera v3 observada (FPLY 03 01 04 00 00 00 00 14) + relleno determinista.
keymsg = bytes([0x46, 0x50, 0x4C, 0x59, 0x03, 0x01, 0x04, 0x00, 0x00, 0x00, 0x00, 0x14])
keymsg += bytes((i * 7 + 3) & 0xFF for i in range(164 - len(keymsg)))
ekey = bytes((i * 11 + 5) & 0xFF for i in range(72))
a = decrypt(keymsg, ekey)
b = decrypt(keymsg, ekey)
assert len(a) == 16, a
assert a == b, (a.hex(), b.hex())
ekey2 = bytearray(ekey)
ekey2[20] ^= 0x01  # chunk1 = ekey[16:32] participa en el descifrado
assert decrypt(keymsg, bytes(ekey2)) != a
print("[build_playfair] smoke test OK: playfair_decrypt -> %s (determinista)" % a.hex())
PY
else
  log "python3 no disponible; se omite el smoke test funcional (sólo nm)"
fi

log "OK: ${OUT_DYLIB}"
log "  $(file -b "${OUT_DYLIB}" 2>/dev/null || true)"
log "  $(grep -E '(^|[[:space:]])[TtS] _playfair_decrypt$' <<<"${NM_OUT}" | head -1)"
log "siguiente paso: python3 tools/airplay/test_sender.py --selftest"
