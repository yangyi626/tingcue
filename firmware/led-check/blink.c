// SPDX-License-Identifier: AGPL-3.0-only
// XIAO nRF52840 Sense, USB powered. The red LED (P0.26) is active low.
#include <nrf52840.h>

#define RED (1u << 26)
#define TICK_CYCLES (64000000u / 10u)

static void stop(void) {
    for (;;) { __WFI(); }
}

static void ticks(unsigned count) {
    while (count--) {
        while (!(SysTick->CTRL & SysTick_CTRL_COUNTFLAG_Msk)) {}
    }
}

void reset(void);
extern uint32_t stack_top;
__attribute__((section(".vectors"), used))
const uintptr_t vectors[64] = {
    [0] = (uintptr_t)&stack_top,
    [1] = (uintptr_t)reset,
    [2 ... 63] = (uintptr_t)stop,
};

void reset(void) {
    __disable_irq();
    SCB->VTOR = (uintptr_t)vectors;
    __DSB();
    __ISB();
    NRF_P0->OUTSET = RED;
    NRF_P0->DIRSET = RED;

    // Poll the Cortex-M4 counter, no interrupts or peripheral timer drivers.
    SysTick->LOAD = TICK_CYCLES - 1;
    SysTick->VAL = 0;
    SysTick->CTRL = SysTick_CTRL_CLKSOURCE_Msk | SysTick_CTRL_ENABLE_Msk;
    for (unsigned group = 0; group < 5; ++group) {
        NRF_P0->OUTCLR = RED;
        ticks(1);
        NRF_P0->OUTSET = RED;
        ticks(2);
        NRF_P0->OUTCLR = RED;
        ticks(1);
        NRF_P0->OUTSET = RED;
        ticks(16);
    }

    // This test has no USB stack. Hand control back to the factory loader
    // using its one-shot UF2 request, without touching flash or UICR.
    SysTick->CTRL = 0;
    NRF_POWER->GPREGRET = 0x57;
    NVIC_SystemReset();
}
