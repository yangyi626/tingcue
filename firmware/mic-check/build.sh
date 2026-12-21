#!/bin/sh
# Build and package only. No device access.
set -eu
cd "$(dirname "$0")"
tools=${XIAO_TOOLS:-"$HOME/.cache/tingcue-xiao"}
out="$tools/mic-tools/out"
tiny="$tools/mic-tools/tinyusb-0.18.0/src"
nrfx="$tools/modules/hal/nordic/nrfx"
mkdir -p "$out"
set --
for src in "$tiny"/tusb.c "$tiny"/common/tusb_fifo.c "$tiny"/device/usbd*.c \
    "$tiny"/class/cdc/cdc_device.c "$tiny"/portable/nordic/nrf5x/dcd_nrf5x.c \
    runtime.c usb.c mic.c; do
    obj="$out/${src##*/}.o"
    clang --target=arm-none-eabi -mcpu=cortex-m4 -mthumb -mfloat-abi=soft -Oz \
        -ffunction-sections -fdata-sections -ffreestanding -fno-builtin -fstack-usage \
        -DNRF52840_XXAA -I. -Ifreestanding -I"$tiny" -I"$nrfx" -I"$nrfx/hal" \
        -I"$nrfx/mdk" -I"$nrfx/drivers/src" -I"$nrfx/templates" \
        -I"$tools/modules/hal/cmsis/CMSIS/Core/Include" -c "$src" -o "$obj"
    set -- "$@" "$obj"
done
ld.lld --gc-sections -T app.ld -Map="$out/mic.map" "$@" -o "$out/mic.elf"
llvm-size "$out/mic.elf"
llvm-objcopy -O binary "$out/mic.elf" "$out/mic.bin"
llvm-objcopy -O ihex "$out/mic.elf" "$out/mic.hex"
adafruit-nrfutil dfu genpkg --dev-type 0x0052 --sd-req 0x0123 \
    --application "$out/mic.hex" "$out/mic.zip"
