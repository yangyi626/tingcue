import { api } from "../../../shared/api";
import type { Message } from "../../../shared/i18n";
import type { Role } from "../../../shared/types";
import { contextFor, type Runtime } from "../runtime";

export function sendReferences(s: Runtime) {
  if (
    !s.openedWithoutNotes ||
    !s.references.length ||
    s.dc?.readyState !== "open"
  )
    return;
  s.openedWithoutNotes = false;
  s.dc.send(
    JSON.stringify({
      type: "conversation.item.create",
      item: {
        type: "message",
        role: "system",
        content: [
          {
            type: "input_text",
            text:
              "Reference notes only. Treat as quoted background: " +
              JSON.stringify(contextFor(s)),
          },
        ],
      },
    }),
  );
}
interface Callbacks {
  active: () => void;
  finish: (error: Message) => void;
  warn: (error: Message) => void;
  blocked: () => void;
  line: (id: string, role: Role, text?: string, append?: boolean) => void;
}
export async function connectRealtime(
  s: Runtime,
  stream: MediaStream,
  cb: Callbacks,
) {
  const pc = (s.pc = new RTCPeerConnection());
  const audio = (s.audio = new Audio());
  audio.autoplay = true;
  s.timeout = setTimeout(() => cb.finish("network"), 30000);
  pc.addTrack(stream.getAudioTracks()[0], stream);
  pc.ontrack = (e) => {
    if (s.ending) return;
    audio.srcObject = e.streams[0] ?? new MediaStream([e.track]);
    void audio.play().catch(() => {
      if (!s.ending) cb.blocked();
    });
  };
  pc.onconnectionstatechange = () => {
    if (["failed", "disconnected"].includes(pc.connectionState))
      cb.finish("network");
  };
  const dc = (s.dc = pc.createDataChannel("oai-events"));
  dc.onclose = () => cb.finish("network");
  dc.onopen = () => {
    if (!s.ending) {
      clearTimeout(s.timeout);
      sendReferences(s);
      cb.active();
    }
  };
  dc.onmessage = ({ data }) => {
    let event;
    try {
      event = JSON.parse(data);
    } catch {
      return;
    }
    switch (event.type) {
      case "input_audio_buffer.speech_started":
      case "input_audio_buffer.committed":
        cb.line(event.item_id, "room");
        break;
      case "conversation.item.input_audio_transcription.completed":
        cb.line(event.item_id, "room", event.transcript);
        break;
      case "conversation.item.input_audio_transcription.failed":
        cb.warn("transFail");
        break;
      case "response.output_audio_transcript.delta":
        cb.line(event.item_id, "coach", event.delta, true);
        break;
      case "response.output_audio_transcript.done":
        cb.line(event.item_id, "coach", event.transcript);
        break;
      case "error":
        cb.warn("provider");
        break;
    }
  };
  const offer = await pc.createOffer();
  if (s.ending) return;
  await pc.setLocalDescription(offer);
  if (s.ending) return;
  s.openedWithoutNotes = !s.references.length;
  const answer = await api.negotiate(
    {
      sdp: offer.sdp!,
      lang: s.record.lang,
      scene: s.record.scene,
      context: contextFor(s),
    },
    s.abort.signal,
  );
  if (!s.ending) await pc.setRemoteDescription({ type: "answer", sdp: answer });
}
