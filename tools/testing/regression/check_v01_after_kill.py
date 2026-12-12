#!/usr/bin/env python3
"""Analiza el logcat del escenario V-01 después del `kill -9` del emisor C.

Un cierre de C no debe tocar el pipeline del emisor D: entre el kill y la parada explícita
provocada por el propio TEARDOWN de D, el decodificador debe seguir trabajando y no debe
aparecer una parada/liberación del pipeline.

Uso: check_v01_after_kill.py <logcat> <HH:MM:SS del kill>
Salida: líneas KEY=VALUE (la última línea es VERDICT=PASS|FAIL).
"""
import re
import sys

log_path, kill_time = sys.argv[1], sys.argv[2]
lines = open(log_path, errors="replace").read().splitlines()
line_re = re.compile(r"^\d\d-\d\d (\d\d:\d\d:\d\d\.\d+) ")


def timestamp(line: str):
    match = line_re.match(line)
    return match.group(1) if match else None


after = [(timestamp(ln), ln) for ln in lines]
after = [(ts, ln) for ts, ln in after if ts is not None and ts >= kill_time]

decoded_after = []
for ts, ln in after:
    if "VideoDecoder" in ln and "diag decodedFps" in ln:
        match = re.search(r"decodedFps=([0-9.]+)", ln)
        if match and float(match.group(1)) >= 55:
            decoded_after.append((ts, float(match.group(1))))

explicit_stop = next(
    (ts for ts, ln in after if "Video stream stopped explicitly" in ln),
    None,
)
early_teardown = [
    (ts, ln.strip())
    for ts, ln in after
    if re.search(r"Stopping video pipeline|release\(\): decoder released|Playback active=false", ln)
    and (explicit_stop is None or ts < explicit_stop)
]
stale_ignored = any("Ignoring onStreamStopped() from a stale video receiver" in ln for _, ln in after)
takeover = any("Sender takeover" in ln or "replaces session of" in ln for _, ln in after)

frames = []
for ts, ln in after:
    match = re.search(r"decodedFrames=(\d+)", ln)
    if match and "VideoDecoder" in ln:
        frames.append(int(match.group(1)))
frames_after = max(frames) if frames else 0

print(f"KILL_TIME={kill_time}")
print(f"DECODED_SAMPLES_AFTER_KILL={len(decoded_after)}")
print(f"EXPLICIT_STOP_AFTER_KILL={explicit_stop or 'none'}")
print(f"EARLY_TEARDOWN_COUNT={len(early_teardown)}")
for ts, ln in early_teardown[:5]:
    print(f"EARLY_TEARDOWN_LINE={ts} {ln}")
print(f"STALE_IGNORED={1 if stale_ignored else 0}")
print(f"TAKEOVER={1 if takeover else 0}")
print(f"MAX_FRAMES_AFTER_KILL={frames_after}")
ok = len(decoded_after) >= 1 and len(early_teardown) == 0
print(f"VERDICT={'PASS' if ok else 'FAIL'}")
