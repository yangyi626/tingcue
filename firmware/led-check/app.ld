/* SPDX-License-Identifier: AGPL-3.0-only */
/* XIAO UF2 with S140 v7 only. Limit this check to one flash page and 2 KiB RAM. */
ENTRY(reset)
/* Do not map ELF headers into the SoftDevice region. */
PHDRS {
    application PT_LOAD FLAGS(5);
}
MEMORY {
    APP (rx) : ORIGIN = 0x27000, LENGTH = 4K
    STACK (rw) : ORIGIN = 0x2003F800, LENGTH = 2K
}
SECTIONS {
    .vectors : { KEEP(*(.vectors)) } > APP :application
    .text : { *(.text*) *(.rodata*) } > APP :application
    .unexpected (NOLOAD) : { *(.data*) *(.bss*) *(COMMON) } > STACK
    ASSERT(SIZEOF(.unexpected) == 0, "no static RAM in this check")
    ASSERT(SIZEOF(.vectors) == 256, "unexpected vector table")
    stack_top = ORIGIN(STACK) + LENGTH(STACK);
    /DISCARD/ : { *(.ARM.exidx*) *(.ARM.extab*) *(.comment) }
}
