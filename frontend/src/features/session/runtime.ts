import type { Reference, SessionNote } from "../../shared/types";
export interface Runtime {
  record: SessionNote;
  selected: string;
  references: Reference[];
  hints?: { question: string; quote: string; source: Reference }[];
  abort: AbortController;
  ending: boolean;
  stream?: MediaStream;
  ctx?: AudioContext;
  pc?: RTCPeerConnection;
  dc?: RTCDataChannel;
  audio?: HTMLAudioElement;
  timeout?: ReturnType<typeof setTimeout>;
  openedWithoutNotes?: boolean;
  deviceChange: () => void;
  closeTurns?: (drain: boolean) => Promise<void>;
}
export function contextFor(s: Runtime) {
  return [s.selected, ...s.references.map((x) => x.text)]
    .filter(Boolean)
    .join("\n\n")
    .slice(0, 3000);
}
