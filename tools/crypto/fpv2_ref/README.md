# FairPlay v2 (selector 2 / SAP) reference vectors

This directory vendors the upstream UxPlay reference implementation of the
FairPlay selector-2 receiver primitives and a small harness that generates
deterministic test vectors for the Kotlin port in
`protocol/src/main/java/com/airplay/tv/protocol/fairplay/v2/`.

## Files

| File | Purpose |
| --- | --- |
| `fairplay_v2.c`, `fairplay_v2.h` | Verbatim copy of `/tmp/airplay-refs/UxPlay/lib/fairplay_v2/` (LGPL-2.1+, Copyright (C) 2026 Omar Roth). |
| `vectors.c` | Harness. Includes `fairplay_v2.c` so it can reach the file-local helpers, fixes the 128-byte receiver SAP (instead of `RAND_bytes`), builds the exact selector-2 `/fp-setup` and `ekey` records a sender would produce, runs the public API and self-checks every result. |
| `generate_vectors.sh` | Compiles `vectors.c` (clang + OpenSSL from Homebrew) and writes `vectors.json` and the generated Kotlin constants file. |
| `vectors.json` | Generated deterministic vectors (hex). Committed so the Kotlin test never needs a C toolchain. |

## Determinism

`fairplay_v2_init()` fills the receiver SAP with `RAND_bytes`; the harness calls it
and then overwrites `receiver_sap` with the fixed 128-byte pattern
`00 01 00 02 ... 00 7f`. The sender SAP is likewise a fixed pattern. Every other
input (setup request, handshake request encryption, confirmation, XOR pad and the
AES-wrapped key) is derived by the reference C itself, so `vectors.json` is a pure
output of the upstream implementation.

The harness fails with a non-zero exit code if any C result is not
`FAIRPLAY_V2_OK`, if the produced response headers are wrong, or if the tampered
records are not rejected with `FAIRPLAY_V2_INVALID`.

## Regenerating

```sh
cd tools/crypto/fpv2_ref
./generate_vectors.sh
```

The script tries `/opt/homebrew/opt/openssl@3`, `/opt/homebrew/opt/openssl@3.5`,
`/opt/homebrew/opt/openssl@4`, `/usr/local/opt/openssl@3` and `/usr` (system
libcrypto) and stops with an explicit message when none is usable (macOS ships no
public OpenSSL headers, so Homebrew OpenSSL is normally required).

Generated Kotlin file:
`protocol/src/test/java/com/airplay/tv/protocol/fairplay/v2/FairPlayV2Vectors.kt`
(do not edit by hand).

## Verification evidence (macOS arm64, Apple clang 21)

Toolchain used: `clang` from Xcode CLT, OpenSSL **3.2.1** (`/opt/homebrew/opt/openssl@3`,
headers + `libcrypto.3.dylib`). macOS 27 provides no public OpenSSL headers and no
linkable `/usr/lib/libcrypto.dylib`, so Homebrew (or MacPorts' `/opt/local`) OpenSSL is
required; the script probes both and fails with an explicit message otherwise.

- `fairplay_v2.c` / `fairplay_v2.h` are verbatim copies of the UxPlay reference
  (`sha256 aaa3d2dbdb7d1456e11f143284e4631e7f59db06574280baee8474a9971272ba`,
  recorded in `vectors.json` together with the header hash).
- The harness self-checks every step (66 checks: OK results, header fields, echoed
  confirmation, recovered media key, rejection of tampered records, ordering of
  state-machine calls) and aborts without emitting vectors if any check fails.
- The generator is deterministic: consecutive runs produce byte-identical
  `vectors.json` (`sha256 6f20daa3e66bffb241840f71a48b1683403b7e94ea5c1bd6f7a3b35b15e2d23b`,
  including the provenance hashes) and byte-identical generated Kotlin.
- The harness also runs clean under `-fsanitize=address,undefined` with identical
  output (no ASan/UBSan findings; leak detection disabled because the process is
  short-lived and the static reference uses `OPENSSL_cleanse`).

Kotlin side: `:protocol:testDebugUnitTest` runs `FairPlayV2Test` (17 tests) and
`FairPlayEngineV2IntegrationTest` (8 tests). They compare setup/handshake/decryptKey
byte-for-byte against these vectors for all four modes, check the negative paths,
and include an independent JCE-only reconstruction of the sender side (no C data).

## Known limitations

- The SAP block cipher is table-driven (S-box lookups, as in the reference C); it is
  not constant-time against local cache-timing adversaries. The only secrets are the
  session SAPs and media key, and both are also handled by JCE when standard AES is
  used (ekey unwrap), matching the reference implementation's own properties.
- JVM garbage collection cannot guarantee scrubbing of secret byte arrays; the port
  calls `fill(0)` on derived/temporary keys as a best-effort equivalent of
  `OPENSSL_cleanse`, but the returned media key and the receiver SAP necessarily
  remain in memory.
- `FairPlayV2.withReceiverSap(...)` is a deterministic test hook; production code uses
  the constructor (`SecureRandom`-backed SAP).
- No real Apple sender was available in this environment: interoperability is
  verified against the upstream reference implementation plus an independent
  sender-side reconstruction, not against a live iOS/macOS device.
