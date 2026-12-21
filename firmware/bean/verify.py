"""Run the packaged ARM codec with synthetic data. No radio, mic, or real pairing code."""

import struct
import sys
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from unicorn import UC_ARCH_ARM, UC_MODE_MCLASS, UC_MODE_THUMB, Uc
from unicorn.arm_const import UC_ARM_REG_LR, UC_ARM_REG_R0, UC_ARM_REG_SP

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "mic-check"))
from check import BASE, RAM, verify

KEY = bytes(16)
SIGNAL = [
    0,
    3135,
    5793,
    7568,
    8192,
    7568,
    5793,
    3135,
    0,
    -3135,
    -5793,
    -7568,
    -8192,
    -7568,
    -5793,
    -3135,
] * 20


class Board:
    def __init__(self, path, hello):
        image, self.symbols = verify(Path(path), "bean")
        self.hello = hello
        self.cpu = u = Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS)
        u.mem_map(BASE, 32768)
        u.mem_write(BASE, image)
        u.mem_map(RAM, 65536)
        s = self.symbols
        u.mem_write(
            s["data_begin"],
            bytes(u.mem_read(s["data_rom"], s["data_end"] - s["data_begin"])),
        )
        self.buf = max(RAM + 32768, (s["bss_end"] + 15) & ~15)
        assert self.buf + 2048 <= RAM + 65536 - 8192
        u.mem_write(self.buf, KEY + hello)
        u.mem_write(self.buf + 256, struct.pack("<320h", *SIGNAL))

    def call(self, name, *args):
        u = self.cpu
        u.reg_write(UC_ARM_REG_SP, RAM + 65536)
        u.reg_write(UC_ARM_REG_LR, BASE | 1)
        for i, value in enumerate(args):
            u.reg_write(UC_ARM_REG_R0 + i, value)
        u.emu_start(self.symbols[name] | 1, BASE, count=2000000)
        return u.reg_read(UC_ARM_REG_R0)

    def auth(self, request):
        self.cpu.mem_write(self.buf + 64, request)
        return self.call("authorize", self.buf, self.buf + 16, self.buf + 64)

    def packet(self, i):
        assert self.call("encode", self.buf + 256, i, self.buf + 1024)
        return bytes(self.cpu.mem_read(self.buf + 1024, 184))


if __name__ == "__main__":
    for path in sys.argv[1:]:
        hello = bytes(range(12)) + bytes([1, int(path.endswith("1"))])
        b = Board(path, hello)
        nonce = bytes([128]) + bytes(11)
        aes = AESGCM(KEY)
        proof = nonce + aes.encrypt(nonce, b"", hello) + hello[-1:]
        assert not b.auth(proof[:14] + bytes([proof[14] ^ 1]) + proof[15:])
        b.call("forget")
        assert not b.auth(proof[:-1] + bytes([proof[-1] ^ 1]))
        b.call("forget")
        assert b.auth(proof)
        for i in range(301):
            packet = b.packet(i)
            assert packet[:4] == struct.pack("<I", i)
            iv = hello[:8] + struct.pack(
                "<I", i ^ int.from_bytes(hello[8:12], "little")
            )
            raw = aes.decrypt(iv, packet[4:], hello)
            assert len(raw) == 164 and raw[3] == 1 and raw[2] <= 88
        print("PASS ARM challenge, rejection and 301 authenticated frames")
