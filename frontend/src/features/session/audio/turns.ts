import { api } from "../../../shared/api";
import { knownError, type Message } from "../../../shared/i18n";
import type { Role } from "../../../shared/types";
import type { Runtime } from "../runtime";
import { liveContext } from "../liveReferences";
import { openSpeechSocket } from "./speechSocket";
import captureUrl from "./capture.worklet.js?url&no-inline";
function wav(pcm: Int16Array<ArrayBuffer>) {
  const header = new ArrayBuffer(44);
  const view = new DataView(header);
  const tag = (at: number, text: string) =>
    [...text].forEach((c, i) => view.setUint8(at + i, c.charCodeAt(0)));
  tag(0, "RIFF");
  view.setUint32(4, 36 + pcm.byteLength, true);
  tag(8, "WAVE");
  tag(12, "fmt ");
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, 16000, true);
  view.setUint32(28, 32000, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  tag(36, "data");
  view.setUint32(40, pcm.byteLength, true);
  return new Blob([header, pcm], { type: "audio/wav" });
}
// Keep a short lead-in before the first voiced sample when the synthesizer pads its WAV.
function playbackOffset(buffer: AudioBuffer) {
  const samples = buffer.getChannelData(0);
  const limit = Math.min(samples.length, Math.floor(buffer.sampleRate * 0.3));
  for (let i = 0; i < limit; i++) {
    if (Math.abs(samples[i]) > 0.008)
      return Math.max(0, i / buffer.sampleRate - 0.008);
  }
  return 0;
}

export async function listen(
  s: Runtime,
  ctx: AudioContext,
  stream: MediaStream,
  streaming: boolean,
  onPartial: (text: string) => void,
  onLine: (role: Role, text: string) => void,
  onError: (error: Message) => void,
  onPlayback: (seconds: number) => void,
) {
  await ctx.audioWorklet.addModule(captureUrl);
  if (s.ending) return;
  const node = new AudioWorkletNode(ctx, "turn-capture");
  const source = ctx.createMediaStreamSource(stream);
  let version = 0,
    pending = Promise.resolve(),
    closed = false;
  let playing: AudioBufferSourceNode | null = null,
    cueRequest: AbortController | undefined,
    flushed: (() => void) | undefined;
  let chunks: Int16Array<ArrayBuffer>[] = [];
  let allowCandidate = false,
    attempt = 0;
  type ReadyCue = { cue: string; audio?: Promise<ArrayBuffer | null> };
  let preparation:
    | {
        text: string;
        context: string;
        transcript: string;
        result: Promise<ReadyCue | null>;
      }
    | undefined;
  function interrupt() {
    cueRequest?.abort();
    preparation = undefined;
    if (playing) {
      playing.stop();
      playing = null;
    }
  }
  function history() {
    return s.record.lines.filter((l) => l.role === "room").map((l) => l.text);
  }
  function prepare(turn: number, text: string, probe: number) {
    if (
      !text ||
      closed ||
      !allowCandidate ||
      probe !== attempt ||
      version !== turn ||
      preparation
    )
      return;
    const context = liveContext(s, text),
      transcript = [...history(), text].join("\n").slice(-12000);
    const controller = new AbortController();
    cueRequest = controller;
    preparation = {
      text,
      context,
      transcript,
      result: api
        .cue(
          s.record.lang,
          s.record.scene,
          transcript,
          context,
          controller.signal,
        )
        .then(({ cue }): ReadyCue => ({
          cue,
          audio:
            cue && !controller.signal.aborted
              ? api
                  .speak(s.record.lang, cue, controller.signal)
                  .catch(() => null)
              : undefined,
        }))
        .catch(() => null),
    };
  }
  const socket = streaming
    ? await openSpeechSocket(s.abort.signal, {
        partial: (turn, text) => {
          if (!closed && version === turn) onPartial(text);
        },
        candidate: prepare,
        offline: () => {
          if (!closed) {
            onPartial("");
            onError("streamFallback");
          }
        },
      })
    : undefined;
  if (s.ending) {
    socket?.close();
    node.port.close();
    return;
  }
  async function respond(turn: number, speechEnd: number, text: string) {
    const { lang, scene } = s.record;
    const transcript = history().join("\n").slice(-12000),
      context = liveContext(s, text);
    const draft = preparation;
    let answer: ReadyCue | null = null;
    if (
      draft &&
      draft.text === text &&
      draft.context === context &&
      draft.transcript === transcript
    )
      answer = await draft.result;
    if (closed || version !== turn) return;
    if (!answer) {
      cueRequest?.abort();
      cueRequest = new AbortController();
      answer = await api.cue(
        lang,
        scene,
        transcript,
        context,
        cueRequest.signal,
      );
    }
    const { cue } = answer;
    const controller = cueRequest!;
    if (!cue || closed || version !== turn) return;
    onLine("coach", cue);
    const audio =
      (await answer.audio) ?? (await api.speak(lang, cue, controller.signal));
    const buffer = await ctx.decodeAudioData(audio);
    if (closed || version !== turn) return;
    const source = ctx.createBufferSource();
    source.buffer = buffer;
    source.connect(ctx.destination);
    source.onended = () => {
      source.disconnect();
      if (playing === source) playing = null;
    };
    playing = source;
    const offset = playbackOffset(buffer);
    const start = ctx.currentTime;
    source.start(start, offset);
    onPlayback(Math.max(0, start - speechEnd));
  }
  function report(error: unknown) {
    if (
      !(error instanceof DOMException && error.name === "AbortError") &&
      !closed &&
      !s.abort.signal.aborted
    )
      onError(knownError(error));
  }
  node.port.onmessage = ({ data }) => {
    switch (data.type) {
      case "flushed":
        flushed?.();
        return;
      case "start":
        version++;
        interrupt();
        onPartial("");
        allowCandidate = false;
        attempt = 0;
        chunks = [];
        socket?.send("start");
        return;
      case "pcm":
        chunks.push(data.pcm);
        socket?.send(data.pcm.buffer);
        return;
      case "preview":
        allowCandidate = true;
        attempt++;
        socket?.send("preview");
        return;
      case "resume":
        allowCandidate = false;
        interrupt();
        socket?.send("resume");
        return;
      case "end":
        break;
      default:
        return;
    }
    const turn = version,
      frames = chunks;
    chunks = [];
    const final = socket?.finish(turn);
    pending = pending
      .then(async () => {
        let text = await final;
        if (text == null) {
          const pcm = new Int16Array(
            frames.reduce((n, frame) => n + frame.length, 0),
          );
          let offset = 0;
          for (const frame of frames) {
            pcm.set(frame, offset);
            offset += frame.length;
          }
          text = (await api.transcribe(wav(pcm), s.abort.signal)).text;
        }
        if (s.abort.signal.aborted) return;
        if (version === turn) onPartial("");
        if (!text) return;
        onLine("room", text);
        if (!closed && !data.continued && version === turn)
          void respond(turn, data.speechEnd, text).catch(report);
      })
      .catch(report);
  };
  source.connect(node);
  node.connect(ctx.destination);
  s.closeTurns = async (drain) => {
    closed = true;
    interrupt();
    source.disconnect();
    if (drain) {
      await new Promise<void>((resolve) => {
        flushed = resolve;
        node.port.postMessage("flush");
        setTimeout(resolve, 250);
      });
      await Promise.race([
        pending,
        new Promise((resolve) => setTimeout(resolve, 6000)),
      ]);
    }
    socket?.close();
    node.disconnect();
    node.port.close();
  };
}
