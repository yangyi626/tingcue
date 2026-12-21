#!/bin/sh
# Local compile only. No device discovery or upload.
set -eu
cd "$(dirname "$0")"
tools=${XIAO_TOOLS:-"$HOME/.cache/tingcue-xiao"}
out="$tools/out"
mkdir -p "$out"
clang --target=arm-none-eabi -mcpu=cortex-m4 -mthumb -mfloat-abi=soft \
    -Oz -Wall -Wextra -Werror -ffreestanding -fno-builtin -fstack-usage \
    -I "$tools/modules/hal/cmsis/CMSIS/Core/Include" \
    -I "$tools/modules/hal/nordic/nrfx/mdk" -c blink.c -o "$out/blink.o"
ld.lld -T app.ld -Map="$out/blink.map" "$out/blink.o" -o "$out/blink.elf"
llvm-size "$out/blink.elf"
llvm-objcopy -O binary "$out/blink.elf" "$out/blink.bin"
python3 "$tools/uf2conv.py" --convert --base 0x27000 --family NRF52840 \
    --output "$out/blink-s140v7.uf2" "$out/blink.bin"
if [ "${1:-}" = "--dfu" ]; then
    llvm-objcopy -O ihex "$out/blink.elf" "$out/blink.hex"
    adafruit-nrfutil dfu genpkg --dev-type 0x0052 --sd-req 0x0123 \
        --application "$out/blink.hex" "$out/led-check-dfu.zip"
fi
