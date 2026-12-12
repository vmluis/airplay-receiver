# Architecture

## Principles

1. **Protocol and platform stay apart.** `:protocol` never touches UI, GPU or
   `MediaCodec` classes; it hands frames to the app through `PlaybackSink`. That
   keeps the protocol testable without Android in the loop.
2. **One process, one receiver.** A foreground service owns the server, the
   Bonjour advertisement and the pipeline. The activity observes state and
   supplies the surface; closing it does not stop the receiver.
3. **Stable identity.** `deviceID`, the 32-byte `pk` and the Ed25519 seed are
   generated once and stored in `SharedPreferences`, so senders recognise the
   same receiver across restarts.
4. **Exact mDNS TXT.** The Bonjour record and the `GET /info?txtAirPlay` answer
   must be the same blob of bytes, so the TXT RDATA is built once and cached.
5. **Own transport.** A hand-written HTTP/RTSP server (`ServerSocket` plus a
   thread pool) instead of a framework, to control framing, keep-alive and the
   exact endpoint set.
6. **Transparent crypto.** Ed25519, X25519 and AES-CTR in plain Kotlin, because
   the device's JCE does not offer the first two (a startup probe records what
   it does offer). Only FairPlay is vendored C.
7. **Built for 1.4 GB of RAM and four A55 cores.** Hardware decode straight to a
   surface, no bitmap copies, reused buffers, one dedicated GL thread.

## Modules

```text
settings.gradle.kts:
  include(":app", ":core", ":network", ":discovery", ":protocol", ":video", ":audio",
          ":renderer", ":imageprocessing", ":capture", ":performance", ":settings",
          ":ui", ":testing")
```

| Module | Responsibility | Depends on | Key classes |
| --- | --- | --- | --- |
| `:app` | TV app, foreground service, status UI, pipeline wiring | all domain modules | `AirPlayService`, `MainActivity`, `MirrorPlaybackController`, `PlaybackState` |
| `:core` | Constants, identity, shared status, log ring buffer, local network, hex, crypto | — | `AirPlayConstants`, `ReceiverIdentity`, `ReceiverStatus`, `Logs`, `Ed25519`, `X25519`, `AesCtr` |
| `:network` | HTTP/RTSP server and parser | `:core` | `HttpServer`, `HttpParser`, `HttpRequest`, `HttpResponse` |
| `:discovery` | `_airplay._tcp` advertisement with JmDNS | `:core` | `AirPlayAdvertiser` |
| `:protocol` | AirPlay logic and the JNI bridge to playfair | `:core`, `:network`, `:discovery` | `AirPlayServer`, `InfoHandlers`, `ControlHandlers`, `PairingManager`, `FairPlayEngine`, `NtpResponder`, `MirrorStreamReceiver` |
| `:video` | H.264 decoding with `MediaCodec` | `:core`, `:imageprocessing` | `MirrorVideoDecoder`, `H264SpsParser`, `VideoDecoderStats` |
| `:audio` | AAC-ELD playback (not implemented) | `:core` | — |
| `:renderer` | OpenGL ES render thread and shaders | `:core`, `:imageprocessing` | `AirPlayVideoView`, `GlRenderThread`, `EglCore`, `VideoShaderProgram` |
| `:imageprocessing` | Scale modes, zoom and pan, colour pipeline | `:core` | `ImageConfig`, `ImageTransform`, `ColorPipeline` |
| `:settings` | Persistent preferences | `:core` | `ReceiverPreferences` |
| `:capture`, `:performance`, `:ui`, `:testing` | Placeholders | `:core` | — |

Everything is `compileSdk 36`, `minSdk 23`; the app targets 34 with
`applicationId com.airplay.tv`. `:protocol` builds the native library with
`ndkVersion 29` and CMake 4, for `armeabi-v7a` and `arm64-v8a`.

## A session

```text
1  The sender discovers _airplay._tcp and connects to port 7000.
2  GET /info with a txtAirPlay qualifier → the TXT blob is echoed back.
3  GET /info without a body → capability plist (displays, audio, features).
4  POST /pair-setup → the receiver's Ed25519 public key.
5  POST /pair-verify (two rounds) → X25519 public key, signature, verification.
6  POST /fp-setup (16 bytes) → 142 bytes of v3 tables.
   POST /fp-setup (164 bytes) → 32-byte response.
7  POST /setup (bplist) → data port, timing port, stream descriptions.
   The 72-byte ekey goes through playfair into the 16-byte audio key.
8  POST /record → 200 with audio latencies.
9  TCP video stream on the data port: SPS/PPS, then AES-128-CTR access units.
10 UDP audio (AAC-ELD) is drained by AudioStreamReceiver.
11 /feedback, /flush, /teardown close the session cleanly.
```

## Threads

| Thread | Created by | Job |
| --- | --- | --- |
| main / UI | Android | Activity, binds, status rendering. Never does network or blocking I/O |
| `airplay-http-accept` | `HttpServer` | `accept()` on 7000 |
| `airplay-http-conn-*` | `HttpServer` | one HTTP/RTSP connection with keep-alive |
| `airplay-receiver-control` | `AirPlayService` | single-thread executor that serialises start/stop |
| `airplay-mirror-video` | `MirrorStreamReceiver` | reads the TCP video stream, decrypts, delivers to the sink |
| `airplay-ntp` | `NtpResponder` | answers NTP timing requests over UDP |
| `airplay-audio` | `AudioStreamReceiver` | drains the UDP audio stream |
| MediaCodec callbacks | `:video` | async input/output, bounded queue, drops stale frames |
| GL render | `GlRenderThread` | EGL, draw, SurfaceTexture; no allocations per frame |

Flags are `@Volatile`, socket start/stop is `@Synchronized`, listeners are
`CopyOnWriteArrayList`, and `ReceiverStatus` / `PlaybackState` / `Logs` are the
process-wide observable state (logs capped at 3000 entries and shared with the
diagnostics panel).

## Failure behaviour

- `HttpServer` answers 400/403/500 and closes the connection on malformed
  requests; body size is capped by the parser.
- `MirrorStreamReceiver` treats `EOFException` as the end of a session and
  reports `onStreamStopped` so the UI returns to idle.
- A release build without a signing configuration fails the build instead of
  producing an unsigned APK.

## Known limits

1. No audio playback: the packet path exists, the decoder and renderer do not.
2. FairPlay v2 (selector 2) is not implemented, only v3.
3. SDR 1080p only; HDR and 4K are out of scope for this hardware.
4. One AirPlay session per process, no multi-session.
5. Identity lives in `SharedPreferences`; a Keystore-backed identity would need a
   migration.
