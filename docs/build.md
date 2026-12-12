# Building and running

## What you need

| Tool | Version used | Notes |
| --- | --- | --- |
| JDK | 17 | AGP 9.5.3 requires it |
| Gradle | 9.6 | provided by the wrapper (`./gradlew`) |
| Android SDK | platform 36, build-tools 36 | `ANDROID_HOME` or `local.properties` |
| NDK | 29.0.14206865 | only for `:protocol`'s native library |
| CMake | 4.1 | only for `:protocol` |
| adb | any recent | to install and inspect |

`local.properties` with `sdk.dir=/path/to/sdk` is ignored by git and is the
easiest way to point Gradle at the SDK.

The native library targets `armeabi-v7a` and `arm64-v8a`, which is what
Chromecast-class devices run.

## Build

```sh
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease        # signed, minified with R8 and resource shrinking
./gradlew test                        # 173 JVM tests across the modules
./gradlew :protocol:testDebugUnitTest # protocol tests only
```

A release build without signing material fails on purpose, instead of producing
an unsigned APK by accident. Signing is read from the environment:

```sh
export AIRPLAY_KEYSTORE_FILE=$HOME/keystore/release.jks
export AIRPLAY_KEYSTORE_PASSWORD=…
export AIRPLAY_KEY_ALIAS=…
export AIRPLAY_KEY_PASSWORD=…
./gradlew :app:assembleRelease
```

Nothing in the repository contains a keystore or its password. If you fork this
and want your own release signing, create a keystore and set those variables, or
place `keystore/release.jks` and `keystore/release.properties` locally.

## Install on the TV

```sh
export ANDROID_SERIAL=<serial>          # or pass -s to adb
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.airplay.tv.debug/com.airplay.tv.app.MainActivity
```

The debug build uses `com.airplay.tv.debug` so it can live next to a release
build. The receiver listens on 7000 and announces itself as **AirPlay Receiver**
on `_airplay._tcp`.

On the Mac: Control Center → Screen Mirroring → AirPlay Receiver. On an iPhone,
Screen Mirroring in Control Center, same list.

## Device helpers

All scripts take the device from `SERIAL` (or `ANDROID_SERIAL`) and never assume
an address; the host has to be given for the ones that talk over the network.

| Script | What it does |
| --- | --- |
| `tools/adb/install_apk.sh [apk]` | installs and starts the debug build |
| `tools/adb/logcat.sh [seconds\|--dump]` | filtered logcat (`AirPlay/`, crashes) |
| `tools/adb/screenshot.sh [label]` | pulls a PNG of the TV screen |
| `tools/adb/device_report.sh` | read-only hardware, codec and network report |
| `tools/adb/hot_settings_test.sh` | sends live setting changes (debug build only) |
| `tools/testing/run_smoke_test.sh` | checks the device, the port, Bonjour and `/info` |
| `tools/testing/regression/run_regression.sh` | protocol probes and the golden path |
| `tools/airplay/run_receiver_test.sh` | runs the synthetic sender end to end |
| `tools/airplay/build_playfair_mac.sh` | builds `libplayfair.dylib` for the sender |

## Synthetic sender

`tools/airplay/test_sender.py` speaks the protocol from a Mac: discovery values,
`/info`, pairing, `fp-setup`, `SETUP`/`RECORD`, an encrypted H.264 stream and
`TEARDOWN`. It needs `pycryptodome` (`cryptography` is used when available),
`ffmpeg` to produce the test video, and the playfair dylib:

```sh
bash tools/airplay/build_playfair_mac.sh
AIRPLAY_HOST=<tv-ip> python3 tools/airplay/test_sender.py --duration 20
```

It is what proves the pipeline without a real Apple sender, and it is how the
frame counters and key derivation were checked against the receiver.

## Troubleshooting

- **Nothing appears in the sender's list.** The advertisement is mDNS; check that
  the TV and the sender are on the same subnet and that multicast is allowed. A
  router with client isolation will hide it. `dns-sd -B _airplay._tcp` on a Mac
  shows what is visible.
- **The sender connects and drops immediately.** Look at logcat around
  `pair-verify` and `fp-setup`; a 403 there means the sender negotiated FairPlay
  v2, which is not implemented.
- **Video is black but the session is alive.** Check `MediaCodec` logs and the
  decoder statistics in the diagnostics panel; a lost surface or a missing
  keyframe both look like this.
- **`UnsatisfiedLinkError` for playfair.** The native library is built per ABI;
  rebuild `:protocol` and make sure the TV's ABI is in the `abiFilters`.
