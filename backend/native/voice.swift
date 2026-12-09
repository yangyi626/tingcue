// Local macOS TTS worker. Read one JSON request per line and return a length-prefixed WAV.
import AVFoundation
import Foundation

extension Data {
    mutating func appendLE<T: FixedWidthInteger>(_ value: T) {
        var little = value.littleEndian
        Swift.withUnsafeBytes(of: &little) { append(contentsOf: $0) }
    }
}

struct Prompt: Decodable {
    let lang: String
    let text: String
}

let synth = AVSpeechSynthesizer()
func render(_ text: String, lang: String) -> Data {
    guard let voice = AVSpeechSynthesisVoice(language: lang == "zh" ? "zh-CN" : "en-US") else {
        return Data()
    }
    let utterance = AVSpeechUtterance(string: text)
    utterance.voice = voice
    let finished = DispatchSemaphore(value: 0)
    var samples = Data()
    var rate = 0
    var valid = true
    synth.write(utterance) { buffer in
        guard let pcm = buffer as? AVAudioPCMBuffer, pcm.frameLength > 0 else {
            finished.signal()
            return
        }
        rate = Int(pcm.format.sampleRate)
        guard pcm.format.channelCount == 1 else { valid = false; return }
        if let floats = pcm.floatChannelData {
            for i in 0..<Int(pcm.frameLength) {
                let value = max(-1, min(1, floats[0][i]))
                samples.appendLE(Int16(value * 32767))
            }
        } else if let integers = pcm.int16ChannelData {
            samples.append(UnsafeBufferPointer(start: integers[0], count: Int(pcm.frameLength)))
        } else {
            valid = false
        }
    }
    let deadline = ProcessInfo.processInfo.systemUptime + 5
    while finished.wait(timeout: .now()) != .success {
        if ProcessInfo.processInfo.systemUptime >= deadline { exit(2) }
        RunLoop.current.run(until: Date().addingTimeInterval(0.003))
    }
    guard valid, rate > 0, !samples.isEmpty else { return Data() }
    var wav = Data("RIFF".utf8)
    wav.appendLE(UInt32(36 + samples.count))
    wav.append(Data("WAVEfmt ".utf8))
    wav.appendLE(UInt32(16))
    wav.appendLE(UInt16(1)) // linear PCM
    wav.appendLE(UInt16(1)) // mono
    wav.appendLE(UInt32(rate))
    wav.appendLE(UInt32(rate * 2))
    wav.appendLE(UInt16(2))
    wav.appendLE(UInt16(16))
    wav.append(Data("data".utf8))
    wav.appendLE(UInt32(samples.count))
    wav.append(samples)
    return wav
}

_ = render("好", lang: "zh")
_ = render("Yes", lang: "en")
let output = FileHandle.standardOutput
output.write(Data("TCV1".utf8))
while let line = readLine() {
    autoreleasepool {
        let prompt = try? JSONDecoder().decode(Prompt.self, from: Data(line.utf8))
        let wav = prompt.map { render($0.text, lang: $0.lang) } ?? Data()
        var packet = Data()
        packet.appendLE(UInt32(wav.count))
        packet.append(wav)
        output.write(packet)
    }
}
