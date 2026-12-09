import { api } from "../../shared/api";
import type { Reference } from "../../shared/types";
import { contextFor, type Runtime } from "./runtime";

const commonWords = new Set(
  "what the how are and you our for with can should would that".split(" "),
);

function words(text: string): Set<string> {
  const tokens =
    text
      .toLowerCase()
      .normalize("NFKC")
      .match(/[\p{Script=Han}]+|[\p{L}\d]+/gu) ?? [];
  const result = new Set<string>();
  for (const token of tokens) {
    if (/\p{Script=Han}/u.test(token)) {
      for (let i = 1; i < token.length; i++)
        result.add(token.slice(i - 1, i + 1));
    } else if (token.length > 2 && !commonWords.has(token)) {
      result.add(token);
    }
  }
  return result;
}

// Enrich the session once, alongside microphone capture. The live cue never waits for Hermes.
export async function prepareLiveReferences(s: Runtime, selected?: Reference) {
  if (!selected && !s.references.length) return;
  try {
    const draft = await api.prepare(
      s.record.scene,
      s.record.topic,
      s.record.lang,
      selected ?? (s.references.length === 1 ? s.references[0] : undefined),
      s.abort.signal,
    );
    if (s.ending) return;
    s.hints = draft.questions.flatMap((item) => {
      const source = draft.sources[item.source - 1];
      return source && source.text.includes(item.quote)
        ? [{ question: item.text, quote: item.quote, source }]
        : [];
    });
  } catch {
    // The original notes remain available when the optional agent is offline or busy.
  }
}

export function liveContext(s: Runtime, question: string) {
  const baseline = contextFor(s);
  const terms = words(question);
  if (!terms.size) return baseline;
  const candidates = [
    ...(s.hints ?? []).map((hint) => ({
      match: hint.question,
      passage: hint.quote,
      title: hint.source.title,
    })),
    ...s.references.map((note) => ({
      match: note.title + " " + note.text,
      passage: note.text,
      title: note.title,
    })),
  ];
  let best = 0;
  let matchTitle = "",
    matchPassage = "";
  for (const { match, passage, title } of candidates) {
    const candidate = words(match);
    const overlap = [...terms].filter((term) => candidate.has(term)).length;
    if (!overlap) continue;
    const score = overlap / Math.sqrt(terms.size * candidate.size);
    if (score > best && score >= 0.2) {
      best = score;
      matchTitle = title;
      matchPassage = passage;
    }
  }
  if (!matchPassage) return baseline;
  // Put the matched evidence first without spending the context budget on it twice.
  const rest = [s.selected, ...s.references.map((note) => note.text)].filter(
    (text) => text && text !== matchPassage,
  );
  return [matchTitle + "\n" + matchPassage, ...rest]
    .join("\n\n")
    .slice(0, 3000);
}
