// SPDX-License-Identifier: AGPL-3.0-only
#include <nrf.h>
#include "tusb.h"

#define BLUE (1u << 6)
#define GREEN (1u << 30)
#define MIC_PWR (1u << 10) // P1.10, MIC CLK = P1.00, DATA = P0.16
#define N 160
#define WINDOWS 6
#define FRAMES 100

extern uint32_t stack_top, data_rom, data_begin, data_end, bss_begin, bss_end;
void usb_start(void);
void usb_irq(void);
void reset(void);
static volatile uint32_t ms;
static volatile uint32_t cutoff;
static volatile int16_t pcm[2][N] __attribute__((aligned(4)));

static void power_off(void) {
    NRF_PDM->ENABLE = 0;
    NRF_PDM->PSEL.CLK = NRF_PDM->PSEL.DIN = 0xffffffffu;
    NRF_P1->OUTCLR = 1 | MIC_PWR;
    NRF_P0->OUTSET = BLUE | GREEN;
    for (unsigned i=0; i<N; i++) pcm[0][i] = pcm[1][i] = 0;
    cutoff = 0;
}
static void loader(void) {
    __disable_irq();
    if (cutoff) power_off();
    NRF_USBD->USBPULLUP = 0;
    NRF_POWER->GPREGRET = 0x57;
    NVIC_SystemReset();
}
static void tick(void) {
    ms++;
    if ((cutoff && ms >= cutoff) || ms >= 45000) loader();
}
uint32_t tusb_time_millis_api(void) { return ms; }

__attribute__((section(".vectors"), used))
const uintptr_t vectors[64] = {
    [0] = (uintptr_t)&stack_top, [1] = (uintptr_t)reset,
    [2 ... 14] = (uintptr_t)loader, [15] = (uintptr_t)tick,
    [16 ... 54] = (uintptr_t)loader, [55] = (uintptr_t)usb_irq,
    [56 ... 63] = (uintptr_t)loader
};

static void send(const char *s) {
    while (*s) {
        tud_task_ext(0,false);
        if (!tud_cdc_connected()) return;
        if (tud_cdc_write_available()) tud_cdc_write_char(*s++);
    }
    tud_cdc_write_flush();
}
static void number(uint32_t v) {
    char buf[12];
    char *p = buf+sizeof(buf)-1;
    *p=0;
    do { *--p='0'+v%10; v/=10; } while (v);
    *--p=' ';
    send(p);
}
static void wait_ms(unsigned n) {
    uint32_t until=ms+n;
    while (ms<until) tud_task_ext(0,false);
}
static bool event(volatile uint32_t *flag) {
    uint32_t until=ms+60;
    while (!*flag) {
        if (ms>=until || !tud_cdc_connected()) return false;
        tud_task_ext(0,false);
    }
    *flag=0;
    __DMB();
    return true;
}
static void queue(unsigned index) {
    NRF_PDM->SAMPLE.PTR=(uint32_t)pcm[index];
    NRF_PDM->SAMPLE.MAXCNT=N;
}
struct stats { uint32_t ac, peak, clipped, changing; };
static void measure(const volatile int16_t samples[N], struct stats *s) {
    int sum=0;
    for (unsigned i=0;i<N;i++) sum+=samples[i];
    int mean=sum/N;
    unsigned peak=0;
    for (unsigned i=0;i<N;i++) {
        int sample=samples[i];
        unsigned mag=sample<mean ? mean-sample : sample-mean;
        s->ac+=mag;
        if (mag>peak) peak=mag;
        if (sample==32767 || sample==-32768) s->clipped++;
    }
    if (peak>s->peak) s->peak=peak;
    if (peak) s->changing++;
}
static void test(void) {
    struct stats windows[WINDOWS]={0};
    cutoff=ms+7200;
    NRF_P0->OUTCLR=BLUE;
    NRF_P1->OUTCLR=1;
    NRF_P1->DIRSET=1;
    NRF_P0->PIN_CNF[16]=0; // input, no pull
    NRF_P1->OUTSET=MIC_PWR;
    NRF_P1->PIN_CNF[10]=(GPIO_PIN_CNF_DRIVE_S0H1 << GPIO_PIN_CNF_DRIVE_Pos) |
                         (GPIO_PIN_CNF_INPUT_Disconnect << GPIO_PIN_CNF_INPUT_Pos) | 1;
    wait_ms(20);
    NRF_PDM->PSEL.CLK=32;
    NRF_PDM->PSEL.DIN=16;
    NRF_PDM->MODE=PDM_MODE_OPERATION_Mono; // left falling
    NRF_PDM->PDMCLKCTRL=PDM_PDMCLKCTRL_FREQ_1280K;
    NRF_PDM->RATIO=PDM_RATIO_RATIO_Ratio80;
    NRF_PDM->GAINL=NRF_PDM->GAINR=0x28; // 0 dB
    NRF_PDM->EVENTS_STARTED=NRF_PDM->EVENTS_STOPPED=NRF_PDM->EVENTS_END=0;
    NRF_PDM->ENABLE=1;
    queue(0);
    NRF_PDM->TASKS_START=1;
    unsigned active=0, frames=0;
    uint32_t start=ms;
    bool ok=event(&NRF_PDM->EVENTS_STARTED);
    while (ok && frames<20+WINDOWS*FRAMES) {
        queue(active^1);
        ok=event(&NRF_PDM->EVENTS_END) && event(&NRF_PDM->EVENTS_STARTED);
        if (!ok) break;
        if (frames>=20) measure(pcm[active], &windows[(frames-20)/FRAMES]);
        frames++;
        if (frames==320) {
            NRF_P0->OUTSET=BLUE;
            NRF_P0->OUTCLR=GREEN;
        }
        active^=1;
    }
    uint32_t elapsed=ms-start;
    NRF_PDM->TASKS_STOP=1;
    bool stopped=event(&NRF_PDM->EVENTS_STOPPED);
    power_off();
    send(ok && stopped ? "OK" : "ERROR");
    number(frames); number(elapsed); send("\n");
    for (unsigned j=0; j<WINDOWS; j++) {
        struct stats *s=&windows[j];
        send("LEVEL"); number(j+1); number(s->ac/(N*FRAMES));
        number(s->peak); number(s->clipped); number(s->changing);
        send("\n");
    }
    send("OFF\n");
}
void reset(void) {
    __disable_irq();
    SCB->VTOR=(uintptr_t)vectors;
    __DSB(); __ISB();
    uint32_t *src=&data_rom;
    for (uint32_t *p=&data_begin; p<&data_end; p++) *p=*src++;
    for (uint32_t *p=&bss_begin; p<&bss_end; p++) *p=0;
    NRF_P0->OUTSET=BLUE | GREEN;
    NRF_P0->DIRSET=BLUE | GREEN;
    SysTick_Config(64000);
    NVIC_SetPriority(SysTick_IRQn,0);
    __enable_irq();
    usb_start();
    const char command[]="TC_MIC_ONCE\n";
    unsigned pos=0;
    while (ms<34000) {
        tud_task_ext(0,false);
        if (!tud_cdc_connected()) {pos=0; continue;}
        if (tud_cdc_available()) {
            int c=tud_cdc_read_char();
            if (c!=command[pos]) {pos=0; continue;}
            if (++pos==sizeof(command)-1) {
                send("START\n");
                test();
                wait_ms(1200);
                break;
            }
        }
    }
    loader();
}
