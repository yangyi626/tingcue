/* SPDX-License-Identifier: AGPL-3.0-only */
ENTRY(reset)
PHDRS { app PT_LOAD FLAGS(5); data PT_LOAD FLAGS(6); }
MEMORY {
    APP (rx) : ORIGIN = 0x27000, LENGTH = 32K
    RAM (rwx) : ORIGIN = 0x20010000, LENGTH = 64K
}
SECTIONS {
    .vectors : { KEEP(*(.vectors)) } > APP :app
    .text : { *(.text*) *(.rodata*) . = ALIGN(4); } > APP :app
    .data : {
        data_begin = .; *(.data*) . = ALIGN(4); data_end = .;
    } > RAM AT> APP :data
    data_rom = LOADADDR(.data);
    .bss (NOLOAD) : {
        bss_begin = .; *(.bss*) *(COMMON) . = ALIGN(4); bss_end = .;
    } > RAM :data
    stack_top = ORIGIN(RAM) + LENGTH(RAM);
    ASSERT(stack_top - bss_end >= 8192, "insufficient stack")
    ASSERT(SIZEOF(.vectors) == 256, "unexpected vectors")
    /DISCARD/ : { *(.ARM.exidx*) *(.ARM.extab*) *(.comment) }
}
