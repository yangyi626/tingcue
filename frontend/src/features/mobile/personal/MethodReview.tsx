// SPDX-License-Identifier: AGPL-3.0-only
import { useState } from "react";
import { native } from "../bridge";
import { errorText, type Localize } from "./profile";
import { ConfirmAction } from "../Sheet";

export type Location = { doc: string; version: number; title: string };
export type Quote = Location & {
  offset: number;
  quote: string;
  changes: number;
};
export type Turn = Location & {
  n: number;
  revision: number;
  response: string;
  identity?: string;
};
export type Activity = {
  revision: number;
  round: number;
  kind: string;
  source?: Turn;
};

export function DecisionTrail({
  l,
  go,
}: {
  l: Localize;
  go: (q: Quote) => void;
}) {
  const [project, scope] = useState("");
  const [query, search] = useState("");
  const [rows, set] = useState<Quote[]>();
  const [busy, lock] = useState(false);
  const [error, say] = useState("");
  async function find() {
    lock(true);
    say("");
    set(undefined);
    try {
      set(
        await native<Quote[]>("experience.trail", {
          project: project.trim(),
          query: query.trim(),
        }),
      );
    } catch (e) {
      say(errorText(e, l));
    } finally {
      lock(false);
    }
  }
  return (
    <details className="methodCard">
      <summary>
        {l("查找项目决定与改期", "Find decisions and date changes")}
      </summary>
      <p>
        {l(
          "仅查启用的资料和会议摘要，按最近编辑排列，最多 50 条。请核对决定是否仍有效。",
          "Search enabled files and summaries. Up to 50 recent edits. Check whether each decision still holds.",
        )}
      </p>
      <label>
        {l("完整项目名", "Exact project name")}
        <input
          maxLength={120}
          disabled={busy}
          value={project}
          onChange={(e) => {
            scope(e.target.value);
            set(undefined);
          }}
        />
      </label>
      <label>
        {l("决定关键词", "Decision keyword")}
        <input
          maxLength={80}
          disabled={busy}
          value={query}
          onChange={(e) => {
            search(e.target.value);
            set(undefined);
          }}
        />
      </label>
      <button
        disabled={!project.trim() || !query.trim() || busy}
        onClick={() => void find()}
      >
        {l("查找来源", "Find sources")}
      </button>
      {error && <p role="alert">{error}</p>}
      {rows?.length === 0 && (
        <p>{l("没有匹配的决定。", "No matching decisions.")}</p>
      )}
      {rows?.map((q, i) => (
        <section className="methodEdge" key={q.doc}>
          <small>
            {i === 0 ? l("最近编辑 · ", "Last edit · ") : ""}
            {new Date(q.version).toLocaleString()} · {q.changes}{" "}
            {l("次修订", "changes")}
          </small>
          <p>{q.quote}</p>
          <button onClick={() => go(q)}>{q.title} ›</button>
        </section>
      ))}
    </details>
  );
}

export function eventLabel(kind: string, l: Localize) {
  const labels: Record<string, [string, string]> = {
    SHOWN: ["已展示", "Shown"],
    PLAYED: ["已播出", "Played"],
    ADOPTED: ["采用过", "Adopted"],
    USEFUL: ["有用", "Useful"],
    KNOWN: ["已知", "Already known"],
    WRONG: ["误判", "Wrong"],
    DISTURBING: ["打扰", "Distracting"],
    POSSIBLE_GAP: ["可能遗漏，待核实", "Possible gap to review"],
    RESOLVED: ["已解决", "Resolved"],
    UNRESOLVED: ["未解决", "Unresolved"],
  };
  return labels[kind] ? l(...labels[kind]) : l("未知", "Unknown");
}

type Choice = { id: string; method: string; revision: number; version: number };
export function LinkOutcome({
  l,
  ...source
}: {
  l: Localize;
  meeting: string;
  n: number;
  revision: number;
}) {
  const [choices, set] = useState<Choice[]>();
  const [status, say] = useState("");
  const [busy, lock] = useState(false);
  async function choose(c?: Choice, kind?: string) {
    lock(true);
    say("");
    try {
      if (!c) set(await native<Choice[]>("experience.choices", source));
      else {
        await native("experience.feedback", {
          ...source,
          id: c.id,
          version: c.version,
          expectedRevision: c.revision,
          kind,
          confirmed: true,
        });
        say(l("已关联，可在我的经验中撤销。", "Linked. Undo from My methods."));
        set(undefined);
      }
    } catch (e) {
      say(errorText(e, l));
    } finally {
      lock(false);
    }
  }
  return (
    <div className="deliveryPair">
      <button disabled={busy} onClick={() => void choose()}>
        {l("将这句关联为后续结果", "Link as later evidence")}
      </button>
      {choices?.length === 0 && (
        <p>
          {l(
            "这场会前没有同范围的已确认经验。",
            "No matching method was confirmed before this meeting.",
          )}
        </p>
      )}
      {choices?.map((c) => (
        <section key={c.id}>
          <strong>{c.method}</strong>
          <div className="methodActions">
            {["RESOLVED", "UNRESOLVED"].map((kind) => (
              <ConfirmAction
                key={kind}
                l={l}
                disabled={busy}
                label={eventLabel(kind, l)}
                title={l(
                  "原句能证明这个结果吗？",
                  "Does the quote support this outcome?",
                )}
                hint={l(
                  "只在本机关联这句与所选经验，可撤销。",
                  "This links the quote locally. You can undo it.",
                )}
                confirm={eventLabel(kind, l)}
                onConfirm={() => void choose(c, kind)}
              />
            ))}
          </div>
        </section>
      ))}
      {status && <p role="status">{status}</p>}
    </div>
  );
}
