// SPDX-License-Identifier: AGPL-3.0-only
#pragma once
#include <stdint.h>
#include <stdbool.h>
#define SAMPLES 320
#define PACKET 184
#define HELLO 14
#define START 29
bool authorize(const uint8_t key[16], const uint8_t hello[HELLO], const uint8_t request[START]);
bool encode(const int16_t *samples, uint32_t sequence, uint8_t out[PACKET]);
void forget(void);
void compress_prefix(const int16_t *samples, uint8_t *block);
