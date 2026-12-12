import type { Language, Scenario } from "../../shared/types";
export interface MobileRef {
  id: string;
  title: string;
  text: string;
  page: number;
  offset: number;
}
export interface MobileState {
  phase: "idle" | "connecting" | "active" | "ending";
  recording: string;
  recordingSamples: number;
  listening?:
    "STARTING" | "NO_FRAMES" | "ZERO" | "BEHIND" | "SPEECH" | "LISTENING";
  turnStatus?: string;
  partial: string;
  cue: string;
  delay: number | null;
  refs: MobileRef[];
  lines: {
    role: "coach" | "room";
    text: string;
    asr?: "pending" | "fallback" | "cloud" | "unscreened";
  }[];
  notice: string;
  key: boolean;
  ui: Language;
  lang: Language;
  speechLang: Language;
  cloudAsr: boolean;
  topic: string;
  scene: Scenario;
  pinned: string;
  revision: number;
  working: number;
}
export interface Doc {
  id: string;
  title: string;
  kind: string;
  excerpt: string;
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
