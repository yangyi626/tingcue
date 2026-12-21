// SPDX-License-Identifier: AGPL-3.0-only
// XIAO nRF52840 Sense, S140 7.3.0. No changes to the bootloader, UICR or SoftDevice.
#include <nrf.h>
#include <nrf_sdm.h>
#include <nrf_soc.h>
#include <ble.h>
#include <string.h>
#include "stream.h"
#include "platform.h"
#include "pairing.h"
#if REPAIR
#include "repair.h"
static ble_gatts_char_handles_t recovery;
static uint8_t challenge[HELLO], recovery_packet[REPAIR_PACKET];
static uint8_t adv_handle = BLE_GAP_ADV_SET_HANDLE_NOT_SET;
static bool capable, joined, waiting;
static uint32_t send_at, connect_until;
#endif
#define BLUE (1u << 6)
#define GREEN (1u << 30)
#define POWER (1u << 10)
#define ATT 247
#define RAM_BASE 0x20010000u

extern uint32_t stack_top, data_rom, data_begin, data_end, bss_begin, bss_end;
static uint16_t link = BLE_CONN_HANDLE_INVALID;
static ble_gatts_char_handles_t control, audio;
static uint8_t hello[HELLO];
// Hold at most four extra 20 ms frames while the controller is busy.
#define TX_DEPTH 4
static uint8_t pending[TX_DEPTH][PACKET];
static unsigned head, queued;
static bool blocked, second_half;
static bool subscribed, streaming, large, split_tone;
static uint32_t sequence, deadline, next, ms;
static int16_t pcm[2][SAMPLES] __attribute__((aligned(4)));
void reset(void);

void *memmove(void *to, const void *from, size_t n) {
    if ((uintptr_t)to <= (uintptr_t)from)
        return memcpy(to, from, n);
    while (n) {
        --n;
        ((uint8_t *)to)[n] = ((const uint8_t *)from)[n];
    }
    return to;
}
static void off(void) {
#if LIVE
    NRF_PDM->ENABLE = 0;
    NRF_PDM->PSEL.CLK = NRF_PDM->PSEL.DIN = 0xffffffffu;
    NRF_P1->OUTCLR = 1 | POWER;
    NRF_P1->DIRSET = POWER; // Keep mic supply off even while advertising.
#endif
    NRF_P0->OUTSET = BLUE | GREEN;
    streaming = false;
}
__attribute__((noreturn)) static void fail(void) {
    off();
#if REPAIR
    repair_clear();
    memset(pcm, 0, sizeof pcm);
#endif
    NVIC_SystemReset();
}
static void fault(uint32_t id, uint32_t pc, uint32_t info) { fail(); }
static void require(uint32_t rc) {
    if (rc != NRF_SUCCESS)
        fail();
}
static void loader(void) {
    off();
    forget();
    memset(pcm, 0, sizeof pcm);
    require(sd_power_gpregret_clr(0, 255));
    require(sd_power_gpregret_set(0, 0x57));
    fail();
}
static void wake(void) { NRF_RTC2->EVENTS_COMPARE[0] = 0; }
__attribute__((section(".vectors"), used))
const uintptr_t vectors[64] = {[0] = (uintptr_t)&stack_top,
                               [1] = (uintptr_t)reset,
                               [2 ... 16 + RTC2_IRQn - 1] = (uintptr_t)fail,
                               [16 + RTC2_IRQn] = (uintptr_t)wake,
                               [17 + RTC2_IRQn... 63] = (uintptr_t)fail};
static void time_update(void) {
    static uint32_t last, fraction;
    uint32_t now = NRF_RTC2->COUNTER;
    fraction += ((now - last) & 0xffffff) * 1000;
    last = now;
    ms += fraction >> 15;
    fraction &= 32767;
}
static void sleep_tick(void) {
    bool busy = streaming;
#if REPAIR
    busy |= repair_active();
#endif
    NRF_RTC2->CC[0] = (NRF_RTC2->COUNTER + BEAN_WAKE_TICKS(busy)) & 0xffffff;
    sd_app_evt_wait();
}
static void configure(uint32_t id, ble_cfg_t cfg) {
    cfg.conn_cfg.conn_cfg_tag = 1;
    require(sd_ble_cfg_set(id, &cfg, RAM_BASE));
}
static void init(void) {
    // Bootloader already forwards application interrupts through the MBR + S140.
    nrf_clock_lf_cfg_t lf = {NRF_CLOCK_LF_SRC_RC, 16, 2, NRF_CLOCK_LF_ACCURACY_500_PPM};
    require(sd_softdevice_enable(&lf, fault));
    require(sd_softdevice_vector_table_base_set(0x27000));
    NRF_RTC2->PRESCALER = 0;
    NRF_RTC2->INTENSET = RTC_INTENSET_COMPARE0_Msk;
    NVIC_SetPriority(RTC2_IRQn, 6);
    NVIC_EnableIRQ(RTC2_IRQn);
    NRF_RTC2->TASKS_START = 1;
    uint32_t base = RAM_BASE;
    configure(BLE_CONN_CFG_GAP,
              (ble_cfg_t){.conn_cfg.params.gap_conn_cfg = {.conn_count = 1, .event_length = 12}});
    configure(BLE_CONN_CFG_GATT, (ble_cfg_t){.conn_cfg.params.gatt_conn_cfg.att_mtu = ATT});
    configure(BLE_CONN_CFG_GATTS,
              (ble_cfg_t){.conn_cfg.params.gatts_conn_cfg.hvn_tx_queue_size = 4});
    require(sd_ble_enable(&base));
    if (base > RAM_BASE)
        fail();
    ble_opt_t opt = {.common_opt.conn_evt_ext.enable = 1};
    require(sd_ble_opt_set(BLE_COMMON_OPT_CONN_EVT_EXT, &opt));
}
static void add(uint16_t service, ble_uuid_t uuid, bool notify, ble_gatts_char_handles_t *out) {
    ble_gatts_attr_md_t md = {.vloc = BLE_GATTS_VLOC_STACK, .vlen = 1};
    ble_gatts_attr_md_t cccd = {.vloc = BLE_GATTS_VLOC_STACK};
    BLE_GAP_CONN_SEC_MODE_SET_OPEN(&cccd.read_perm);
    BLE_GAP_CONN_SEC_MODE_SET_OPEN(&cccd.write_perm);
    ble_gatts_char_md_t properties = {0};
    if (notify) {
        properties.char_props.notify = 1;
        properties.p_cccd_md = &cccd;
    } else {
        properties.char_props.read = properties.char_props.write = 1;
        BLE_GAP_CONN_SEC_MODE_SET_OPEN(&md.read_perm);
        BLE_GAP_CONN_SEC_MODE_SET_OPEN(&md.write_perm);
    }
    ble_gatts_attr_t attr = {.p_uuid = &uuid,
                             .p_attr_md = &md,
                             .max_len = notify ? PACKET : START,
                             .init_len = notify ? 0 : HELLO,
                             .p_value = notify ? NULL : hello};
#if REPAIR
    if (notify) attr.max_len = REPAIR_PACKET;
    if (out == &recovery) {
        attr.max_len = REPAIR_CMD;
        attr.p_value = challenge;
    }
#endif
    require(sd_ble_gatts_characteristic_add(service, &properties, &attr, out));
}
static void advertise(void) {
    uint32_t end = ms + 2000;
    while (sd_rand_application_vector_get(hello, 12) != NRF_SUCCESS) {
        time_update();
        if (ms >= end)
            loader();
        sleep_tick();
    }
    hello[0] &= 127;
    hello[12] = 1;
    hello[13] = LIVE;
    static uint8_t adv[] = {2,    1,    6,    17,   7,    0x65, 0x1a, 0xd2, 0x16, 0xfa,
                            0x54, 0xd7, 0x98, 0xaf, 0x45, 0x37, 0xd1, 1,    0,    0x40,
                            0xc3, 8,    9,    'T',  'i',  'n',  'g',  'C',  'u',  'e'};
    ble_uuid128_t base;
    memcpy(&base, adv + 5, 16);
    ble_uuid_t uuid = {.uuid = 1};
    uint16_t service;
    require(sd_ble_uuid_vs_add(&base, &uuid.type));
    require(sd_ble_gatts_service_add(BLE_GATTS_SRVC_TYPE_PRIMARY, &uuid, &service));
    uuid.uuid = 2;
    add(service, uuid, false, &control);
    uuid.uuid = 3;
    add(service, uuid, true, &audio);
#if REPAIR
    uuid.uuid = 4;
    add(service, uuid, false, &recovery);
#endif
    ble_gap_conn_params_t cp = {
        .min_conn_interval = 12, .max_conn_interval = 24, .conn_sup_timeout = 200};
    require(sd_ble_gap_ppcp_set(&cp));
    ble_gap_adv_params_t params = {.interval = 160, .primary_phy = BLE_GAP_PHY_1MBPS};
    params.properties.type = BLE_GAP_ADV_TYPE_CONNECTABLE_SCANNABLE_UNDIRECTED;
    ble_gap_adv_data_t data = {.adv_data = {.p_data = adv, .len = sizeof adv}};
    uint8_t handle = BLE_GAP_ADV_SET_HANDLE_NOT_SET;
    require(sd_ble_gap_adv_set_configure(&handle, &data, &params));
#if REPAIR
    adv_handle = handle;
#endif
    require(sd_ble_gap_adv_start(handle, 1));
    NRF_P0->OUTCLR = BLUE;
    // Only the one-shot bench image returns to DFU on idle.
    if (!LIVE)
        deadline = ms + 90000;
}
#if LIVE
static unsigned active, completed, discard;
static uint32_t mic_ready_at;
static unsigned dma_samples(void) {
#if REPAIR
    if (repair_active()) return SAMPLES / 2;
#endif
    return SAMPLES;
}
static void queue(unsigned i) {
    NRF_PDM->SAMPLE.PTR = (uint32_t)pcm[i];
    NRF_PDM->SAMPLE.MAXCNT = dma_samples();
}
static void begin_mic(void) {
    require(sd_clock_hfclk_request());
    NRF_P1->OUTCLR = 1;
    NRF_P1->DIRSET = 1;
    NRF_P0->PIN_CNF[16] = 0;
    NRF_P1->OUTSET = POWER;
    NRF_P1->PIN_CNF[10] = (GPIO_PIN_CNF_DRIVE_S0H1 << GPIO_PIN_CNF_DRIVE_Pos) |
                          (GPIO_PIN_CNF_INPUT_Disconnect << GPIO_PIN_CNF_INPUT_Pos) | 1;
    // Allow the mic to settle without blocking BLE disconnect events.
    mic_ready_at = ms + 20;
    next = ms + 80;
}
static void start_pdm(void) {
    NRF_PDM->PSEL.CLK = 32;
    NRF_PDM->PSEL.DIN = 16;
    NRF_PDM->MODE = PDM_MODE_OPERATION_Mono;
    NRF_PDM->PDMCLKCTRL = PDM_PDMCLKCTRL_FREQ_1280K;
    NRF_PDM->RATIO = PDM_RATIO_RATIO_Ratio80;
    NRF_PDM->GAINL = NRF_PDM->GAINR = 0x28;
    NRF_PDM->EVENTS_STARTED = NRF_PDM->EVENTS_END = 0;
    NRF_PDM->ENABLE = 1;
    queue(0);
    discard = dma_samples() == SAMPLES ? 10 : 20;
    NRF_PDM->TASKS_START = 1;
    next = ms + 80;
}
static int16_t *read_mic(void) {
    if (ms > next)
        loader();
    if (mic_ready_at) {
        if (ms < mic_ready_at)
            return NULL;
        uint32_t running = 0;
        require(sd_clock_hfclk_is_running(&running));
        if (!running)
            return NULL;
        mic_ready_at = 0;
        start_pdm();
        return NULL;
    }
    if (NRF_PDM->EVENTS_STARTED) {
        NRF_PDM->EVENTS_STARTED = 0;
        queue(active ^ 1);
        active ^= 1;
    }
    if (!NRF_PDM->EVENTS_END)
        return NULL;
    NRF_PDM->EVENTS_END = 0;
    __DMB();
    next = ms + (dma_samples() == SAMPLES ? 38 : 18);
    int16_t *frame = pcm[completed];
    completed ^= 1;
    if (discard) {
        discard--;
        return NULL;
    }
    return frame;
}
#endif
static void begin_tone(void) {
    static const int16_t sine[] = {0, 3135,  5793,  7568,  8192,  7568,  5793,  3135,
                                   0, -3135, -5793, -7568, -8192, -7568, -5793, -3135};
    for (unsigned i = 0; i < SAMPLES; i++)
        pcm[0][i] = sine[i % 16];
    next = ms + 20;
}
static int16_t *read_tone(void) {
    if (ms < next)
        return NULL;
    next += 20;
    return pcm[0];
}
static int16_t *read_frame(void) {
#if LIVE
    if (hello[13])
        return read_mic();
#endif
    return read_tone();
}
static void write_request(const ble_gatts_evt_write_t *w) {
#if REPAIR
    if (w->handle == recovery.value_handle) {
        if (!capable || !subscribed || w->offset || w->len != REPAIR_CMD ||
            (streaming && !repair_active())) fail();
        time_update();
        unsigned op = repair_command(w->data, ms);
        if (!op || op == PURGE) fail();
        if (op == START_NEW) {
            begin_mic();
            streaming = true;
        }
        if (op == STOP) {
            off();
            waiting = false;
            memset(pcm, 0, sizeof pcm);
        } else {
            NRF_P0->OUTSET = BLUE;
            NRF_P0->OUTCLR = GREEN;
        }
        joined = true;
        return;
    }
    if (repair_active() && w->handle == control.value_handle) fail();
#endif
    if (w->handle == audio.cccd_handle) {
        subscribed = w->len == 2 && w->data[0] == 1 && w->data[1] == 0;
        if (!subscribed && streaming)
            loader();
    } else if (w->handle == control.value_handle) {
        if (streaming || (!large && !split_tone) || !subscribed || w->offset || w->len != START ||
            w->data[28] > LIVE)
            loader();
        // The requested source is part of the authenticated challenge.
        hello[13] = w->data[28];
        if (!authorize(secret, hello, w->data))
            loader();
        streaming = true;
        NRF_P0->OUTSET = BLUE;
        NRF_P0->OUTCLR = GREEN;
        deadline = ms + (hello[13] ? 8u * 3600000 : 12500);
#if LIVE
        if (hello[13])
            begin_mic();
        else
#endif
            begin_tone();
    }
}
static void events(void) {
    static uint32_t storage[(BLE_EVT_LEN_MAX(ATT) + 3) / 4];
    ble_evt_t *e = (ble_evt_t *)storage;
    uint32_t event;
    while (sd_evt_get(&event) == NRF_SUCCESS) {
    }
    for (int i = 0; i < 8; i++) {
        uint16_t len = sizeof storage;
        uint32_t rc = sd_ble_evt_get((uint8_t *)e, &len);
        if (rc == NRF_ERROR_NOT_FOUND)
            return;
        require(rc);
        switch (e->header.evt_id) {
        case BLE_GAP_EVT_CONNECTED:
            link = e->evt.gap_evt.conn_handle;
            // Live advertising can outlast a 32-bit millisecond counter.
            // All subsequent timeouts belong to this one connection.
#if REPAIR
            if (!repair_active()) ms = 0;
            connect_until = ms + 15000;
            require(sd_rand_application_vector_get(challenge, 12));
            challenge[0] &= 127;
            challenge[12] = 2;
            challenge[13] = 3; // V2 with valid counts and separate durable progress
            ble_gatts_value_t value = {.len=HELLO, .p_value=challenge};
            require(sd_ble_gatts_value_set(link, recovery.value_handle, &value));
            if (!repair_open(secret, challenge)) fail();
#else
            ms = 0;
#endif
            require(sd_ble_gatts_sys_attr_set(link, NULL, 0, 0));
            sd_ble_gap_data_length_update(link, NULL, NULL);
            deadline = ms + 15000;
            break;
        case BLE_GAP_EVT_DISCONNECTED:
#if REPAIR
            if (repair_active() && streaming && !repair_expired(ms)) {
                repair_detach();
                link = BLE_CONN_HANDLE_INVALID;
                joined = waiting = blocked = subscribed = capable = large = false;
                require(sd_ble_gap_adv_start(adv_handle, 1));
                break;
            }
#endif
        case BLE_GATTS_EVT_TIMEOUT:
            off();
            if (LIVE) {
                forget();
                memset(pcm, 0, sizeof pcm);
                fail(); // reset with a new challenge on each connection
            }
            loader();
            break;
        case BLE_GAP_EVT_PHY_UPDATE_REQUEST: {
            ble_gap_phys_t phy = {BLE_GAP_PHY_AUTO, BLE_GAP_PHY_AUTO};
            sd_ble_gap_phy_update(link, &phy);
            break;
        }
        case BLE_GAP_EVT_DATA_LENGTH_UPDATE_REQUEST:
            sd_ble_gap_data_length_update(link, NULL, NULL);
            break;
        case BLE_GATTS_EVT_SYS_ATTR_MISSING:
            require(sd_ble_gatts_sys_attr_set(link, NULL, 0, 0));
            break;
        case BLE_GATTS_EVT_EXCHANGE_MTU_REQUEST:
#if REPAIR
            capable = e->evt.gatts_evt.params.exchange_mtu_request.client_rx_mtu >= REPAIR_PACKET + 3;
#endif
            large = e->evt.gatts_evt.params.exchange_mtu_request.client_rx_mtu >= PACKET + 3;
            // Some centrals offer less than 184 bytes per notification. Only
            // the bench receiver supports 96 + 88 byte split tone frames.
            split_tone = !LIVE && !large &&
                         e->evt.gatts_evt.params.exchange_mtu_request.client_rx_mtu >= 99;
            require(sd_ble_gatts_exchange_mtu_reply(link, ATT));
            break;
        case BLE_GATTS_EVT_HVN_TX_COMPLETE:
            blocked = false;
            break;
        case BLE_GATTS_EVT_WRITE:
            write_request(&e->evt.gatts_evt.params.write);
            break;
        }
    }
}
static bool notify_bytes(uint8_t *data, uint16_t size) {
    uint16_t n = size;
    ble_gatts_hvx_params_t hvx = {.handle = audio.value_handle,
                                  .type = BLE_GATT_HVX_NOTIFICATION,
                                  .p_len = &n,
                                  .p_data = data};
    uint32_t rc = sd_ble_gatts_hvx(link, &hvx);
    if (rc == NRF_ERROR_RESOURCES) {
        blocked = true;
        return false;
    }
#if REPAIR
    if (repair_active() && (rc == NRF_ERROR_INVALID_STATE || rc == BLE_ERROR_INVALID_CONN_HANDLE))
        return false;
#endif
    if (rc != NRF_SUCCESS || n != size)
        loader();
    return true;
}
static void drain(void) {
    while (queued && !blocked) {
        uint8_t *packet = pending[head];
        if (split_tone && !second_half) {
            if (!notify_bytes(packet, 96))
                return;
            second_half = true;
        }
        if (!notify_bytes(packet + (second_half ? 96 : 0), second_half ? PACKET - 96 : PACKET))
            return;
        second_half = false;
        head = (head + 1) % TX_DEPTH;
        queued--;
    }
}
void reset(void) {
#if !LIVE
    // One shot. A reset after an initialization fault also returns to USB DFU.
    NRF_POWER->GPREGRET = 0x57;
#endif
    uint32_t *src = &data_rom;
    for (uint32_t *p = &data_begin; p < &data_end; p++)
        *p = *src++;
    for (uint32_t *p = &bss_begin; p < &bss_end; p++)
        *p = 0;
    NRF_P0->OUTSET = BLUE | GREEN;
    NRF_P0->DIRSET = BLUE | GREEN;
    off();
    __enable_irq();
    init();
    advertise();
    while (1) {
        time_update();
#if REPAIR
        if (repair_expired(ms)) fail();
#endif
        events();
#if REPAIR
        time_update();
        if (repair_active()) {
            if (repair_expired(ms) || (!joined && link != BLE_CONN_HANDLE_INVALID && ms >= connect_until))
                fail();
            if (streaming) {
                int16_t *data = read_mic();
                // Never transmit a queued old LIVE packet after congestion. Its
                // sequence remains recoverable as replay in the RAM window.
                if (data && repair_sample(data, dma_samples(), ms)) waiting = false;
                if (!joined) {
                    if ((ms / 160) & 1) NRF_P0->OUTSET = GREEN;
                    else NRF_P0->OUTCLR = GREEN;
                }
            }
            if (joined && !blocked && ms >= send_at) {
                if (!waiting) waiting = repair_output(recovery_packet);
                if (waiting && notify_bytes(recovery_packet, REPAIR_PACKET)) {
                    waiting = false;
                    send_at = ms + 8;
                }
            }
            sleep_tick();
            continue;
        }
#endif
        if ((!LIVE || link != BLE_CONN_HANDLE_INVALID) && ms >= deadline) {
            if (LIVE && !streaming)
                fail(); // stale connection: restart advertising with a new challenge
            loader();
        }
        if (streaming) {
            drain();
            int16_t *data = read_frame();
            if (data) {
                if (queued == TX_DEPTH) {
                    // Bound latency on sustained congestion. Preserve the sequence gap.
                    head = (head + 1) % TX_DEPTH;
                    queued--;
                    second_half = false;
                }
                if (!encode(data, sequence++, pending[(head + queued) % TX_DEPTH]))
                    loader();
                queued++;
                drain();
            }
        }
        sleep_tick();
    }
}
