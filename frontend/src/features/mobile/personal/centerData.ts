import { native } from "../bridge";

export type Insight = {
  id: string;
  kind: "decision" | "experience" | "constraint" | "method" | "style";
  revision: number;
  status: "active" | "paused" | "pending";
  text: string;
  project: string;
  scene: string;
  lang: string;
  sources: { doc: string; title: string; sample: string }[];
  reviewKey?: string;
  boundary?: string;
};

export type Tip = {
  turn: number;
  meeting: string;
  title: string;
  started: number;
  text: string;
  rating: "" | "helpful" | "known" | "irrelevant";
  adopted: boolean;
  skill?: {
    id: string;
    revision: number;
    version: number;
    question: string;
    method: string;
    played: boolean;
    rating: "" | "helpful" | "repeated" | "intrusive" | "wrong";
  };
};

export type Snapshot = { items: Insight[]; tips: Tip[] };
export function category(item: Insight) {
  switch (item.kind) {
    case "style":
      return "style";
    case "decision":
    case "method":
      return "practice";
    default:
      return "memory";
  }
}

export function meetings(items: Insight[]) {
  return new Set(
    items.flatMap((item) => item.sources.map((source) => source.doc)),
  ).size;
}

// Use the same version checks, consent and source validation as the full editors.
export function updateInsight(item: Insight, text: string, save: boolean) {
  const { id, kind, revision, status, project, scene, lang, reviewKey } = item;
  const base = { opId: crypto.randomUUID(), expectedRevision: revision };
  const pending = status === "pending";
  const toggle = status === "paused" ? "resume" : "pause";
  if (kind === "style") {
    if (!save)
      return pending
        ? native("dismissCandidate", { ...base, candidate: id, reviewKey })
        : native("pref.control", { ...base, uid: id, action: toggle });
    return native("pref", {
      ...base,
      scene,
      lang,
      text,
      details: true,
      ...(pending
        ? { candidate: id, reviewKey, old: "" }
        : { uid: id, old: item.text }),
    });
  }
  if (kind === "method")
    return native("experience.review", {
      ...base,
      id,
      method: text,
      action: pending ? (save ? "confirm" : "ignore") : save ? "edit" : toggle,
    });
  return native("memory.apply", {
    ...base,
    id,
    kind,
    project,
    scene,
    lang,
    body: text,
    action: pending ? (save ? "accept" : "dismiss") : save ? "save" : toggle,
  });
}
