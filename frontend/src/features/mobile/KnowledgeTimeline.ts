// SPDX-License-Identifier: AGPL-3.0-only
import type { Doc } from "./bridge";
import type { Logic } from "./KnowledgeHub";

export type Fact = Logic & {
  id: string;
  updated: number;
  created?: number;
  statement: string;
  offset: number;
  length: number;
  quote?: string;
  stamp?: string;
  page?: number;
  excerpt?: boolean;
};
type Group = {
  key: string;
  name: string;
  type: string;
  files: Map<string, Doc>;
  facts: Fact[];
};
export function groupsFor(
  docs: Doc[],
  facts: Fact[],
  l: (zh: string, en: string) => string,
) {
  const current = new Map(
    docs
      .filter((d) => d.enabled !== false && d.kind !== "recording")
      .map((d) => [d.id, d]),
  );
  const map = new Map<string, Group>();
  function add(type: string, name: string, doc: Doc, fact?: Fact) {
    // Match the database's exact project identity, including case.
    const key = JSON.stringify([type, doc.project ?? "", name]);
    let group = map.get(key);
    if (!group) {
      group = { key, name, type, files: new Map(), facts: [] };
      map.set(key, group);
    }
    group.files.set(doc.id, doc);
    if (fact) group.facts.push(fact);
  }
  for (const row of facts) {
    const d = current.get(row.id);
    if (
      !d ||
      row.updated !== d.updated ||
      !Number.isInteger(row.offset) ||
      row.offset < 0 ||
      !Number.isInteger(row.length) ||
      row.length < 1 ||
      (row.quote !== undefined && row.quote.length !== row.length)
    )
      continue;
    if (row.concept?.trim())
      add(
        l("概念", "Concept"),
        (d.project ? d.project + " · " : "") + row.concept.trim(),
        d,
        row,
      );
    else if (!d.project) add(l("资料", "File"), d.title, d, row);
    if (d.project) add(l("项目", "Project"), d.project, d, row);
  }
  for (const d of current.values())
    if (d.project) add(l("项目", "Project"), d.project, d);
  return [...map.values()].sort(
    (a, b) => b.files.size - a.files.size || b.facts.length - a.facts.length,
  );
}

type Entry = {
  fact: Fact;
  sources: Fact[];
  time: number;
  status?: "correction" | "earlier" | "conflict";
};
const date =
  /\d{4}[-/.]\d{1,2}[-/.]\d{1,2}|(?:\d{4}年)?\d{1,2}月\d{1,2}[日号]|[上下本]?(?:周|星期)[一二三四五六日天]|\b(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday)\b/gi;
const correction =
  /^(?:已?改到|已?改为|更正为|延期至|推迟至|(?:moved|changed|rescheduled|corrected|postponed) to)$/i;
const negation = /未|不|没有|禁止|\b(?:not|never|no)\s+/i;
const uncertain =
  /[?？]|不|未|否|取消|暂定|拟|预计|可能|如果|待定|建议|\b(?:not|never|no|cancelled|canceled|proposed|tentative|maybe|if|might|could|pending)\b/i;
const normalize = (text = "") => text.trim().replace(/\s+/g, " ");

// Compare all evidence before filtering. A file selection must never promote an old claim.
export function timeline(group: Group): Entry[] {
  const unique = new Map<string, Entry>();
  const sorted = group.facts
    .map((fact) => ({
      fact,
      time: group.files.get(fact.id)?.started || fact.created || fact.updated,
    }))
    .sort((a, b) => b.time - a.time);
  for (const { fact, time } of sorted) {
    const key = JSON.stringify(
      [fact.concept, fact.statement, fact.scope, fact.method, fact.basis].map(
        normalize,
      ),
    );
    const entry = unique.get(key);
    if (!entry) unique.set(key, { fact, time, sources: [fact] });
    else if (
      !entry.sources.some((s) => s.id === fact.id && s.offset === fact.offset)
    )
      entry.sources.push(fact);
  }
  const topics = new Map<string, Entry[]>();
  const polarity = new Map<string, Entry[]>();
  for (const entry of unique.values()) {
    const { concept, scope, statement } = entry.fact;
    if (!concept) continue;
    const base = normalize(statement)
      .replace(negation, "")
      .replace(/[.!。！]$/, "");
    const claim = JSON.stringify([normalize(concept), normalize(scope), base]);
    const variants = polarity.get(claim) ?? [];
    variants.push(entry);
    polarity.set(claim, variants);
    if (!statement.match(date) && !uncertain.test(statement)) continue;
    const key = JSON.stringify([normalize(concept), normalize(scope)]);
    const topic = topics.get(key) ?? [];
    topic.push(entry);
    topics.set(key, topic);
  }
  for (const entries of topics.values()) {
    const latest = entries[0];
    const value = (entry: Entry) => entry.fact.statement.match(date)?.at(-1);
    const dates = new Set(entries.map(value));
    if (entries.length < 2 || (!value(latest) && dates.size === 1)) continue;
    const disputed = entries.some((e) => uncertain.test(e.fact.statement));
    if (dates.size === 1 && !disputed) continue;
    // Never resolve an ambiguous tie, a conditional change or an undated cancellation.
    const changed =
      !disputed &&
      latest.time > entries[1].time &&
      !!group.files.get(latest.fact.id)?.project &&
      entries.every((e) => {
        const { statement, concept } = e.fact;
        const matches = statement.match(date);
        if (
          matches?.length !== 1 ||
          !statement.toLowerCase().startsWith(concept!.toLowerCase())
        )
          return false;
        const verb = statement
          .slice(concept!.length, statement.indexOf(matches[0]))
          .trim();
        return (
          correction.test(verb) ||
          (e !== latest &&
            /^(?:定于|日期为|为|是|on|is scheduled for)$/i.test(verb))
        );
      });
    for (const e of entries) {
      if (!changed) e.status = "conflict";
      else if (e === latest) e.status = "correction";
      else if (value(e) !== value(latest)) e.status = "earlier";
    }
  }
  for (const entries of polarity.values()) {
    if (
      entries.some((e) => negation.test(e.fact.statement)) &&
      entries.some((e) => !negation.test(e.fact.statement))
    )
      for (const e of entries) e.status = "conflict";
  }
  return [...unique.values()];
}
