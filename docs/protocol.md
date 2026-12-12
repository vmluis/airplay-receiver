# Protocol notes

What the receiver implements, and the parts of the AirPlay 1 / legacy protocol
that are easy to get wrong. The behaviour was derived from the public
implementations — [UxPlay](https://github.com/FDH2/UxPlay),
[RPiPlay](https://github.com/FD-/RPiPlay) and
[airplay2-receiver](https://github.com/openairplay/airplay2-receiver) — and
checked against a real sender.

## Discovery

One DNS-SD service is registered, `_airplay._tcp`, on the HTTP port (7000 here,
which is what airplay2-receiver uses; UxPlay picks an ephemeral port unless told
otherwise). The TXT record has to match UxPlay's byte for byte:

| Key | Value |
| --- | --- |
| `deviceid` | MAC address, lower case, colon separated |
| `features` | `0x527FFEE6,0x0` for a mirroring receiver without PIN or password |
| `pw` | `false` |
| `flags` | `0x4` |
| `model` | `AppleTV3,2` |
| `pk` | receiver's Ed25519 public key, 32 bytes as lowercase hex |
| `pi` | `2e388006-13ba-4041-9a67-25dd4a43d536` (fixed, not generated) |
| `srcvers` | `220.68` |
| `vv` | `2` |

`features` is a 64-bit mask split into two `0x` words; in `GET /info` it is a
single `uint64`. Bit 27 is the legacy pairing flag (`0x5A7FFEE6` when set), bit
42 enables H.265. `GET /info?txtAirPlay` must return exactly the same TXT bytes,
which is why the record is built once and reused.

`_raop._tcp` is not advertised: it carries audio-only AirPlay 1 (`RAOP`)
sessions, which this receiver does not implement.

## Endpoints

```
GET  /                    GET  /info                GET  /server-info
POST /pair-setup          POST /pair-setup-pin      POST /pair-verify
POST /fp-setup            POST /setup               POST /record
POST /feedback            POST /flush               POST /teardown
POST /set_parameter       POST /get_parameter       POST /stop
POST /play                POST /photo               POST /scrub
POST /rate                POST /volume              POST /audioMode
GET  /slideshow-features                            POST /command
```

Routes without behaviour answer an empty `200` on purpose: a sender that probes
them should not abort the session. `/info` has three shapes (no body, a
`txtAirPlay` qualifier, a BLE variant without `CSeq`) and the full response is a
binary plist of about 910 bytes describing displays, audio formats and the
feature mask.

## Pairing

Legacy pairing, in two parts:

- `pair-setup` — the sender sends 32 bytes and gets the receiver's Ed25519 public
  key. The private key is generated once and stored, so the sender keeps
  recognising the device.
- `pair-verify` — X25519 key exchange with an Ed25519 signature, encrypted with
  AES-CTR. Keys come from `SHA-512("Pair-Verify-AES-Key" | ecdh)` and
  `SHA-512("Pair-Verify-AES-IV" | ecdh)`, truncated to 16 bytes, and the second
  round skips 64 bytes of keystream before reading the signature.

`pair-setup-pin` (SRP) exists in the endpoint table but modern macOS/iOS senders
use the legacy flow, which is the one that is implemented.

## FairPlay

`POST /fp-setup` runs twice. The first request is 16 bytes and the answer is 142
bytes of v3 tables; the second is 164 bytes and the answer is 32 bytes. The
`ekey` that arrives later in `SETUP` is unwrapped by the vendored playfair
primitive, which yields the 16-byte audio key.

This is the SAP key exchange, not DRM decryption: the sender transmits the media
key wrapped for the receiver, and playfair unwraps it. FairPlay Streaming
protected content is not involved and cannot be decrypted with this code.

Only selector 3 (v3) is implemented. A sender that negotiates v2 is answered
with 403 and the attempt is logged. `tools/crypto/fpv2_ref/` keeps a reference
implementation and its test vectors, used by the Kotlin tests, but the engine
does not use them in the session path.

## Session keys

| Key | Formula |
| --- | --- |
| audio (FairPlay) | `playfair_decrypt(keymsg, ekey)` → 16 bytes |
| audio (with pairing) | `SHA-512(audioKey | ecdhSecret)[:16]` |
| video key | `SHA-512("AirPlayStreamKey" | u64(streamConnectionID) | audioKey)[:16]` |
| video IV | `SHA-512("AirPlayStreamIV" | u64(streamConnectionID) | audioKey)[:16]` |

The stream connection ID is the one the sender put in `SETUP`.

## Video stream

After `SETUP` the sender opens a TCP connection to `dataPort` and every packet
is a 128-byte header followed by the payload, whose size is the first four bytes
of the header as a little-endian `uint32`. Packets can arrive fragmented, so
header and payload are reassembled. The receiver caps the payload size as a
sanity check.

The payload type is `header[4]`:

| Type | Content | Encrypted |
| --- | --- | --- |
| `0x00` | H.264 access unit (IDR or non-IDR) | AES-128-CTR |
| `0x01` | SPS/PPS, plus geometry in the header (floats, little-endian) | no |
| `0x02` | "old protocol" keepalive | no |
| `0x05` | streaming report (bplist) | no |

The AES-CTR counter is 128-bit big-endian and **continues across packets**: it is
not reset per packet or per frame, and partial 16-byte blocks carry their
keystream into the next packet. Non-IDR frames are length-prefixed (AVCC-like)
and have to be rewritten as Annex-B start codes before the decoder, with the
last SPS/PPS prepended to the next keyframe.

`header[6]` says whether the stream is running normally (`0x16` for H.264) or the
sender paused (`0x56`), which maps to `video_pause` / `video_resume`.

## Timing

A UDP NTP responder answers timing queries on an ephemeral port announced in
`SETUP`. Video timestamps in the 128-byte header are 64-bit fixed point, without
the 1900→1970 epoch offset that NTP normally carries.

## Audio

The audio stream arrives over UDP with RTP framing and AAC-ELD payloads. The
receiver reads and drains it, and records its packet statistics; decoding and
playback are not implemented yet.

## Reference values worth keeping

- `srcvers 220.68`, `model AppleTV3,2`, `vv 2`, `flags 0x4`.
- `features 0x527FFEE6` (no PIN, no password, mirroring on).
- Full `/info` response: about 910 bytes of binary plist.
- Default ports in the reference receivers: 7000 (airplay2-receiver), ephemeral
  unless `-p` (UxPlay); 7100 for the RAOP control channel, which is unused here.
