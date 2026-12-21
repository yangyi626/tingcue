#!/bin/sh
# Builds application-only images. Never touches a connected board.
set -eu
umask 077
cd "$(dirname "$0")"
tools=${XIAO_TOOLS:-"$HOME/.cache/tingcue-xiao"}
sd="$tools/ble-tools"
mb="$sd/mbedtls-mbedtls-3.6.5"
nrfx="$tools/modules/hal/nordic/nrfx"
repair=0
extra=
case "${1:-tone}" in
    tone) live=0 ;;
    live) live=1 ;;
    repair) live=1; repair=1; extra=repair.c ;;
    *) exit 2 ;;
esac
out="$sd/build-$live"
if [ "$repair" = 1 ]; then out="$sd/build-repair"; fi
mkdir -p "$out"
python3 - "$sd" "$out" <<'PY'
import pathlib,sys,secrets
key=pathlib.Path(sys.argv[1])/'pairing.txt'
if not key.exists():
    with key.open('x') as f: f.write(secrets.token_hex(16)+'\n')
raw=bytes.fromhex(key.read_text())
assert len(raw)==16
(pathlib.Path(sys.argv[2])/'pairing.h').write_text('static const uint8_t secret[16]={'+','.join(map(str,raw))+'};\n')
PY
set --
for src in "$mb/library/aes.c" "$mb/library/gcm.c" "$mb/library/block_cipher.c" \
    "$mb/library/constant_time.c" "$mb/library/platform_util.c" \
    ../mic-check/runtime.c stream.c $extra board.c; do
    obj="$out/${src##*/}.o"
    clang --target=arm-none-eabi -mcpu=cortex-m4 -mthumb -mfloat-abi=soft -Oz \
        -ffunction-sections -fdata-sections -ffreestanding -fno-builtin -fstack-usage \
        -DNRF52840_XXAA -DLIVE="$live" -DREPAIR="$repair" -DMBEDTLS_CONFIG_FILE='"config.h"' \
        -I. -Ifreestanding -I"$out" -I../mic-check/freestanding -I"$mb/include" -I"$sd" -I"$sd/nrf52" \
        -I"$nrfx/mdk" -I"$tools/modules/hal/cmsis/CMSIS/Core/Include" -c "$src" -o "$obj"
    set -- "$@" "$obj"
done
ld.lld --gc-sections -T app.ld -Map="$out/bean.map" "$@" -o "$out/bean.elf"
llvm-size "$out/bean.elf"
llvm-objcopy -O binary "$out/bean.elf" "$out/bean.bin"
llvm-objcopy -O ihex "$out/bean.elf" "$out/bean.hex"
adafruit-nrfutil dfu genpkg --dev-type 0x0052 --sd-req 0x0123 \
    --application "$out/bean.hex" "$out/bean.zip"
