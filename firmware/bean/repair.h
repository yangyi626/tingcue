// SPDX-License-Identifier: AGPL-3.0-only
#pragma once
#include "stream.h"
#define REPAIR_CMD 53
#define REPAIR_PACKET 189
#define WINDOW 200
enum { START_NEW = 1, RESUME, KEEP, STOP, PURGE };
enum { LIVE_DATA = 1, REPLAY_DATA, END_DATA, PREFIX_DATA };
bool repair_open(const uint8_t key[16], const uint8_t *challenge);
unsigned repair_command(const uint8_t *packet, uint32_t now);
bool repair_sample(const int16_t *pcm, unsigned count, uint32_t now);
bool repair_output(uint8_t *packet);
void repair_detach(void);
void repair_clear(void);
bool repair_active(void);
bool repair_expired(uint32_t now);
void compress_frame(const int16_t *samples, uint8_t *block);
