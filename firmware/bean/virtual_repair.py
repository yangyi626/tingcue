"""Netsim only. Exercise the compiled ARM RAM window using numbered synthetic frames."""
import asyncio
import struct
import sys
import time

from bumble import hci
from bumble.device import Device
from bumble.gatt import Characteristic as Char, CharacteristicValue, Service
from bumble.transport import open_transport
from verify_repair import RepairBoard


async def main():
    async with await open_transport("android-netsim") as transport:
        device = Device.with_hci("TingCue", hci.Address("F3:CE:BA:12:34:56"),
                                 transport.source, transport.sink)
        device.gatt_server.max_mtu = 247
        board = RepairBoard(sys.argv[1])
        origin = time.monotonic()
        now = lambda: int((time.monotonic() - origin) * 1000)
        connection = None
        stopped = False
        started = asyncio.Event()

        def write(conn, value):
            nonlocal connection, stopped
            op = board.command(bytes(value), now())
            assert op, "unexpected control request"
            if op in (1, 2):
                connection = conn
                started.set()
                print("NEW" if op == 1 else "RESUMED", now())
            if op == 4:
                stopped = True
            if op == 5:
                board.call("repair_clear")

        def uuid(n):
            return f"C340000{n}-D137-45AF-98D7-54FA16D21A65"

        ctl = Char(uuid(4), Char.Properties.READ | Char.Properties.WRITE,
                   Char.Permissions.READABLE | Char.Permissions.WRITEABLE,
                   CharacteristicValue(read=lambda conn: board.hello, write=write))
        audio = Char(uuid(3), Char.Properties.NOTIFY, Char.Permissions(0), b"")
        device.add_service(Service(uuid(1), [ctl, audio]))
        await device.power_on()
        adv = bytes.fromhex("0201061107651ad216fa54d798af4537d1010040c30809") + b"TingCue"
        await device.start_advertising(advertising_data=adv)
        print("READY")
        await asyncio.wait_for(started.wait(), 30)
        tick = time.monotonic()
        seq = 0
        for i in range(2500):
            if board.call("repair_expired", now()):
                raise RuntimeError("lease expired")
            if not i % 2 and not stopped:
                board.cpu.mem_write(board.buf + 256, struct.pack("<h", seq))
                board.sample(now=now())
                seq += 1
            if seq == 104 and connection:
                await connection.disconnect()
                connection = None
                board.call("repair_detach")
                board.connect()
                await device.start_advertising(advertising_data=adv)
                print("HOLD", now())
            if connection:
                packet = board.packet()
                if packet and i != 66:
                    await device.notify_subscribers(audio, packet)
                    if i == 78:
                        await device.notify_subscribers(audio, packet)
                if stopped and not packet:
                    await asyncio.sleep(0.5)
                    print("STOP", now())
                    return
            await asyncio.sleep(max(0, tick + (i + 1)*0.01 - time.monotonic()))
        raise RuntimeError("test did not stop")


if __name__ == "__main__":
    asyncio.run(main())
