// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState } from "react";
import { type Doc, type MobileState, native } from "./bridge";
import { type Logic, logicFields, logicLabel } from "./KnowledgeHub";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import { clockTime } from "./RecordingWave";
import "./recording-review.css";

type L = (zh: string, en: string) => string;
const features = ["summary", "insights", "tasks"] as const;
type Options = Record<(typeof features)[number], boolean>;
export type OrganizerState = {
  revision: number;
  current?: string;
  latest?: string;
  auto: boolean;
  defaults: Options;
};
export type ReviewJob = {
  id: string;
  ticket: string;
  doc: string;
  options: Options;
  done: number;
  total: number;
  phase: "speech" | "analysis" | "failed" | "paused" | "review" | "saved";
  issue: string;
};
type Draft = {
  segments: { ms: number; text: string }[];
  summary: string;
  insights: ({ statement: string; n: number } & Logic)[];
  tasks: { title: string; n: number }[];
};
type Shared = {
  s: MobileState & { organizer: OrganizerState };
  l: L;
  fail: (reason: string) => void;
};
export function useReviews(s: MobileState | undefined, fail: Shared["fail"]) {
  const [jobs, set] = useState<ReviewJob[]>();
  const revision = s?.organizer?.revision;
  useEffect(() => {
    if (revision === undefined) return;
    let disposed = false;
    void native<ReviewJob[]>("review.list")
      .then((rows) => {
        if (!disposed) set(rows);
      })
      .catch((e: Error) => {
        if (!disposed) fail(e.message);
      });
    return () => {
      disposed = true;
    };
  }, [revision, s?.revision, fail]);
  return jobs;
}
function status(job: ReviewJob, l: L) {
  switch (job.phase) {
    case "speech":
      return l("正在转写", "Transcribing");
    case "analysis":
      return l("正在提炼", "Extracting");
    case "review":
      return l("待核对", "Ready for review");
    case "failed":
      return l("整理未完成", "Incomplete");
    case "paused":
      return l("已暂停", "Paused");
    case "saved":
      return l("已存入我的资料", "Saved to materials");
  }
}
export function ReviewCenter({
  jobs,
  docs,
  l,
  open,
}: {
  jobs: ReviewJob[];
  docs: Doc[];
  l: L;
  open: (id: string) => void;
}) {
  const [show, toggle] = useState(false);
  const pending = jobs.filter((j) => j.phase !== "saved");
  if (!pending.length) return null;
  const label = l("录音整理", "Recording reviews");
  return (
    <>
      <button className="reviewCenter" onClick={() => toggle(true)}>
        <Icon name="audio" size={18} />
        {label} · {pending.length}
        <span>{status(pending[0], l)}</span>
        <Icon name="right" size={16} />
      </button>
      {show && (
        <Sheet
          title={label}
          close={() => toggle(false)}
          back={l("返回", "Back")}
          variant="reviewSheet"
        >
          {pending.map((j) => (
            <button
              className="reviewLine"
              key={j.id}
              onClick={() => {
                toggle(false);
                open(j.id);
              }}
            >
              <strong>{docs.find((d) => d.id === j.id)?.title || label}</strong>
              <span>
                {status(j, l)}{" "}
                {j.total > 0 &&
                  j.phase !== "review" &&
                  j.done + " / " + j.total}
              </span>
              <Icon name="right" size={16} />
            </button>
          ))}
        </Sheet>
      )}
    </>
  );
}

function OptionsSheet({
  s,
  l,
  fail,
  close,
  recording,
}: {
  close: () => void;
  recording?: {
    id: string;
    ms: number;
    job?: ReviewJob;
    interrupted?: boolean;
  };
} & Shared) {
  const resume = recording?.job;
  const [opts, set] = useState(resume?.options ?? s.organizer.defaults);
  const [auto, toggle] = useState(s.organizer.auto);
  const [busy, lock] = useState(false);
  const [error, warn] = useState(false);
  const needKey = !s.key && (!!recording || auto);
  const labels = {
    summary: l("生成纪要", "Summary"),
    tasks: l("提取待办", "Action items"),
    insights: l("知识要点与思维逻辑", "Insights & reasoning"),
  };
  async function submit() {
    lock(true);
    warn(false);
    try {
      if (recording)
        await native("review.start", {
          ...opts,
          id: recording.id,
          ticket: resume?.ticket,
          confirmed: true,
        });
      else await native("review.defaults", { ...opts, auto, confirmed: true });
      close();
    } catch (e) {
      fail((e as Error).message);
      warn(true);
      lock(false);
    }
  }
  return (
    <Sheet
      variant="reviewSheet"
      title={
        recording
          ? resume
            ? l("继续整理", "Resume")
            : l("一键智能整理", "Organize recording")
          : l("录音整理设置", "Recording preferences")
      }
      close={() => {
        if (!busy) close();
      }}
      back={l("返回", "Back")}
    >
      <div className="reviewOptions">
        <label>
          <input type="checkbox" checked disabled />
          {l("分段转写", "Transcript")}
          {recording && <small>{clockTime(recording.ms)}</small>}
        </label>
        {features.map((k) => (
          <label key={k}>
            <input
              type="checkbox"
              disabled={!!resume}
              checked={opts[k]}
              onChange={() => set({ ...opts, [k]: !opts[k] })}
            />
            {labels[k]}
          </label>
        ))}
      </div>
      {!recording && (
        <label className="reviewAuto">
          <input
            type="checkbox"
            checked={auto}
            onChange={() => toggle(!auto)}
          />
          {l(
            "今后纯录音结束后自动整理",
            "Automatically process future record-only sessions",
          )}
        </label>
      )}
      {recording?.interrupted && (
        <p>
          {l(
            "录音曾中断，只能整理已保存的部分。",
            "Only the saved audio can be processed.",
          )}
        </p>
      )}
      {resume && (
        <p>
          {l(
            "已完成的部分会保留，从未完成的分段继续。",
            "Completed steps are kept. Only unfinished steps will run.",
          )}
        </p>
      )}
      <p>
        {!recording && auto
          ? l(
              "开启后，新录音正常结束时将自动上传并计费，历史录音不受影响。",
              "When enabled, future completed recordings will be uploaded and billed automatically. Existing recordings stay local. ",
            )
          : null}
        {l(
          "整理会将录音（含环境声）分段发给 DeepSeek，按量计费。暂停后已发送的部分仍可能收费。",
          "Audio including background sounds is sent to DeepSeek in batches. Sent data may incur charges even if paused.",
        )}
      </p>
      <p>
        {l(
          "原录音和已有笔记保留。核对保存后，整理内容才会用于搜索和会中提示。",
          "Existing audio and notes stay intact. Review and save before use in search or live cues.",
        )}
      </p>
      {needKey && (
        <p role="alert">
          {l(
            "请先在「我的」配置 DeepSeek 密钥。",
            "Add your DeepSeek key under Me first.",
          )}
        </p>
      )}
      {error && (
        <p role="alert">
          {l(
            "操作失败，请检查密钥和当前任务。",
            "Check your key and active jobs.",
          )}
        </p>
      )}
      <div className="reviewButtons">
        <button disabled={busy} onClick={close}>
          {recording ? l("稍后处理", "Later") : l("取消", "Cancel")}
        </button>
        <button
          className="reviewMain"
          disabled={
            busy ||
            needKey ||
            s.phase !== "idle" ||
            !!(recording && s.organizer.current)
          }
          onClick={() => void submit()}
        >
          {recording
            ? resume
              ? l("确认继续", "Resume now")
              : l("发送并整理", "Send & organize")
            : auto
              ? l("同意并开启", "Agree & enable")
              : l("保存设置", "Save")}
        </button>
      </div>
    </Sheet>
  );
}
export function ReviewDefaults(props: Shared) {
  const [show, set] = useState(false);
  const { s, l } = props;
  return (
    <>
      <button className="reviewPrefs" onClick={() => set(true)}>
        {l("录音整理设置", "Recording preferences")} ·{" "}
        {s.organizer.auto ? l("自动", "Auto") : l("手动", "Manual")}
        <Icon name="right" size={14} />
      </button>
      {show && <OptionsSheet {...props} close={() => set(false)} />}
    </>
  );
}

export function RecordingAction({
  jobs,
  id,
  title,
  ms,
  interrupted,
  open,
  replay,
  ...shared
}: Shared & {
  jobs: ReviewJob[];
  id: string;
  title: string;
  ms: number;
  interrupted?: boolean;
  open: (id: string) => void;
  replay?: (ms: number) => void;
}) {
  const { l, s, fail } = shared;
  const job = jobs.find((j) => j.id === id);
  const [modal, show] = useState<"options" | "discard" | "draft">();
  const [draft, load] = useState<Draft>();
  const [busy, lock] = useState(false);
  if (!ms && !job) return null;
  const running = job?.phase === "speech" || job?.phase === "analysis";
  const saved = job?.phase === "saved";
  const checking = job?.phase === "review";
  const silent = job?.issue === "noSpeech";
  const waiting = !!s.organizer.current && !running && !checking && !saved;
  async function perform(action: string) {
    lock(true);
    try {
      const result = await native<Draft>("review." + action, {
        id,
        ticket: job?.ticket,
        confirmed: true,
      });
      if (action === "draft") {
        load(result);
        show("draft");
      } else show(undefined);
    } catch (e) {
      fail((e as Error).message);
    } finally {
      lock(false);
    }
  }
  const close = () => show(undefined);
  return (
    <>
      <section className="reviewCard">
        <div className="reviewHeading">
          <Icon name="audio" size={18} />
          <strong>
            {job ? status(job, l) : l("录音已保存", "Recording saved")}
          </strong>
          <small>
            {running
              ? job.done + " / " + job.total
              : ms > 0
                ? clockTime(ms)
                : ""}
          </small>
        </div>
        {running && <progress max={job.total || 1} value={job.done} />}
        <p>
          {running
            ? l(
                "可离开此页。开始新会话会暂停整理。",
                "You can leave this page. A new session pauses processing.",
              )
            : silent
              ? l(
                  "未识别到人声，请回听录音。",
                  "No speech detected. Check your audio.",
                )
              : job?.phase === "failed"
                ? failure(job.issue, l)
                : checking
                  ? l(
                      "草稿仅保存在本机，核对后再入库。",
                      "Draft saved locally. Review before adding to your library.",
                    )
                  : saved
                    ? l(
                        "已保留原录音记录，可在「我的资料」查看整理结果。",
                        "Open your notes in Materials.",
                      )
                    : job
                      ? l(
                          "已保留进度，可从上次中断处继续。",
                          "Progress saved. Continue where you left off.",
                        )
                      : l(
                          "转成文字，提炼纪要、知识要点和待办。",
                          "Create a transcript, summary, insights and tasks.",
                        )}
        </p>
        {waiting && (
          <p>
            {l("请先暂停其他录音的整理。", "Pause the other recording first.")}
          </p>
        )}
        <div className="reviewButtons">
          {job && !running && !saved && (
            <button disabled={busy} onClick={() => show("discard")}>
              {l("丢弃草稿", "Discard")}
            </button>
          )}
          {!silent && (
            <button
              className={running ? "" : "reviewMain"}
              disabled={busy || waiting || (!saved && s.phase !== "idle")}
              onClick={() => {
                if (saved) open(job.doc);
                else if (running) void perform("pause");
                else if (checking) {
                  if (!replay) open(id);
                  else void perform("draft");
                } else show("options");
              }}
            >
              {saved
                ? l("查看整理笔记", "Open notes")
                : running
                  ? l("暂停整理", "Pause")
                  : checking
                    ? l("核对并保存", "Review & save")
                    : job
                      ? l("继续整理", "Resume")
                      : l("一键智能整理", "Organize recording")}
            </button>
          )}
        </div>
      </section>
      {modal === "options" && (
        <OptionsSheet
          {...shared}
          recording={{ id, ms, job, interrupted }}
          close={close}
        />
      )}
      {modal === "discard" && job && (
        <Sheet
          variant="reviewSheet"
          title={l("丢弃整理草稿？", "Discard this draft?")}
          close={close}
          back={l("返回", "Back")}
        >
          <p>
            {l(
              "原录音和已有笔记不会删除。再次整理需要重新发送并计费。",
              "Audio and existing notes stay intact. Starting over will incur new charges.",
            )}
          </p>
          <div className="reviewButtons">
            <button onClick={close}>{l("取消", "Cancel")}</button>
            <button disabled={busy} onClick={() => void perform("discard")}>
              {l("确认丢弃", "Discard draft")}
            </button>
          </div>
        </Sheet>
      )}
      {modal === "draft" && checking && draft && replay && (
        <ReviewDraft
          {...shared}
          replay={replay}
          initial={draft}
          title={title}
          job={job}
          close={close}
          open={open}
        />
      )}
    </>
  );
}

function failure(code: string, l: L) {
  if (["noKey", "keyDenied"].includes(code))
    return l("请检查 DeepSeek 密钥。", "Check your DeepSeek key.");
  if (code === "balance")
    return l("DeepSeek 余额不足。", "Insufficient DeepSeek balance.");
  if (code.startsWith("insight"))
    return l(
      "提炼结果无法核对，请继续整理。",
      "Could not verify insights. Resume to try again.",
    );
  return l(
    "本段处理失败。进度已保留，请检查网络后继续。",
    "Progress saved. Check your connection and resume.",
  );
}

function ReviewDraft({
  initial,
  title,
  job,
  l,
  s,
  close,
  open,
  replay,
}: Shared & {
  initial: Draft;
  title: string;
  job: ReviewJob;
  close: () => void;
  open: (id: string) => void;
  replay: (ms: number) => void;
}) {
  const [name, rename] = useState(
    title.slice(0, 165) + l(" · 整理", " · Notes"),
  );
  const [summary, edit] = useState(initial.summary);
  const [ideas, update] = useState(initial.insights);
  const [tasks, change] = useState(initial.tasks);
  const [busy, lock] = useState(false);
  const [error, warn] = useState(false);
  const [playing, play] = useState<number>();
  const valid =
    name.trim() &&
    ideas.every((i) => i.statement.trim()) &&
    tasks.every((t) => t.title.trim());
  useEffect(
    () => () => {
      void native("stopRecordingPlayback").catch(() => {});
    },
    [],
  );
  useEffect(() => {
    if (playing === undefined) return;
    const timer = setInterval(() => {
      void native<{ id: string } | null>("playbackState")
        .then((v) => {
          if (v?.id !== job.id) play(undefined);
        })
        .catch(() => play(undefined));
    }, 600);
    return () => clearInterval(timer);
  }, [job.id, playing]);
  function source(n: number) {
    const line = initial.segments[n];
    const active = line.ms === playing;
    return (
      <div className="reviewQuote">
        <button
          type="button"
          onClick={() => {
            if (active) {
              void native("stopRecordingPlayback").catch(() => {});
              play(undefined);
            } else {
              replay(line.ms);
              play(line.ms);
            }
          }}
        >
          {active ? l("停止", "Stop") : l("回听", "Play")} {clockTime(line.ms)}
        </button>
        {line.text}
      </div>
    );
  }
  async function save() {
    lock(true);
    warn(false);
    try {
      const doc = await native<string>("review.save", {
        id: job.id,
        ticket: job.ticket,
        title: name.trim(),
        summary,
        insights: ideas,
        tasks,
        confirmed: true,
      });
      close();
      open(doc);
    } catch {
      warn(true);
      lock(false);
    }
  }
  return (
    <Sheet
      variant="reviewSheet"
      title={l("核对整理结果", "Review notes")}
      back={l("返回", "Back")}
      close={() => {
        if (!busy) close();
      }}
    >
      <label className="reviewField">
        {l("笔记标题", "Title")}
        <input
          maxLength={180}
          value={name}
          onChange={(e) => rename(e.target.value)}
        />
      </label>
      {job.options.summary && (
        <label className="reviewField">
          {l("纪要", "Summary")}
          <textarea
            rows={4}
            maxLength={100000}
            value={summary}
            onChange={(e) => edit(e.target.value)}
          />
        </label>
      )}
      <details>
        <summary>
          {l("分段转写", "Transcript")} · {initial.segments.length}
        </summary>
        {initial.segments.map((_, i) => (
          <div key={i}>{source(i)}</div>
        ))}
      </details>
      {job.options.insights && (
        <strong>
          {l("知识要点", "Insights")} · {ideas.length}
        </strong>
      )}
      {ideas.map((idea, i) => {
        function patch(changes: Partial<typeof idea>) {
          update(ideas.map((v, k) => (k === i ? { ...v, ...changes } : v)));
        }
        return (
          <section className="reviewItem" key={i}>
            <textarea
              aria-label={l("要点", "Insight") + " " + (i + 1)}
              value={idea.statement}
              maxLength={240}
              rows={3}
              onChange={(e) => patch({ statement: e.target.value })}
            />
            {source(idea.n)}
            <details>
              <summary>
                {l("思维逻辑", "Reasoning")} {idea.concept}
              </summary>
              {logicFields.map((k) => (
                <label className="reviewField" key={k}>
                  {logicLabel(k, l)}
                  <textarea
                    rows={k === "concept" ? 1 : 2}
                    maxLength={k === "concept" ? 32 : 120}
                    value={idea[k] ?? ""}
                    onChange={(e) => patch({ [k]: e.target.value })}
                  />
                </label>
              ))}
            </details>
            <button onClick={() => update(ideas.filter((_, k) => k !== i))}>
              {l("移除要点", "Remove insight")}
            </button>
          </section>
        );
      })}
      {job.options.tasks && (
        <strong>
          {l("待办", "Tasks")} · {tasks.length}
        </strong>
      )}
      {tasks.map((t, i) => (
        <section className="reviewItem" key={i}>
          <textarea
            aria-label={l("待办", "Task") + " " + (i + 1)}
            rows={2}
            maxLength={240}
            value={t.title}
            onChange={(e) =>
              change(
                tasks.map((v, k) =>
                  k === i ? { ...v, title: e.target.value } : v,
                ),
              )
            }
          />
          {source(t.n)}
          <button onClick={() => change(tasks.filter((_, k) => k !== i))}>
            {l("移除待办", "Remove task")}
          </button>
        </section>
      ))}
      <p>
        {l(
          "笔记将保存到「我的资料」。相同概念会在知识图谱关联，保留的待办会加入待办列表。",
          "Notes go to Materials. Matching concepts link in the map. Kept tasks will appear in Tasks.",
        )}
      </p>
      {error && (
        <p role="alert">
          {l(
            "未能保存，请检查内容或重新打开草稿。",
            "Could not save. Check your edits or reopen the draft.",
          )}
        </p>
      )}
      <div className="reviewButtons">
        <button
          className="reviewMain"
          disabled={!valid || busy || s.phase !== "idle"}
          onClick={() => void save()}
        >
          {l("确认保存到知识库", "Save to library")}
        </button>
      </div>
    </Sheet>
  );
}
