# SPDX-License-Identifier: AGPL-3.0-only
"""Real-time numbered test signals over a dedicated local Android netsim transport.

Use with BeanRadioTest. Drop complete notifications during a gap. A short preview
keeps the link alive but cannot replace a missing full frame. A separate outage
trial stops the control channel too. No external adapter or pairing material.
"""
import argparse
import asyncio
import os
import struct
import time

from bumble import hci
from bumble.device import Device
from bumble.gatt import Characteristic as Char, CharacteristicValue, Service
from bumble.transport import open_transport
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from verify import KEY
from verify_repair import RepairBoard


def uuid(n):
    return f"C340000{n}-D137-45AF-98D7-54FA16D21A65"


async def run(args):
    scenario = args.scenario
    gap = int(scenario[4:]) if scenario.startswith("gap-") else 0
    frames = 51 + gap
    if scenario.startswith("stop-"):
        frames = int(scenario[5:])
    elif scenario == "reconnect":
        frames = 300
    elif scenario == "legacy":
        frames = 100
    elif scenario in ("wrong", "expired", "power"):
        frames = 50
    board = RepairBoard(args.image)
    if scenario == "legacy":
        board.connect(capability=1)
    aes = AESGCM(KEY)
    origin = time.monotonic()

    def now():
        return int((time.monotonic() - origin) * 1000)

    started = asyncio.Event()
    stopped = False
    rejected = asyncio.Event()
    token = None
    connection = None
    detached_at = None
    resumed = asyncio.Event()
    previous_ack = 0
    sent = 0
    failure = None

    def write(conn, value):
        nonlocal stopped, connection, token, previous_ack, failure
        try:
            command = bytes(value)
            op, stream, _, word = struct.unpack(
                "<B16sII", aes.decrypt(command[:12], command[12:], board.hello)
            )
            cursor = word & 0x1fffff
            lag = word >> 21
            ack = cursor + 1 - lag if lag else 0
            ok = board.command(command, now())
            print(now(), "cmd", op, "cursor", cursor, "ACK", ack, "accepted", ok)
            assert cursor <= sent
            assert previous_ack <= ack <= min(cursor, 50 if gap >= 200 else sent)
            assert ack % 25 == 0
            previous_ack = ack
            if op == 2 and scenario in ("power", "expired"):
                assert ok == 0
                rejected.set()
                return
            assert ok == op
            if op == 1:
                assert token is None
                token = stream
                connection = conn
                started.set()
            else:
                assert token == stream
            if op == 2:
                assert scenario == "reconnect" and detached_at is not None
                assert 0 < now() - detached_at < 4000
                connection = conn
                print("RESUME elapsedMs", now() - detached_at, "next", sent)
                resumed.set()
            if op == 4:
                stopped = True
        except Exception as exc:
            failure = exc
            raise

    async with await open_transport(f"android-netsim:127.0.0.1:{args.port}") as transport:
        device = Device.with_hci("TingCue", hci.Address("F3:CE:BA:12:34:56"),
                                 transport.source, transport.sink)
        device.gatt_server.max_mtu = 247
        ctl = Char(uuid(4), Char.Properties.READ | Char.Properties.WRITE,
                   Char.Permissions.READABLE | Char.Permissions.WRITEABLE,
                   CharacteristicValue(read=lambda conn: board.hello, write=write))
        audio = Char(uuid(3), Char.Properties.NOTIFY, Char.Permissions(0), b"")
        device.add_service(Service(uuid(1), [ctl, audio]))
        await device.power_on()
        adv = bytes.fromhex("0201061107651ad216fa54d798af4537d1010040c30809") + b"TingCue"
        await device.start_advertising(advertising_data=adv)
        print("READY", scenario)
        await asyncio.wait_for(started.wait(), 30)
        start = time.monotonic()
        dropped = 0

        async def output(suppress=False, live=False):
            nonlocal dropped
            while (packet := board.packet()) is not None:
                iv = board.hello[:8] + bytes(a ^ b for a, b in zip(packet, board.hello[8:12]))
                plain = aes.decrypt(iv, packet[4:], board.hello + token)
                kind, seq = struct.unpack_from("<BI", plain)
                if suppress and kind in (1, 2):
                    dropped += kind == 1
                    continue
                if kind in (1, 2):
                    assert struct.unpack_from("<h", plain, 5)[0] == seq
                await device.notify_subscribers(audio, packet)
                if kind == 1 and seq == 10:
                    await device.notify_subscribers(audio, packet)
                if live:
                    # Bound replay work between successive real-time samples.
                    return False
                if kind == 2:
                    await asyncio.sleep(0.004)
                if kind == 3:
                    assert seq == frames
                    print("END", seq, "dropped", dropped, "ACK", previous_ack)
                    return True
            return False

        for seq in range(frames):
            assert not stopped and not board.call("repair_expired", now())
            board.cpu.mem_write(board.buf + 256, struct.pack("<h", seq))
            lose = 50 <= seq < 50 + gap
            # Lease refreshes and intermediate previews still use actual GATT.
            if lose:
                await asyncio.sleep(max(0, start + seq * 0.020 + 0.010 - time.monotonic()))
                board.sample(160, now())
                await output(True)
            await asyncio.sleep(max(0, start + (seq + 1) * 0.020 - time.monotonic()))
            board.sample(160 if lose else 320, now())
            sent += 1
            if scenario == "reconnect":
                await output(live=True)
                if seq == 49:
                    await asyncio.sleep(0.012)
                    detached_at = now()
                    await connection.disconnect()
                    board.call("repair_detach")
                    board.connect()
                    await device.start_advertising(advertising_data=adv)
                    print("DETACHED", detached_at)
                elif resumed.is_set():
                    await asyncio.sleep(0.008)
                    await output(live=True)
            else:
                await output(lose)
        if scenario == "reconnect":
            assert resumed.is_set()
        print("source frames", sent, "elapsedMs", round((time.monotonic() - start) * 1000))
        assert dropped == gap
        if scenario == "wrong":
            # An unrelated session's valid notification must never extend this archive.
            other = RepairBoard(args.image)
            nonce = bytes([128]) + os.urandom(11)
            raw = struct.pack("<B16sII", 1, os.urandom(16), 0, 0)
            assert other.command(nonce + aes.encrypt(nonce, raw, other.hello), 0) == 1
            other.sample()
            await device.notify_subscribers(audio, other.packet())
            print("FOREIGN")
            await asyncio.sleep(0.5)
        elif scenario in ("power", "expired"):
            await asyncio.sleep(0.10)
            await connection.disconnect()
            board.call("repair_detach")
            if scenario == "power":
                board = RepairBoard(args.image)
            else:
                while not board.call("repair_expired", now()):
                    await asyncio.sleep(0.020)
                    board.sample(now=now())
                print("EXPIRED", now())
                board.connect()
            await device.start_advertising(advertising_data=adv)
            await asyncio.wait_for(rejected.wait(), 12)
            assert not board.packet()
            print("RESUME REJECTED")
            await asyncio.sleep(0.4)
        else:
            until = time.monotonic() + 8
            while time.monotonic() < until:
                if await output():
                    await asyncio.sleep(0.4)
                    break
                await asyncio.sleep(0.005)
            else:
                raise RuntimeError("Missing STOP or END")
            assert stopped
            if scenario != "legacy":
                assert previous_ack > 0
        if failure is not None:
            raise failure
        print("PASS", scenario)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("image")
    parser.add_argument("port", type=int)
    parser.add_argument("scenario", choices=[
        *(f"gap-{n}" for n in (0, 1, 50, 100, 199, 200, 201, 750)),
        "stop-1495", "stop-1500", "stop-1505", "wrong", "power", "expired", "legacy", "reconnect",
    ])
    asyncio.run(run(parser.parse_args()))
