"""Local Android emulator only. Serve ARM-encoded synthetic packets over netsim."""

import asyncio
import os
import sys
import time

from bumble import hci
from bumble.device import Device
from bumble.gatt import Characteristic as Char
from bumble.gatt import CharacteristicValue, Service
from bumble.transport import open_transport
from verify import Board


async def main():
    # Long runs use the same fault pattern and wall clock as the 6 s smoke test.
    seconds = 60 if "--minute" in sys.argv else 6
    if "--seconds" in sys.argv:
        seconds = int(sys.argv[sys.argv.index("--seconds") + 1])
    if not 6 <= seconds <= 28800:
        raise ValueError("expected 6 to 28800 seconds")
    async with await open_transport("android-netsim") as transport:
        device = Device.with_hci(
            "TingCue",
            hci.Address("F3:CE:BA:12:34:56"),
            transport.source,
            transport.sink,
        )
        device.gatt_server.max_mtu = 247
        hello = bytes(1) + os.urandom(11) + bytes([1, 1])
        arm = Board(sys.argv[1], hello)
        start = asyncio.get_running_loop().create_future()

        def request(connection, data):
            assert len(data) == 29
            arm.cpu.mem_write(arm.buf + 16, hello[:13] + bytes(data[-1:]))
            assert arm.auth(bytes(data))
            print("START verified, mode", data[-1], "MTU", connection.att_mtu)
            start.set_result(connection)

        def uuid(n):
            return f"C340000{n}-D137-45AF-98D7-54FA16D21A65"

        control = Char(
            uuid(2),
            Char.Properties.READ | Char.Properties.WRITE,
            Char.Permissions.READABLE | Char.Permissions.WRITEABLE,
            CharacteristicValue(read=lambda conn: hello, write=request),
        )
        audio = Char(uuid(3), Char.Properties.NOTIFY, Char.Permissions(0), b"")
        device.add_service(Service(uuid(1), [control, audio]))
        await device.power_on()
        await device.start_advertising(
            advertising_data=bytes.fromhex(
                "0201061107651ad216fa54d798af4537d1010040c30809"
            )
            + b"TingCue"
        )
        print("Virtual Bean ready")
        connection = await asyncio.wait_for(start, 120)
        await asyncio.sleep(0.2)
        t = time.monotonic()
        slots = seconds * 50 + 2
        for i in range(slots):
            if connection.handle not in device.connections:
                return
            p = arm.packet(i)
            if i != 101 or "--clean" in sys.argv:
                await device.notify_subscribers(audio, p)
            if i == 131 and "--clean" not in sys.argv:
                await device.notify_subscribers(audio, p)
            await asyncio.sleep(max(0, t + (i + 1) * 0.02 - time.monotonic()))
        print(slots, "slots delivered, fault injection", "--clean" not in sys.argv)
        await asyncio.sleep(0.25)
        if connection.handle in device.connections:
            await connection.disconnect()
        await asyncio.sleep(0.3)


if __name__ == "__main__":
    asyncio.run(main())
