/*
 * Deterministic test-vector generator for the FairPlay v2 (selector 2 / SAP)
 * reference implementation vendored in this directory.
 *
 * Build (see generate_vectors.sh):
 *   clang -O2 -o fpv2_vectors vectors.c \
 *       -I/opt/homebrew/opt/openssl@3/include \
 *       -L/opt/homebrew/opt/openssl@3/lib -lcrypto \
 *       -Wl,-rpath,/opt/homebrew/opt/openssl@3/lib
 *
 * Usage: ./fpv2_vectors > vectors.json
 *
 * The harness #includes the reference .c file so that it can:
 *   1. reach the file-local helpers (encrypt_sap / decrypt_sap / confirmation /
 *      derive_*_key) to build the same records a real sender would send, and
 *   2. overwrite the 128-byte receiver SAP that fairplay_v2_init() would
 *      otherwise fill from RAND_bytes, making the whole vector set
 *      deterministic and reproducible.
 *
 * Every public-API result is self-checked here; the program exits non-zero if
 * any check fails, so a stale/broken vectors.json is never produced silently.
 */

#include "fairplay_v2.c"

#include <stdio.h>

/* ------------------------------------------------------------------------- */
/* Fixed inputs                                                              */
/* ------------------------------------------------------------------------- */

/* Receiver SAP: same layout fairplay_v2_init() produces (byte 0 = 0,
 * byte 1 = 1, remaining 126 bytes random), but with a fixed pattern here. */
static void
fixed_receiver_sap(uint8_t sap[128])
{
    unsigned i;
    sap[0] = 0;
    sap[1] = 1;
    for (i = 2; i < 128; i++) {
        sap[i] = (uint8_t)i;
    }
}

/* Sender SAP: fixed 0xff..0x80 descending pattern, deliberately different from
 * the receiver SAP so that a sender/receiver mix-up in the derived keys cannot
 * slip through the vectors. It is encrypted with the custom selector-2 SAP
 * cipher inside the handshake request. */
static void
fixed_sender_sap(uint8_t sap[128])
{
    unsigned i;
    for (i = 0; i < 128; i++) {
        sap[i] = (uint8_t)(0xff - i);
    }
}

/* Fixed 16-byte media key (the AES key carried in SETUP's ekey blob). */
static const uint8_t raw_key[16] = {
    0x10, 0x32, 0x54, 0x76, 0x98, 0xba, 0xdc, 0xfe,
    0xef, 0xcd, 0xab, 0x89, 0x67, 0x45, 0x23, 0x01
};

/* Fixed XOR pad used in the ekey record (encrypted_key[16..31]). */
static void
fixed_xor_pad(uint8_t pad[16])
{
    unsigned i;
    for (i = 0; i < 16; i++) {
        pad[i] = (uint8_t)(0xa0 + i);
    }
}

/* ------------------------------------------------------------------------- */
/* Tiny self-check + hex output helpers                                      */
/* ------------------------------------------------------------------------- */

static int checks;
static int failures;

static void
check(int condition, const char *what)
{
    checks++;
    if (!condition) {
        failures++;
        fprintf(stderr, "SELF-CHECK FAILED: %s\n", what);
    }
}

static void
print_hex(const uint8_t *data, size_t length)
{
    size_t i;
    for (i = 0; i < length; i++) {
        fprintf(stdout, "%02x", data[i]);
    }
}

static void
print_field(const char *name, const uint8_t *data, size_t length, int last)
{
    fprintf(stdout, "  \"%s\": \"", name);
    print_hex(data, length);
    fprintf(stdout, "\"%s\n", last ? "" : ",");
}

/* ------------------------------------------------------------------------- */
/* Record construction (mirrors what an Apple sender emits)                  */
/* ------------------------------------------------------------------------- */

/* 16-byte selector-2 /fp-setup request: FPLY header type 1 len 4 + payload. */
static void
build_setup_request(uint8_t request[16], uint8_t mode)
{
    record_header(request, 1, 4);
    request[12] = 2;
    request[13] = 0;
    request[14] = mode;
    request[15] = 0xbb;
}

/* 164-byte selector-2 handshake request: encrypted sender SAP + confirmation. */
static int
build_handshake_request(uint8_t request[164], uint8_t mode, const uint8_t sender_sap[128],
                        const uint8_t receiver_sap[128])
{
    uint8_t confirmation_value[20];

    record_header(request, 3, 152);
    request[12] = mode;
    request[13] = 0x8f;
    request[14] = 0x1a;
    request[15] = 0x9c;
    if (fairplay_v2_encrypt_sap(mode, sender_sap, request + 16) != FAIRPLAY_V2_OK) {
        return FAIRPLAY_V2_CRYPTO;
    }
    if (confirmation(sender_sap, receiver_sap, confirmation_value) != FAIRPLAY_V2_OK) {
        return FAIRPLAY_V2_CRYPTO;
    }
    memcpy(request + 144, confirmation_value, sizeof(confirmation_value));
    OPENSSL_cleanse(confirmation_value, sizeof(confirmation_value));
    return FAIRPLAY_V2_OK;
}

/* 72-byte ekey record, built exactly inverse to fairplay_v2_decrypt_key():
 *
 *   wrapping_key = MD5(wrapping_prefix || sender_sap || receiver_sap || wrapping_suffix)
 *   recovered    = AES-128-ECB-decrypt(encrypted_key[56..71]) ^ encrypted_key[16..31]
 *   HMAC-SHA1(mac_key, encrypted_key[0..35] || recovered) -> encrypted_key[36..55]
 */
static int
build_encrypted_key(const uint8_t sender_sap[128], const uint8_t receiver_sap[128],
                    const uint8_t key[16], uint8_t encrypted_key[72])
{
    uint8_t wrapping_key[16];
    uint8_t mac_key[20];
    uint8_t pad[16];
    uint8_t plaintext[16];
    uint8_t ciphertext[16];
    uint8_t authenticated[52];
    uint8_t digest[20];
    unsigned digest_length = 0;
    unsigned i;
    int result;
    EVP_CIPHER_CTX *cipher;
    int written = 0;

    encrypted_key[0] = 'F';
    encrypted_key[1] = 'P';
    encrypted_key[2] = 'L';
    encrypted_key[3] = 'Y';
    encrypted_key[4] = 1;
    encrypted_key[5] = 2;
    encrypted_key[6] = 1;
    encrypted_key[7] = 0;
    store_be32(encrypted_key + 8, 60);
    store_be32(encrypted_key + 12, 0);
    store_be32(encrypted_key + 32, 16);

    fixed_xor_pad(pad);
    memcpy(encrypted_key + 16, pad, sizeof(pad));
    for (i = 0; i < 16; i++) {
        plaintext[i] = (uint8_t)(key[i] ^ pad[i]);
    }

    result = derive_wrapping_key(sender_sap, receiver_sap, wrapping_key);
    if (result != FAIRPLAY_V2_OK) {
        return result;
    }
    cipher = EVP_CIPHER_CTX_new();
    if (cipher == NULL) {
        return FAIRPLAY_V2_NOMEM;
    }
    result = (EVP_EncryptInit_ex(cipher, EVP_aes_128_ecb(), NULL, wrapping_key, NULL) == 1 &&
              EVP_CIPHER_CTX_set_padding(cipher, 0) == 1 &&
              EVP_EncryptUpdate(cipher, ciphertext, &written, plaintext, 16) == 1 && written == 16 &&
              EVP_EncryptFinal_ex(cipher, ciphertext + written, &written) == 1 && written == 0)
                 ? FAIRPLAY_V2_OK
                 : FAIRPLAY_V2_CRYPTO;
    EVP_CIPHER_CTX_free(cipher);
    if (result != FAIRPLAY_V2_OK) {
        return result;
    }
    memcpy(encrypted_key + 56, ciphertext, sizeof(ciphertext));

    result = derive_mac_key(sender_sap, receiver_sap, mac_key);
    if (result != FAIRPLAY_V2_OK) {
        return result;
    }
    memcpy(authenticated, encrypted_key, 36);
    memcpy(authenticated + 36, key, 16);
    if (HMAC(EVP_sha1(), mac_key, sizeof(mac_key), authenticated, sizeof(authenticated), digest,
             &digest_length) == NULL ||
        digest_length != 20) {
        return FAIRPLAY_V2_CRYPTO;
    }
    memcpy(encrypted_key + 36, digest, sizeof(digest));

    OPENSSL_cleanse(wrapping_key, sizeof(wrapping_key));
    OPENSSL_cleanse(mac_key, sizeof(mac_key));
    OPENSSL_cleanse(pad, sizeof(pad));
    OPENSSL_cleanse(plaintext, sizeof(plaintext));
    OPENSSL_cleanse(ciphertext, sizeof(ciphertext));
    OPENSSL_cleanse(authenticated, sizeof(authenticated));
    OPENSSL_cleanse(digest, sizeof(digest));
    return FAIRPLAY_V2_OK;
}

/* ------------------------------------------------------------------------- */
/* Per-mode vector capture                                                   */
/* ------------------------------------------------------------------------- */

struct mode_vectors {
    uint8_t mode;
    uint8_t setup_request[16];
    uint8_t setup_response[142];
    uint8_t handshake_request[164];
    uint8_t handshake_response[32];
};

static int
run_mode(uint8_t mode, const uint8_t receiver_sap[128], const uint8_t sender_sap[128],
         const uint8_t encrypted_key[72], struct mode_vectors *vectors)
{
    fairplay_v2_t *fairplay;
    uint8_t expected_sap[128];
    uint8_t rejected_key[16];
    uint8_t tampered_handshake[164];
    uint8_t tampered_key[72];
    int result;
    char label[96];

    memset(vectors, 0, sizeof(*vectors));
    vectors->mode = mode;
    build_setup_request(vectors->setup_request, mode);

    fairplay = fairplay_v2_init();
    check(fairplay != NULL, "init");
    if (fairplay == NULL) {
        return FAIRPLAY_V2_NOMEM;
    }
    memcpy(fairplay->receiver_sap, receiver_sap, 128);

    /* --- setup ---------------------------------------------------------- */
    result = fairplay_v2_setup(fairplay, vectors->setup_request, vectors->setup_response);
    snprintf(label, sizeof(label), "mode %u: setup returns OK", mode);
    check(result == FAIRPLAY_V2_OK, label);
    if (result != FAIRPLAY_V2_OK) {
        fairplay_v2_destroy(fairplay);
        return result;
    }
    snprintf(label, sizeof(label), "mode %u: setup response is a 142-byte type-2 record", mode);
    check(valid_record(vectors->setup_response, 2, 130) && vectors->setup_response[12] == 2 &&
              vectors->setup_response[13] == mode,
          label);
    snprintf(label, sizeof(label), "mode %u: setup response carries encrypt_sap(receiver_sap)", mode);
    check(fairplay_v2_encrypt_sap(mode, receiver_sap, expected_sap) == FAIRPLAY_V2_OK &&
              memcmp(vectors->setup_response + 14, expected_sap, 128) == 0,
          label);

    /* --- handshake ------------------------------------------------------ */
    result = build_handshake_request(vectors->handshake_request, mode, sender_sap, receiver_sap);
    snprintf(label, sizeof(label), "mode %u: handshake request built", mode);
    check(result == FAIRPLAY_V2_OK, label);
    if (result != FAIRPLAY_V2_OK) {
        fairplay_v2_destroy(fairplay);
        return result;
    }
    result = fairplay_v2_handshake(fairplay, vectors->handshake_request, vectors->handshake_response);
    snprintf(label, sizeof(label), "mode %u: handshake returns OK", mode);
    check(result == FAIRPLAY_V2_OK, label);
    if (result != FAIRPLAY_V2_OK) {
        fairplay_v2_destroy(fairplay);
        return result;
    }
    snprintf(label, sizeof(label), "mode %u: handshake response is a 32-byte type-4 record", mode);
    check(valid_record(vectors->handshake_response, 4, 20), label);
    snprintf(label, sizeof(label), "mode %u: handshake echoes the confirmation", mode);
    check(memcmp(vectors->handshake_response + 12, vectors->handshake_request + 144, 20) == 0, label);

    /* --- decrypt_key ---------------------------------------------------- */
    result = fairplay_v2_decrypt_key(fairplay, encrypted_key, rejected_key);
    snprintf(label, sizeof(label), "mode %u: decrypt_key returns OK", mode);
    check(result == FAIRPLAY_V2_OK, label);
    snprintf(label, sizeof(label), "mode %u: decrypt_key recovers the raw key", mode);
    check(memcmp(rejected_key, raw_key, 16) == 0, label);
    OPENSSL_cleanse(rejected_key, sizeof(rejected_key));

    /* --- negative: tampered ekey must be rejected ----------------------- */
    memcpy(tampered_key, encrypted_key, sizeof(tampered_key));
    tampered_key[36] ^= 0x01; /* corrupt the HMAC */
    result = fairplay_v2_decrypt_key(fairplay, tampered_key, rejected_key);
    snprintf(label, sizeof(label), "mode %u: tampered ekey rejected", mode);
    check(result == FAIRPLAY_V2_INVALID, label);

    /* --- negative: tampered handshake confirmation must be rejected ----- */
    memcpy(tampered_handshake, vectors->handshake_request, sizeof(tampered_handshake));
    tampered_handshake[163] ^= 0x01; /* corrupt the confirmation */
    free(fairplay);
    fairplay = NULL;
    fairplay = fairplay_v2_init();
    check(fairplay != NULL, "re-init");
    if (fairplay == NULL) {
        return FAIRPLAY_V2_NOMEM;
    }
    memcpy(fairplay->receiver_sap, receiver_sap, 128);
    check(fairplay_v2_setup(fairplay, vectors->setup_request, vectors->setup_response) ==
              FAIRPLAY_V2_OK,
          "re-setup for tamper test");
    result = fairplay_v2_handshake(fairplay, tampered_handshake, vectors->handshake_response);
    snprintf(label, sizeof(label), "mode %u: tampered handshake rejected", mode);
    check(result == FAIRPLAY_V2_INVALID, label);
    fairplay_v2_destroy(fairplay);

    return FAIRPLAY_V2_OK;
}

/* ------------------------------------------------------------------------- */
/* main                                                                      */
/* ------------------------------------------------------------------------- */

int
main(void)
{
    uint8_t receiver_sap[128];
    uint8_t sender_sap[128];
    uint8_t wrapping_key[16];
    uint8_t mac_key[20];
    uint8_t encrypted_key[72];
    uint8_t tampered_key[72];
    uint8_t tampered_handshake[164];
    uint8_t recovered[16];
    uint8_t sap_plaintext[128];
    uint8_t sap_ciphertext[128];
    uint8_t sap_decrypted[128];
    struct mode_vectors vectors[4];
    unsigned mode;
    unsigned i;
    int result;

    fixed_receiver_sap(receiver_sap);
    fixed_sender_sap(sender_sap);
    if (build_encrypted_key(sender_sap, receiver_sap, raw_key, encrypted_key) != FAIRPLAY_V2_OK) {
        fprintf(stderr, "FATAL: could not build ekey record\n");
        return 1;
    }

    /* Direct cipher round-trip for every mode (extra evidence for port). */
    for (i = 0; i < 128; i++) {
        sap_plaintext[i] = (uint8_t)((i * 7 + 3) & 0xff);
    }
    for (mode = 0; mode < 4; mode++) {
        char label[96];
        snprintf(label, sizeof(label), "mode %u: encrypt_sap/decrypt_sap round-trip", mode);
        check(fairplay_v2_encrypt_sap((uint8_t)mode, sap_plaintext, sap_ciphertext) == FAIRPLAY_V2_OK &&
                  fairplay_v2_decrypt_sap((uint8_t)mode, sap_ciphertext, sap_decrypted) ==
                      FAIRPLAY_V2_OK &&
                  memcmp(sap_plaintext, sap_decrypted, 128) == 0,
              label);
    }

    /* Full public-API flow for every mode. */
    for (mode = 0; mode < 4; mode++) {
        result = run_mode((uint8_t)mode, receiver_sap, sender_sap, encrypted_key, &vectors[mode]);
        if (result != FAIRPLAY_V2_OK) {
            fprintf(stderr, "FATAL: mode %u vector capture failed (%d)\n", mode, result);
            return 1;
        }
    }

    /* Diagnostics: derived keys + negative fixtures. */
    check(derive_wrapping_key(sender_sap, receiver_sap, wrapping_key) == FAIRPLAY_V2_OK,
          "derive wrapping key");
    check(derive_mac_key(sender_sap, receiver_sap, mac_key) == FAIRPLAY_V2_OK, "derive mac key");

    memcpy(tampered_key, encrypted_key, sizeof(tampered_key));
    tampered_key[36] ^= 0x01;
    memcpy(tampered_handshake, vectors[2].handshake_request, sizeof(tampered_handshake));
    tampered_handshake[163] ^= 0x01;

    /* Other negative paths, unrelated to records. */
    {
        fairplay_v2_t *fairplay = fairplay_v2_init();
        uint8_t response[142];
        check(fairplay != NULL, "init for negative checks");
        if (fairplay != NULL) {
            memcpy(fairplay->receiver_sap, receiver_sap, 128);
            check(fairplay_v2_decrypt_key(fairplay, encrypted_key, recovered) == FAIRPLAY_V2_INVALID,
                  "decrypt_key before handshake rejected");
            check(fairplay_v2_handshake(fairplay, vectors[2].handshake_request, vectors[2].handshake_response) ==
                      FAIRPLAY_V2_INVALID,
                  "handshake before setup rejected");
            check(fairplay_v2_setup(fairplay, vectors[2].setup_request, response) == FAIRPLAY_V2_OK,
                  "setup after failed handshake works");
            fairplay_v2_destroy(fairplay);
        }
    }

    if (failures != 0) {
        fprintf(stderr, "FATAL: %d/%d self-checks failed; refusing to emit vectors\n", failures,
                checks);
        return 1;
    }
    fprintf(stderr, "all %d self-checks passed\n", checks);

    /* ---- JSON output (hex encoded, stable order) ----------------------- */
    fprintf(stdout, "{\n");
    fprintf(stdout, "  \"description\": \"FairPlay v2 (selector 2 / SAP) deterministic vectors generated by the vendored UxPlay C reference\",\n");
    fprintf(stdout, "  \"generator\": \"tools/crypto/fpv2_ref/vectors.c\",\n");
    print_field("receiver_sap", receiver_sap, 128, 0);
    print_field("sender_sap", sender_sap, 128, 0);
    print_field("wrapping_key", wrapping_key, 16, 0);
    print_field("mac_key", mac_key, 20, 0);
    print_field("raw_key", raw_key, 16, 0);
    print_field("encrypted_key", encrypted_key, 72, 0);
    print_field("tampered_encrypted_key", tampered_key, 72, 1);
    fprintf(stdout, "  ,\"tampered_handshake_request\": \"");
    print_hex(tampered_handshake, 164);
    fprintf(stdout, "\",\n");
    print_field("sap_plaintext", sap_plaintext, 128, 0);
    fprintf(stdout, "  \"sap_ciphertext\": [\n");
    for (mode = 0; mode < 4; mode++) {
        fairplay_v2_encrypt_sap((uint8_t)mode, sap_plaintext, sap_ciphertext);
        fprintf(stdout, "    {\"mode\": %u, \"ciphertext\": \"", mode);
        print_hex(sap_ciphertext, 128);
        fprintf(stdout, "\"}%s\n", mode == 3 ? "" : ",");
    }
    fprintf(stdout, "  ],\n");
    fprintf(stdout, "  \"modes\": [\n");
    for (mode = 0; mode < 4; mode++) {
        fprintf(stdout, "    {\n");
        fprintf(stdout, "      \"mode\": %u,\n", mode);
        print_field("setup_request", vectors[mode].setup_request, 16, 0);
        print_field("setup_response", vectors[mode].setup_response, 142, 0);
        print_field("handshake_request", vectors[mode].handshake_request, 164, 0);
        print_field("handshake_response", vectors[mode].handshake_response, 32, 1);
        fprintf(stdout, "    }%s\n", mode == 3 ? "" : ",");
    }
    fprintf(stdout, "  ]\n");
    fprintf(stdout, "}\n");
    return 0;
}
