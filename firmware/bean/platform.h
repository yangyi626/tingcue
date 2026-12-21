// SPDX-License-Identifier: AGPL-3.0-only
#pragma once
#include <stdbool.h>
#include <stdint.h>

// Local board port. No backing flash, gauge or update slot on the RAM-only target.
// Budget per record: 164 ADPCM + 12 metadata + 16 authentication. The storage
// backend owns encryption, crash-safe commits and erasure. Never queue plaintext.
enum {
    BEAN_RECORD_BYTES = 192,
    BEAN_STORAGE_BYTES = 50 * 8 * 3600 * BEAN_RECORD_BYTES,
    BEAN_IO_SCRATCH = 2 * BEAN_RECORD_BYTES,
    BEAN_IMAGE_MAX = 32768,
    BEAN_MIN_UPDATE_PERCENT = 40,
};

typedef struct {
    uint32_t free_bytes;
    bool (*append_sealed)(const uint8_t record[BEAN_RECORD_BYTES]);
    bool (*sync)(void);
    bool (*read_sealed)(uint32_t index, uint8_t record[BEAN_RECORD_BYTES]);
    bool (*erase)(void);
} bean_storage;

typedef struct {
    bool (*battery)(uint8_t *percent, bool *external_power); // false means unknown
    // Inactive bank only. Bootloader verifies board ID, signature and rollback
    // counter before trial boot. Watchdog returns to the previous bank on failure.
    bool (*stage)(uint32_t offset, const uint8_t *chunk, uint16_t length);
    bool (*verify_and_trial)(uint32_t length);
    void (*abort_trial)(void);
} bean_update;

#define BEAN_CAN_STAGE(idle, approved, known, pct, bytes, capacity) \
    ((idle) && (approved) && (known) && (pct) >= BEAN_MIN_UPDATE_PERCENT && (pct) <= 100 && \
     (bytes) > 0 && (bytes) <= BEAN_IMAGE_MAX && (bytes) <= (capacity))

// RTC2 ticks. Keep the fast wake during capture, lease hold and STOP drain.
#define BEAN_WAKE_TICKS(busy) ((busy) ? 64u : 320u)
_Static_assert(BEAN_STORAGE_BYTES == 276480000, "8 hour storage budget");
_Static_assert(BEAN_IO_SCRATCH <= 512, "storage buffer budget");
_Static_assert(BEAN_WAKE_TICKS(true) < BEAN_WAKE_TICKS(false), "idle duty cycle");
_Static_assert(!BEAN_CAN_STAGE(false, true, true, 100, 10, 32), "active capture");
_Static_assert(!BEAN_CAN_STAGE(true, false, true, 100, 10, 32), "no consent");
_Static_assert(!BEAN_CAN_STAGE(true, true, false, 100, 10, 32), "unknown battery");
_Static_assert(!BEAN_CAN_STAGE(true, true, true, 39, 10, 32), "low battery");
_Static_assert(!BEAN_CAN_STAGE(true, true, true, 80, 33, 32), "slot too small");
_Static_assert(BEAN_CAN_STAGE(true, true, true, 40, 32, 32), "staging boundary");
