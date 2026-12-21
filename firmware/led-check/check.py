"""Check the S140 v7 UF2, five LED cycles and return to the factory loader."""
from pathlib import Path
import binascii
import json
import struct
import sys
import zipfile

from unicorn import Uc, UC_ARCH_ARM, UC_MODE_MCLASS, UC_MODE_THUMB, UC_HOOK_MEM_WRITE, UC_HOOK_MEM_READ
from unicorn.arm_const import UC_ARM_REG_SP

BASE = 0x27000
TOP = 0x20040000
LED = 1 << 26
SET, CLEAR, DIR = 0x50000508, 0x5000050C, 0x50000518
TIMER = 0xE000E010
GPREGRET = 0x4000051C
AIRCR = 0xE000ED0C


def require(ok, message):
    if not ok:
        raise ValueError(message)


def unpack(uf2, binary):
    require(256 < len(binary) <= 4096, "bad app size")
    count = (len(binary) + 255) // 256
    require(len(uf2) == count * 512, "bad block count")
    payload = bytearray()
    for i in range(count):
        block = uf2[i*512:(i+1)*512]
        header = (0x0A324655, 0x9E5D5157, 0x2000, BASE + i*256, 256, i, count, 0xADA52840)
        require(struct.unpack_from("<8I", block) == header, f"bad UF2 header or target in block {i}")
        require(struct.unpack_from("<I", block, 508)[0] == 0x0AB16F30, "bad footer")
        payload.extend(block[32:288])
    require(payload == binary.ljust(count*256, b"\x00"), "binary mismatch")
    sp, *vectors = struct.unpack_from("<64I", payload)
    require(sp == TOP, "bad initial stack")
    require(all(v & 1 and BASE+256 <= v < BASE+len(binary) for v in vectors), "bad Thumb vector")
    print(f"{count} UF2 blocks checked: {BASE:#x}..{BASE + len(payload)-1:#x}")
    return vectors[0]


def simulate(binary, entry):
    arm = Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS)
    arm.mem_map(BASE, 4096)
    arm.mem_write(BASE, binary)
    arm.mem_map(TOP-4096, 4096)
    arm.mem_map(0x50000000, 4096)
    arm.mem_map(0x40000000, 4096)
    arm.mem_map(0xE000E000, 4096)
    arm.reg_write(UC_ARM_REG_SP, TOP)
    writes = []
    ticks = 0

    def read(cpu, access, addr, size, value, data):
        nonlocal ticks
        if addr == TIMER:
            # Each counter poll sees one 100 ms rollover. This does not test wall time.
            ticks += 1
            cpu.mem_write(TIMER, struct.pack("<I", 0x10005))
        elif addr != AIRCR:
            require(BASE <= addr < BASE + len(binary) or TOP-2048 <= addr < TOP, "unexpected read")

    def write(cpu, access, addr, size, value, data):
        if TOP-2048 <= addr and addr+size <= TOP:
            return
        require(size == 4, "non-word write")
        writes.append((ticks, addr, value))
        if addr == AIRCR:
            cpu.emu_stop()

    arm.hook_add(UC_HOOK_MEM_READ, read)
    arm.hook_add(UC_HOOK_MEM_WRITE, write)
    arm.emu_start(entry, BASE+len(binary), count=5000)
    expected = [(0, 0xE000ED08, BASE), (0, SET, LED), (0, DIR, LED),
                (0, TIMER+4, 6399999), (0, TIMER+8, 0), (0, TIMER, 5)]
    for start in range(0, 100, 20):
        expected += [(start+t, reg, LED) for t, reg in [(0, CLEAR), (1, SET), (3, CLEAR), (4, SET)]]
    expected.extend([(100, TIMER, 0), (100, GPREGRET, 0x57), (100, AIRCR, 0x05FA0004)])
    require(writes == expected, f"unexpected register trace: {writes}")
    print("PASS: five double-blinks, timer off, UF2 request and software reset")


def check_dfu(out, binary):
    from elftools.elf.elffile import ELFFile
    from intelhex import IntelHex

    with (out / "blink.elf").open("rb") as elf:
        loads = [s for s in ELFFile(elf).iter_segments() if s["p_type"] == "PT_LOAD"]
        require(len(loads) == 1 and loads[0]["p_paddr"] == BASE and
                loads[0]["p_memsz"] == len(binary) and loads[0].data() == binary,
                "ELF layout mismatch")
    image = IntelHex(str(out / "blink.hex"))
    require(image.segments() == [(BASE, BASE + len(binary))] and
            image.tobinstr() == binary, "HEX layout mismatch")
    require(len(binary) % 4 == 0, "unaligned DFU image")
    with zipfile.ZipFile(out / "led-check-dfu.zip") as package:
        require(sorted(package.namelist()) == ["blink.bin", "blink.dat", "manifest.json"],
                "unexpected package member")
        manifest = json.loads(package.read("manifest.json"))["manifest"]
        require(set(manifest) == {"application", "dfu_version"} and manifest["dfu_version"] == 0.5,
                "expected legacy application DFU")
        app = manifest["application"]
        crc = binascii.crc_hqx(binary, 0xffff)
        require(app["bin_file"] == "blink.bin" and app["dat_file"] == "blink.dat" and
                app["init_packet_data"]["softdevice_req"] == [0x0123] and
                app["init_packet_data"]["firmware_crc16"] == crc, "manifest mismatch")
        require(package.read("blink.bin") == binary, "DFU image differs")
        require(package.read("blink.dat") ==
                struct.pack("<HHIHHH", 0x52, 0xffff, 0xffffffff, 1, 0x0123, crc),
                "unexpected target or checksum")
    print(f"PASS: application only, SD 0x0123, {len(binary)} bytes, CRC {crc:#06x}")


if __name__ == "__main__":
    out = Path(sys.argv[1])
    binary = (out/"blink.bin").read_bytes()
    simulate(binary, unpack((out/"blink-s140v7.uf2").read_bytes(), binary))
    if "--dfu" in sys.argv[2:]:
        check_dfu(out, binary)
