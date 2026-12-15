import type { Language, Scenario } from "../../shared/types";
export interface MobileRef {
  id: string;
  title: string;
  text: string;
  page: number;
  offset: number;
}
export interface MobileState {
  version?: string;
  quoteRequested?: number;
  quoteReady?: number;
  quoteStatus?: "IDLE" | "READY" | "FAILED" | "CANCELLED" | null;
  voiceDraftId?: string | null;
  prepId?: string | null;
  phase: "idle" | "connecting" | "active" | "ending";
  recording: string;
  recordingSamples: number;
  listening?:
    | "STARTING"
    | "NO_FRAMES"
    | "ZERO"
    | "FAINT"
    | "BEHIND"
    | "SPEECH"
    | "LISTENING";
  turnStatus?: string;
  cue: string;
  delay: number | null;
  refs: MobileRef[];
  lines: {
    role: "coach" | "room";
    text: string;
    asr?: "cloud" | "partial" | "overlap";
  }[];
  notice: string;
  key: boolean;
  ui: Language;
  lang: Language;
  topic: string;
  scene: Scenario;
  pinned: string;
  revision: number;
  hermes?: boolean;
  styleOptIn?: boolean;
  working: number;
}
export interface Doc {
  started?: number;
  audioMs?: number;
  id: string;
  title: string;
  kind: string;
  excerpt: string;
  voiceQuotes?: { ticket: string; text: string; lang: Language }[];
  updated?: number;
  enabled?: boolean;
  project?: string;
}
declare global {
  interface Window {
    TingCueNative?: { call(id: number, method: string, payload: string): void };
    tingcueReply?: (reply: {
      id: number;
      value: unknown;
      error?: string;
    }) => void;
  }
}
let seq = 0;
const pending = new Map<
  number,
  { resolve: (v: unknown) => void; reject: (e: Error) => void }
>();
window.tingcueReply = ({ id, value, error }) => {
  const req = pending.get(id);
  if (!req) return;
  pending.delete(id);
  if (error) req.reject(new Error(error));
  else req.resolve(value);
};
export function native<T>(
  method: string,
  args: Record<string, unknown> = {},
): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    if (!window.TingCueNative) {
      reject(new Error("operationFailed"));
      return;
    }
    const id = ++seq;
    pending.set(id, { resolve: (v) => resolve(v as T), reject });
    window.TingCueNative.call(id, method, JSON.stringify(args));
  });
}
