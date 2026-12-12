#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
test_sender.py — Emisor AirPlay 1 sintético para validar el receptor de referencia.

Este script implementa el lado EMISOR del protocolo AirPlay 1 / screen mirroring tal y
como lo implementa el receptor Kotlin de este repositorio (ver
docs/PROTOCOL_SPEC_INTERNAL.md y los fuentes de :protocol). Sirve para probar el pipeline
completo del receptor sin depender del menú "Duplicar pantalla" de macOS:

  1. GET  /info                        (capacidades del receptor; informativo)
  2. POST /pair-setup                  (32 B -> 32 B Ed25519 pub del receptor)
  3. POST /pair-verify  paso 1         (68 B -> 96 B: X25519 pub + firma cifrada del receptor)
     POST /pair-verify  paso 2         (68 B -> 200: firma del emisor cifrada)
  4. POST /fp-setup    16 B            ( -> 142 B; tablas FairPlay v3)
     POST /fp-setup    164 B keymsg    ( -> 32 B; el receptor guarda el keymsg)
  5. SETUP (método RTSP "SETUP rtsp://<receptor>/<id>", bplist con ekey/eiv/streams)
     -> dataPort del vídeo + timingPort. (Los receptores antiguos que enrutaban por ruta
     se cubren con fallback a "POST /setup"; ver --legacy-http-setup.)
  6. RECORD (método RTSP; fallback a POST /record)
  7. Conexión TCP al dataPort y envío en tiempo real de:
        - paquete de formato 0x01 (SPS/PPS H.264 sin cifrar)
        - paquetes 0x00 con access units H.264 en AVCC cifrados con AES-128-CTR continuo
  8. TEARDOWN (método RTSP; además POST /teardown como compatibilidad)

La clave AES de 16 B se calcula localmente con la MISMA librería C de FairPlay v3 que
usa el receptor (third_party/playfair -> tools/airplay/libplayfair.dylib, cargada por
ctypes). Así el emisor conoce de antemano la clave que el receptor derivará y puede
cifrar el vídeo exactamente igual que un emisor Apple real (no hay DRM implicado: sólo
se "desenvuelve" la clave de sesión que el propio emisor genera).

Requisitos:
  - Python 3.10+ (este proyecto usa 3.10.13).
  - `cryptography` (Ed25519, X25519, AES-CTR). Si no está, el script intenta
    `pip3 install --user cryptography` y avisa; sin ella no puede ejecutar la prueba real
    (el --selftest de AES/packetizer sí funciona porque usa una implementación AES pura).
  - ffmpeg con libx264 (por defecto /opt/homebrew/bin/ffmpeg) para generar el H.264.
  - tools/airplay/libplayfair.dylib (generado por tools/airplay/build_playfair_mac.sh).

Uso rápido:
  bash tools/airplay/build_playfair_mac.sh
  python3 tools/airplay/test_sender.py --selftest
  python3 tools/airplay/test_sender.py --host <tv-ip> --port 7000
  bash tools/airplay/run_receiver_test.sh          # orquesta adb + prueba real + logcat

Código de salida: 0 = todo OK; 1 = fallo en algún paso (se indica cuál y por qué).

Protocolo de cabecera de 128 bytes del canal TCP de vídeo (little-endian, verificado
empíricamente con macOS 27 real y con UxPlay `byteutils_get_int/get_long/get_float`,
que usan `memcpy` sobre CPUs little-endian; ver --endian):
  [0..4)   payloadSize = uint32 LITTLE-ENDIAN
  [4]      tipo de payload (0x00 vídeo cifrado, 0x01 SPS/PPS sin cifrar)
  [5]      0x10 en el primer paquete de un IDR (informativo)
  [6]      0x16 SPS/PPS H.264 normal / 0x00 en vídeo
  [7]      0x01 SPS/PPS / 0x00 en vídeo
  [8..16)  timestamp NTP Q32.32 = uint64 LITTLE-ENDIAN
  [16..64) geometría como float32 LITTLE-ENDIAN en 16/20 (origen), 40/44 (origen
           duplicado), 48/52 (offset) y 56/60 (destino)
  [64..128) ceros
ATENCIÓN a la mezcla de endianness del protocolo: en el payload 0x00 las longitudes de
NAL AVCC (4 B) son BIG-ENDIAN y en el paquete 0x01 los tamaños de SPS/PPS (payload[6..8)
y payload[sps_size+9..+11)) también son BIG-ENDIAN. El payload 0x00 se cifra con
AES-128-CTR usando un keystream CONTINUO entre paquetes (el contador de 128 bits no se
reinicia).
"""

from __future__ import annotations

import argparse
import ctypes
import dataclasses
import hashlib
import importlib
import os
import plistlib
import random
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import traceback
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

# --------------------------------------------------------------------------- constantes

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
WORKSPACE_DIR = os.path.dirname(os.path.dirname(SCRIPT_DIR))
PLAYFAIR_DYLIB = os.path.join(SCRIPT_DIR, "libplayfair.dylib")
PLAYFAIR_SOURCES = os.path.join(WORKSPACE_DIR, "third_party", "playfair")

DEFAULT_HOST = os.environ.get("AIRPLAY_HOST", "127.0.0.1")
DEFAULT_PORT = 7000
DEFAULT_FFMPEG = "/opt/homebrew/bin/ffmpeg"
FONT_CANDIDATES = (
    "/System/Library/Fonts/Supplemental/Arial.ttf",
    "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
    "/System/Library/Fonts/Helvetica.ttc",
)

HEADER_SIZE = 128
MAX_PAYLOAD = 8 * 1024 * 1024
NTP_EPOCH_OFFSET = 2208988800  # segundos entre 1900-01-01 y 1970-01-01
UINT64_MASK = (1 << 64) - 1
MASK128 = (1 << 128) - 1

# Cabecera FairPlay v3 (12 B): FPLY 03 01 04 00 00 00 00 14
FP_HEADER = bytes((0x46, 0x50, 0x4C, 0x59, 0x03, 0x01, 0x04, 0x00, 0x00, 0x00, 0x00, 0x14))
# Petición de setup FairPlay v3 de 16 B: cabecera + selector/modo (mode = byte [14] = 0)
FP_SETUP_REQUEST = FP_HEADER + b"\x00\x00\x00\x00"

PAIR_VERIFY_SALT_KEY = b"Pair-Verify-AES-Key"
PAIR_VERIFY_SALT_IV = b"Pair-Verify-AES-IV"

# Tipos de NAL H.264
NAL_SLICE_NON_IDR = 1
NAL_SLICE_IDR = 5
NAL_SEI = 6
NAL_SPS = 7
NAL_PPS = 8
NAL_AUD = 9

USER_AGENT = "AirPlay/220.68 (AirPlay-Test-Sender)"
TAG = "[test_sender]"


# --------------------------------------------------------------------------- logging


class Log:
    """Logger con salida por stdout y fichero, timestamps y helpers de diagnóstico."""

    def __init__(self, verbose: bool = False, logfile: Optional[str] = None) -> None:
        self.verbose = verbose
        self.logfile = logfile
        self._fh = None
        if logfile:
            try:
                os.makedirs(os.path.dirname(logfile) or ".", exist_ok=True)
                self._fh = open(logfile, "w", encoding="utf-8")
            except OSError as exc:  # pragma: no cover - sólo diagnóstico
                print(f"{TAG} WARN no se pudo abrir el log {logfile}: {exc}")
                self._fh = None

    def _emit(self, level: str, message: str) -> None:
        now = time.time()
        stamp = time.strftime("%H:%M:%S", time.localtime(now)) + f".{int(now * 1000) % 1000:03d}"
        line = f"{stamp} {level:<5} {message}"
        print(line, flush=True)
        if self._fh is not None:
            self._fh.write(line + "\n")
            self._fh.flush()

    def debug(self, message: str) -> None:
        if self.verbose:
            self._emit("DEBUG", message)

    def info(self, message: str) -> None:
        self._emit("INFO", message)

    def warn(self, message: str) -> None:
        self._emit("WARN", message)

    def error(self, message: str) -> None:
        self._emit("ERROR", message)

    def stage(self, message: str) -> None:
        self._emit(">>>", message)

    def hexdump(self, label: str, data: bytes, maxlen: int = 48) -> None:
        if not data:
            self.debug(f"{label}: <vacío>")
            return
        shown = data[:maxlen]
        suffix = "" if len(data) <= maxlen else f" ... (+{len(data) - maxlen} B)"
        self.debug(f"{label} [{len(data)}B] {shown.hex()}{suffix}")

    def close(self) -> None:
        if self._fh is not None:
            try:
                self._fh.close()
            finally:
                self._fh = None


# --------------------------------------------------------------------------- errores


class StageError(RuntimeError):
    """Error asociado a un paso concreto del protocolo (se reporta con su nombre)."""

    def __init__(self, stage: str, message: str) -> None:
        super().__init__(message)
        self.stage = stage


class CryptoUnavailable(RuntimeError):
    """`cryptography` no está disponible y no se pudo instalar."""


# --------------------------------------------------------------------------- AES-128 puro
#
# Implementación AES-128 (FIPS-197) pura en Python. Se usa como DESCIFRADOR DE REFERENCIA
# en --selftest (independiente de `cryptography`/OpenSSL) y como fallback lento cuando
# `cryptography` no está instalada. No es el camino rápido de la prueba real.

_SBOX = bytes((
    0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
    0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
    0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
    0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
    0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
    0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
    0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
    0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
    0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
    0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
    0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
    0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
    0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
    0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
    0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
    0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
))


def _xtime(value: int) -> int:
    value <<= 1
    if value & 0x100:
        value ^= 0x11B
    return value & 0xFF


def _aes128_expand_key(key: bytes) -> List[List[int]]:
    if len(key) != 16:
        raise ValueError("AES-128: la clave debe tener 16 bytes")
    words: List[List[int]] = [list(key[i:i + 4]) for i in range(0, 16, 4)]
    rcon = 1
    for index in range(4, 44):
        temp = list(words[index - 1])
        if index % 4 == 0:
            temp = temp[1:] + temp[:1]
            temp = [_SBOX[b] for b in temp]
            temp[0] ^= rcon
            rcon = _xtime(rcon)
        words.append([words[index - 4][j] ^ temp[j] for j in range(4)])
    return words


def _aes128_encrypt_block(block: bytes, schedule: List[List[int]]) -> bytes:
    """Cifra un bloque de 16 B (FIPS-197 §5.1)."""
    if len(block) != 16:
        raise ValueError("AES-128: el bloque debe tener 16 bytes")
    # Estado column-major: s[r][c] = block[r + 4*c]
    state = [[block[r + 4 * c] for c in range(4)] for r in range(4)]

    def add_round_key(rnd: int) -> None:
        for c in range(4):
            word = schedule[rnd * 4 + c]
            for r in range(4):
                state[r][c] ^= word[r]

    add_round_key(0)
    for rnd in range(1, 11):
        # SubBytes + ShiftRows (fila r desplazada r posiciones a la izquierda)
        state = [[_SBOX[state[r][(c + r) % 4]] for c in range(4)] for r in range(4)]
        if rnd != 10:
            # MixColumns
            for c in range(4):
                a0, a1, a2, a3 = (state[r][c] for r in range(4))
                state[0][c] = _xtime(a0) ^ (_xtime(a1) ^ a1) ^ a2 ^ a3
                state[1][c] = a0 ^ _xtime(a1) ^ (_xtime(a2) ^ a2) ^ a3
                state[2][c] = a0 ^ a1 ^ _xtime(a2) ^ (_xtime(a3) ^ a3)
                state[3][c] = (_xtime(a0) ^ a0) ^ a1 ^ a2 ^ _xtime(a3)
        add_round_key(rnd)
    return bytes(state[r][c] for c in range(4) for r in range(4))


class PureAesCtrStream:
    """AES-128-CTR de referencia con contador 128-bit big-endian y keystream continuo.

    Mantiene el estado entre llamadas a `crypt()` (bloques parciales inclusive), por lo
    que replicar exactamente el modelo del receptor: un único keystream para todo el
    stream de vídeo, sin reinicio por paquete.
    """

    def __init__(self, key: bytes, iv: bytes) -> None:
        if len(key) != 16 or len(iv) != 16:
            raise ValueError("AES-128-CTR: clave e IV deben tener 16 bytes")
        self._schedule = _aes128_expand_key(key)
        self._counter = int.from_bytes(iv, "big")
        self._keystream = b""

    def crypt(self, data: bytes) -> bytes:
        if not data:
            return b""
        out = bytearray()
        offset = 0
        while offset < len(data):
            if not self._keystream:
                counter_block = (self._counter & MASK128).to_bytes(16, "big")
                self._keystream = _aes128_encrypt_block(counter_block, self._schedule)
                self._counter = (self._counter + 1) & MASK128
            take = min(len(self._keystream), len(data) - offset)
            out.extend(a ^ b for a, b in zip(data[offset:offset + take], self._keystream[:take]))
            self._keystream = self._keystream[take:]
            offset += take
        return bytes(out)


def pure_aes_ctr(key: bytes, iv: bytes, data: bytes, keystream_offset: int = 0) -> bytes:
    """AES-128-CTR de referencia (una sola pasada, con offset de keystream opcional)."""
    stream = PureAesCtrStream(key, iv)
    if keystream_offset:
        stream.crypt(b"\x00" * keystream_offset)
    return stream.crypt(data)


# --------------------------------------------------------------------------- capa crypto


@dataclasses.dataclass
class _CryptographyLib:
    """Subconjunto de `cryptography` que usa el emisor (importado una sola vez)."""

    version: str
    Ed25519PrivateKey: Any
    Ed25519PublicKey: Any
    X25519PrivateKey: Any
    X25519PublicKey: Any
    Encoding: Any
    PrivateFormat: Any
    PublicFormat: Any
    NoEncryption: Any
    Cipher: Any
    AES: Any
    CTR: Any
    InvalidSignature: Any


class _CryptographyAesCtrStream:
    """AES-128-CTR continuo usando `cryptography` (OpenSSL EVP_aes_128_ctr)."""

    def __init__(self, lib: _CryptographyLib, key: bytes, iv: bytes) -> None:
        self._encryptor = lib.Cipher(lib.AES(key), lib.CTR(iv)).encryptor()

    def crypt(self, data: bytes) -> bytes:
        if not data:
            return b""
        return self._encryptor.update(data)


class Crypto:
    """Fachada de criptografía del emisor.

    Usa `cryptography` cuando está disponible (camino normal) y una implementación AES
    pura como fallback para AES-CTR. Ed25519/X25519 requieren `cryptography`.
    """

    def __init__(self, log: Log, auto_install: bool = True) -> None:
        self.log = log
        self.lib: Optional[_CryptographyLib] = self._import_cryptography()
        if self.lib is None and auto_install:
            self.log.warn(
                "`cryptography` no está instalada; intentando "
                "`python3 -m pip install --user cryptography` (necesaria para Ed25519/X25519)"
            )
            self._try_install()
            self.lib = self._import_cryptography()
        if self.lib is None:
            self.log.warn(
                "`cryptography` sigue sin estar disponible: Ed25519/X25519 no se podrán usar. "
                "Instálala con: pip3 install --user cryptography"
            )
        else:
            self.log.debug(f"cryptography {self.lib.version} disponible")

    @staticmethod
    def _import_cryptography() -> Optional[_CryptographyLib]:
        try:
            from cryptography import __version__ as cryptography_version
            from cryptography.exceptions import InvalidSignature
            from cryptography.hazmat.primitives import serialization
            from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
            from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

            return _CryptographyLib(
                version=getattr(cryptography_version, "__str__", lambda: "?")(),
                Ed25519PrivateKey=ed25519.Ed25519PrivateKey,
                Ed25519PublicKey=ed25519.Ed25519PublicKey,
                X25519PrivateKey=x25519.X25519PrivateKey,
                X25519PublicKey=x25519.X25519PublicKey,
                Encoding=serialization.Encoding,
                PrivateFormat=serialization.PrivateFormat,
                PublicFormat=serialization.PublicFormat,
                NoEncryption=serialization.NoEncryption,
                Cipher=Cipher,
                AES=algorithms.AES,
                CTR=modes.CTR,
                InvalidSignature=InvalidSignature,
            )
        except Exception:  # pragma: no cover - depende del entorno
            return None

    def _try_install(self) -> None:
        commands = [
            [sys.executable, "-m", "pip", "install", "--user", "cryptography"],
            ["pip3", "install", "--user", "cryptography"],
        ]
        for command in commands:
            try:
                self.log.info("ejecutando: " + " ".join(command))
                completed = subprocess.run(command, capture_output=True, text=True, timeout=180)
                if completed.returncode == 0:
                    importlib.invalidate_caches()
                    return
                self.log.warn(f"falló `{' '.join(command)}`: {completed.stderr.strip()[-300:]}")
            except Exception as exc:
                self.log.warn(f"no se pudo ejecutar `{' '.join(command)}`: {exc}")
        self.log.warn("instalación automática fallida; usa: pip3 install --user cryptography")

    @property
    def has_curves(self) -> bool:
        return self.lib is not None

    def require_curves(self) -> None:
        if self.lib is None:
            raise CryptoUnavailable(
                "Ed25519/X25519 requieren el paquete `cryptography`. "
                "Instálalo con: pip3 install --user cryptography"
            )

    # ---- primitivas comunes

    def sha512(self, *chunks: bytes) -> bytes:
        digest = hashlib.sha512()
        for chunk in chunks:
            digest.update(chunk)
        return digest.digest()

    def random_bytes(self, count: int) -> bytes:
        return os.urandom(count)

    def aes_ctr_stream(self, key: bytes, iv: bytes) -> Any:
        if self.lib is not None:
            return _CryptographyAesCtrStream(self.lib, key, iv)
        return PureAesCtrStream(key, iv)

    def aes_ctr(self, key: bytes, iv: bytes, data: bytes, keystream_offset: int = 0) -> bytes:
        stream = self.aes_ctr_stream(key, iv)
        if keystream_offset:
            stream.crypt(b"\x00" * keystream_offset)
        return stream.crypt(data)

    # ---- Ed25519

    def ed25519_keypair(self) -> Tuple[bytes, bytes]:
        """Devuelve (seed privada de 32 B, clave pública de 32 B)."""
        self.require_curves()
        assert self.lib is not None
        private_key = self.lib.Ed25519PrivateKey.generate()
        seed = private_key.private_bytes(
            self.lib.Encoding.Raw,
            self.lib.PrivateFormat.Raw,
            self.lib.NoEncryption(),
        )
        public_key = private_key.public_key().public_bytes(
            self.lib.Encoding.Raw, self.lib.PublicFormat.Raw
        )
        return seed, public_key

    def ed25519_public_from_seed(self, seed: bytes) -> bytes:
        self.require_curves()
        assert self.lib is not None
        private_key = self.lib.Ed25519PrivateKey.from_private_bytes(seed)
        return private_key.public_key().public_bytes(
            self.lib.Encoding.Raw, self.lib.PublicFormat.Raw
        )

    def ed25519_sign(self, seed: bytes, message: bytes) -> bytes:
        self.require_curves()
        assert self.lib is not None
        return self.lib.Ed25519PrivateKey.from_private_bytes(seed).sign(message)

    def ed25519_verify(self, public_key: bytes, signature: bytes, message: bytes) -> bool:
        self.require_curves()
        assert self.lib is not None
        try:
            self.lib.Ed25519PublicKey.from_public_bytes(public_key).verify(signature, message)
            return True
        except self.lib.InvalidSignature:
            return False
        except Exception:
            return False

    # ---- X25519

    def x25519_keypair(self) -> Tuple[bytes, bytes]:
        """Devuelve (clave privada de 32 B, clave pública de 32 B)."""
        self.require_curves()
        assert self.lib is not None
        private_key = self.lib.X25519PrivateKey.generate()
        private_bytes = private_key.private_bytes(
            self.lib.Encoding.Raw,
            self.lib.PrivateFormat.Raw,
            self.lib.NoEncryption(),
        )
        public_bytes = private_key.public_key().public_bytes(
            self.lib.Encoding.Raw, self.lib.PublicFormat.Raw
        )
        return private_bytes, public_bytes

    def x25519_public_from_private(self, private_key: bytes) -> bytes:
        self.require_curves()
        assert self.lib is not None
        return self.lib.X25519PrivateKey.from_private_bytes(private_key).public_key().public_bytes(
            self.lib.Encoding.Raw, self.lib.PublicFormat.Raw
        )

    def x25519_shared(self, private_key: bytes, peer_public_key: bytes) -> bytes:
        self.require_curves()
        assert self.lib is not None
        private = self.lib.X25519PrivateKey.from_private_bytes(private_key)
        peer = self.lib.X25519PublicKey.from_public_bytes(peer_public_key)
        return private.exchange(peer)


# --------------------------------------------------------------------------- FairPlay v3


class PlayfairLibrary:
    """Carga libplayfair.dylib por ctypes y ejecuta playfair_decrypt(keymsg, ekey)."""

    def __init__(self, path: str, log: Log) -> None:
        self.path = path
        self.log = log
        self._fn: Optional[Callable[..., Any]] = None
        self._error: Optional[str] = None

    @property
    def available(self) -> bool:
        return self._load() is not None

    @property
    def error(self) -> Optional[str]:
        self._load()
        return self._error

    def _load(self) -> Optional[Callable[..., Any]]:
        if self._fn is not None:
            return self._fn
        if self._error is not None:
            return None
        if not os.path.isfile(self.path):
            self._error = (
                f"no existe {self.path}; ejecuta `bash tools/airplay/build_playfair_mac.sh`"
            )
            return None
        try:
            library = ctypes.CDLL(self.path)
            function = library.playfair_decrypt
            function.restype = None
            function.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
            self._fn = function
            self.log.debug(f"cargada {self.path} (playfair_decrypt listo)")
            return function
        except Exception as exc:  # pragma: no cover - depende del binario
            self._error = f"no se pudo cargar {self.path}: {exc}"
            return None

    def decrypt(self, key_message: bytes, encrypted_key: bytes) -> bytes:
        """Devuelve la clave AES de 16 B que el receptor derivará de ese ekey."""
        function = self._load()
        if function is None:
            raise StageError("playfair", f"librería FairPlay no disponible: {self._error}")
        if len(key_message) != 164:
            raise ValueError("playfair_decrypt: keymsg debe tener 164 bytes")
        if len(encrypted_key) != 72:
            raise ValueError("playfair_decrypt: ekey debe tener 72 bytes")
        message_buffer = (ctypes.c_ubyte * 164).from_buffer_copy(key_message)
        key_buffer = (ctypes.c_ubyte * 72).from_buffer_copy(encrypted_key)
        output_buffer = (ctypes.c_ubyte * 16)()
        function(message_buffer, key_buffer, output_buffer)
        return bytes(output_buffer)


# --------------------------------------------------------------------------- plist helpers


def build_fp_key_message(crypto: Crypto, log: Log) -> bytes:
    """Construye el keymsg de 164 B de la segunda llamada a /fp-setup.

    El receptor sólo valida `keymsg[4] == 0x03` y `keymsg[12] < 4`, guarda los 164 B y
    responde `FP_HEADER + keymsg[144:164]`. Los bytes aleatorios son válidos: la clave
    FairPlay se deriva de forma determinista de (keymsg, ekey) y ambos lados usan la
    misma implementación C.
    """
    key_message = bytearray(FP_HEADER + b"\x00\x00\x00\x00" + crypto.random_bytes(148))
    assert len(key_message) == 164
    key_message[12] = 0  # mode (< 4 en el receptor)
    log.hexdump("fp-setup keymsg (164 B, primeros 48)", bytes(key_message))
    return bytes(key_message)


@dataclasses.dataclass
class PairVerifyStepOne:
    client_ecdh_private: bytes
    client_ecdh_public: bytes
    client_ed25519_seed: bytes
    client_ed25519_public: bytes
    receiver_ecdh_public: bytes
    receiver_ed25519_public: bytes
    shared_secret: bytes
    aes_key: bytes
    aes_iv: bytes


def derive_pair_verify_key_iv(crypto: Crypto, shared_secret: bytes) -> Tuple[bytes, bytes]:
    """key/iv de pair-verify: SHA-512(salt || ecdh_secret)[:16]."""
    key = crypto.sha512(PAIR_VERIFY_SALT_KEY, shared_secret)[:16]
    iv = crypto.sha512(PAIR_VERIFY_SALT_IV, shared_secret)[:16]
    return key, iv


def derive_audio_key(crypto: Crypto, fairplay_key: bytes, ecdh_secret: Optional[bytes]) -> bytes:
    """Clave AES de audio/vídeo: SHA-512(fairplay_key || ecdh_secret)[:16], o la FairPlay directa."""
    if ecdh_secret is None:
        return bytes(fairplay_key[:16])
    return crypto.sha512(bytes(fairplay_key[:16]), ecdh_secret)[:16]


def format_uint64(value: int) -> str:
    """Representación decimal sin signo de un uint64 (equivalente a Long.toUnsignedString)."""
    return str(value & UINT64_MASK)


def derive_video_key_iv(crypto: Crypto, audio_key: bytes, stream_connection_id: int) -> Tuple[bytes, bytes]:
    """Claves de vídeo: SHA-512("AirPlayStreamKey|IV" + id_decimal || audio_key)[:16]."""
    identifier = format_uint64(stream_connection_id)
    key = crypto.sha512(("AirPlayStreamKey" + identifier).encode("ascii"), bytes(audio_key[:16]))[:16]
    iv = crypto.sha512(("AirPlayStreamIV" + identifier).encode("ascii"), bytes(audio_key[:16]))[:16]
    return key, iv


def build_setup_plist(
    ekey: bytes,
    eiv: bytes,
    stream_connection_id: int,
    device_id: str,
    model: str,
    name: str,
) -> bytes:
    """Cuerpo bplist de SETUP (mismas claves que procesa el receptor Kotlin)."""
    request: Dict[str, Any] = {
        "ekey": ekey,
        "eiv": eiv,
        "deviceID": device_id,
        "model": model,
        "name": name,
        "timingProtocol": "NTP",
        "streams": [
            {"type": 110, "streamConnectionID": int(stream_connection_id)},
            {
                "type": 96,
                "controlPort": 0,
                "ct": 0,
                "spf": 352,
                "audioFormat": 0x100,
                "usingScreen": True,
            },
        ],
    }
    return plistlib.dumps(request, fmt=plistlib.FMT_BINARY)


def build_record_plist() -> bytes:
    """RECORD acepta un plist vacío (el receptor no lee el cuerpo)."""
    return plistlib.dumps({}, fmt=plistlib.FMT_BINARY)


def parse_info_plist(body: bytes, log: Log) -> Optional[Dict[str, Any]]:
    try:
        parsed = plistlib.loads(body)
    except Exception as exc:
        log.warn(f"GET /info: respuesta no es un plist válido ({exc}); {len(body)} B")
        return None
    if not isinstance(parsed, dict):
        log.warn("GET /info: la respuesta no es un diccionario")
        return None
    summary_keys = ("deviceID", "model", "name", "srcvers", "model", "protocolVersion")
    summary = {key: parsed.get(key) for key in summary_keys if key in parsed}
    features = parsed.get("features")
    if isinstance(features, int):
        summary["features"] = f"0x{features:X}"
    pk = parsed.get("pk")
    if isinstance(pk, bytes):
        summary["pk"] = f"{len(pk)}B"
    log.info(f"GET /info -> {summary}")
    return parsed


def parse_setup_response(body: bytes) -> Dict[str, Any]:
    """Extrae dataPort del stream 110 y el timingPort de la respuesta bplist de SETUP."""
    try:
        response = plistlib.loads(body)
    except Exception as exc:
        raise StageError("SETUP", f"respuesta no es un bplist válido: {exc}") from exc
    if not isinstance(response, dict):
        raise StageError("SETUP", "la respuesta no es un diccionario plist")
    streams = response.get("streams") or []
    video_data_port: Optional[int] = None
    audio_ports: Optional[Dict[str, int]] = None
    for stream in streams:
        if not isinstance(stream, dict):
            continue
        try:
            stream_type = int(stream.get("type", -1))
        except (TypeError, ValueError):
            continue
        if stream_type == 110:
            data_port = stream.get("dataPort")
            if data_port is not None:
                video_data_port = int(data_port)
        elif stream_type == 96:
            audio_ports = {
                "dataPort": int(stream.get("dataPort", 0)),
                "controlPort": int(stream.get("controlPort", 0)),
            }
    timing_port = response.get("timingPort")
    event_port = response.get("eventPort")
    return {
        "video_data_port": video_data_port,
        "audio_ports": audio_ports,
        "timing_port": int(timing_port) if timing_port is not None else None,
        "event_port": int(event_port) if event_port is not None else None,
        "raw": response,
    }


# --------------------------------------------------------------------------- NTP / paquetes


def ntp_now() -> int:
    """Timestamp NTP Q32.32 actual (segundos desde 1900 + fracción)."""
    seconds = time.time() + NTP_EPOCH_OFFSET
    whole = int(seconds)
    fraction = int((seconds - whole) * (1 << 32)) & 0xFFFFFFFF
    return ((whole & 0xFFFFFFFF) << 32) | fraction


def ntp_add(base: int, seconds_offset: float) -> int:
    """Suma un desplazamiento en segundos a un timestamp NTP Q32.32."""
    return (base + int(seconds_offset * (1 << 32))) & UINT64_MASK


def _endian_tag(endian: str) -> str:
    if endian not in ("be", "le"):
        raise ValueError(f"endianness no soportada: {endian}")
    return ">" if endian == "be" else "<"


def build_packet_header(
    payload_size: int,
    payload_type: int,
    ntp_timestamp: int,
    width: int,
    height: int,
    endian: str = "le",
    option6: int = 0,
    option7: int = 0,
    ntp_word_high_idr: bool = False,
) -> bytes:
    """Cabecera de 128 B del canal TCP de vídeo (offsets según el receptor Kotlin)."""
    tag = _endian_tag(endian)
    header = bytearray(HEADER_SIZE)
    header[0:4] = struct.pack(tag + "I", payload_size & 0xFFFFFFFF)
    header[4] = payload_type & 0xFF
    header[5] = 0x10 if ntp_word_high_idr else 0x00
    header[6] = option6 & 0xFF
    header[7] = option7 & 0xFF
    header[8:16] = struct.pack(tag + "Q", ntp_timestamp & UINT64_MASK)
    for offset, value in (
        (16, width), (20, height),
        (40, width), (44, height),
        (48, 0), (52, 0),
        (56, width), (60, height),
    ):
        header[offset:offset + 4] = struct.pack(tag + "f", float(value))
    return bytes(header)


def build_format_payload(sps: bytes, pps: bytes) -> bytes:
    """Payload del paquete 0x01: cabecera 6 B + SPS + nºPPS + tamaño PPS + PPS.

    Formato que parsea el receptor (`MirrorStreamReceiver.handleFormatPacket`, idéntico a
    UxPlay `raop_rtp_mirror.c` para H.264):
      [0..6)        cabecera (para HEVC [4..8) = "hvc1"; en H.264 ceros)
      [6..8)        tamaño del SPS, BE
      [8..8+sps)    SPS (NAL type 7)
      [8+sps]       número de PPS (1)
      [9+sps..11+sps) tamaño del PPS, BE
      [11+sps..)    PPS (NAL type 8)
    """
    if not sps or not pps:
        raise ValueError("SPS/PPS vacíos")
    payload = bytearray()
    payload += b"\x00\x00\x00\x00"  # [0..4)
    payload += b"\x00\x00"          # [4..6) ("hvc1" en HEVC)
    payload += struct.pack(">H", len(sps))
    payload += sps
    payload += b"\x01"              # número de PPS
    payload += struct.pack(">H", len(pps))
    payload += pps
    return bytes(payload)


def build_format_packet(
    sps: bytes,
    pps: bytes,
    ntp_timestamp: int,
    width: int,
    height: int,
    endian: str = "le",
) -> bytes:
    """Paquete 0x01 completo (cabecera 128 B + payload SIN cifrar)."""
    payload = build_format_payload(sps, pps)
    header = build_packet_header(
        len(payload), 0x01, ntp_timestamp, width, height, endian=endian,
        option6=0x16, option7=0x01,
    )
    return header + payload


def build_video_packet(
    access_unit_nals: Sequence[bytes],
    ntp_timestamp: int,
    width: int,
    height: int,
    aes_stream: Any,
    endian: str = "le",
) -> bytes:
    """Paquete 0x00 completo: AVCC (longitudes 4 B BE) cifrado con el keystream continuo."""
    plain = bytearray()
    for nal_unit in access_unit_nals:
        plain += struct.pack(">I", len(nal_unit))
        plain += nal_unit
    ciphertext = aes_stream.crypt(bytes(plain))
    is_idr = any((nal[0] & 0x1F) == NAL_SLICE_IDR for nal in access_unit_nals if nal)
    header = build_packet_header(
        len(ciphertext), 0x00, ntp_timestamp, width, height,
        endian=endian, option6=0x00, option7=0x00, ntp_word_high_idr=is_idr,
    )
    return header + ciphertext


def parse_video_packet(stream: bytes, offset: int, endian: str = "le") -> Tuple[Dict[str, Any], int]:
    """Parsea un paquete del wire (para --selftest). Devuelve (info, nuevo_offset)."""
    if offset + HEADER_SIZE > len(stream):
        raise ValueError("paquete truncado (cabecera)")
    header = stream[offset:offset + HEADER_SIZE]
    tag = _endian_tag(endian)
    payload_size = struct.unpack(tag + "I", header[0:4])[0]
    payload_type = header[4]
    ntp_timestamp = struct.unpack(tag + "Q", header[8:16])[0]
    floats = {
        name: struct.unpack(tag + "f", header[pos:pos + 4])[0]
        for name, pos in (("w0", 16), ("h0", 20), ("w1", 40), ("h1", 44), ("w", 56), ("h", 60))
    }
    start = offset + HEADER_SIZE
    end = start + payload_size
    if end > len(stream):
        raise ValueError("paquete truncado (payload)")
    return (
        {
            "payload_size": payload_size,
            "payload_type": payload_type,
            "ntp": ntp_timestamp,
            "floats": floats,
            "payload": stream[start:end],
            "header": header,
        },
        end,
    )


def parse_format_payload(payload: bytes) -> Tuple[bytes, bytes]:
    """Replica exacta del parseo de SPS/PPS del receptor (para --selftest)."""
    if len(payload) < 11:
        raise ValueError("payload de formato demasiado corto")
    sps_size = struct.unpack(">H", payload[6:8])[0]
    if sps_size <= 0 or 8 + sps_size + 3 > len(payload):
        raise ValueError(f"tamaño de SPS inválido: {sps_size}")
    sps = payload[8:8 + sps_size]
    pps_size_offset = sps_size + 9
    pps_size = struct.unpack(">H", payload[pps_size_offset:pps_size_offset + 2])[0]
    if pps_size <= 0 or sps_size + pps_size + 11 > len(payload):
        raise ValueError(f"tamaño de PPS inválido: {pps_size}")
    pps = payload[sps_size + 11:sps_size + 11 + pps_size]
    return sps, pps


# --------------------------------------------------------------------------- H.264 helpers


def nal_unit_type(nal_unit: bytes) -> int:
    return nal_unit[0] & 0x1F if nal_unit else -1


def split_annexb_stream(data: bytes) -> List[bytes]:
    """Divide un stream H.264 Annex-B en NAL units (sin start codes)."""
    nal_units: List[bytes] = []
    position = 0
    length = len(data)
    while position < length:
        start = data.find(b"\x00\x00\x01", position)
        if start < 0:
            break
        nal_start = start + 3
        next_start = data.find(b"\x00\x00\x01", nal_start)
        if next_start < 0:
            end = length
        else:
            end = next_start
            # Un start code de 4 bytes (00 00 00 01) deja el 0x00 extra al final del NAL.
            if end - 1 >= nal_start and data[end - 1] == 0x00:
                end -= 1
        if end > nal_start:
            nal_units.append(data[nal_start:end])
        position = nal_start
    return nal_units


def group_access_units(nal_units: Sequence[bytes]) -> Tuple[bytes, bytes, List[List[bytes]]]:
    """Agrupa NALs en access units; devuelve (SPS, PPS, lista de AUs).

    El SPS/PPS se envían aparte (paquete 0x01). Cada AU contiene la SEI/AUD previa y su
    NAL VCL, que es lo que un emisor Apple mete en un paquete 0x00.
    """
    sps: Optional[bytes] = None
    pps: Optional[bytes] = None
    access_units: List[List[bytes]] = []
    pending: List[bytes] = []
    for nal_unit in nal_units:
        unit_type = nal_unit_type(nal_unit)
        if unit_type == NAL_SPS:
            sps = sps or nal_unit
            continue
        if unit_type == NAL_PPS:
            pps = pps or nal_unit
            continue
        if unit_type in (1, 2, 3, 4, NAL_SLICE_IDR):
            access_units.append(pending + [nal_unit])
            pending = []
        else:
            pending.append(nal_unit)
    if sps is None or pps is None:
        raise ValueError("no se encontraron SPS (7) y PPS (8) en el stream H.264")
    if not access_units:
        raise ValueError("no se encontraron NAL VCL (access units) en el stream H.264")
    return sps, pps, access_units


def avcc_to_annexb(payload: bytes) -> bytes:
    """Convierte AVCC (longitud 4 B BE) a Annex-B; replica el receptor (--selftest)."""
    out = bytearray()
    offset = 0
    while offset < len(payload):
        if offset + 4 > len(payload):
            raise ValueError("AVCC truncado (longitud)")
        nal_length = struct.unpack(">I", payload[offset:offset + 4])[0]
        offset += 4
        if nal_length <= 0 or offset + nal_length > len(payload):
            raise ValueError(f"longitud AVCC inválida: {nal_length}")
        out += b"\x00\x00\x00\x01"
        out += payload[offset:offset + nal_length]
        offset += nal_length
    return bytes(out)


def annexb_to_nal_types(data: bytes) -> List[int]:
    return [nal_unit_type(nal) for nal in split_annexb_stream(data)]


def find_ffmpeg(explicit_path: Optional[str]) -> Optional[str]:
    candidates = []
    if explicit_path:
        candidates.append(explicit_path)
    if os.environ.get("FFMPEG"):
        candidates.append(os.environ["FFMPEG"])
    candidates.extend((DEFAULT_FFMPEG, shutil.which("ffmpeg") or ""))
    for candidate in candidates:
        if candidate and os.path.isfile(candidate) and os.access(candidate, os.X_OK):
            return candidate
    return None


def _drawtext_filter(log: Log) -> Optional[str]:
    for font_path in FONT_CANDIDATES:
        if os.path.isfile(font_path):
            escaped = font_path.replace("\\", "\\\\").replace(":", "\\:").replace("'", "\\'")
            log.debug(f"drawtext con fuente {font_path}")
            return (
                "drawtext=fontfile='" + escaped + "':text='AIRPLAY TEST FRAME %{n}':"
                "x=48:y=48:fontsize=48:fontcolor=white:box=1:boxcolor=black@0.45"
            )
    log.debug("sin fuentes de sistema: se genera el vídeo sin drawtext")
    return None


def generate_h264_video(
    ffmpeg: str,
    width: int,
    height: int,
    fps: int,
    duration: float,
    output_path: str,
    log: Log,
    x264_preset: str = "veryfast",
    drawtext: bool = True,
) -> str:
    """Genera un H.264 Annex-B de prueba con libx264 (testsrc2 + frame counter opcional)."""

    def run_ffmpeg(with_text: bool) -> subprocess.CompletedProcess:
        command = [
            ffmpeg, "-hide_banner", "-loglevel", "warning", "-nostdin", "-y",
            "-f", "lavfi",
            "-i", f"testsrc2=size={width}x{height}:rate={fps}:duration={duration}",
        ]
        text_filter = _drawtext_filter(log) if with_text and drawtext else None
        if text_filter:
            command += ["-vf", text_filter]
        command += [
            "-c:v", "libx264",
            "-preset", x264_preset,
            "-profile:v", "high",
            "-level:v", "4.0",
            "-pix_fmt", "yuv420p",
            "-g", str(fps),
            "-keyint_min", str(fps),
            "-sc_threshold", "0",
            "-bf", "0",
            "-an",
            "-f", "h264",
            output_path,
        ]
        log.debug("ffmpeg: " + " ".join(command))
        return subprocess.run(command, capture_output=True, text=True, timeout=180)

    if os.path.exists(output_path):
        os.unlink(output_path)
    completed = run_ffmpeg(with_text=True)
    if completed.returncode != 0 and drawtext:
        log.warn("ffmpeg con drawtext falló; reintentando sin drawtext")
        log.debug(f"stderr: {completed.stderr.strip()[-400:]}")
        completed = run_ffmpeg(with_text=False)
    if completed.returncode != 0:
        raise StageError(
            "video-generate",
            f"ffmpeg falló (código {completed.returncode}): {completed.stderr.strip()[-600:]}",
        )
    if not os.path.isfile(output_path) or os.path.getsize(output_path) < 1024:
        raise StageError("video-generate", f"ffmpeg no generó un H.264 válido en {output_path}")
    log.info(
        f"vídeo H.264 generado: {output_path} "
        f"({width}x{height}@{fps}, {duration}s, {os.path.getsize(output_path)} B)"
    )
    return output_path


def load_video(path: str, log: Log) -> Tuple[bytes, bytes, List[List[bytes]]]:
    """Lee un .h264, extrae SPS/PPS y agrupa las access units."""
    with open(path, "rb") as handle:
        data = handle.read()
    nal_units = split_annexb_stream(data)
    if not nal_units:
        raise StageError("video-parse", f"{path} no contiene NAL units Annex-B")
    sps, pps, access_units = group_access_units(nal_units)
    types = [nal_unit_type(nal) for nal in nal_units]
    log.info(
        f"H.264 parseado: {len(nal_units)} NALs, {len(access_units)} access units, "
        f"SPS={len(sps)}B, PPS={len(pps)}B, tipos={sorted(set(types))}"
    )
    if NAL_SLICE_IDR not in types:
        raise StageError("video-parse", "el stream H.264 no contiene ningún IDR (NAL type 5)")
    return sps, pps, access_units


# --------------------------------------------------------------------------- HTTP/RTSP


@dataclasses.dataclass
class HttpResponse:
    protocol: str
    status: int
    reason: str
    headers: Dict[str, str]
    body: bytes
    elapsed: float


class AirPlayHttpClient:
    """Cliente HTTP/1.1 + RTSP/1.0 mínimo sobre un socket TCP persistente."""

    def __init__(self, host: str, port: int, log: Log, timeout: float = 10.0) -> None:
        self.host = host
        self.port = port
        self.log = log
        self.timeout = timeout
        self.socket: Optional[socket.socket] = None
        self._reader: Optional[Any] = None
        self._cseq = 0

    def connect(self) -> None:
        self.log.info(f"conectando al canal de control {self.host}:{self.port} ...")
        self.socket = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.socket.settimeout(self.timeout)
        self.socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self._reader = self.socket.makefile("rb")
        self.log.info(
            f"conectado desde {self.socket.getsockname()[0]}:{self.socket.getsockname()[1]}"
        )

    def close(self) -> None:
        for closable in (self._reader, self.socket):
            try:
                if closable is not None:
                    closable.close()
            except OSError:
                pass
        self._reader = None
        self.socket = None

    def _read_line(self) -> bytes:
        assert self._reader is not None
        line = self._reader.readline(65536)
        if not line:
            raise ConnectionError("el receptor cerró la conexión de control")
        return line.rstrip(b"\r\n")

    def _read_response(self) -> HttpResponse:
        started = time.monotonic()
        status_line = self._read_line().decode("latin-1", errors="replace")
        parts = status_line.split(" ", 2)
        if len(parts) < 2:
            raise ConnectionError(f"línea de estado inválida: {status_line!r}")
        protocol = parts[0]
        try:
            status = int(parts[1])
        except ValueError as exc:
            raise ConnectionError(f"código de estado inválido: {status_line!r}") from exc
        reason = parts[2] if len(parts) > 2 else ""
        headers: Dict[str, str] = {}
        while True:
            line = self._read_line()
            if not line:
                break
            key, _, value = line.decode("latin-1", errors="replace").partition(":")
            if key:
                headers[key.strip().lower()] = value.strip()
        try:
            content_length = int(headers.get("content-length", "0") or 0)
        except ValueError:
            content_length = 0
        body = b""
        if content_length > 0:
            assert self._reader is not None
            body = self._reader.read(content_length)
            if len(body) != content_length:
                raise ConnectionError(
                    f"cuerpo truncado: esperados {content_length} B, recibidos {len(body)} B"
                )
        elapsed = time.monotonic() - started
        return HttpResponse(protocol, status, reason, headers, body, elapsed)

    def request(
        self,
        method: str,
        path: str,
        stage: str,
        body: bytes = b"",
        content_type: Optional[str] = None,
        extra_headers: Optional[Dict[str, str]] = None,
        expect_status: int = 200,
        allow_empty: bool = True,
    ) -> HttpResponse:
        if self.socket is None:
            raise StageError(stage, "socket de control no conectado")
        self._cseq += 1
        headers = [
            f"{method} {path} RTSP/1.0",
            f"CSeq: {self._cseq}",
            f"User-Agent: {USER_AGENT}",
            "Connection: keep-alive",
            f"Content-Length: {len(body)}",
        ]
        if content_type:
            headers.append(f"Content-Type: {content_type}")
        for key, value in (extra_headers or {}).items():
            headers.append(f"{key}: {value}")
        raw = ("\r\n".join(headers) + "\r\n\r\n").encode("latin-1") + body
        self.log.debug(
            f"-> {method} {path} ({len(body)} B"
            + (f", {content_type}" if content_type else "")
            + f") cseq={self._cseq}"
        )
        self.log.hexdump(f"   request body", body, maxlen=40)
        try:
            self.socket.sendall(raw)
        except OSError as exc:
            raise StageError(stage, f"fallo enviando {method} {path}: {exc}") from exc
        try:
            response = self._read_response()
        except (OSError, ConnectionError) as exc:
            raise StageError(stage, f"fallo leyendo respuesta de {method} {path}: {exc}") from exc
        self.log.debug(
            f"<- {response.protocol} {response.status} {response.reason} "
            f"({len(response.body)} B, {response.elapsed * 1000:.1f} ms)"
        )
        self.log.hexdump("   response body", response.body, maxlen=40)
        if response.status != expect_status:
            raise StageError(
                stage,
                f"{method} {path} devolvió {response.status} {response.reason} "
                f"(esperado {expect_status}); cuerpo={response.body[:64].hex()}",
            )
        return response


# --------------------------------------------------------------------------- prueba real


@dataclasses.dataclass
class StageResult:
    name: str
    ok: bool
    detail: str
    seconds: float
    error: Optional[str] = None


class AirPlayTestSender:
    """Ejecuta la secuencia completa de screen mirroring contra el receptor."""

    def __init__(self, args: argparse.Namespace, log: Log, crypto: Crypto) -> None:
        self.args = args
        self.log = log
        self.crypto = crypto
        self.playfair = PlayfairLibrary(PLAYFAIR_DYLIB, log)
        self.control: Optional[AirPlayHttpClient] = None
        self.video_socket: Optional[socket.socket] = None
        self.stages: List[StageResult] = []

        # Estado del handshake / claves (se rellena por etapas).
        self.receiver_ed25519_public: Optional[bytes] = None
        self.pair_verify: Optional[PairVerifyStepOne] = None
        self.ecdh_secret: Optional[bytes] = None
        self.fp_key_message: Optional[bytes] = None
        self.ekey: bytes = b""
        self.eiv: bytes = b""
        self.fairplay_key: Optional[bytes] = None
        self.audio_key: Optional[bytes] = None
        self.stream_connection_id: int = 0
        self.video_key: Optional[bytes] = None
        self.video_iv: Optional[bytes] = None

        # Estado del vídeo.
        self.video_file: Optional[str] = None
        self.sps: bytes = b""
        self.pps: bytes = b""
        self.access_units: List[List[bytes]] = []
        self.frame_interval: float = 1.0 / max(1, args.fps)

        self.video_stats: Dict[str, Any] = {}
        self.session_url: Optional[str] = None

        # Resumen final.
        self.summary: Dict[str, Any] = {}

    # ------------------------------------------------------------- utilidades de etapas

    def _run_stage(self, name: str, function: Callable[[], Optional[str]], required: bool = True) -> bool:
        self.log.stage(f"{name}")
        started = time.monotonic()
        try:
            detail = function() or ""
            elapsed = time.monotonic() - started
            self.stages.append(StageResult(name, True, detail, elapsed))
            self.log.info(f"[OK] {name} ({elapsed:.3f}s) {detail}")
            return True
        except StageError as exc:
            elapsed = time.monotonic() - started
            self.stages.append(StageResult(name, False, "", elapsed, str(exc)))
            self.log.error(f"[FALLO] {name}: {exc}")
            if required:
                raise
            return False
        except Exception as exc:  # error inesperado: se reporta igualmente con su traza
            elapsed = time.monotonic() - started
            message = f"{type(exc).__name__}: {exc}"
            self.stages.append(StageResult(name, False, "", elapsed, message))
            self.log.error(f"[FALLO] {name}: {message}")
            if self.log.verbose:
                traceback.print_exc()
            if required:
                raise StageError(name, message) from exc
            return False

    # ------------------------------------------------------------- etapas del protocolo

    def _session_rtsp_url(self) -> str:
        """URL RTSP de la sesión, como la que usa un emisor Apple real."""
        if self.session_url is None:
            self.session_url = (
                f"rtsp://{self.args.host}/{format_uint64(self.stream_connection_id)}"
            )
        return self.session_url

    def stage_get_info(self) -> str:
        assert self.control is not None
        response = self.control.request(
            "GET", "/info", "GET /info",
            content_type="application/x-apple-binary-plist",
        )
        info = parse_info_plist(response.body, self.log)
        self.summary["receiver_info"] = info is not None
        return f"{len(response.body)} B"

    def stage_options(self) -> str:
        assert self.control is not None
        response = self.control.request("OPTIONS", "*", "OPTIONS")
        public = response.headers.get("public", "")
        self.log.debug(f"OPTIONS Public: {public}")
        return f"{response.status}, {len(public)} B de Public"

    def stage_pair_setup(self) -> str:
        assert self.control is not None
        self.crypto.require_curves()
        client_seed, client_public = self.crypto.ed25519_keypair()
        self._client_ed25519_seed = client_seed
        self._client_ed25519_public = client_public
        response = self.control.request(
            "POST", "/pair-setup", "pair-setup",
            body=client_public,
            content_type="application/octet-stream",
        )
        if len(response.body) != 32:
            raise StageError(
                "pair-setup",
                f"respuesta de {len(response.body)} B (esperados 32 B de clave Ed25519). "
                "Si el cuerpo viene vacío con 200, la app instalada aún no implementa /pair-setup "
                "(recompilar e instalar el APK; ver README_TEST_SENDER.md).",
            )
        self.receiver_ed25519_public = response.body
        self.log.info(
            f"clave pública Ed25519 del receptor: {self.receiver_ed25519_public.hex()}"
        )
        return f"receptor Ed25519 pub {self.receiver_ed25519_public.hex()[:16]}..."

    def stage_pair_verify_one(self) -> str:
        assert self.control is not None
        assert self.receiver_ed25519_public is not None
        client_ecdh_private, client_ecdh_public = self.crypto.x25519_keypair()
        request = (
            b"\x01\x00\x00\x00"
            + client_ecdh_public
            + self._client_ed25519_public
        )
        assert len(request) == 68
        response = self.control.request(
            "POST", "/pair-verify", "pair-verify-1",
            body=request,
            content_type="application/octet-stream",
        )
        if len(response.body) != 96:
            raise StageError(
                "pair-verify-1",
                f"respuesta de {len(response.body)} B (esperados 96 B = 32 X25519 + 64 firma). "
                "El receptor no está completando el paso 1 del pair-verify.",
            )
        receiver_ecdh_public = response.body[:32]
        encrypted_signature = response.body[32:96]
        shared_secret = self.crypto.x25519_shared(client_ecdh_private, receiver_ecdh_public)
        if not any(shared_secret):
            raise StageError("pair-verify-1", "secreto ECDH X25519 todo ceros (clave inválida)")
        aes_key, aes_iv = derive_pair_verify_key_iv(self.crypto, shared_secret)
        self.log.hexdump("secreto ECDH (32 B)", shared_secret)
        self.log.hexdump("pair-verify AES key", aes_key)
        self.log.hexdump("pair-verify AES iv", aes_iv)
        signature = self.crypto.aes_ctr(aes_key, aes_iv, encrypted_signature)
        signed_message = receiver_ecdh_public + client_ecdh_public
        if not self.crypto.ed25519_verify(
            self.receiver_ed25519_public, signature, signed_message
        ):
            raise StageError(
                "pair-verify-1",
                "la firma Ed25519 del receptor NO verifica con "
                "Ed25519(receptor_ecdh_pub || cliente_ecdh_pub). "
                f"firma descifrada={signature.hex()}",
            )
        self.log.info("firma Ed25519 del receptor verificada correctamente")
        self.pair_verify = PairVerifyStepOne(
            client_ecdh_private=client_ecdh_private,
            client_ecdh_public=client_ecdh_public,
            client_ed25519_seed=self._client_ed25519_seed,
            client_ed25519_public=self._client_ed25519_public,
            receiver_ecdh_public=receiver_ecdh_public,
            receiver_ed25519_public=self.receiver_ed25519_public,
            shared_secret=shared_secret,
            aes_key=aes_key,
            aes_iv=aes_iv,
        )
        self.ecdh_secret = shared_secret
        return (
            f"receptor X25519 pub {receiver_ecdh_public.hex()[:16]}..., "
            "firma del receptor OK"
        )

    def stage_pair_verify_two(self) -> str:
        assert self.control is not None
        assert self.pair_verify is not None
        session = self.pair_verify
        client_signature = self.crypto.ed25519_sign(
            session.client_ed25519_seed,
            session.client_ecdh_public + session.receiver_ecdh_public,
        )
        # El receptor descifra saltando 64 bytes de keystream (una firma "falsa" previa).
        encrypted_signature = self.crypto.aes_ctr(
            session.aes_key, session.aes_iv, client_signature, keystream_offset=64
        )
        request = b"\x00\x00\x00\x00" + encrypted_signature
        assert len(request) == 68
        response = self.control.request(
            "POST", "/pair-verify", "pair-verify-2",
            body=request,
            content_type="application/octet-stream",
        )
        if response.status != 200:
            raise StageError("pair-verify-2", f"el receptor devolvió {response.status}")
        self.log.info("pair-verify completado: el receptor ha verificado la firma del emisor")
        return f"{response.status} {response.reason}"

    def stage_fp_setup(self) -> str:
        assert self.control is not None
        response_1 = self.control.request(
            "POST", "/fp-setup", "fp-setup-1",
            body=FP_SETUP_REQUEST,
            content_type="application/octet-stream",
        )
        if len(response_1.body) != 142:
            raise StageError(
                "fp-setup-1",
                f"respuesta de {len(response_1.body)} B (esperados 142 B de tablas FairPlay v3)",
            )
        self.log.info(
            f"fp-setup #1 OK: {len(response_1.body)} B "
            f"(prefijo {response_1.body[:14].hex()})"
        )
        self.fp_key_message = build_fp_key_message(self.crypto, self.log)
        response_2 = self.control.request(
            "POST", "/fp-setup", "fp-setup-2",
            body=self.fp_key_message,
            content_type="application/octet-stream",
        )
        if len(response_2.body) != 32:
            raise StageError(
                "fp-setup-2",
                f"respuesta de {len(response_2.body)} B (esperados 32 B: cabecera + eco de 20 B)",
            )
        expected = FP_HEADER + self.fp_key_message[144:164]
        if bytes(response_2.body) != expected:
            raise StageError(
                "fp-setup-2",
                "la respuesta no es FP_HEADER + keymsg[144:164]: "
                f"recibido={response_2.body.hex()} esperado={expected.hex()}",
            )
        self.log.info("fp-setup #2 OK: keymsg de 164 B almacenado por el receptor")
        return f"{len(response_2.body)} B, keymsg {len(self.fp_key_message)} B"

    def stage_derive_keys(self) -> str:
        assert self.fp_key_message is not None
        if not self.crypto.has_curves:
            raise StageError("keys", "no se puede derivar la clave sin `cryptography`")
        self.ekey = self.crypto.random_bytes(72)
        self.eiv = self.crypto.random_bytes(16)
        self.fairplay_key = self.playfair.decrypt(self.fp_key_message, self.ekey)
        self.audio_key = derive_audio_key(self.crypto, self.fairplay_key, self.ecdh_secret)
        if self.args.stream_id:
            self.stream_connection_id = self.args.stream_id & UINT64_MASK
        else:
            self.stream_connection_id = int.from_bytes(self.crypto.random_bytes(8), "big") & ((1 << 63) - 1)
        if self.stream_connection_id == 0:
            self.stream_connection_id = 1
        self.video_key, self.video_iv = derive_video_key_iv(
            self.crypto, self.audio_key, self.stream_connection_id
        )
        self.log.info(f"ekey={len(self.ekey)} B  eiv={len(self.eiv)} B")
        self.log.hexdump("clave FairPlay descifrada", self.fairplay_key)
        self.log.hexdump("clave AES de audio (tras mezclar ECDH)", self.audio_key)
        self.log.info(f"streamConnectionID={self.stream_connection_id} ({format_uint64(self.stream_connection_id)})")
        self.log.hexdump("clave AES de vídeo", self.video_key)
        self.log.hexdump("IV AES de vídeo", self.video_iv)
        self.summary["fairplay_key"] = self.fairplay_key.hex()
        self.summary["audio_key"] = self.audio_key.hex()
        self.summary["video_key"] = self.video_key.hex()
        self.summary["video_iv"] = self.video_iv.hex()
        self.summary["stream_connection_id"] = self.stream_connection_id
        return (
            f"fairplay={self.fairplay_key.hex()} audio={self.audio_key.hex()} "
            f"vídeo={self.video_key.hex()}/{self.video_iv.hex()} id={self.stream_connection_id}"
        )

    def stage_setup(self) -> str:
        assert self.control is not None
        assert self.fairplay_key is not None and self.audio_key is not None
        body = build_setup_plist(
            ekey=self.ekey,
            eiv=self.eiv,
            stream_connection_id=self.stream_connection_id,
            device_id=self.args.device_id,
            model=self.args.model,
            name=self.args.name,
        )
        self.log.debug(f"SETUP plist: {len(body)} B")
        # AirPlay real usa el MÉTODO RTSP "SETUP rtsp://<receptor>/<id>" (el receptor
        # actual enruta por método). Algunos receptores antiguos enrutaban por ruta
        # ("POST /setup"): se mantiene como fallback.
        if self.args.legacy_http_setup:
            attempts = [("POST", "/setup")]
        else:
            attempts = [("SETUP", self._session_rtsp_url()), ("POST", "/setup")]
        last_error: Optional[StageError] = None
        for index, (method, target) in enumerate(attempts):
            if index > 0:
                self.log.warn(
                    f"SETUP con {method} {target} no dio un dataPort válido; "
                    "reintentando con la variante POST /setup (receptor antiguo)"
                )
            try:
                response = self.control.request(
                    method, target, "SETUP",
                    body=body,
                    content_type="application/x-apple-binary-plist",
                )
                parsed = parse_setup_response(response.body)
                if parsed["video_data_port"] is None:
                    raise StageError(
                        "SETUP",
                        "la respuesta no incluye dataPort para el stream 110 (vídeo): "
                        f"{parsed['raw']!r}. Si el cuerpo viene vacío, el receptor no "
                        "reconoce el SETUP (comprueba si enruta por método 'SETUP' o por "
                        "ruta 'POST /setup').",
                    )
            except StageError as exc:
                last_error = exc
                continue
            self._setup_response = parsed
            self.log.info(
                f"SETUP OK ({method} {target}): dataPort vídeo={parsed['video_data_port']}, "
                f"timingPort={parsed['timing_port']}, eventPort={parsed['event_port']}, "
                f"audio={parsed['audio_ports']}"
            )
            return (
                f"dataPort={parsed['video_data_port']} timingPort={parsed['timing_port']} "
                f"vía {method}"
            )
        assert last_error is not None
        raise last_error

    def stage_record(self) -> str:
        assert self.control is not None
        # RECORD como método RTSP (AirPlay real). El receptor actual responde un bplist
        # con audioLatencies; si la respuesta viene vacía se prueba la ruta antigua.
        if self.args.legacy_http_setup:
            attempts = [("POST", "/record")]
        else:
            attempts = [("RECORD", self._session_rtsp_url()), ("POST", "/record")]
        latency = ""
        body_size = 0
        for index, (method, target) in enumerate(attempts):
            response = self.control.request(
                method, target, "RECORD",
                body=build_record_plist(),
                content_type="application/x-apple-binary-plist",
            )
            latency = response.headers.get("audio-latency", "")
            body_size = len(response.body)
            if body_size > 0:
                self.log.info(
                    f"RECORD OK ({method} {target}): respuesta plist de {body_size} B "
                    f"(audio-latency={latency or 'n/d'})"
                )
                return f"{response.status} {body_size} B audio-latency={latency or 'n/d'}"
            if index + 1 < len(attempts):
                self.log.warn(
                    f"RECORD con {method} {target} devolvió cuerpo vacío; probando "
                    "POST /record (receptor antiguo)"
                )
        self.log.warn(
            "RECORD sin cuerpo de respuesta (el receptor puede no implementar la ruta); "
            "se continúa con el stream de vídeo"
        )
        return f"{200} (sin cuerpo) audio-latency={latency or 'n/d'}"

    def stage_video_prepare(self) -> str:
        ffmpeg = find_ffmpeg(self.args.ffmpeg)
        if self.args.video_file:
            path = self.args.video_file
            if not os.path.isfile(path):
                raise StageError("video-parse", f"no existe el fichero --video-file {path}")
            self.log.info(f"usando vídeo H.264 existente: {path}")
        else:
            if ffmpeg is None:
                raise StageError(
                    "video-generate",
                    "ffmpeg no encontrado (usa --ffmpeg RUTA o instala ffmpeg con libx264)",
                )
            output = self.args.video_out or os.path.join(
                tempfile.gettempdir(),
                f"airplay_test_video_{int(time.time())}.h264",
            )
            path = generate_h264_video(
                ffmpeg=ffmpeg,
                width=self.args.width,
                height=self.args.height,
                fps=self.args.fps,
                duration=self.args.duration,
                output_path=output,
                log=self.log,
                x264_preset=self.args.x264_preset,
                drawtext=not self.args.no_drawtext,
            )
        self.video_file = path
        self.sps, self.pps, self.access_units = load_video(path, self.log)
        self.summary["video_file"] = path
        self.summary["frames"] = len(self.access_units)
        return (
            f"{len(self.access_units)} frames, SPS={len(self.sps)}B PPS={len(self.pps)}B, "
            f"fichero={path}"
        )

    def stage_video_connect(self) -> str:
        parsed = getattr(self, "_setup_response", None)
        if not parsed or parsed["video_data_port"] is None:
            raise StageError("video-connect", "no hay dataPort de vídeo (SETUP no completado)")
        port = parsed["video_data_port"]
        self.log.info(f"conectando al canal TCP de vídeo {self.args.host}:{port} ...")
        self.video_socket = socket.create_connection(
            (self.args.host, port), timeout=self.args.timeout
        )
        self.video_socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.video_socket.settimeout(self.args.timeout)
        self.log.info("conectado al canal de vídeo")
        return f"{self.args.host}:{port}"

    def stage_video_stream(self) -> str:
        assert self.video_socket is not None
        aes_stream = self.crypto.aes_ctr_stream(self.video_key, self.video_iv)
        base_ntp = ntp_now()
        fps = self.args.fps
        interval = 1.0 / fps
        width, height = self.args.width, self.args.height

        format_packet = build_format_packet(
            self.sps, self.pps, base_ntp, width, height, endian=self.args.endian
        )
        self.video_socket.sendall(format_packet)
        self.log.info(
            f"enviado paquete de formato 0x01 ({len(format_packet)} B: "
            f"SPS+PPS={len(format_packet) - HEADER_SIZE} B)"
        )

        if self.args.send_streaming_report:
            self._send_streaming_report()

        total_frames = len(self.access_units)
        total_bytes = 0
        started = time.monotonic()
        for index, access_unit in enumerate(self.access_units):
            target = started + index * interval
            remaining = target - time.monotonic()
            if remaining > 0:
                time.sleep(remaining)
            timestamp = ntp_add(base_ntp, index * interval)
            packet = build_video_packet(
                access_unit, timestamp, width, height, aes_stream, endian=self.args.endian
            )
            self.video_socket.sendall(packet)
            total_bytes += len(packet)
            if self.args.send_streaming_report and index and index % max(1, fps) == 0:
                self._send_streaming_report()
            if self.log.verbose and (index == 0 or (index + 1) % 30 == 0):
                self.log.debug(f"frame {index + 1}/{total_frames} enviado ({len(packet)} B)")
        elapsed = time.monotonic() - started
        if self.args.hold_after > 0:
            time.sleep(self.args.hold_after)
        stats = {
            "frames": total_frames,
            "bytes_video": total_bytes,
            "bytes_total": total_bytes + len(format_packet),
            "elapsed": elapsed,
            "fps_measured": (total_frames / elapsed) if elapsed > 0 else 0.0,
        }
        self.video_stats = stats
        self.summary.update(stats)
        self.log.info(
            f"stream de vídeo enviado: {total_frames} frames, "
            f"{stats['bytes_total']} B en {elapsed:.2f}s ({stats['fps_measured']:.1f} fps)"
        )
        return (
            f"{total_frames} frames, {stats['bytes_total']} B, "
            f"{stats['fps_measured']:.1f} fps"
        )

    def _send_streaming_report(self) -> None:
        """Paquete 0x05 (streaming report) unencrypted con un bplist mínimo de estadísticas."""
        if self.video_socket is None:
            return
        try:
            report = plistlib.dumps(
                {
                    "numVideoFrames": 0,
                    "numVideoFramesDropped": 0,
                    "avgFrameRate": float(self.args.fps),
                },
                fmt=plistlib.FMT_BINARY,
            )
            header = build_packet_header(
                len(report), 0x05, 0, 0, 0, endian=self.args.endian, option6=0x00, option7=0x00
            )
            self.video_socket.sendall(header + report)
            self.log.debug(f"enviado streaming report 0x05 ({len(report)} B)")
        except Exception as exc:  # informativo, no debe tumbar el test
            self.log.warn(f"no se pudo enviar el streaming report 0x05: {exc}")

    def stage_teardown(self) -> str:
        if self.control is None:
            return "sin conexión de control"
        results: List[str] = []
        # TEARDOWN como método RTSP (AirPlay real) + POST /teardown por compatibilidad
        # con receptores antiguos; ambos son idempotentes en el receptor.
        for method, target in (
            ("TEARDOWN", self._session_rtsp_url()),
            ("POST", "/teardown"),
        ):
            try:
                response = self.control.request(
                    method, target, "TEARDOWN",
                    body=build_record_plist(),
                    content_type="application/x-apple-binary-plist",
                    expect_status=200,
                )
                results.append(f"{method} {target} -> {response.status}")
            except StageError as exc:
                self.log.warn(f"TEARDOWN con {method} {target} no completado: {exc}")
        if not results:
            return "aviso: TEARDOWN sin respuesta"
        self.log.info("TEARDOWN: " + "; ".join(results))
        return "; ".join(results)

    # ------------------------------------------------------------- ejecución completa

    def run(self) -> int:
        self.log.info("=" * 78)
        self.log.info(
            f"EMISOR AirPlay 1 de pruebas -> {self.args.host}:{self.args.port} "
            f"(receptor: {self.args.name}, streamConnectionID aleatorio)"
        )
        self.log.info("=" * 78)
        self._print_environment()

        carried_error: Optional[StageError] = None
        try:
            self.control = AirPlayHttpClient(
                self.args.host, self.args.port, self.log, timeout=self.args.timeout
            )

            def connect() -> str:
                assert self.control is not None
                self.control.connect()
                return f"{self.args.host}:{self.args.port}"

            self._run_stage("connect (RTSP/HTTP)", connect)
            self._run_stage("GET /info", self.stage_get_info, required=False)
            self._run_stage("OPTIONS", self.stage_options, required=False)

            if self.args.skip_pairing:
                self.log.warn(
                    "--skip-pairing: no se ejecuta pair-setup/pair-verify; el receptor deberá "
                    "derivar la clave AES sólo con FairPlay (sin mezclar el secreto ECDH)."
                )
                self.ecdh_secret = None
            else:
                self._run_stage("pair-setup", self.stage_pair_setup)
                self._run_stage("pair-verify paso 1", self.stage_pair_verify_one)
                self._run_stage("pair-verify paso 2", self.stage_pair_verify_two)

            self._run_stage("fp-setup (142 B)", self.stage_fp_setup)
            self._run_stage("derivación de claves AES", self.stage_derive_keys)

            if self.args.handshake_only:
                self.log.info("--handshake-only: se omite SETUP/RECORD/vídeo")
                return self._report_success()

            self._run_stage("SETUP", self.stage_setup)
            self._run_stage("RECORD", self.stage_record)

            if self.args.skip_video:
                self.log.warn("--skip-video: no se envían paquetes de vídeo")
                self._run_stage("TEARDOWN", self.stage_teardown, required=False)
                return self._report_success()

            self._run_stage("preparación del vídeo H.264", self.stage_video_prepare)
            self._run_stage("conexión TCP de vídeo", self.stage_video_connect)
            self._run_stage("envío del stream de vídeo", self.stage_video_stream)
            self._run_stage("TEARDOWN", self.stage_teardown, required=False)
            return self._report_success()
        except StageError as exc:
            carried_error = exc
            return self._report_failure(exc)
        except KeyboardInterrupt:
            self.log.warn("interrumpido por el usuario")
            return 1
        finally:
            self._close_sockets()
            if carried_error is None and not self.args.keep_video and self.video_file:
                pass  # los ficheros de vídeo se conservan por defecto (evidencia)
            if not self.args.handshake_only:
                self.log.info("conexiones cerradas")

    def _close_sockets(self) -> None:
        if self.video_socket is not None:
            try:
                self.video_socket.close()
            except OSError:
                pass
            self.video_socket = None
        if self.control is not None:
            self.control.close()
            self.control = None

    def _print_environment(self) -> None:
        self.log.info(f"host={self.args.host} port={self.args.port} endian={self.args.endian}")
        self.log.info(
            f"vídeo={self.args.width}x{self.args.height}@{self.args.fps} "
            f"durante {self.args.duration}s; videofile={self.args.video_file or '(generado con ffmpeg)'}"
        )
        self.log.info(
            f"playfair dylib: {PLAYFAIR_DYLIB} "
            f"({'disponible' if self.playfair.available else 'NO disponible: ' + str(self.playfair.error)})"
        )

    def _report_success(self) -> int:
        self.log.info("")
        self.log.info("=" * 78)
        self.log.info("RESULTADO: OK — el emisor completó el flujo sin errores")
        self.log.info("=" * 78)
        self._print_stage_table()
        self._print_key_summary()
        if self.video_stats:
            self.log.info(
                f"vídeo: {self.video_stats['frames']} frames, "
                f"{self.video_stats['bytes_total']} B, "
                f"{self.video_stats['fps_measured']:.1f} fps medidos"
            )
        self.log.info(
            "Comprueba en logcat del receptor (`bash tools/airplay/run_receiver_test.sh`) "
            "las líneas 'FairPlay media key', 'Video format', 'Sender connected to video stream'."
        )
        return 0

    def _report_failure(self, error: StageError) -> int:
        self.log.info("")
        self.log.info("=" * 78)
        self.log.error(f"RESULTADO: FALLO en el paso '{error.stage}'")
        self.log.error(f"detalle: {error}")
        self.log.info("-" * 78)
        self.log.info("etapas completadas antes del fallo:")
        self._print_stage_table()
        self._print_key_summary()
        self.log.info("=" * 78)
        return 1

    def _print_stage_table(self) -> None:
        for index, stage in enumerate(self.stages, start=1):
            status = "OK  " if stage.ok else "FALLO"
            detail = stage.detail or stage.error or ""
            self.log.info(f"  {index:2d}. [{status}] {stage.name} ({stage.seconds:.3f}s) {detail}")
        if not self.stages:
            self.log.info("  (ninguna etapa registrada)")

    def _print_key_summary(self) -> None:
        if not self.summary:
            return
        self.log.info("claves derivadas por el emisor (compáralas con los logs del receptor):")
        for key in ("fairplay_key", "audio_key", "video_key", "video_iv"):
            if key in self.summary:
                self.log.info(f"  {key}: {self.summary[key]}")
        if "stream_connection_id" in self.summary:
            self.log.info(f"  streamConnectionID: {self.summary['stream_connection_id']}")


# --------------------------------------------------------------------------- selftest


class SelfTestRunner:
    """Batería de verificación local (--selftest).

    No necesita el receptor: valida AES-128-CTR contra un descifrador de referencia puro,
    los vectores RFC de Ed25519/X25519, el layout de paquetes y el packetizer H.264
    completo usando vectores generados con ffmpeg.
    """

    def __init__(self, args: argparse.Namespace, log: Log, crypto: Crypto) -> None:
        self.args = args
        self.log = log
        self.crypto = crypto
        self.playfair = PlayfairLibrary(PLAYFAIR_DYLIB, log)
        self.results: List[Tuple[str, str, str]] = []  # (nombre, estado, detalle)

    def _record(self, name: str, ok: bool, detail: str = "") -> None:
        status = "PASS" if ok else "FAIL"
        self.results.append((name, "PASS" if ok else "FAIL", detail))
        line = f"  [{status}] {name}"
        if detail:
            line += f" — {detail}"
        if ok:
            self.log.info(line)
        else:
            self.log.error(line)

    def _skip(self, name: str, reason: str) -> None:
        self.results.append((name, "SKIP", reason))
        self.log.warn(f"  [SKIP] {name} — {reason}")

    def _check(self, name: str, function: Callable[[], str]) -> None:
        try:
            detail = function()
        except AssertionError as exc:
            self._record(name, False, str(exc) or "comprobación fallida")
        except Exception as exc:  # noqa: BLE001 - el selftest reporta cualquier fallo
            self._record(name, False, f"{type(exc).__name__}: {exc}")
            if self.log.verbose:
                traceback.print_exc()
        else:
            self._record(name, True, detail or "")

    # ---- tests

    def test_aes128_fips197(self) -> None:
        def run() -> str:
            key = bytes.fromhex("000102030405060708090a0b0c0d0e0f")
            plaintext = bytes.fromhex("00112233445566778899aabbccddeeff")
            expected = "69c4e0d86a7b0430d8cdb78070b4c55a"
            schedule = _aes128_expand_key(key)
            actual = _aes128_encrypt_block(plaintext, schedule).hex()
            assert actual == expected, f"FIPS-197 C.1: esperado {expected}, obtenido {actual}"
            return f"cifrado de bloque AES-128 = {actual}"

        self._check("AES-128 cifrado de bloque (FIPS-197 C.1)", run)

    def test_aes_ctr_nist(self) -> None:
        def run() -> str:
            key = bytes.fromhex("2b7e151628aed2a6abf7158809cf4f3c")
            iv = bytes.fromhex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
            plaintext = bytes.fromhex(
                "6bc1bee22e409f96e93d7e117393172a"
                "ae2d8a571e03ac9c9eb76fac45af8e51"
                "30c81c46a35ce411e5fbc1191a0a52ef"
                "f69f2445df4f9b17ad2b417be66c3710"
            )
            expected = bytes.fromhex(
                "874d6191b620e3261bef6864990db6ce"
                "9806f66b7970fdff8617187bb9fffdff"
                "5ae4df3edbd5d35e5b4f09020db03eab"
                "1e031dda2fbe03d1792170a0f3009cee"
            )
            actual = pure_aes_ctr(key, iv, plaintext)
            assert actual == expected, f"NIST SP800-38A F.5.1: CTC={actual.hex()}"
            if self.crypto.has_curves:
                backend = self.crypto.aes_ctr(key, iv, plaintext)
                assert backend == expected, "el backend cryptography no coincide con NIST"
                return "vector NIST F.5.1 OK en referencia pura Y en cryptography"
            return "vector NIST SP800-38A F.5.1 OK (referencia pura)"

        self._check("AES-128-CTR vector NIST SP800-38A F.5.1", run)

    def test_aes_ctr_continuous(self) -> None:
        def run() -> str:
            key = bytes(range(16))
            iv = bytes(range(16, 32))
            data = bytes((i * 37 + 11) & 0xFF for i in range(1234))
            one_shot = pure_aes_ctr(key, iv, data)
            chunked = PureAesCtrStream(key, iv)
            pieces = []
            position = 0
            for size in (1, 15, 16, 17, 300, 101, 784):
                if position >= len(data):
                    break
                piece = data[position:position + size]
                pieces.append(chunked.crypt(piece))
                position += size
            if position < len(data):
                pieces.append(chunked.crypt(data[position:]))
            reassembled = b"".join(pieces)
            assert reassembled == one_shot, "el keystream continuo no coincide con una pasada"
            # Contra el backend real (cryptography) con los mismos trozos.
            if self.crypto.has_curves:
                backend_stream = self.crypto.aes_ctr_stream(key, iv)
                backend = b"".join(
                    backend_stream.crypt(piece) for piece in self._split_like_above(data)
                )
                assert backend == one_shot, "cryptography no mantiene el keystream entre updates"
            reset_per_packet = b"".join(pure_aes_ctr(key, iv, piece) for piece in self._split_like_above(data))
            assert reset_per_packet != one_shot, (
                "un CTR reiniciado por paquete debería diferir del continuo (el test no es significativo)"
            )
            return f"{len(data)} B con trozos de tamaño irregular; continuo != reinicio por paquete"

        self._check("AES-128-CTR continuo entre paquetes (vs reinicio por paquete)", run)

    @staticmethod
    def _split_like_above(data: bytes) -> List[bytes]:
        sizes = (1, 15, 16, 17, 300, 101, 784)
        chunks: List[bytes] = []
        position = 0
        for size in sizes:
            if position >= len(data):
                break
            chunks.append(data[position:position + size])
            position += size
        if position < len(data):
            chunks.append(data[position:])
        return chunks

    def test_aes_ctr_keystream_offset(self) -> None:
        def run() -> str:
            key = bytes(range(16))
            iv = bytes(reversed(range(16)))
            data = bytes((i * 13 + 7) & 0xFF for i in range(64 + 37))
            expected = pure_aes_ctr(key, iv, b"\x00" * 64 + data)[64:]
            actual = pure_aes_ctr(key, iv, data, keystream_offset=64)
            assert actual == expected, "offset de 64 B de keystream incorrecto"
            if self.crypto.has_curves:
                backend = self.crypto.aes_ctr(key, iv, data, keystream_offset=64)
                assert backend == expected, "el offset de keystream no coincide con cryptography"
            return "offset=64 (usado en pair-verify paso 2) correcto"

        self._check("AES-128-CTR con offset de keystream (pair-verify)", run)

    def test_ed25519_rfc8032(self) -> None:
        if not self.crypto.has_curves:
            self._skip("Ed25519 vectores RFC 8032", "cryptography no disponible")
            return
        vectors = [
            (
                "TEST 1 (mensaje vacío)",
                "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
                "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            (
                "TEST 2 (1 byte)",
                "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
                "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            (
                "TEST 3 (2 bytes)",
                "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
                "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
                "af82",
                "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac"
                "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        ]

        def run() -> str:
            for name, seed_hex, public_hex, message_hex, signature_hex in vectors:
                seed = bytes.fromhex(seed_hex)
                expected_public = bytes.fromhex(public_hex)
                message = bytes.fromhex(message_hex)
                expected_signature = bytes.fromhex(signature_hex)
                public_key = self.crypto.ed25519_public_from_seed(seed)
                assert public_key == expected_public, f"{name}: clave pública incorrecta"
                signature = self.crypto.ed25519_sign(seed, message)
                assert signature == expected_signature, f"{name}: firma incorrecta"
                assert self.crypto.ed25519_verify(public_key, signature, message), (
                    f"{name}: la firma no verifica"
                )
                tampered = bytes([signature[0] ^ 0xFF]) + signature[1:]
                assert not self.crypto.ed25519_verify(public_key, tampered, message), (
                    f"{name}: una firma manipulada no debería verificar"
                )
            return f"{len(vectors)} vectores RFC 8032 §7.1 (firma y verificación)"

        self._check("Ed25519 vectores RFC 8032 §7.1", run)

    def test_x25519_rfc7748(self) -> None:
        if not self.crypto.has_curves:
            self._skip("X25519 vectores RFC 7748", "cryptography no disponible")
            return

        def run() -> str:
            alice_private = bytes.fromhex(
                "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
            )
            alice_public = bytes.fromhex(
                "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
            )
            bob_private = bytes.fromhex(
                "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
            )
            bob_public = bytes.fromhex(
                "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
            )
            expected_secret = bytes.fromhex(
                "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
            )
            assert self.crypto.x25519_public_from_private(alice_private) == alice_public, (
                "clave pública de Alice incorrecta"
            )
            assert self.crypto.x25519_public_from_private(bob_private) == bob_public, (
                "clave pública de Bob incorrecta"
            )
            assert self.crypto.x25519_shared(alice_private, bob_public) == expected_secret, (
                "secreto compartido Alice->Bob incorrecto"
            )
            assert self.crypto.x25519_shared(bob_private, alice_public) == expected_secret, (
                "secreto compartido Bob->Alice incorrecto"
            )
            private, public = self.crypto.x25519_keypair()
            assert len(private) == 32 and len(public) == 32
            assert self.crypto.x25519_public_from_private(private) == public
            return "RFC 7748 §6.1 (Curve25519 Diffie-Hellman, ambas direcciones)"

        self._check("X25519 vectores RFC 7748 §6.1", run)

    def test_pair_verify_simulation(self) -> None:
        if not self.crypto.has_curves:
            self._skip("Simulación pair-verify (receptor de referencia)", "cryptography no disponible")
            return

        def run() -> str:
            # Emisor
            client_ed_seed, client_ed_public = self.crypto.ed25519_keypair()
            client_x_private, client_x_public = self.crypto.x25519_keypair()
            # Receptor (emulado con la misma criptografía)
            receiver_ed_seed, receiver_ed_public = self.crypto.ed25519_keypair()
            receiver_x_private, receiver_x_public = self.crypto.x25519_keypair()

            # --- paso 1: el receptor firma (su_pub || cliente_pub) y cifra la firma
            receiver_secret = self.crypto.x25519_shared(receiver_x_private, client_x_public)
            key, iv = derive_pair_verify_key_iv(self.crypto, receiver_secret)
            receiver_signature = self.crypto.ed25519_sign(
                receiver_ed_seed, receiver_x_public + client_x_public
            )
            encrypted_receiver_signature = self.crypto.aes_ctr(key, iv, receiver_signature)
            response = receiver_x_public + encrypted_receiver_signature

            # --- el emisor lo procesa
            client_secret = self.crypto.x25519_shared(client_x_private, response[:32])
            assert client_secret == receiver_secret, "los secretos ECDH no coinciden"
            key2, iv2 = derive_pair_verify_key_iv(self.crypto, client_secret)
            decrypted_receiver_signature = self.crypto.aes_ctr(key2, iv2, response[32:96])
            assert self.crypto.ed25519_verify(
                receiver_ed_public,
                decrypted_receiver_signature,
                response[:32] + client_x_public,
            ), "la firma del receptor no verifica"

            # --- paso 2: el emisor firma (cliente_pub || receptor_pub) con offset 64
            client_signature = self.crypto.ed25519_sign(
                client_ed_seed, client_x_public + receiver_x_public
            )
            encrypted_client_signature = self.crypto.aes_ctr(
                key, iv, client_signature, keystream_offset=64
            )
            # El receptor descifra saltándose los 64 B de keystream ya "gastados".
            decrypted_client_signature = self.crypto.aes_ctr(
                key2, iv2, encrypted_client_signature, keystream_offset=64
            )
            assert decrypted_client_signature == client_signature, "offset 64 incorrecto"
            assert self.crypto.ed25519_verify(
                client_ed_public,
                decrypted_client_signature,
                client_x_public + receiver_x_public,
            ), "la firma del emisor no verifica"
            # Negativo: firma verificada con la clave equivocada
            wrong_seed, wrong_public = self.crypto.ed25519_keypair()
            assert not self.crypto.ed25519_verify(
                wrong_public, decrypted_client_signature, client_x_public + receiver_x_public
            ), "la verificación con clave ajena debería fallar"
            return "firma del receptor + firma del emisor (offset 64) verificadas"

        self._check("Simulación completa de pair-verify (emisor <-> receptor)", run)

    def test_plist_setup(self) -> None:
        def run() -> str:
            ekey = bytes(range(72))
            eiv = bytes(range(16))
            stream_id = 0x1122334455667788 & ((1 << 63) - 1)
            body = build_setup_plist(
                ekey, eiv, stream_id, "AA:BB:CC:DD:EE:FF", "MacBookPro18,3", "Test Sender"
            )
            request = plistlib.loads(body)
            assert isinstance(request, dict)
            assert request["ekey"] == ekey and len(request["ekey"]) == 72
            assert request["eiv"] == eiv and len(request["eiv"]) == 16
            assert request["timingProtocol"] == "NTP"
            assert request["deviceID"] == "AA:BB:CC:DD:EE:FF"
            streams = request["streams"]
            assert isinstance(streams, list) and len(streams) == 2
            video_stream = next(s for s in streams if int(s["type"]) == 110)
            assert int(video_stream["streamConnectionID"]) == stream_id
            audio_stream = next(s for s in streams if int(s["type"]) == 96)
            assert int(audio_stream["audioFormat"]) == 0x100
            # Respuesta de ejemplo con la misma forma que envía el receptor.
            response = plistlib.dumps(
                {
                    "timingPort": 5005,
                    "eventPort": 0,
                    "streams": [
                        {"dataPort": 7100, "type": 110},
                        {"dataPort": 7101, "controlPort": 7102, "type": 96},
                    ],
                },
                fmt=plistlib.FMT_BINARY,
            )
            parsed = parse_setup_response(response)
            assert parsed["video_data_port"] == 7100
            assert parsed["timing_port"] == 5005
            assert parsed["audio_ports"] == {"dataPort": 7101, "controlPort": 7102}
            return (
                f"SETUP bplist {len(body)} B -> ekey/eiv/streams OK; "
                "respuesta parseada (dataPort=7100 timingPort=5005)"
            )

        self._check("plist de SETUP/RECORD y parseo de la respuesta", run)

    def test_key_derivation(self) -> None:
        def run() -> str:
            audio_key = bytes(range(16))
            stream_id = 0x1122334455667788
            key, iv = derive_video_key_iv(self.crypto, audio_key, stream_id)
            expected_key = hashlib.sha512(
                ("AirPlayStreamKey" + str(stream_id)).encode() + audio_key
            ).digest()[:16]
            expected_iv = hashlib.sha512(
                ("AirPlayStreamIV" + str(stream_id)).encode() + audio_key
            ).digest()[:16]
            assert key == expected_key, f"clave de vídeo incorrecta: {key.hex()}"
            assert iv == expected_iv, f"IV de vídeo incorrecto: {iv.hex()}"
            # id sin signo (uint64 alto) debe formatearse como decimal sin signo
            high_id = 0xFFFFFFFFFFFFFFFF
            assert format_uint64(high_id) == "18446744073709551615"
            _, _ = derive_video_key_iv(self.crypto, audio_key, high_id)
            # Mezcla con el secreto ECDH (SHA-512, primeros 16 B)
            secret = bytes(range(32))
            fairplay_key = bytes(range(16, 32))
            mixed = derive_audio_key(self.crypto, fairplay_key, secret)
            assert mixed == hashlib.sha512(fairplay_key + secret).digest()[:16]
            assert derive_audio_key(self.crypto, fairplay_key, None) == fairplay_key
            key16, iv16 = derive_pair_verify_key_iv(self.crypto, secret)
            assert key16 == hashlib.sha512(b"Pair-Verify-AES-Key" + secret).digest()[:16]
            assert iv16 == hashlib.sha512(b"Pair-Verify-AES-IV" + secret).digest()[:16]
            return "videoKey/videoIv, audioKey(+ECDH) y pair-verify key/iv correctos"

        self._check("Derivación de claves (SHA-512) del protocolo", run)

    def test_playfair_dylib(self) -> None:
        if not self.playfair.available:
            self._skip(
                "Librería FairPlay playfair_decrypt",
                f"{self.playfair.error} (ejecuta build_playfair_mac.sh y repite el selftest)",
            )
            return

        def run() -> str:
            key_message = bytearray(FP_HEADER + b"\x00\x00\x00\x00" + bytes(range(148)))
            assert len(key_message) == 164
            assert key_message[4] == 0x03 and key_message[12] < 4
            ekey = bytes((i * 11 + 5) & 0xFF for i in range(72))
            first = self.playfair.decrypt(bytes(key_message), ekey)
            second = self.playfair.decrypt(bytes(key_message), ekey)
            assert len(first) == 16
            assert first == second, "playfair_decrypt no es determinista"
            ekey_changed = bytearray(ekey)
            ekey_changed[20] ^= 0x01  # chunk1 = ekey[16:32] participa en el descifrado
            third = self.playfair.decrypt(bytes(key_message), bytes(ekey_changed))
            assert third != first, "un ekey distinto debería producir una clave distinta"
            return f"playfair_decrypt determinista, clave={first.hex()}"

        self._check("Librería FairPlay v3 (playfair_decrypt por ctypes)", run)

    def test_packetizer_with_ffmpeg(self) -> None:
        ffmpeg = find_ffmpeg(self.args.ffmpeg)
        if ffmpeg is None:
            self._skip("Packetizer H.264 + AES-CTR (vector ffmpeg)", "ffmpeg no encontrado")
            return

        def run() -> str:
            with tempfile.TemporaryDirectory(prefix="airplay_selftest_") as temp_dir:
                video_path = os.path.join(temp_dir, "vector_320x240.h264")
                generate_h264_video(
                    ffmpeg=ffmpeg,
                    width=320,
                    height=240,
                    fps=5,
                    duration=1.0,
                    output_path=video_path,
                    log=self.log,
                    x264_preset="ultrafast",
                    drawtext=False,
                )
                sps, pps, access_units = load_video(video_path, self.log)
                assert nal_unit_type(sps) == NAL_SPS, "el SPS no es NAL type 7"
                assert nal_unit_type(pps) == NAL_PPS, "el PPS no es NAL type 8"
                first_au_types = [nal_unit_type(nal) for nal in access_units[0]]
                assert NAL_SLICE_IDR in first_au_types, (
                    f"el primer access unit no contiene IDR: {first_au_types}"
                )

                # --- paquete de formato: construir y re-parsear como el receptor
                # La cabecera es LITTLE-ENDIAN (payloadSize/NTP/floats) pero los tamaños
                # de SPS/PPS dentro del payload son BIG-ENDIAN. Se comprueban ambos.
                format_timestamp = ntp_now()
                format_packet = build_format_packet(
                    sps, pps, format_timestamp, 320, 240
                )
                info, offset = parse_video_packet(format_packet, 0)
                assert info["payload_type"] == 0x01
                assert info["payload_size"] == len(format_packet) - HEADER_SIZE
                assert struct.unpack("<I", info["header"][0:4])[0] == info["payload_size"], (
                    "payloadSize no está en little-endian"
                )
                assert struct.unpack("<Q", info["header"][8:16])[0] == format_timestamp, (
                    "el timestamp NTP no está en little-endian"
                )
                assert info["header"][6] == 0x16 and info["header"][7] == 0x01
                assert info["floats"]["w1"] == 320.0 and info["floats"]["h1"] == 240.0
                assert info["floats"]["w"] == 320.0 and info["floats"]["h"] == 240.0
                payload = info["payload"]
                assert struct.unpack(">H", payload[6:8])[0] == len(sps), (
                    "el tamaño del SPS debe ser BE16 en payload[6..8)"
                )
                assert struct.unpack(">H", payload[len(sps) + 9:len(sps) + 11])[0] == len(pps), (
                    "el tamaño del PPS debe ser BE16 en payload[sps+9..+11)"
                )
                parsed_sps, parsed_pps = parse_format_payload(payload)
                assert parsed_sps == sps, "el SPS re-parseado no coincide"
                assert parsed_pps == pps, "el PPS re-parseado no coincide"

                # --- paquetes de vídeo: cifrar con keystream continuo y descifrar de referencia
                key = bytes(range(16))
                iv = bytes(range(16, 32))
                sender_stream = PureAesCtrStream(key, iv)  # mismo modelo continuo
                wire = bytearray()
                plain_payloads = bytearray()
                for index, access_unit in enumerate(access_units):
                    # AVCC: longitudes NAL de 4 bytes BIG-ENDIAN (mezcla de endianness
                    # del protocolo; el keystream AES-CTR cubre el payload completo).
                    plain = b"".join(struct.pack(">I", len(nal)) + nal for nal in access_unit)
                    plain_payloads += plain
                    timestamp = ntp_add(ntp_now(), index / 5.0)
                    packet = build_video_packet(
                        access_unit, timestamp, 320, 240, sender_stream
                    )
                    wire += packet
                assert len(wire) > len(plain_payloads), "el wire no contiene payloads"

                # El "receptor de referencia": parsea cabeceras, descifra con un único
                # keystream continuo y convierte AVCC -> Annex-B.
                reference_stream = PureAesCtrStream(key, iv)
                position = 0
                decrypted_all = bytearray()
                video_packets = 0
                idr_found = False
                while position < len(wire):
                    packet_info, position = parse_video_packet(bytes(wire), position)
                    assert packet_info["payload_type"] in (0x00, 0x01)
                    if packet_info["payload_type"] == 0x01:
                        continue
                    video_packets += 1
                    decrypted = reference_stream.crypt(packet_info["payload"])
                    decrypted_all += decrypted
                    annexb = avcc_to_annexb(decrypted)
                    nal_types = annexb_to_nal_types(annexb)
                    assert nal_types, "un paquete descifrado no contiene NALs"
                    if NAL_SLICE_IDR in nal_types:
                        idr_found = True
                assert video_packets == len(access_units), (
                    f"paquetes de vídeo={video_packets}, access units={len(access_units)}"
                )
                assert bytes(decrypted_all) == bytes(plain_payloads), (
                    "el descifrado de referencia no reproduce el AVCC original"
                )
                assert idr_found, "no se encontró ningún IDR en los paquetes descifrados"

                # --- variante big-endian explícita (sólo para --endian be; no es el
                # protocolo real) comprueba que el parser respeta el endianness pedido.
                be_packet = build_format_packet(sps, pps, ntp_now(), 320, 240, endian="be")
                be_info, _ = parse_video_packet(be_packet, 0, endian="be")
                assert be_info["payload_type"] == 0x01
                assert be_info["floats"]["w1"] == 320.0
                assert struct.unpack(">I", be_info["header"][0:4])[0] == be_info["payload_size"]

                return (
                    f"{len(access_units)} access units, SPS={len(sps)}B PPS={len(pps)}B, "
                    f"{video_packets} paquetes descifrados con el descifrador de referencia, "
                    "IDR OK, cabecera LE y tamaños SPS/PPS/AVCC BE"
                )

        self._check("Packetizer H.264 + AES-CTR LE con vector generado por ffmpeg", run)

    def run(self) -> int:
        self.log.info("=" * 78)
        self.log.info("SELFTEST del emisor AirPlay (sin receptor): cripto, paquetes y packetizer")
        self.log.info("=" * 78)
        started = time.monotonic()
        self.test_aes128_fips197()
        self.test_aes_ctr_nist()
        self.test_aes_ctr_continuous()
        self.test_aes_ctr_keystream_offset()
        self.test_ed25519_rfc8032()
        self.test_x25519_rfc7748()
        self.test_pair_verify_simulation()
        self.test_plist_setup()
        self.test_key_derivation()
        self.test_playfair_dylib()
        self.test_packetizer_with_ffmpeg()
        elapsed = time.monotonic() - started

        passed = sum(1 for _, status, _ in self.results if status == "PASS")
        failed = sum(1 for _, status, _ in self.results if status == "FAIL")
        skipped = sum(1 for _, status, _ in self.results if status == "SKIP")
        self.log.info("-" * 78)
        for name, status, detail in self.results:
            mark = {"PASS": "OK  ", "FAIL": "FALLO", "SKIP": "SKIP"}[status]
            self.log.info(f"  [{mark}] {name}" + (f" — {detail}" if detail else ""))
        self.log.info("-" * 78)
        self.log.info(
            f"selftest: {passed} PASS, {failed} FAIL, {skipped} SKIP en {elapsed:.2f}s"
        )
        if failed:
            self.log.error("SELFTEST: FALLO")
            return 1
        if skipped:
            self.log.warn(
                "SELFTEST: OK con avisos "
                f"({skipped} test(s) omitido(s); ver detalle arriba)"
            )
        else:
            self.log.info("SELFTEST: OK")
        return 0


# --------------------------------------------------------------------------- CLI


def build_argument_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Emisor AirPlay 1 sintético para validar el receptor (screen mirroring) del "
            "proyecto AirPlay Receiver Ultimate."
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__.split("Uso rápido:")[1] if "Uso rápido:" in __doc__ else None,
    )
    parser.add_argument("--host", default=os.environ.get("AIRPLAY_HOST", DEFAULT_HOST),
                        help=f"IP del receptor (por defecto {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=int(os.environ.get("AIRPLAY_PORT", DEFAULT_PORT)),
                        help=f"puerto RTSP/HTTP del receptor (por defecto {DEFAULT_PORT})")
    parser.add_argument("--duration", type=float, default=6.0,
                        help="duración del vídeo de prueba en segundos (por defecto 6)")
    parser.add_argument("--fps", type=int, default=30, help="frames por segundo (por defecto 30)")
    parser.add_argument("--width", type=int, default=1920, help="ancho del vídeo (por defecto 1920)")
    parser.add_argument("--height", type=int, default=1080, help="alto del vídeo (por defecto 1080)")
    parser.add_argument("--x264-preset", default="veryfast", help="preset de libx264")
    parser.add_argument("--no-drawtext", action="store_true",
                        help="no añadir frame counter sobre el patrón testsrc2")
    parser.add_argument("--ffmpeg", default=None, help=f"ruta de ffmpeg (por defecto {DEFAULT_FFMPEG})")
    parser.add_argument("--video-file", default=None,
                        help="usar un .h264 Annex-B ya existente en vez de generar uno con ffmpeg")
    parser.add_argument("--video-out", default=None,
                        help="ruta del .h264 generado (por defecto /tmp/airplay_test_video_<ts>.h264)")
    parser.add_argument("--keep-video", action="store_true",
                        help="(por defecto el vídeo generado se conserva como evidencia)")
    parser.add_argument("--skip-video", action="store_true",
                        help="hacer handshake+SETUP+RECORD pero no enviar vídeo")
    parser.add_argument("--handshake-only", action="store_true",
                        help="sólo pairing + fp-setup + derivación de claves")
    parser.add_argument("--skip-pairing", action="store_true",
                        help="omitir pair-setup/pair-verify (para receptores sin pairing; "
                             "la clave se deriva sin mezclar el secreto ECDH)")
    parser.add_argument("--legacy-http-setup", action="store_true",
                        help="usar las rutas antiguas POST /setup, POST /record y POST /teardown "
                             "en lugar de los métodos RTSP SETUP/RECORD/TEARDOWN")
    parser.add_argument("--endian", choices=("be", "le"), default="le",
                        help="endianness de payloadSize/NTP/floats de la cabecera de vídeo. "
                             "El protocolo real (macOS/UxPlay y el receptor Kotlin actual) usa 'le'; "
                             "'be' sólo se conserva para experimentos")
    parser.add_argument("--stream-id", default=None,
                        help="streamConnectionID fijo (decimal o 0xHEX); por defecto aleatorio")
    parser.add_argument("--device-id", default="AA:BB:CC:DD:EE:FF", help="deviceID del SETUP")
    parser.add_argument("--model", default="MacBookPro18,3", help="model del SETUP")
    parser.add_argument("--name", default="AirPlay Test Sender", help="name del SETUP")
    parser.add_argument("--timeout", type=float, default=10.0,
                        help="timeout de socket en segundos (por defecto 10)")
    parser.add_argument("--hold-after", type=float, default=0.3,
                        help="segundos a mantener el socket de vídeo tras el último frame")
    parser.add_argument("--send-streaming-report", action="store_true",
                        help="enviar paquetes 0x05 de streaming report (1/segundo, informativo)")
    parser.add_argument("--verbose", "-v", action="store_true", help="log detallado (DEBUG)")
    parser.add_argument("--log-file", default=None,
                        help="fichero de log (por defecto /tmp/airplay_test_sender_<ts>.log)")
    parser.add_argument("--no-auto-install-crypto", action="store_true",
                        help="no intentar `pip3 install --user cryptography` si falta")
    parser.add_argument("--selftest", action="store_true",
                        help="ejecutar la batería local de verificación (no toca la red)")
    return parser


def parse_stream_id(value: Optional[str]) -> Optional[int]:
    if value is None:
        return None
    try:
        if value.lower().startswith("0x"):
            return int(value, 16)
        return int(value, 10)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f"stream-id inválido: {value!r}") from exc


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_argument_parser()
    args = parser.parse_args(argv)
    try:
        args.stream_id = parse_stream_id(args.stream_id)
    except argparse.ArgumentTypeError as exc:
        parser.error(str(exc))

    if args.selftest:
        if args.log_file is None:
            args.log_file = os.path.join(
                tempfile.gettempdir(), f"airplay_selftest_{int(time.time())}.log"
            )
    elif args.log_file is None:
        args.log_file = os.path.join(
            tempfile.gettempdir(), f"airplay_test_sender_{int(time.time())}.log"
        )

    log = Log(verbose=args.verbose, logfile=args.log_file)
    log.info(f"log completo en {args.log_file}")
    crypto = Crypto(log, auto_install=not args.no_auto_install_crypto)
    try:
        if args.selftest:
            return SelfTestRunner(args, log, crypto).run()
        return AirPlayTestSender(args, log, crypto).run()
    finally:
        log.close()


if __name__ == "__main__":
    sys.exit(main())
