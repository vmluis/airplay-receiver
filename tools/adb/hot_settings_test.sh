#!/usr/bin/env bash
# Debug-only QA helper: verifies that settings changes are applied live (hot) without
# restarting the receiver. Requires the DEBUG APK (the release build has no debug hook).
#
#   bash tools/adb/hot_settings_test.sh [serial] [--restore]
set -uo pipefail
SERIAL="${1:-${ANDROID_SERIAL:-}}"
if [ -z "$SERIAL" ]; then
    echo "ERROR: define SERIAL (o ANDROID_SERIAL) con el serial ADB del dispositivo." >&2
    exit 2
fi
PKG="com.airplay.tv.debug"
RCV="$PKG/com.airplay.tv.app.DebugSettingsReceiver"
ACTION="com.airplay.tv.debug.SET_SETTING"
RESTORE=0; [[ "${2:-}" == "--restore" ]] && RESTORE=1

: "${TV_IP:?Define TV_IP with the address of the TV}"

setv() { adb -s "$SERIAL" shell am broadcast -a "$ACTION" -n "$RCV" --es key "$1" --es value "$2" >/dev/null; }
info() {
  python3 - "$1" <<'PY'
import os, socket, plistlib, sys
def get_info():
    s=socket.create_connection((os.environ["TV_IP"],7000),timeout=5)
    s.sendall(b'GET /info HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n')
    data=b''
    while b'\r\n\r\n' not in data: data+=s.recv(65536)
    head,_,rest=data.partition(b'\r\n\r\n')
    cl=int([l for l in head.decode().split('\r\n') if l.lower().startswith('content-length')][0].split(':')[1])
    body=rest
    while len(body)<cl: body+=s.recv(65536)
    s.close(); return plistlib.loads(body[:cl])
p=get_info(); d=p.get('displays',[{}])[0]
print(f"{sys.argv[1]}: display={d.get('width')}x{d.get('height')} maxFPS={d.get('maxFPS')} "
      f"audio={'yes' if 'audioFormats' in p else 'no'} name={p.get('name')}")
PY
}
if [[ $RESTORE -eq 1 ]]; then
  setv mirror_resolution auto; setv mirror_max_fps 0; setv audio_enabled true
  setv latency_profile balanced; setv receiver_name "AirPlay Receiver"
  sleep 2; info "restored"; exit 0
fi
info "before"
setv mirror_resolution 720p; setv mirror_max_fps 30; setv audio_enabled false
sleep 2; info "after (720p/30/audio-off)"
setv mirror_resolution auto; setv mirror_max_fps 0; setv audio_enabled true
sleep 2; info "restored"
