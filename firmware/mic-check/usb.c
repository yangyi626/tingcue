// SPDX-License-Identifier: AGPL-3.0-only
#include <nrf.h>
#include "tusb.h"

// TinyUSB example IDs for a local bench test, not for distribution.
static const tusb_desc_device_t device = {
    .bLength = sizeof(tusb_desc_device_t), .bDescriptorType = TUSB_DESC_DEVICE,
    .bcdUSB = 0x0200, .bDeviceClass = TUSB_CLASS_MISC,
    .bDeviceSubClass = MISC_SUBCLASS_COMMON, .bDeviceProtocol = MISC_PROTOCOL_IAD,
    .bMaxPacketSize0 = 64, .idVendor = 0xcafe, .idProduct = 0x4001,
    .bcdDevice = 0x0100, .iManufacturer = 1, .iProduct = 2, .iSerialNumber = 3,
    .bNumConfigurations = 1,
};
static const uint8_t config[] = {
    TUD_CONFIG_DESCRIPTOR(1, 2, 0, TUD_CONFIG_DESC_LEN+TUD_CDC_DESC_LEN, 0, 100),
    TUD_CDC_DESCRIPTOR(0, 0, 0x81, 8, 0x02, 0x82, 64)
};
const uint8_t *tud_descriptor_device_cb(void) { return (const uint8_t *)&device; }
const uint8_t *tud_descriptor_configuration_cb(uint8_t n) { return n ? NULL : config; }
const uint16_t *tud_descriptor_string_cb(uint8_t n, uint16_t lang) {
    (void)lang;
    static const char *const strings[] = {NULL, "TingCue", "TingCue Mic Check", "TCMIC01"};
    static uint16_t buf[32];
    if (n >= sizeof(strings)/sizeof(*strings)) return NULL;
    unsigned len = 1;
    if (!n) buf[1] = 0x0409;
    else {
        len = strlen(strings[n]);
        for (unsigned i=0; i<len; i++) buf[i+1] = strings[n][i];
    }
    buf[0] = (TUSB_DESC_STRING << 8) | (2+len*2);
    return buf;
}

extern void tusb_hal_nrf_power_event(uint32_t event);
void usb_irq(void) { tud_int_handler(0); }
void usb_start(void) {
    NVIC_SetPriority(USBD_IRQn, 2);
    tusb_rhport_init_t init = {.role = TUSB_ROLE_DEVICE, .speed = TUSB_SPEED_FULL};
    tusb_init(0, &init);
    tusb_hal_nrf_power_event(0);
    while (!(NRF_POWER->USBREGSTATUS & POWER_USBREGSTATUS_OUTPUTRDY_Msk)) {}
    tusb_hal_nrf_power_event(2);
}
