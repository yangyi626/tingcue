"""Run one short, level-only check on an already flashed USB test device."""
import sys
import time
import serial
from serial.tools.list_ports import comports

def run(location,timeout=15):
    end=time.monotonic()+timeout
    while time.monotonic()<end:
        ports=[p for p in comports() if (p.vid,p.pid,p.location)==(0xcafe,0x4001,location)]
        if len(ports)==1:
            p=ports[0]
            if (p.product,p.serial_number)!=("TingCue Mic Check","TCMIC01"):
                raise RuntimeError("unexpected USB identity")
            break
        time.sleep(.15)
    else:
        raise TimeoutError("test USB serial not present")
    print("Mic Check USB ready",flush=True)
    with serial.Serial(p.device,115200,timeout=.5,write_timeout=1,exclusive=True) as port:
        time.sleep(.35)
        port.write(b'TC_MIC_ONCE\n')
        end=time.monotonic()+10
        rows=[]
        while time.monotonic()<end:
            data=port.readline(96)
            if not data: continue
            fields=data.decode("ascii").strip().split()
            if (not fields or fields[0] not in ("START","LEVEL","OK","ERROR","OFF") or
                    not all(x.isdecimal() for x in fields[1:])):
                raise ValueError("unexpected response")
            print(*fields,flush=True)
            rows.append(fields)
            if fields[0]=="OFF":break
        if len(rows)!=9 or rows[0]!=["START"] or rows[-1]!=["OFF"] or rows[1][:2]!=["OK","620"]:
            raise RuntimeError("incomplete capture")
        if not (6100<=int(rows[1][2])<=6300):raise RuntimeError("frame rate")
        for i,row in enumerate(rows[2:8],1):
            if len(row)!=6 or row[:2]!=["LEVEL",str(i)] or int(row[5])==0:
                raise RuntimeError("missing or constant signal")
if __name__=="__main__":
    run(sys.argv[1])
