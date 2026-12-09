// Emit voiced PCM in 80 ms packets; keep 160 ms of pre-roll for word onsets.
class TurnCapture extends AudioWorkletProcessor {
  constructor() {
    super();
    this.recent = [];
    this.packet = new Int16Array(1280);
    this.active = false;
    this.used = 0;
    this.port.onmessage = () => {
      if (this.active) this.end(false);
      this.port.postMessage({ type: "flushed" });
    };
  }
  sendPacket() {
    if (!this.used) return;
    const pcm = this.packet.slice(0, this.used);
    this.port.postMessage({ type: "pcm", pcm }, [pcm.buffer]);
    this.used = 0;
  }
  append(frame) {
    for (const value of frame) {
      this.packet[this.used++] = Math.max(-1, Math.min(1, value)) * 32767;
      if (this.used === this.packet.length) this.sendPacket();
    }
    this.samples += frame.length;
  }
  end(continued) {
    this.sendPacket();
    this.port.postMessage({
      type: "end",
      speechEnd: this.lastSpeechEnd,
      continued,
    });
    this.active = false;
    this.recent = [];
  }
  process(inputs) {
    const frame = inputs[0]?.[0];
    if (!frame) return true;
    let power = 0;
    for (const value of frame) power += value * value;
    const loud = power / frame.length > 0.00012;
    if (!this.active) {
      if (!loud) {
        this.recent.push(frame.slice());
        if (this.recent.length > 20) this.recent.shift();
        return true;
      }
      this.active = true;
      this.samples = 0;
      this.silence = 0;
      this.attempts = 0;
      this.lastPreviewAt = 0;
      this.tentative = false;
      this.port.postMessage({ type: "start" });
      for (const block of this.recent) this.append(block);
      this.recent = [];
    }
    if (loud && this.tentative) {
      this.tentative = false;
      this.port.postMessage({ type: "resume" });
    }
    this.append(frame);
    if (loud) this.lastSpeechEnd = (currentFrame + frame.length) / sampleRate;
    this.silence = loud ? 0 : this.silence + frame.length;
    // Allow a second tentative endpoint after a continued phrase.
    if (
      !this.tentative &&
      this.attempts < 2 &&
      this.samples - this.lastPreviewAt > sampleRate * 0.65 &&
      this.samples > sampleRate * 0.75 &&
      this.silence >= sampleRate * 0.16
    ) {
      this.attempts++;
      this.lastPreviewAt = this.samples;
      this.tentative = true;
      this.sendPacket();
      this.port.postMessage({ type: "preview" });
    }
    if (this.silence >= sampleRate * 0.4) this.end(false);
    else if (this.samples >= sampleRate * 20) this.end(true);
    return true;
  }
}
registerProcessor("turn-capture", TurnCapture);
