// SPDX-License-Identifier: AGPL-3.0-only
// Single foreground loop owns this RAM-only ring. No persistent sensor data.
#include "repair.h"
#include "mbedtls/gcm.h"
#include "mbedtls/platform_util.h"
#include <string.h>

static struct {
    uint8_t ring[WINDOW][164];
    uint8_t token[16];
    uint32_t next, lease, limit, stop_at, stop_deadline;
    bool active, sealed;
} session;
static struct {
    mbedtls_gcm_context cipher;
    uint8_t aad[HELLO + 16];
    uint32_t command, tx, replay, until;
    bool authorized, fresh, end;
} channel;

static uint32_t load(const uint8_t *p) {
    uint32_t n = 0;
    for (unsigned i = 0; i < 4; i++)
        n |= (uint32_t)p[i] << (8 * i);
    return n;
}
static void store(uint8_t *p, uint32_t n) {
    for (unsigned i = 0; i < 4; i++)
        p[i] = n >> (8 * i);
}
void repair_detach(void) {
    mbedtls_gcm_free(&channel.cipher);
    mbedtls_platform_zeroize(&channel, sizeof channel);
}
void repair_clear(void) {
    repair_detach();
    mbedtls_platform_zeroize(&session, sizeof session);
}
bool repair_active(void) { return session.active; }
bool repair_expired(uint32_t now) {
    return session.active && (now >= session.limit ||
                              now >= (session.sealed ? session.stop_deadline : session.lease));
}
bool repair_open(const uint8_t key[16], const uint8_t *challenge) {
    repair_detach();
    if (challenge[0] & 128 || challenge[12] != 2 || challenge[13] != 1)
        return false;
    mbedtls_gcm_init(&channel.cipher);
    memcpy(channel.aad, challenge, HELLO);
    return !mbedtls_gcm_setkey(&channel.cipher, MBEDTLS_CIPHER_ID_AES, key, 128);
}
static uint32_t oldest(void) { return session.next > WINDOW ? session.next - WINDOW : 0; }
static unsigned accept(const uint8_t *plain, uint32_t now) {
    unsigned op = plain[0];
    uint32_t cursor = load(plain + 21);
    if (repair_expired(now) || load(plain + 17) != channel.command || cursor > session.next)
        return 0;
    if (!channel.authorized) {
        if (op == START_NEW && !session.active && !cursor) {
            session.active = true;
            session.limit = now + 8u * 3600000;
            memcpy(session.token, plain + 1, 16);
        } else if (op != RESUME || !session.active || session.sealed ||
                   memcmp(plain + 1, session.token, 16))
            return 0;
        memcpy(channel.aad + HELLO, session.token, 16);
        channel.authorized = true;
    } else {
        if (memcmp(plain + 1, session.token, 16))
            return 0;
        if (op == PURGE)
            return op;
        if (session.sealed || (op != KEEP && op != STOP))
            return 0;
        if (op == STOP) {
            session.sealed = true;
            session.stop_at = session.next;
            session.stop_deadline = now + 3000;
            channel.fresh = false;
            channel.end = true;
        }
    }
    channel.command++;
    session.lease = now + 3900; // leave a margin for the foreground tick
    channel.replay = cursor < oldest() ? oldest() : cursor;
    channel.until = session.next;
    return op;
}
unsigned repair_command(const uint8_t *packet, uint32_t now) {
    uint8_t plain[25];
    if (!(packet[0] & 128) ||
        mbedtls_gcm_auth_decrypt(&channel.cipher, sizeof plain, packet, 12, channel.aad, HELLO,
                                 packet + 37, 16, packet + 12, plain))
        return 0;
    unsigned op = accept(plain, now);
    mbedtls_platform_zeroize(plain, sizeof plain);
    return op;
}
void repair_sample(const int16_t *pcm) {
    if (!session.active || session.sealed)
        return;
    compress_frame(pcm, session.ring[session.next++ % WINDOW]);
    if (channel.authorized)
        channel.fresh = true;
}
// Send current audio first. Retries have a fresh transport counter independent of sample ID.
bool repair_output(uint8_t *packet) {
    if (!channel.authorized || channel.tx == UINT32_MAX)
        return false;
    uint8_t plain[169] = {0}, iv[12];
    uint32_t id;
    if (channel.fresh) {
        id = session.next - 1;
        channel.fresh = false;
        plain[0] = LIVE_DATA;
    } else {
        if (channel.replay < oldest())
            channel.replay = oldest();
        if (channel.replay < channel.until) {
            id = channel.replay++;
            plain[0] = REPLAY_DATA;
        } else if (channel.end) {
            id = session.stop_at;
            channel.end = false;
            plain[0] = END_DATA;
        } else
            return false;
    }
    store(plain + 1, id);
    if (plain[0] != END_DATA)
        memcpy(plain + 5, session.ring[id % WINDOW], 164);
    store(packet, channel.tx++);
    memcpy(iv, channel.aad, 12);
    for (unsigned i = 0; i < 4; i++)
        iv[8 + i] ^= packet[i];
    int rc = mbedtls_gcm_crypt_and_tag(&channel.cipher, MBEDTLS_GCM_ENCRYPT, sizeof plain, iv, 12,
                                       channel.aad, sizeof channel.aad, plain, packet + 4, 16,
                                       packet + 173);
    mbedtls_platform_zeroize(plain, sizeof plain);
    return !rc;
}
