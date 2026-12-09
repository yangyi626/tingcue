import type {
  Preparation,
  Reference,
  Scenario,
  SessionNote,
  Language,
} from "./types";
async function request(path: string, init: RequestInit = {}) {
  const response = await fetch("/api/" + path, init);
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || "provider");
  }
  return response;
}
function post(path: string, body: unknown, signal?: AbortSignal) {
  return request(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal,
  });
}
interface Archived {
  session_id: string;
  knowledge_id: string;
  scene: Scenario;
  topic: string;
  day: string;
  note: string;
}
export const api = {
  async preferences(signal?: AbortSignal): Promise<string[]> {
    return (await request("preferences", { signal })).json();
  },
  async editPreference(previous?: string, text?: string): Promise<string[]> {
    return (await post("preferences", { previous, text })).json();
  },
  async suggestPreference(lang: Language, text: string): Promise<string> {
    return (await post("preferences/suggest", { lang, text })).json();
  },
  async status(signal: AbortSignal): Promise<{
    provider: "deepseek" | "openai";
    ready: boolean;
    streaming_asr?: boolean;
  }> {
    return (await request("status", { signal })).json();
  },
  async prepare(
    scene: Scenario,
    topic: string,
    lang: Language,
    selected: Reference | undefined,
    signal: AbortSignal,
  ): Promise<Preparation> {
    return (
      await post("preparation", { scene, topic, lang, selected }, signal)
    ).json();
  },
  async recall(
    scene: Scenario,
    topic: string,
    signal: AbortSignal,
  ): Promise<{ notes: Reference[] }> {
    return (await post("knowledge/recall", { scene, topic }, signal)).json();
  },
  async list(
    page: number,
    signal: AbortSignal,
  ): Promise<{ notes: Archived[]; next_page: number | null }> {
    return (await request("knowledge/notes?page=" + page, { signal })).json();
  },
  async archive({
    id,
    started,
    scene,
    topic,
    note,
  }: SessionNote): Promise<{ id: string }> {
    return (
      await post("knowledge/save", { id, started, scene, topic, note })
    ).json();
  },
  async extract(lang: Language, transcript: string): Promise<{ note: string }> {
    return (await post("extract", { lang, transcript })).json();
  },
  async transcribe(body: Blob, signal: AbortSignal): Promise<{ text: string }> {
    return (
      await request("transcribe", {
        method: "POST",
        body,
        signal,
        headers: { "Content-Type": "audio/wav" },
      })
    ).json();
  },
  async cue(
    lang: Language,
    scene: Scenario,
    transcript: string,
    context: string,
    signal: AbortSignal,
  ): Promise<{ cue: string }> {
    return (
      await post("cue", { lang, scene, transcript, context }, signal)
    ).json();
  },
  async speak(lang: Language, text: string, signal: AbortSignal) {
    return (await post("speak", { lang, text }, signal)).arrayBuffer();
  },
  async negotiate(
    data: { lang: Language; scene: Scenario; context: string; sdp: string },
    signal: AbortSignal,
  ) {
    return (await post("session", data, signal)).text();
  },
};
