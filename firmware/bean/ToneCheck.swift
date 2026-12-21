// SPDX-License-Identifier: AGPL-3.0-only
// macOS bench receiver. Never requests mode 1. Write timing and counts only.
import Foundation
import CoreBluetooth
import CryptoKit

let work = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".cache/tingcue-xiao/ble-tools")
let output = work.appendingPathComponent("tone-result.log")
FileManager.default.createFile(atPath: output.path, contents: nil)
let logFile = try FileHandle(forWritingTo: output)
func report(_ text: String) {
    logFile.write(Data((text + "\n").utf8))
}
let raw = try String(contentsOf: work.appendingPathComponent("pairing.txt"), encoding: .utf8)
    .trimmingCharacters(in: .whitespacesAndNewlines)
guard raw.count == 32 else { exit(1) }
let key = SymmetricKey(data: Data(stride(from: 0, to: 32, by: 2).map { i in
    UInt8(raw.dropFirst(i).prefix(2), radix: 16)!
}))
func uuid(_ n:Int) -> CBUUID {
    CBUUID(string:"C340000\(n)-D137-45AF-98D7-54FA16D21A65")
}
final class Receiver: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    var central: CBCentralManager!
    var peer: CBPeripheral?
    var control: CBCharacteristic?
    var audio: CBCharacteristic?
    var hello = Data()
    var head = Data()
    var first: Double = 0, last: Double = 0
    var intervals = [Double]()
    var count = 0, lost = 0, reordered = 0, bad = 0, fragments = 0
    var expected = 0, matching = 0, samples = 0
    var finished = false
    let steps = [7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,
        73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,
        449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,
        2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,
        7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,20350,22385,
        24623,27086,29794,32767]
    let changes = [-1,-1,-1,-1,2,4,6,8]
    let tone = [0,3135,5793,7568,8192,7568,5793,3135,0,-3135,-5793,-7568,-8192,-7568,-5793,-3135]
    func stop(_ reason: String) {
        if finished { return }
        finished = true
        if central.state == .poweredOn {
            central.stopScan()
            if let p = peer { central.cancelPeripheralConnection(p) }
        }
        intervals.sort()
        let p95 = intervals.isEmpty ? 0 : intervals[Int(Double(intervals.count)*0.95)]
        report("END \(reason) frames=\(count) missing=\(lost) duplicateOrLate=\(reordered) invalid=\(bad) fragments=\(fragments) matching=\(matching)/\(samples)")
        report(String(format:"elapsedMs=%.2f intervalP95Ms=%.2f maxMs=%.2f",last-first,p95,intervals.last ?? 0))
        DispatchQueue.main.asyncAfter(deadline:.now()+0.5) { exit(0) }
    }
    func start() {
        report("CoreBluetooth authorization=\(CBManager.authorization.rawValue)")
        central = CBCentralManager(delegate:self, queue:nil, options:[CBCentralManagerOptionShowPowerAlertKey:false])
        DispatchQueue.main.asyncAfter(deadline:.now()+240) { self.stop("timeout") }
    }
    func centralManagerDidUpdateState(_ central:CBCentralManager) {
        report("State=\(central.state.rawValue) authorization=\(CBManager.authorization.rawValue)")
        switch central.state {
        case .poweredOn:
            central.scanForPeripherals(withServices:[uuid(1)])
            report("Scanning for TingCue only")
        case .unauthorized,.unsupported: stop("Bluetooth unavailable")
        default: break
        }
    }
    func centralManager(_ central:CBCentralManager,didDiscover p:CBPeripheral,advertisementData:[String:Any],rssi RSSI:NSNumber) {
        guard peer == nil, advertisementData[CBAdvertisementDataLocalNameKey] as? String == "TingCue" else { return }
        report("Found TingCue RSSI=\(RSSI)")
        central.stopScan()
        peer=p
        p.delegate=self
        central.connect(p)
        DispatchQueue.main.asyncAfter(deadline:.now()+25) { self.stop("link timeout") }
    }
    func centralManager(_ central:CBCentralManager,didFailToConnect peripheral:CBPeripheral,error:Error?) {stop("connect failed")}
    func centralManager(_ central:CBCentralManager,didDisconnectPeripheral peripheral:CBPeripheral,error:Error?) {stop("disconnected")}
    func centralManager(_ central:CBCentralManager,didConnect p:CBPeripheral) {
        report("Connected ATT write payload=\(p.maximumWriteValueLength(for:.withoutResponse))")
        p.discoverServices([uuid(1)])
    }
    func peripheral(_ p:CBPeripheral,didDiscoverServices error:Error?) {
        guard let s = p.services?.first(where:{$0.uuid==uuid(1)}) else {stop("service unavailable"); return}
        p.discoverCharacteristics([uuid(2),uuid(3)],for:s)
    }
    func peripheral(_ p:CBPeripheral,didDiscoverCharacteristicsFor s:CBService,error:Error?) {
        control=s.characteristics?.first(where:{$0.uuid==uuid(2)})
        audio=s.characteristics?.first(where:{$0.uuid==uuid(3)})
        guard let c=control, audio != nil else {stop("missing characteristics"); return}
        p.readValue(for:c)
    }
    func peripheral(_ p:CBPeripheral,didUpdateNotificationStateFor c:CBCharacteristic,error:Error?) {
        guard !finished, c.isNotifying, c==audio, hello.count==14, hello[13]==0,let cmd=control else {stop("subscribe failed");return}
        do {
            var iv=Data(AES.GCM.Nonce())
            iv[0] |= 128
            let tag=try AES.GCM.seal(Data(),using:key,nonce:AES.GCM.Nonce(data:iv),authenticating:hello).tag
            report("Subscribed. Requesting tone mode 0")
            p.writeValue(iv+tag+Data([0]),for:cmd,type:.withResponse)
        } catch {stop("authorization failed")}
    }
    func peripheral(_ p:CBPeripheral,didWriteValueFor c:CBCharacteristic,error:Error?) {
        if error != nil {stop("write failed")} else {report("Write acknowledged")}
    }
    func peripheral(_ p:CBPeripheral,didUpdateValueFor c:CBCharacteristic,error:Error?) {
        guard !finished,let value=c.value,error==nil else {stop("read failed");return}
        if c==control {
            guard hello.isEmpty, value.count==14,value[0]<128,value[12]==1,value[13]==0,let ch=audio else {stop("not tone-only firmware");return}
            hello=value
            report("Tone-only firmware verified")
            p.setNotifyValue(true,for:ch)
        } else if c==audio {
            let now=ProcessInfo.processInfo.systemUptime*1000
            var frame=value
            if value.count==96 {head=value; fragments+=1; return}
            if value.count==88 && head.count==96 {frame=head+value;head=Data();fragments+=1}
            guard frame.count==184,hello.count==14 else {bad+=1;return}
            var iv=Data(hello.prefix(12))
            var seq=0
            for i in 0..<4 {iv[8+i] ^= frame[i];seq |= Int(frame[i]) << (8*i)}
            do {
                let box=try AES.GCM.SealedBox(nonce:AES.GCM.Nonce(data:iv),ciphertext:frame[4..<168],tag:frame.suffix(16))
                let bytes=Array(try AES.GCM.open(box,using:key,authenticating:hello))
                guard bytes.count==164,bytes[3]==1,bytes[2]<=88 else {bad+=1;return}
                if seq<expected {reordered+=1;return}
                lost+=seq-expected
                expected=seq+1
                var sample=Int(Int16(bitPattern:UInt16(bytes[0]) | UInt16(bytes[1])<<8))
                var index=Int(bytes[2])
                for i in 0..<320 {
                    if i>0 {
                        let v=(Int(bytes[4+(i-1)/2]) >> (4*((i-1)%2))) & 15
                        let step=steps[index]
                        var delta=step>>3
                        if v&4 != 0 {delta+=step}
                        if v&2 != 0 {delta+=step>>1}
                        if v&1 != 0 {delta+=step>>2}
                        sample=min(32767,max(-32768,sample+(v&8 == 0 ? delta : -delta)))
                        index=min(88,max(0,index+changes[v&7]))
                    }
                    if abs(sample-tone[i%16])<1500 {matching+=1}
                    samples+=1
                }
                if count==0 {first=now;report("First valid frame seq=\(seq)")} else {intervals.append(now-last)}
                last=now
                count+=1
                if count%100==0 {report("Frames \(count), missing \(lost), invalid \(bad)")}
                if seq>=499 {stop("complete")}
            } catch {bad+=1;if bad>=5 {stop("packet verification failed")}}
        }
    }
}
let receiver=Receiver()
receiver.start()
dispatchMain()
