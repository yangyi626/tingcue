"""Run compiled repair core on Unicorn with test-only synthetic PCM and credentials."""
import os
import struct
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from verify import Board, KEY, RAM, verify_stream


class RepairBoard(Board):
    def __init__(self, path):
        super().__init__(path, bytes(14))
        self.connect()

    def connect(self, capability=3):
        self.hello = bytes(1) + os.urandom(11) + bytes([2, capability])
        self.cpu.mem_write(self.buf + 16, self.hello)
        assert self.call("repair_open", self.buf, self.buf + 16)

    def command(self, data, now):
        assert len(data) == 53
        self.cpu.mem_write(self.buf + 64, data)
        return self.call("repair_command", self.buf + 64, now)

    def sample(self, count=320, now=0):
        self.call("repair_sample", self.buf + 256, count, now)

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

    board.sample()
    assert board.packet() is None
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
    # A retry uses a fresh transport counter and must not extend the drain deadline.
    assert board.command(command(4,6,292),6510) == 4
    read(3,292)
    assert board.call("repair_expired", 9400)
    assert board.command(command(5,7,292),6520) == 5
    assert not board.call("repair_active")
    board.call("repair_clear")
    assert not board.call("repair_active")
    board.connect()
    assert board.command(command(2,0,0),7000) == 0
    assert board.command(command(1,0,0),7000) == 1
    assert not board.command(command(3,1,0),10900)
    board.sample(now=10900)
    assert board.packet() is None
    print("PASS ARM: lease, stream isolation, resume, priority, wrap, stop, purge")

    def start():
        board.call("repair_clear")
        board.connect()
        assert board.command(command(1, 0, 0), 0) == 1

    board.call("repair_clear")
    board.connect(capability=1)
    assert board.command(command(1, 0, 0), 0) == 1
    board.sample(now=20)
    read(1, 0)
    assert board.command(command(4, 1, 0), 30) == 4
    read(2, 0)
    read(3, 1)
    print("PASS ARM: legacy V2 control and original full-frame layout")

    for valid in (1, 159, 160, 319):
        start()
        board.sample(valid, 10)
        prefix = read(4, valid << 21)
        assert board.packet() is None
        assert board.command(command(4, 1, 0), 15) == 4
        board.sample(now=16)
        assert read(2, valid << 21) == prefix
        assert struct.unpack_from("<I", read(3, 1))[0] == valid
        assert not board.packet()
    start()
    board.sample(160, 10)
    prefix = read(4, 160 << 21)
    board.sample(160, 20)
    assert read(1, 0)[:83] == prefix[:83]
    board.sample(now=40)
    read(1, 1)
    # A read cursor alone, even at the live edge, must leave both frames replayable.
    assert board.command(command(3, 1, 2), 45) == 3
    assert not board.packet()
    assert board.command(command(3, 2, 0), 47) == 3
    read(2, 0)
    read(2, 1)
    assert not board.command(command(3, 3, (4 << 21) | 2), 50)
    assert board.command(command(3, 3, (1 << 21) | 1), 60) == 3
    read(2, 1)
    # An older range request cannot roll a durable ACK back.
    assert board.command(command(3, 4, 0), 70) == 3
    read(2, 1)
    assert not board.packet()
    # Power loss starts with fresh RAM. RESUME never acts as START.
    board = RepairBoard(path)
    assert not board.command(command(2, 0, 0), 100)
    board.sample(now=120)
    assert not board.packet()
    print("PASS ARM: 4 partial tails, full replacement, durable ACK, power cycle")

    for gap in (0, 1, 50, 100, 199, 200, 201, 750):
        start()
        for i in range(gap + 1):
            if i and i % 25 == 0:
                assert board.command(command(3, i // 25, 0), i * 20) == 3
            board.cpu.mem_write(board.buf + 256, struct.pack("<h", i))
            board.sample(now=i * 20)
        assert struct.unpack_from("<h", read(1, gap))[0] == gap
        assert board.command(command(4, gap // 25 + 1, 0), gap * 20 + 5) == 4
        for i in range(max(0, gap - 199), gap + 1):
            assert struct.unpack_from("<h", read(2, i))[0] == i
        assert struct.unpack_from("<I", read(3, gap + 1))[0] == 320
        assert not board.packet()
        start()
        board.call("repair_detach")
        for i in range(gap):
            accepted = board.call("repair_sample", board.buf + 256, 320, (i + 1) * 20)
            assert bool(accepted) == ((i + 1) * 20 < 3900)
        board.connect()
        result = board.command(command(2, 0, 0), gap * 20)
        if gap >= 195:
            assert result == 0 and board.call("repair_expired", gap * 20)
            assert board.packet() is None
        else:
            assert result == 2
            for i in range(gap):
                read(2, i)
            assert not board.packet()
        print(f"ARM gap={gap} replay=[{max(0, gap-199)},{gap+1}) "
              f"unavailable={max(0, gap-199)} detachedMs={gap*20} "
              f"resume={bool(result)} detachedSamples={min(194, gap)*320}")
    print("PASS ARM: 8 notification loss + 8 disconnect windows (3900 ms cutoff)")

    for frames in (1495, 1500, 1505):
        start()
        for i in range(frames):
            if i and i % 25 == 0:
                assert board.command(command(3, i // 25, i), i * 20) == 3
            board.sample(160, i * 20 + 10)
            board.sample(160, i * 20 + 20)
            read(1, i)
        # Only the preceding checkpoint was synced. The newer cursor is a range request.
        ack = ((frames - 1) // 25) * 25
        cursor = frames | ((frames - ack + 1) << 21)
        counter = (frames - 1) // 25 + 1
        assert board.command(command(4, counter, cursor), frames * 20) == 4
        assert struct.unpack_from("<I", read(3, frames))[0] == 320
        assert not board.packet()
        # A STOP retry from zero still replays exactly the unacknowledged suffix.
        assert board.command(command(4, counter + 1, 0), frames * 20 + 5) == 4
        for seq in range(ack, frames):
            read(2, seq)
        print(f"ARM stopMs={frames*20} samples={frames*320} ACK={ack} retry=[{ack},{frames})")
        assert struct.unpack_from("<I", read(3, frames))[0] == 320
        assert not board.packet()
    used = board.symbols["bss_end"] - RAM
    print("PASS ARM: 29.9/30.0/30.1 s; static", used, "remaining incl stack", 65536 - used)


if __name__ == "__main__":
    verify_stream(sys.argv[1], False)
    verify_stream(sys.argv[1], True)
    verify(sys.argv[1])
