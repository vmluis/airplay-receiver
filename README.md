# AirPlay Receiver

An Android TV application that turns a Google TV device into an AirPlay
destination. Open Screen Mirroring on a Mac or iPhone, pick the TV from the
list, and the screen appears on the television, decoded in hardware, with no
extra hardware in between.

The protocol is implemented from the wire in Kotlin: Bonjour advertisement,
HTTP/RTSP, legacy pairing, the FairPlay key exchange and the encrypted H.264
stream. Only the FairPlay primitive itself is vendored C, taken from UxPlay with
its licence intact.

## Status

Working, and honest about what that means:

- The receiver advertises `_airplay._tcp`, answers `GET /info`, completes
  `pair-setup` and the FairPlay v3 handshake, and accepts `SETUP`/`RECORD`.
- Screen mirroring from a macOS sender has been verified on a Chromecast HD
  running Google TV: 1920×1080, H.264 decoded by `MediaCodec`, rendered through
  OpenGL ES, around 60 fps with the frame pacing on. A synthetic sender has
  driven the same path at 1080p30 with zero dropped frames.
- Audio: the AAC-ELD stream is received and drained, but there is no decoder or
  renderer behind it yet. Video only for now.
- iPhone and iPad have not been tested, and an Apple sender that negotiates
  FairPlay v2 instead of v3 gets a 403.
- One session at a time, no AirPlay 2, no multi-room, no HDR/4K.

The TV used for development is a 1.4 GB, 4-core A55 device, which sets the
budget the whole design aims at: no copies to bitmaps, one decode, one draw.

## How it works

```
sender (macOS / iOS)
   │  Bonjour _airplay._tcp :7000
   ▼
:discovery   JmDNS advertisement, exact TXT records
   │
   ▼
:network     HTTP/RTSP server on 7000, one thread per connection, keep-alive
   │
   ▼
:protocol    /info, /pair-setup, /pair-verify, /fp-setup, /setup, /record,
             /feedback, /flush, /teardown, /volume …
   │            ├─ identity and capabilities          (InfoHandlers)
   │            ├─ Ed25519 / X25519 legacy pairing    (PairingManager)
   │            ├─ FairPlay v3 via JNI                (FairPlayEngine + libairplayfair)
   │            └─ session keys, NTP timing
   │
   ▼
             TCP video stream: 128-byte header + AES-128-CTR payload
   │
   ▼
:video       H.264 in MediaCodec, output to a Surface
   │
   ▼
:renderer    SurfaceTexture + EGL + GLES2, FIT/FILL/CROP/zoom, colour controls
   │
   ▼
             the TV screen
```

A foreground service owns the server, the advertisement and the pipeline, so
closing the UI does not stop the receiver. Identity (`deviceid`, Ed25519 key) is
generated once and kept, so the sender recognises the same receiver after a
reboot.

Session key derivation, in short: the 72-byte `ekey` from `SETUP` is unwrapped by
the FairPlay primitive into a 16-byte audio key, mixed with the pairing secret if
there was one, and the video key and IV are derived from
`SHA-512("AirPlayStreamKey" | streamConnectionID | audioKey)` and its `…IV`
counterpart. The AES-CTR counter runs continuously across packets. Details are
in [`docs/protocol.md`](docs/protocol.md).

## Modules

Fourteen Gradle modules, each with one job:

| Module | Responsibility |
| --- | --- |
| `:app` | TV application, foreground service, state UI, pipeline wiring |
| `:core` | AirPlay constants, receiver identity, shared status, logs, crypto |
| `:network` | HTTP/RTSP server and parser |
| `:discovery` | Bonjour advertisement over JmDNS |
| `:protocol` | Everything AirPlay: handlers, pairing, FairPlay, media streams, NTP |
| `:video` | H.264 decoding with `MediaCodec`, SPS parsing, statistics |
| `:renderer` | OpenGL ES render thread, shaders, frame counters |
| `:imageprocessing` | Scale modes, zoom/pan, colour pipeline |
| `:settings` | Persistent preferences |
| `:audio`, `:capture`, `:performance`, `:ui`, `:testing` | Placeholders for the next layers |

`docs/architecture.md` has the module graph, the thread model and the session
flow.

## Building

Requires the Android SDK with platform 36, build-tools 36, NDK 29 and CMake 4,
and JDK 17. The wrapper pins Gradle 9.6 and AGP 9.5.3.

```sh
# debug APK for the TV
./gradlew :app:assembleDebug

# signed release (keystore and passwords are read from the environment)
AIRPLAY_KEYSTORE_FILE=~/keystore/release.jks \
AIRPLAY_KEYSTORE_PASSWORD=… AIRPLAY_KEY_ALIAS=… AIRPLAY_KEY_PASSWORD=… \
./gradlew :app:assembleRelease
```

Install and start it:

```sh
export ANDROID_SERIAL=<serial of the TV>       # adb also accepts -s
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.airplay.tv.debug/com.airplay.tv.app.MainActivity
```

The receiver listens on port 7000 and advertises itself as **AirPlay Receiver**.
On the Mac, open Control Center, Screen Mirroring, and pick it.

## Testing

Unit tests run on the JVM:

```sh
./gradlew test          # 173 tests: crypto vectors (RFC 8032/7748), key derivation, parsers, handlers
```

The repository also has a synthetic sender in `tools/airplay/`, a Python script
that speaks the protocol:

```sh
AIRPLAY_HOST=<tv-ip> python3 tools/airplay/test_sender.py --duration 20
```

and shell helpers for the device: `tools/testing/run_smoke_test.sh`,
`tools/adb/logcat.sh`, `tools/adb/screenshot.sh`, `tools/adb/device_report.sh`.
All of them take the device from `SERIAL` or `ANDROID_SERIAL` and do not assume
an address.

## Legal and licensing

This project is licensed under the **GNU AGPL v3**: you can read, run, modify
and share it, but a distributed version or a network service built on it has to
publish its source under the same terms.

`third_party/playfair` keeps its own **GPL v3** licence; it is vendored C from
[UxPlay](https://github.com/FDH2/UxPlay) and the GPL allows combining it with
AGPL code. That code implements the FairPlay SAP key exchange: it unwraps the
session media key that the sender transmits during the AirPlay `SETUP` handshake.
It does not decrypt DRM content and cannot be used to bypass FairPlay Streaming.
Its own README says as much; read it before assuming otherwise.

AirPlay, FairPlay and Apple TV are trademarks of Apple Inc. This project is not
affiliated with Apple, is not an Apple-certified receiver, and is meant to mirror
screens and audio you have the right to play. Reverse-engineered protocol
implementations sit in a grey area in some jurisdictions; the references used
here (UxPlay, RPiPlay, airplay2-receiver) are public and this one is published
for study and personal use.
