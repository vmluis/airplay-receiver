# playfair (FairPlay v3 key decryption)

Vendored from UxPlay (https://github.com/FDH2/UxPlay), directory `lib/playfair`.
Licensed under the GNU Lesser General Public License v2.1 (see LICENSE.md).

It implements the publicly reverse engineered FairPlay "SAP" key exchange used by
AirPlay v3 (selector 3) senders to wrap the per-session AES key.

This library does not implement DRM content decryption: it only unwraps the AES-128
media key that the sender itself transmits during the AirPlay SETUP handshake. It cannot
decrypt FairPlay Streaming (FPS) protected media and is not used to bypass any DRM.
