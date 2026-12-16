// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState } from "react";
import {
  DecisionTrail,
  eventLabel,
  type Activity,
  type Turn,
  type Quote,
} from "./MethodReview";
import { native } from "../bridge";
import { Sheet, ConfirmAction } from "../Sheet";
import { errorText, type Localize } from "./profile";
import "./experience.css";

type PairPreview = {
  S: string;
  A: string;
  project: string;
  ticket: string;
  consent: number;
};
export function LearnPair({
  l,
  ...source
}: {
  meeting: string;
  n: number;
  revision: number;
  l: Localize;
}) {
  const [preview, set] = useState<PairPreview>();
  const [status, say] = useState("");
  const [busy, lock] = useState(false);
  async function run() {
    if (busy) return;
    lock(true);
    say("");
    try {
      if (!preview)
        set(await native<PairPreview>("experience.preview", source));
      else {
        const queued = await native<boolean>("experience.queue", {
          ...source,
          ticket: preview.ticket,
          consent: preview.consent,
          confirmed: true,
        });
        say(
          queued
            ? l(
                "已排队。到知识库的「我的经验」查看进度。",
                "Queued. See My methods in Library.",
              )
            : l(
                "这场会议或相同原句已处理。",
                "Meeting or wording already processed.",
              ),
        );
        set(undefined);
      }
    } catch (e) {
      set(undefined);
      say(
        (e as Error).message === "SOURCE_GONE"
          ? l(
              "请先核对上一句为他人交付计划、这句为本人独立追问。需要明确项目，混叠、撤回或受提示影响的发言不可用。",
              "Check the previous speaker’s plan and your independent follow-up. A project is required. Overlap, withdrawals and coached speech are excluded.",
            )
          : errorText(e, l),
      );
    } finally {
      lock(false);
    }
  }
  return (
    <section className="deliveryPair">
      {preview && (
        <>
          <strong>
            {preview.project} · {l("交付评审", "Delivery review")}
          </strong>
          <p>
            {l("对方", "Other")} · {preview.S}
          </p>
          <p>
            {l("我", "Me")} · {preview.A}
          </p>
          <small>
            {l(
              "请确认有权分享这两句，且回答未参考助手提示。仅发送这两句给 Hermes 和 DeepSeek，可能计费，发出后无法收回。两场独立证据才提议，确认前不使用。",
              "Verify permission to share both lines and that your reply was independent. Only these lines go to Hermes and DeepSeek. Charges may apply. Sent data cannot be recalled. Two independent meetings and your approval are required.",
            )}
          </small>
        </>
      )}
      <button
        className="stageSecondary"
        disabled={busy}
        onClick={() => void run()}
      >
        {preview
          ? l("确认并授权分析这两句", "Authorize this pair")
          : l("预览交付评审片段", "Preview delivery review")}
      </button>
      {preview && (
        <button disabled={busy} onClick={() => set(undefined)}>
          {l("取消", "Cancel")}
        </button>
      )}
      {status && <p role="status">{status}</p>}
    </section>
  );
}

type Proof = {
  doc: string;
  version: number;
  title: string;
  n: number;
  revision: number;
  signal: string;
  response: string;
  role: string;
  started: number;
};
type Revision = {
  revision: number;
  status: string;
  method: string;
  judgment: string;
  boundary: string;
};
type Card = Revision & {
  id: string;
  project: string;
  scene: string;
  lang: string;
  reasoning: string;
  expires: number;
  sources: Proof[];
  history: Revision[];
  events?: Activity[];
};
type Board = {
  cards: Card[];
  jobs: { id: string; title: string; project: string; stage: string }[];
};
type Props = {
  revision: number;
  l: Localize;
  open: (proof: Turn | Quote) => void;
};

function label(key: string, l: Localize) {
  const words: Record<string, [string, string]> = {
    invalid: [
      "来源已变更，已停用。忘记后可重新核对学习。",
      "Source changed. Disabled. Forget before learning again.",
    ],
    pending: ["待确认", "Proposed"],
    active: ["已确认", "Confirmed"],
    paused: ["已暂停", "Paused"],
    conflict: ["有反例，暂停使用", "Conflicting evidence · suspended"],
    queued: ["等待空闲", "Queued"],
    sending: ["分析中", "Analyzing"],
    unknown: ["发送状态不明，已停止重试", "Delivery unknown. No retry."],
    offline: ["离线，已停止重试", "Offline. Retries stopped."],
    failed: ["未能分析", "Analysis failed"],
    rejected: ["结果未通过核验", "Result rejected"],
    observed: ["已记录单场行为", "Observation saved"],
    discussion: ["讨论", "Discussion"],
    briefing: ["汇报", "Briefing"],
    speech: ["发言", "Speech"],
  };
  return words[key] ? l(...words[key]) : key;
}

export function ExperienceLibrary({ l, revision, open }: Props) {
  const [shown, show] = useState(false);
  return (
    <>
      <button
        className="methodEntry"
        onClick={() => show(true)}
        aria-haspopup="dialog"
      >
        {l("我的经验", "My methods")}{" "}
        <span>{l("交付评审 · 实验", "Delivery reviews · Lab")} ›</span>
      </button>
      {shown && (
        <BoardSheet
          l={l}
          revision={revision}
          open={open}
          close={() => show(false)}
        />
      )}
    </>
  );
}

function BoardSheet({
  l,
  revision,
  open,
  close,
}: Props & { close: () => void }) {
  const [board, set] = useState<Board>();
  const [error, say] = useState("");
  const [busy, lock] = useState(false);
  const [query, search] = useState("");
  const [editing, edit] = useState<Card>();
  const [discard, ask] = useState(false);
  useEffect(() => {
    let current = true;
    void native<Board>("experience.list").then(
      (b) => {
        if (current) set(b);
      },
      (e) => {
        if (current) say(errorText(e, l));
      },
    );
    return () => {
      current = false;
    };
  }, [revision, l]);
  async function change(action: string, row: Card | Board["jobs"][number]) {
    if (busy) return;
    lock(true);
    say("");
    try {
      const args =
        "stage" in row
          ? { id: row.id, stage: row.stage, confirmed: true }
          : {
              id: row.id,
              expectedRevision: row.revision,
              action,
              opId: crypto.randomUUID(),
              confirmed: action === "forget",
              method: row.method,
              boundary: row.boundary,
              judgment: row.judgment,
            };
      set(
        await native<Board>(
          action === "cancel" ? "experience.cancel" : "experience.review",
          args,
        ),
      );
      edit(undefined);
    } catch (e) {
      say(errorText(e, l));
    } finally {
      lock(false);
    }
  }
  async function feedback(c: Card, kind: string, undo?: Activity) {
    if (busy) return;
    lock(true);
    say("");
    try {
      set(
        await native<Board>("experience.feedback", {
          id: c.id,
          expectedRevision: undo?.revision ?? c.revision,
          kind,
          undo: !!undo,
          confirmed: true,
          meeting: undo?.source?.doc,
          n: undo?.source?.n,
          version: undo?.source?.version,
          revision: undo?.source?.revision,
        }),
      );
    } catch (e) {
      say(errorText(e, l));
    } finally {
      lock(false);
    }
  }
  const cards = board?.cards.filter((c) =>
    [
      c.project,
      c.method,
      c.judgment,
      c.boundary,
      ...c.sources.flatMap((p) => [p.title, p.signal, p.response]),
    ].some((v) => v.toLowerCase().includes(query.trim().toLowerCase())),
  );
  return (
    <Sheet
      variant="methods"
      title={l("我的经验", "My methods")}
      hint={l(
        "项目交付评审 · 仅本机核对，未接入会中播报",
        "Delivery reviews · Local review only. No live playback.",
      )}
      back={l("关闭", "Close")}
      close={() => {
        if (!busy) {
          if (editing) ask(true);
          else close();
        }
      }}
    >
      {error && <p role="alert">{error}</p>}
      {editing ? (
        <section className="methodCard">
          {(["judgment", "method", "boundary"] as const).map((key, i) => (
            <label key={key}>
              {
                [
                  l("判断", "Judgment"),
                  l("动作", "Action"),
                  l("不适用条件", "Exceptions"),
                ][i]
              }
              <textarea
                rows={3}
                maxLength={140}
                value={editing[key]}
                onChange={(e) => edit({ ...editing, [key]: e.target.value })}
              />
            </label>
          ))}
          <button
            className="stagePrimary"
            disabled={busy}
            onClick={() =>
              void change(
                editing.status === "pending" ? "confirm" : "edit",
                editing,
              )
            }
          >
            {l("保存并确认", "Save and confirm")}
          </button>
          <button disabled={busy} onClick={() => ask(true)}>
            {l("取消", "Cancel")}
          </button>
          {discard && (
            <Sheet
              variant="confirmSheet"
              title={l("放弃修改？", "Discard changes?")}
              back={l("继续编辑", "Keep editing")}
              close={() => ask(false)}
            >
              <button
                onClick={() => {
                  edit(undefined);
                  ask(false);
                }}
              >
                {l("放弃修改", "Discard")}
              </button>
            </Sheet>
          )}
        </section>
      ) : (
        <>
          <input
            type="search"
            aria-label={l("查找经验", "Search methods")}
            placeholder={l("查项目、方法或原句", "Project, method or quote")}
            value={query}
            onChange={(e) => search(e.target.value)}
          />
          <DecisionTrail
            key={revision}
            l={l}
            go={(q) => {
              close();
              open(q);
            }}
          />
          {!board && !error && (
            <p role="status">{l("正在读取…", "Loading…")}</p>
          )}
          {cards?.length === 0 && (
            <p>
              {query
                ? l("没有匹配项", "No matches")
                : l(
                    "还没有经验卡。开启会后学习后，在两场同项目会议中核对他人的交付计划和自己的追问，再逐对授权。",
                    "No cards yet. Enable learning, verify the plan and your question in two meetings for the same project, then authorize each pair.",
                  )}
            </p>
          )}
          {cards?.map((c) => (
            <article className="methodCard" key={c.id}>
              <small>
                {c.project} · {label(c.scene, l)} · {c.lang} · v{c.revision}
              </small>
              <strong>
                {c.expires && Date.now() >= c.expires
                  ? l("已过期", "Expired")
                  : label(c.status, l)}
              </strong>
              <h3>{c.method}</h3>
              <p>{c.judgment}</p>
              <p>{c.reasoning}</p>
              <p>
                {l("不适用条件", "Exceptions")} · {c.boundary}
              </p>
              {!c.events?.some(
                (e) =>
                  e.revision === c.revision &&
                  ["RESOLVED", "UNRESOLVED"].includes(e.kind),
              ) && <p>{l("结果未知", "Outcome unknown")}</p>}
              <details>
                <summary>{l("个人复盘", "Personal review")}</summary>
                <p>
                  {l(
                    "反馈只代表你的评价。请在后续会议中核对本人原句，再关联实际结果。",
                    "Feedback records your view. Link verified speech from a later meeting to record an outcome.",
                  )}
                </p>
                {c.status === "active" && (
                  <div className="methodActions">
                    {["ADOPTED", "USEFUL", "KNOWN", "WRONG", "DISTURBING"].map(
                      (kind) => (
                        <button
                          key={kind}
                          disabled={
                            busy ||
                            c.events?.some(
                              (e) =>
                                e.revision === c.revision &&
                                e.kind === kind &&
                                e.round === 0,
                            )
                          }
                          onClick={() => void feedback(c, kind)}
                        >
                          {eventLabel(kind, l)}
                        </button>
                      ),
                    )}
                  </div>
                )}
                {c.events?.map((e) => (
                  <section
                    className="methodEdge"
                    key={[e.revision, e.kind, e.round].join("/")}
                  >
                    <strong>
                      v{e.revision} · {eventLabel(e.kind, l)}
                    </strong>
                    {e.source && (
                      <button
                        onClick={() => {
                          if (e.source) {
                            close();
                            open(e.source);
                          }
                        }}
                      >
                        {e.source.title} · #{e.source.n} · {e.source.response} ›
                      </button>
                    )}
                    {(e.round === 0 ||
                      e.kind === "RESOLVED" ||
                      e.kind === "UNRESOLVED") && (
                      <button
                        disabled={busy}
                        onClick={() => void feedback(c, e.kind, e)}
                      >
                        {l("撤销", "Undo")}
                      </button>
                    )}
                  </section>
                ))}
              </details>
              <details>
                <summary>
                  {l("经验图谱与原句", "Method history and quotes")} ·{" "}
                  {c.sources.length}
                </summary>
                {c.sources.map((p, i) => (
                  <section className="methodEdge" key={p.doc}>
                    <strong>
                      {p.role === "counter"
                        ? l("反例", "Counterexample")
                        : l("支持", "Support")}{" "}
                      ·{" "}
                      {i === 0
                        ? l("最新来源", "Latest source")
                        : new Date(p.started).toLocaleDateString()}
                    </strong>
                    <p>{p.signal}</p>
                    <p>↳ {p.response}</p>
                    <button
                      onClick={() => {
                        close();
                        open(p);
                      }}
                    >
                      {p.title} · #{p.n} · v{p.revision} ›
                    </button>
                  </section>
                ))}
                {c.history.map((v) => (
                  <p key={v.revision}>
                    v{v.revision} · {label(v.status, l)} · {v.judgment} ·{" "}
                    {v.method} · {v.boundary}
                  </p>
                ))}
              </details>
              <div className="methodActions">
                {(c.status === "pending" || c.status === "active") && (
                  <button disabled={busy} onClick={() => edit(c)}>
                    {l("修改", "Edit")}
                  </button>
                )}
                {c.status === "pending" && (
                  <>
                    <button
                      disabled={busy}
                      onClick={() => void change("confirm", c)}
                    >
                      {l("确认经验", "Confirm method")}
                    </button>
                    <button
                      disabled={busy}
                      onClick={() => void change("ignore", c)}
                    >
                      {l("忽略", "Ignore")}
                    </button>
                  </>
                )}
                {c.status === "active" && (
                  <button
                    disabled={busy}
                    onClick={() => void change("pause", c)}
                  >
                    {l("暂停", "Pause")}
                  </button>
                )}
                {c.status === "paused" && (
                  <button
                    disabled={busy}
                    onClick={() => void change("resume", c)}
                  >
                    {l("恢复", "Resume")}
                  </button>
                )}
                <ConfirmAction
                  l={l}
                  disabled={busy}
                  label={l("忘记", "Forget")}
                  title={l("忘记这条经验？", "Forget this method?")}
                  hint={l(
                    "删除经验、历史修订与关联分析。保留会议原文。",
                    "Delete the method, revisions and linked analyses. Keep the transcripts.",
                  )}
                  confirm={l("确认忘记", "Forget method")}
                  onConfirm={() => void change("forget", c)}
                />
              </div>
            </article>
          ))}
          {board?.jobs.map((j) => (
            <section className="methodCard" key={j.id}>
              <strong>
                {j.project} · {j.title}
              </strong>
              <p>{label(j.stage, l)}</p>
              <ConfirmAction
                l={l}
                disabled={busy}
                label={l("撤销分析", "Remove analysis")}
                title={l("撤销这条分析？", "Remove analysis?")}
                hint={l(
                  "清除本机任务。已发送的内容无法收回。",
                  "Remove the local job. Sent data cannot be recalled.",
                )}
                confirm={l("确认撤销", "Remove")}
                onConfirm={() => void change("cancel", j)}
              />
            </section>
          ))}
        </>
      )}
    </Sheet>
  );
}
