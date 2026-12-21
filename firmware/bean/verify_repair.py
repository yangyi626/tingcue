"""Run compiled repair core on Unicorn with test-only synthetic PCM and credentials."""
import os
import struct
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from verify import Board, KEY


class RepairBoard(Board):
    def __init__(self, path):
        super().__init__(path, bytes(14))
        self.connect()

    def connect(self):
        self.hello = bytes(1) + os.urandom(11) + b"\x02\x01"
        self.cpu.mem_write(self.buf + 16, self.hello)
        assert self.call("repair_open", self.buf, self.buf + 16)

    def command(self, data, now):
        assert len(data) == 53
        self.cpu.mem_write(self.buf + 64, data)
        return self.call("repair_command", self.buf + 64, now)

    def sample(self):
        self.call("repair_sample", self.buf + 256)

    def packet(self):
        if self.call("repair_output", self.buf + 1024):
            return bytes(self.cpu.mem_read(self.buf + 1024, 189))


def verify(path):
    board = RepairBoard(path)
    aes = AESGCM(KEY)
    token = os.urandom(16)

    def command(op, counter, cursor, stream=token):
        nonce = bytes([128]) + os.urandom(11)
        return nonce + aes.encrypt(nonce, struct.pack("<B16sII", op, stream, counter, cursor), board.hello)

    def read(kind, seq):
        data = board.packet()
        iv = board.hello[:8] + bytes(a ^ b for a, b in zip(data, board.hello[8:12]))
        raw = aes.decrypt(iv, data[4:], board.hello + token)
        assert struct.unpack_from("<BI", raw) == (kind, seq)
        if kind != 3:
            assert raw[8] == 1
        return raw[5:]

    first = command(1, 0, 0)
    assert board.command(first, 0) == 1
    assert board.command(first, 1) == 0
    assert not board.call("repair_expired", 3899)
    assert board.call("repair_expired", 3900)
    assert board.command(command(3, 1, 0), 500) == 3
    board.sample()
    block = read(1, 0)
    assert board.command(command(3, 2, 0), 550) == 3
    assert read(2, 0) == block
    board.call("repair_detach")
    for _ in range(90):
        board.sample()
    assert board.packet() is None
    board.connect()
    assert board.command(command(2, 0, 1, bytes(16)), 2300) == 0
    assert board.command(command(2, 0, 1), 2350) == 2
    board.sample()
    read(1, 91)
    for i in range(1,91):
        read(2,i)
    assert board.packet() is None
    for i in range(200):
        if i % 50 == 0:
            assert board.command(command(3, 1+i//50, 92+i), 2400 + 20*i) == 3
        board.sample()
        read(1, 92+i)
    assert board.command(command(4,5,0),6400) == 4
    board.sample()
    for i in range(92,292):
        read(2,i)
    read(3,292)
    assert board.packet() is None
    assert board.command(command(3,6,292),6500) == 0
    assert board.command(command(5,6,292),6510) == 5
    board.call("repair_clear")
    assert not board.call("repair_active")
    board.connect()
    assert board.command(command(2,0,0),7000) == 0
    assert board.command(command(1,0,0),7000) == 1
    assert not board.command(command(3,1,0),10900)
    print("PASS ARM: lease, stream isolation, resume, priority, wrap, stop, purge")


if __name__ == "__main__":
    verify(sys.argv[1])
