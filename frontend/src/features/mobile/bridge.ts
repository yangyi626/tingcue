import type { Language, Scenario } from "../../shared/types";
export interface MobileRef {
  takeaways?: string;
  updated?: number;
  citation?: { offset: number; length: number };
  id: string;
  title: string;
  text: string;
  page: number;
  offset: number;
}
export interface MobileState {
  memoryEpoch?: number;
  memoryContract?: import("./memoryContract").MemoryCapabilities;
  version?: string;
  preview?: boolean;
  personal?: boolean;
  twinCenter?: boolean;
  styleReview?: boolean;
  deliveryLab?: boolean;
  learningLab?: boolean;
  learningStored?: boolean;
  sourceDeletion?: boolean;
  diagnosticHistory?: boolean;
  imageImport?: boolean;
  cloudOcr?: boolean;
  organizer?: import("./RecordingReview").OrganizerState;
  recordOnly?: boolean;
  beanPaired?: boolean;
  beanManager?: boolean;
  beanReconnect?: boolean;
  testingMic?: boolean;
  testingBean?: boolean;
  usingBean?: boolean;
  knowledgeHub?: boolean;
  scan?:
    | { mediaSeconds?: number; ticket: string; pages: number[]; total: number }
    | { mediaSeconds?: number; page: number; total: number; stopping: boolean }
    | null;
  imageRefine?: boolean;
  fileInsights?: boolean;
  owner?: boolean;
  meetingId?: string;
  historyTrimmed?: boolean;
  cueTurn?: number;
  cueStatus?: string | null;
  cueIssue?: "balance" | "busy" | "noKey" | "keyDenied" | "voiceNetwork" | null;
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
  usageRevision?: number;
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

// Offline previews have no native storage, microphone or remote credentials.
// Older previews only identify themselves by the version label.
export async function mobileState(): Promise<MobileState> {
  const state = await native<MobileState>("state");
  if (!state.preview && state.version !== "UI Preview") return state;
  return {
    ...state,
    preview: true,
    memoryContract: undefined,
    key: false,
    owner: false,
    personal: false,
    hermes: false,
    styleOptIn: false,
    imageImport: false,
    fileInsights: false,
  };
}
