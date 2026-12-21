// SPDX-License-Identifier: AGPL-3.0-only
#include "stream.h"
#include "mbedtls/gcm.h"
#include "mbedtls/platform_util.h"
#include <string.h>

// One stream per connection. Each block starts with a fresh predictor so a
// lost notification cannot change the decoding of the next one.
static mbedtls_gcm_context cipher;
static uint8_t base[HELLO];
static int index_hint;
static const int changes[] = {-1, -1, -1, -1, 2, 4, 6, 8};
static const int steps[] = {
    7,     8,     9,     10,    11,    12,    13,    14,    16,    17,    19,   21,    23,
    25,    28,    31,    34,    37,    41,    45,    50,    55,    60,    66,   73,    80,
    88,    97,    107,   118,   130,   143,   157,   173,   190,   209,   230,  253,   279,
    307,   337,   371,   408,   449,   494,   544,   598,   658,   724,   796,  876,   963,
    1060,  1166,  1282,  1411,  1552,  1707,  1878,  2066,  2272,  2499,  2749, 3024,  3327,
    3660,  4026,  4428,  4871,  5358,  5894,  6484,  7132,  7845,  8630,  9493, 10442, 11487,
    12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};
static int limit(int x, int low, int high) { return x < low ? low : x > high ? high : x; }
void compress_frame(const int16_t *s, uint8_t *dst) {
    int p = s[0], idx = index_hint;
    dst[0] = p;
    dst[1] = (uint16_t)p >> 8;
    dst[2] = idx;
    dst[3] = 1;
    for (unsigned i = 1; i < SAMPLES; i++) {
        int diff = s[i] - p, sign = diff < 0 ? 8 : 0;
        if (sign)
            diff = -diff;
        int step = steps[idx], delta = step >> 3, code = 0;
        for (int mask = 4; mask; mask >>= 1, step >>= 1) {
            if (diff >= step) {
                diff -= step;
                delta += step;
                code |= mask;
            }
        }
        p = limit(p + (sign ? -delta : delta), -32768, 32767);
        idx = limit(idx + changes[code], 0, 88);
        if (i & 1)
            dst[4 + i / 2] = code | sign;
        else
            dst[4 + (i - 1) / 2] |= (code | sign) << 4;
    }
    index_hint = idx;
}
// A speculative prefix must not change the predictor of the full frame.
void compress_prefix(const int16_t *samples, uint8_t *block) {
    int saved = index_hint;
    compress_frame(samples, block);
    index_hint = saved;
}
void forget(void) {
    mbedtls_gcm_free(&cipher);
    mbedtls_platform_zeroize(base, sizeof base);
    index_hint = 0;
}
bool authorize(const uint8_t key[16], const uint8_t hello[HELLO], const uint8_t request[START]) {
    // Opposite directions use disjoint IV spaces. Only one attempt per challenge.
    if (request[28] != hello[13] || !(request[0] & 128) || (hello[0] & 128))
        return false;
    mbedtls_gcm_init(&cipher);
    if (mbedtls_gcm_setkey(&cipher, MBEDTLS_CIPHER_ID_AES, key, 128))
        return false;
    uint8_t dummy = 0;
    if (mbedtls_gcm_auth_decrypt(&cipher, 0, request, 12, hello, HELLO, request + 12, 16, &dummy,
                                 &dummy))
        return false;
    memcpy(base, hello, HELLO);
    return true;
}
bool encode(const int16_t *samples, uint32_t sequence, uint8_t out[PACKET]) {
    uint8_t plain[164], iv[12];
    memcpy(iv, base, 12);
    for (unsigned i = 0; i < 4; i++) {
        out[i] = sequence >> (8 * i);
        iv[8 + i] ^= out[i];
    }
    compress_frame(samples, plain);
    int error = mbedtls_gcm_crypt_and_tag(&cipher, MBEDTLS_GCM_ENCRYPT, sizeof plain, iv, 12, base,
                                          HELLO, plain, out + 4, 16, out + 168);
    mbedtls_platform_zeroize(plain, sizeof plain);
    return !error;
}
