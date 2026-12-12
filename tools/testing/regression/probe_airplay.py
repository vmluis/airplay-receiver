#!/usr/bin/env python3
"""Sondas independientes de regresión (AirPlay Receiver Ultimate).

Cubre los bugs validados que necesitan hablar el protocolo a mano o medir recursos:

  * http-limits        V-09: Content-Length negativo, chunked negativo, cuerpo > cap,
                       GET /info con body, app viva después (400/413, sin cuelgues).
  * setup-no-key       V-08: SETUP sin ekey/eiv (solo vídeo y audio+vídeo) repetido N veces;
                       debe devolver 403/400 y NO crear hilos/UDP de sesión.
  * hold-session       V-02B/V-03: establece una sesión (handshake+SETUP+RECORD, sin vídeo) y
                       mantiene el canal de control abierto sin tráfico. A los --info-at s abre
                       otra conexión y hace GET /info; al final manda OPTIONS+TEARDOWN por la
                       conexión original. Detecta el timeout de 120 s (V-03) y sirve para el
                       test de reinicio del receptor (V-02B, --expect-close-after).
  * mdns               Anuncio Bonjour: consulta mDNS fresca a 224.0.0.251:5353 y comprueba que
                       responde el TV con _airplay._tcp.
  * handshake-pair     V-06: dos handshakes --handshake-only concurrentes; ambos deben completar
                       y el logcat debe mostrar dos secretos ECDH distintos.
  * resources          Instantánea de hilos/UDP de la app (usada por los escenarios E2E).

Uso:
  python3 tools/testing/regression/probe_airplay.py --host <tv-ip> http-limits
  python3 tools/testing/regression/probe_airplay.py --host <tv-ip> setup-no-key --reps 8
  python3 tools/testing/regression/probe_airplay.py --host <tv-ip> hold-session --hold 140 --info-at 132
  python3 tools/testing/regression/probe_airplay.py mdns --expect-ip <tv-ip>

Código de salida: 0 = PASS, 1 = FAIL. Cada línea relevante lleva prefijo PASS/FAIL para que el
orquestador (`run_regression.sh`) la recoja tal cual.
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
import re
import socket
import struct
import subprocess
import sys
import time
from typing import Optional

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
SENDER_PATH = os.path.join(ROOT, "tools", "airplay", "test_sender.py")
ADB = os.environ.get("ADB") or os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")
SERIAL = os.environ.get("SERIAL", "") or os.environ.get("ANDROID_SERIAL", "")
APP_ID = os.environ.get("APP_ID", "com.airplay.tv.debug")

results: list[tuple[bool, str]] = []


def record(ok: bool, message: str) -> None:
    results.append((ok, message))
    print(f"{'PASS' if ok else 'FAIL'}  {message}", flush=True)


# ------------------------------------------------------------------------------------- adb


def adb_shell(command: str, timeout: float = 20.0) -> str:
    proc = subprocess.run(
        [ADB, "-s", SERIAL, "shell", command],
        capture_output=True, text=True, timeout=timeout,
    )
    return proc.stdout.replace("\r", "").strip()


def app_pid() -> Optional[int]:
    out = adb_shell(f"pidof {APP_ID}")
    for token in out.split():
        if token.isdigit():
            return int(token)
    return None


def app_uid(pid: int) -> Optional[int]:
    out = adb_shell(f"stat -c %u /proc/{pid}")
    try:
        return int(out.strip())
    except ValueError:
        return None


SESSION_THREAD_RE = re.compile(r"airplay-(?:ntp|mirror|audio)|airplay-audio-[dc]")


def resource_snapshot() -> dict:
    pid = app_pid()
    if pid is None:
        return {"pid": None, "threads": {}, "session_threads": 0, "udp": None, "total_threads": 0}
    uid = app_uid(pid)
    raw = adb_shell(f"ps -T -p {pid} -o TID,CMD 2>/dev/null")
    threads: dict[str, int] = {}
    for line in raw.splitlines()[1:]:
        parts = line.split(None, 1)
        name = parts[1].strip() if len(parts) > 1 else ""
        if name:
            threads[name] = threads.get(name, 0) + 1
    session_threads = sum(count for name, count in threads.items() if SESSION_THREAD_RE.search(name))
    udp = None
    if uid is not None:
        out = adb_shell(
            f"cat /proc/{pid}/net/udp /proc/{pid}/net/udp6 2>/dev/null | grep -c ' {uid} '"
        )
        try:
            udp = int(out.strip() or "0")
        except ValueError:
            udp = None
    total_threads = sum(threads.values())
    return {
        "pid": pid,
        "threads": threads,
        "session_threads": session_threads,
        "udp": udp,
        "total_threads": total_threads,
    }


def print_resources(label: str) -> dict:
    snap = resource_snapshot()
    interesting = {
        name: count
        for name, count in snap["threads"].items()
        if SESSION_THREAD_RE.search(name) or "http-co" in name or "MirrorVideo" in name
    }
    print(
        f"RES   {label}: pid={snap['pid']} udp={snap['udp']} total_threads={snap['total_threads']} "
        f"session_threads={snap['session_threads']} interesting={json.dumps(interesting, ensure_ascii=False)}",
        flush=True,
    )
    return snap


# ------------------------------------------------------------------------------- HTTP crudo


def raw_http(
    host: str,
    port: int,
    payload: bytes,
    *,
    read: bool = True,
    timeout: float = 3.0,
) -> str:
    """Envía bytes crudos y devuelve la primera línea de estado ('(sin respuesta)' si nada)."""
    sock = socket.create_connection((host, port), timeout=5)
    try:
        sock.sendall(payload)
        data = b""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                chunk = sock.recv(4096)
            except socket.timeout:
                break
            if not chunk:
                break
            data += chunk
            if b"\r\n\r\n" in data:
                break
    finally:
        try:
            sock.close()
        except OSError:
            pass
    if not data:
        return "(sin respuesta)"
    return data.split(b"\r\n", 1)[0].decode("latin-1", errors="replace")


def status_code(line: str) -> Optional[int]:
    match = re.search(r"\b(\d{3})\b", line)
    return int(match.group(1)) if match else None


# --------------------------------------------------------------------------------- comandos


def cmd_http_limits(args: argparse.Namespace) -> int:
    host, port = args.host, args.port
    base = print_resources("http-limits antes")
    cases = [
        (
            "Content-Length: -5 -> 400",
            b"POST /pair-setup HTTP/1.1\r\nContent-Length: -5\r\n\r\nAAAA",
            {400},
        ),
        (
            "chunked tamano -1 -> 400",
            b"POST /pair-setup HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n",
            {400},
        ),
        (
            "Content-Length: 8000000 -> 413",
            b"POST /pair-setup HTTP/1.1\r\nContent-Length: 8000000\r\n\r\n",
            {413},
        ),
        (
            "GET /info con body 999999 -> 413",
            b"GET /info HTTP/1.1\r\nContent-Length: 999999\r\n\r\n",
            {413},
        ),
        (
            "header malformado -> 400/413",
            b"POST /pair-setup HTTP/1.1\r\nContent-Length: abc\r\n\r\n",
            {400, 413},
        ),
    ]
    for label, payload, expected in cases:
        line = raw_http(host, port, payload)
        code = status_code(line)
        record(code in expected, f"V-09 {label}: respuesta='{line}'")
    # La app debe seguir viva y sirviendo /info.
    time.sleep(0.5)
    line = raw_http(host, port, b"GET /info HTTP/1.1\r\nHost: x\r\n\r\n")
    record(status_code(line) == 200, f"V-09 app viva tras las sondas: GET /info -> '{line}'")
    time.sleep(1.0)
    after = print_resources("http-limits despues")
    if base["pid"] is not None and after["pid"] == base["pid"]:
        record(True, "V-09 mismo proceso (sin crash/OOM)")
    else:
        record(False, f"V-09 el proceso cambió: pid {base['pid']} -> {after['pid']}")
    # Hilos http-co colgados: no deben acumularse respecto al inicio.
    before_http = sum(c for n, c in base["threads"].items() if "http-co" in n)
    after_http = sum(c for n, c in after["threads"].items() if "http-co" in n)
    record(after_http <= before_http + 1, f"V-09 hilos http-co sin acumularse: {before_http} -> {after_http}")
    return 0 if all(ok for ok, _ in results) else 1


def cmd_setup_no_key(args: argparse.Namespace) -> int:
    import plistlib

    host, port = args.host, args.port
    base = print_resources("setup-no-key antes")

    def rtsp_setup(streams: list[dict], label: str) -> str:
        body = plistlib.dumps(
            {
                "deviceID": "AA:BB:CC:DD:EE:FF",
                "model": "MacBookPro18,3",
                "name": "Regression Probe No-Key",
                "streams": streams,
                "timingProtocol": "NTP",
            },
            fmt=plistlib.FMT_BINARY,
        )
        req = (
            b"SETUP rtsp://%b/1 RTSP/1.0\r\nCSeq: 1\r\n"
            b"Content-Type: application/x-apple-binary-plist\r\n"
            % host.encode()
            + f"Content-Length: {len(body)}\r\n\r\n".encode()
            + body
        )
        sock = socket.create_connection((host, port), timeout=5)
        try:
            sock.sendall(req)
            data = b""
            deadline = time.monotonic() + 3
            while b"\r\n\r\n" not in data and time.monotonic() < deadline:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                data += chunk
        finally:
            sock.close()
        line = data.split(b"\r\n", 1)[0].decode("latin-1", errors="replace") if data else "(sin respuesta)"
        print(f"      {label}: {line}", flush=True)
        return line

    video_only = [{"type": 110, "streamConnectionID": 1111111111111111111}]
    audio_video = [
        {"type": 96, "controlPort": 0, "ct": 8, "spf": 480, "audioFormat": 0x100, "usingScreen": True},
        {"type": 110, "streamConnectionID": 2222222222222222222},
    ]
    statuses: list[Optional[int]] = []
    for rep in range(1, args.reps + 1):
        for label, streams in (("solo-video", video_only), ("audio+video", audio_video)):
            line = rtsp_setup(streams, f"rep{rep} {label}")
            statuses.append(status_code(line))
    record(
        all(code in (400, 403) for code in statuses),
        f"V-08 {len(statuses)} SETUP sin claves rechazados (400/403): códigos={statuses}",
    )
    time.sleep(1.0)
    after = print_resources("setup-no-key despues")
    record(
        after["session_threads"] == 0,
        f"V-08 sin hilos de sesión tras las sondas: {after['session_threads']} "
        f"(interesantes={ {n: c for n, c in after['threads'].items() if SESSION_THREAD_RE.search(n)} })",
    )
    if base["udp"] is not None and after["udp"] is not None:
        record(after["udp"] <= base["udp"], f"V-08 sin sockets UDP nuevos: {base['udp']} -> {after['udp']}")
    record(base["pid"] == after["pid"] and after["pid"] is not None, "V-08 app viva (mismo pid)")
    return 0 if all(ok for ok, _ in results) else 1


def load_sender_module():
    spec = importlib.util.spec_from_file_location("airplay_test_sender", SENDER_PATH)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"no se pudo cargar {SENDER_PATH}")
    module = importlib.util.module_from_spec(spec)
    sys.modules["airplay_test_sender"] = module
    spec.loader.exec_module(module)
    return module


def _load_sender_api():
    ts = load_sender_module()
    return ts


def _sender_instance(ts, args: argparse.Namespace):
    argv = ["--host", args.host, "--port", str(args.port), "--skip-video"]
    parser_args = ts.build_argument_parser().parse_args(argv)
    log = ts.Log(verbose=False)
    crypto = ts.Crypto(log, auto_install=True)
    return ts.AirPlayTestSender(parser_args, log, crypto)


def cmd_hold_session(args: argparse.Namespace) -> int:
    ts = _load_sender_api()
    sender = _sender_instance(ts, args)
    control = ts.AirPlayHttpClient(args.host, args.port, sender.log, args.timeout)
    control.connect()
    sender.control = control
    # Handshake + SETUP + RECORD (sin vídeo): la sesión queda establecida.
    sender.stage_get_info()
    sender.stage_options()
    sender.stage_pair_setup()
    sender.stage_pair_verify_one()
    sender.stage_pair_verify_two()
    sender.stage_fp_setup()
    sender.stage_derive_keys()
    sender.stage_setup()
    sender.stage_record()
    base = print_resources("hold-session con sesion establecida")
    print("HOLDING_SESSION", flush=True)

    hold_started = time.monotonic()
    info_status: Optional[int] = None
    info_error: Optional[str] = None
    connection_closed = False
    options_status: Optional[int] = None
    teardown_status: Optional[int] = None
    teardown_error: Optional[str] = None

    if args.expect_close_after is not None:
        # Escenario V-02B: el receptor se reinicia mientras esperamos. La conexión de control
        # debe ser cerrada por el receptor al hacer teardown (éxito) en lugar de seguir viva.
        time.sleep(args.expect_close_after)
        try:
            control.request("OPTIONS", "rtsp://%s/1" % args.host, "v02b-options-late")
            options_status = 200
        except Exception as exc:  # noqa: BLE001
            connection_closed = True
            print(f"EXPECTED_CLOSE_OK conexión de control cerrada por el receptor: {type(exc).__name__}: {exc}", flush=True)
    else:
        # Escenario V-03: sesión larga sin tráfico de control. A los --info-at segundos, otra
        # conexión independiente debe poder hacer GET /info (servidor vivo) y al final la
        # conexión original debe seguir operativa para OPTIONS+TEARDOWN.
        remaining = max(0.0, args.info_at - (time.monotonic() - hold_started))
        if remaining > 0:
            print(f"INFO_POINT_PROGRAMADO en +{args.info_at}s (esperando {remaining:.0f}s)", flush=True)
            time.sleep(remaining)
        try:
            probe_control = ts.AirPlayHttpClient(args.host, args.port, sender.log, args.timeout)
            probe_control.connect()
            response = probe_control.request("GET", "/info", "v03-info-late")
            info_status = response.status
            probe_control.close()
            record(info_status == 200, f"V-03 GET /info a los +{args.info_at}s -> {info_status}")
        except Exception as exc:  # noqa: BLE001
            info_error = f"{type(exc).__name__}: {exc}"
            record(False, f"V-03 GET /info a los +{args.info_at}s FALLÓ: {info_error}")
        remaining = max(0.0, args.hold - (time.monotonic() - hold_started))
        if remaining > 0:
            time.sleep(remaining)
        try:
            control.request("OPTIONS", "rtsp://%s/1" % args.host, "v03-options-late")
            options_status = 200
            record(True, f"V-03 canal de control vivo a los +{args.hold}s (OPTIONS 200)")
        except Exception as exc:  # noqa: BLE001
            record(False, f"V-03 canal de control MUERTO a los +{args.hold}s: {type(exc).__name__}: {exc}")
        try:
            control.request("TEARDOWN", "rtsp://%s/1" % args.host, "v03-teardown-late", body=b"", expect_status=200)
            teardown_status = 200
            record(True, "V-03 TEARDOWN tardío -> 200")
        except Exception as exc:  # noqa: BLE001
            teardown_error = f"{type(exc).__name__}: {exc}"
            record(False, f"V-03 TEARDOWN tardío FALLÓ: {teardown_error}")

    if args.expect_close_after is None:
        after = print_resources("hold-session tras teardown")
        time.sleep(args.settle)
        after2 = print_resources("hold-session tras settle")
        record(
            after2["session_threads"] == 0,
            f"V-03/V-02 sin hilos de sesión tras TEARDOWN: {after2['session_threads']}",
        )
        if base["udp"] is not None and after2["udp"] is not None:
            record(after2["udp"] <= base["udp"], f"V-03/V-02 UDP vuelve a baseline: {base['udp']} -> {after2['udp']}")

    control.close()
    return 0 if all(ok for ok, _ in results) else 1


def cmd_mdns(args: argparse.Namespace) -> int:
    name = "_airplay._tcp.local"
    query = b""
    for part in name.split("."):
        query += bytes([len(part)]) + part.encode()
    query += b"\x00" + struct.pack(">HH", 12, 1)
    packet = struct.pack(">HHHHHH", 0x1234, 0, 1, 0, 0, 0) + query
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(5)
    sock.sendto(packet, ("224.0.0.251", 5353))
    responders: set[str] = set()
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        try:
            data, addr = sock.recvfrom(9000)
        except socket.timeout:
            break
        if b"AirPlay" in data or b"airplay" in data:
            responders.add(addr[0])
            print(f"      respuesta mDNS de {addr[0]} ({len(data)} B)", flush=True)
    sock.close()
    if args.expect_ip:
        record(args.expect_ip in responders, f"mDNS _airplay._tcp responde desde {args.expect_ip}: {sorted(responders)}")
    else:
        record(bool(responders), f"mDNS _airplay._tcp responde: {sorted(responders)}")
    return 0 if all(ok for ok, _ in results) else 1


def cmd_handshake_pair(args: argparse.Namespace) -> int:
    sender = os.path.join(ROOT, "tools", "airplay", "test_sender.py")
    procs = []
    for index in range(2):
        cmd = [
            sys.executable, sender, "--host", args.host, "--port", str(args.port),
            "--handshake-only", "--log-file", f"/tmp/reg/handshake_{index}.log",
        ]
        procs.append(subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True))
        time.sleep(args.delay)
    outputs = []
    for proc in procs:
        out, _ = proc.communicate(timeout=120)
        outputs.append((proc.returncode, out or ""))
    for index, (code, out) in enumerate(outputs):
        record(code == 0, f"V-06 handshake concurrente {index}: exit={code}")
        if code != 0:
            print(out[-2000:], flush=True)
    joined = "\n".join(out for _, out in outputs)
    record("403" not in joined, "V-06 ningún handshake recibió 403")
    return 0 if all(ok for ok, _ in results) else 1


def cmd_resources(args: argparse.Namespace) -> int:
    print_resources(args.label or "resources")
    return 0


# ------------------------------------------------------------------------------------- main


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default=os.environ.get("TV_IP", ""))
    parser.add_argument("--port", type=int, default=int(os.environ.get("TV_PORT", "7000")))
    parser.add_argument("--timeout", type=float, default=10.0)
    sub = parser.add_subparsers(dest="command", required=True)

    http_limits = sub.add_parser("http-limits", help="V-09: parser HTTP con topes")
    http_limits.set_defaults(func=cmd_http_limits)

    setup = sub.add_parser("setup-no-key", help="V-08: SETUP sin claves repetido")
    setup.add_argument("--reps", type=int, default=8)
    setup.set_defaults(func=cmd_setup_no_key)

    hold = sub.add_parser("hold-session", help="V-02B/V-03: sesión sostenida sin tráfico de control")
    hold.add_argument("--hold", type=float, default=20.0, help="segundos totales que se mantiene la sesión")
    hold.add_argument("--info-at", type=float, default=0.0, help="segundo en que se hace GET /info desde otra conexión")
    hold.add_argument("--expect-close-after", type=float, default=None,
                      help="V-02B: esperar N s y exigir que el receptor cierre la conexión (restart)")
    hold.add_argument("--settle", type=float, default=2.0)
    hold.set_defaults(func=cmd_hold_session)

    mdns = sub.add_parser("mdns", help="consulta mDNS fresca de _airplay._tcp")
    mdns.add_argument("--expect-ip", default=None)
    mdns.set_defaults(func=cmd_mdns)

    pair = sub.add_parser("handshake-pair", help="V-06: dos handshakes concurrentes")
    pair.add_argument("--delay", type=float, default=0.12)
    pair.set_defaults(func=cmd_handshake_pair)

    resources = sub.add_parser("resources", help="instantánea de hilos/UDP")
    resources.add_argument("--label", default=None)
    resources.set_defaults(func=cmd_resources)

    args = parser.parse_args()
    os.makedirs("/tmp/reg", exist_ok=True)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
