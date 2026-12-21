"""Check application-only package and exercise ARM logic with mocked USB and PDM."""
from pathlib import Path
from zipfile import ZipFile
import binascii, json, struct, sys

from elftools.elf.elffile import ELFFile
from intelhex import IntelHex
from unicorn import Uc, UC_ARCH_ARM, UC_MODE_MCLASS, UC_MODE_THUMB, UC_HOOK_CODE, UC_HOOK_MEM_WRITE
from unicorn.arm_const import UC_ARM_REG_SP, UC_ARM_REG_LR, UC_ARM_REG_PC, UC_ARM_REG_R0, UC_ARM_REG_R1

BASE, RAM, PDM = 0x27000, 0x20010000, 0x4001d000
def require(ok, reason):
    if not ok:
        raise ValueError(reason)

def verify(out, name="mic"):
    image=(out/f"{name}.bin").read_bytes()
    require(256<len(image)<=32768 and len(image)%4==0, "size")
    hexfile=IntelHex(str(out/f"{name}.hex"))
    require(hexfile.segments()==[(BASE,BASE+len(image))] and hexfile.tobinstr()==image,"HEX")
    with (out/f"{name}.elf").open("rb") as file:
        elf=ELFFile(file)
        symbols={s.name:s.entry.st_value for s in elf.get_section_by_name(".symtab").iter_symbols()}
        pos=0
        for s in elf.iter_segments():
            if s["p_type"]!="PT_LOAD": continue
            require(s["p_paddr"]==BASE+pos and s.data()==image[pos:pos+s["p_filesz"]],"ELF")
            pos+=s["p_filesz"]
        require(pos==len(image),"load size")
    stack,*vectors=struct.unpack_from("<64I",image)
    require(stack==RAM+65536 and all(BASE+256<=v<BASE+len(image) and v&1 for v in vectors),"vectors")
    with ZipFile(out/f"{name}.zip") as z:
        require(sorted(z.namelist())==sorted(["manifest.json",f"{name}.bin",f"{name}.dat"]),"package")
        manifest=json.loads(z.read("manifest.json"))["manifest"]
        require(set(manifest)=={"application","dfu_version"} and manifest["dfu_version"]==0.5,"DFU")
        app=manifest["application"]
        require(app["bin_file"]==f"{name}.bin" and app["dat_file"]==f"{name}.dat" and
                app["init_packet_data"]["softdevice_req"]==[0x123],"profile")
        require(z.read(f"{name}.bin")==image,"payload")
        require(z.read(f"{name}.dat")==struct.pack("<HHIHHH",82,65535,0xffffffff,1,0x123,
                binascii.crc_hqx(image,65535)),"SD ID or CRC")
    print("Application only:",len(image),"bytes",hex(BASE),hex(BASE+len(image)-1))
    return image,symbols

def simulate(image,symbols,scenario):
    cpu=Uc(UC_ARCH_ARM,UC_MODE_THUMB|UC_MODE_MCLASS)
    for address,size in [(BASE,32768),(RAM,65536),(0x40000000,4096),(0x50000000,4096),
                         (PDM,4096),(0xe000e000,4096),(0x40027000,4096)]:
        cpu.mem_map(address,size)
    cpu.mem_write(BASE,image)
    cpu.reg_write(UC_ARM_REG_SP,RAM+65536)
    command=bytearray(b"TC_MIC_ONCE\n" if scenario!="idle" else b"WRONG\n")
    frames=now=active=0
    seen=[]
    output=[]
    def put(a,v): cpu.mem_write(a,struct.pack("<I",v))
    def get(a): return struct.unpack("<I",cpu.mem_read(a,4))[0]
    def hook(cpu,addr,size,name):
        nonlocal now,active,frames
        val=0
        if name=="tud_task_ext":
            now += 1 if command else 10 if scenario!="idle" else 1000
            put(symbols["ms"],now)
            if get(PDM+0x500) and get(PDM):
                if get(PDM+4):
                    put(PDM+0x104,1)
                elif scenario!="timeout":
                    if active:
                        amp=50 if frames<320 else 500
                        cpu.mem_write(active,struct.pack("<hh",amp,-amp)*80)
                        put(PDM+0x108,1)
                        frames+=1
                    active=get(PDM+0x560)
                    require(active in [symbols["pcm"],symbols["pcm"]+320] and get(PDM+0x564)==160,"DMA")
                    put(PDM+0x100,1)
        elif name=="tud_cdc_n_connected": val=int(scenario!="disconnect" or frames<5)
        elif name=="tud_cdc_n_available": val=len(command)
        elif name=="tud_cdc_n_read":
            cpu.mem_write(cpu.reg_read(UC_ARM_REG_R1),bytes([command.pop(0)]))
            val=1
        elif name=="send":
            output.append(bytes(cpu.mem_read(cpu.reg_read(UC_ARM_REG_R0),48)).split(b"\0")[0])
        cpu.reg_write(UC_ARM_REG_R0,val)
        cpu.reg_write(UC_ARM_REG_PC,cpu.reg_read(UC_ARM_REG_LR))
    for name in ["usb_start","tud_task_ext","tud_cdc_n_connected","tud_cdc_n_available","tud_cdc_n_read","send"]:
        start=symbols[name]&~1
        cpu.hook_add(UC_HOOK_CODE,hook,name,start,start)
    def write(cpu,access,a,size,v,data):
        if RAM<=a and a+size<=RAM+65536: return
        if 0x50000000<=a<0x50001000:
            allowed={0x508:0x40000040,0x50c:0x40000040,0x518:0x40000040,0x740:0,
                     0x808:0x400,0x80c:0x401,0x818:1,0xa28:0x303}
            require((a&4095) in allowed and not (v&~allowed[a&4095]),f"GPIO {a:x} {v:x}")
        else:
            require(PDM<=a<=PDM+0x564 or 0xe000e000<=a<0xe000f000 or
                    a in [0x4000051c,0x40027504],f"peripheral {a:x}")
        seen.append((a,v))
        if a==0xe000ed0c: cpu.emu_stop()
    cpu.hook_add(UC_HOOK_MEM_WRITE,write)
    cpu.emu_start(get(BASE+4),BASE+len(image),count=8000000)
    report=b"".join(output)
    require((0x4000051c,0x57) in seen and seen[-1][0]==0xe000ed0c,"return")
    require(get(PDM+0x500)==0 and not any(cpu.mem_read(symbols["pcm"],640)),"cleanup")
    if scenario=="idle": require((PDM,1) not in seen and (0x50000808,1024) not in seen,"idle start")
    else:
        require((PDM,1) in seen and (PDM+4,1) in seen and (0x5000080c,1025) in seen,"stop")
        if scenario=="normal":
            require(b"OK 620 " in report and b"LEVEL 1 50 50 0 100" in report and
                    b"LEVEL 6 500 500 0 100" in report,repr(report))
        else: require(b"ERROR" in report and frames<10,"error")
    print("PASS",scenario,frames,"mock frames")
if __name__=="__main__":
    image,syms=verify(Path(sys.argv[1]))
    for case in ("idle","timeout","disconnect","normal"):
        simulate(image,syms,case)
