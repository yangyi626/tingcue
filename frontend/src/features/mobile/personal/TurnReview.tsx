import { Fragment, lazy, Suspense, useEffect, useRef, useState } from "react";
import { native } from "../bridge";
import { Picker, Sheet } from "../Sheet";
import type { Localize } from "./profile";

const StudyExchange = lazy(async () => ({
  default: (await import("./StudyExchange")).StudyExchange,
}));
const LearnPair = lazy(async () => ({
  default: (await import("./ExperienceLibrary")).LearnPair,
}));
const LinkOutcome = lazy(async () => ({
  default: (await import("./MethodReview")).LinkOutcome,
}));

export type SpeakerTurn = {
  n: number;
  revision: number;
  identity: "SELF" | "OTHER" | "UNKNOWN";
  origin: string;
  start?: number;
  assisted?: boolean;
  clear?: boolean;
  gap?: boolean;
  text: string;
};
export function TurnReview({
  meeting,
  turns,
  sourceTurn,
  replay,
  playAt,
  l,
  deliveryLab,
  learningLab,
  canLearn,
  paused,
  refresh,
}: {
  meeting: string;
  turns: SpeakerTurn[];
  sourceTurn?: number;
  replay?: { start: number };
  playAt: (ms: number) => void;
  l: Localize;
  deliveryLab?: boolean;
  learningLab?: boolean;
  canLearn: boolean;
  paused: boolean;
  refresh: () => Promise<void>;
}) {
  const [selected, choose] = useState<SpeakerTurn>();
  const [identity, setIdentity] = useState("UNKNOWN");
  const [body, edit] = useState("");
  const [status, notify] = useState("");
  const [busy, lock] = useState(false);
  const spot = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (sourceTurn != null && spot.current) {
      spot.current.focus({ preventScroll: true });
      spot.current.scrollIntoView({ block: "center" });
    }
  }, [sourceTurn]);
  const index = selected ? turns.findIndex((t) => t.n === selected.n) : -1;
  const options = [
    { value: "UNKNOWN", label: l("不确定", "Unknown") },
    { value: "SELF", label: l("我", "Me") },
    { value: "OTHER", label: l("他人", "Other") },
  ];
  async function run(analyze: boolean) {
    if (!selected || busy) return;
    lock(true);
    notify("");
    try {
      if (analyze) {
        const queued = await native<boolean>("turn.learn", {
          meeting,
          n: selected.n,
          revision: selected.revision,
        });
        notify(
          queued
            ? l(
                "已申请分析，请在「我的」查看结果。",
                "Queued. Check Me for results.",
              )
            : l(
                "没有新的习惯依据，或这句已分析。",
                "No new explicit preference, or already analyzed.",
              ),
        );
      } else {
        await native("turn.correct", {
          meeting,
          n: selected.n,
          expectedRevision: selected.revision,
          identity,
          text: body.trim(),
          opId: crypto.randomUUID(),
        });
        await refresh();
        choose(undefined);
      }
    } catch (e) {
      notify(
        (e as Error).message === "noKey"
          ? l("请先配置模型密钥。", "Set a model key first.")
          : l(
              "未完成，请重新打开会议检查原句或授权。",
              "Reopen the meeting to check the source and permissions.",
            ),
      );
    } finally {
      lock(false);
    }
  }
  return (
    <details className="turnReview" open={sourceTurn != null}>
      <summary>
        {l("核对发言人", "Review speakers")} · {turns.length}
      </summary>
      {turns.map((t) => (
        <Fragment key={t.n}>
          <button
            ref={sourceTurn === t.n ? spot : undefined}
            aria-current={sourceTurn === t.n ? "true" : undefined}
            onClick={() => {
              choose(t);
              edit(t.text);
              setIdentity(t.identity);
              notify("");
            }}
          >
            <strong>
              {options.find((v) => v.value === t.identity)?.label}
            </strong>
            <span>{sourceTurn === t.n ? <mark>{t.text}</mark> : t.text}</span>
          </button>
          {sourceTurn === t.n && replay && (
            <button
              className="quoteReplay"
              onClick={() => playAt(Math.max(0, replay.start / 16 - 300))}
            >
              {l("回听这句", "Replay from here")}
            </button>
          )}
        </Fragment>
      ))}
      {selected && (
        <Sheet
          title={l("核对原句", "Check source")}
          back={l("返回", "Back")}
          variant="mePanel"
          close={() => {
            if (!busy) choose(undefined);
          }}
        >
          {learningLab && (
            <div className="studyContext">
              {selected.start != null && selected.start >= 0 && (
                <small>
                  {Math.floor(selected.start / 960000)}:
                  {String(Math.floor(selected.start / 16000) % 60).padStart(
                    2,
                    "0",
                  )}
                </small>
              )}
              {turns[index - 1] && (
                <small>
                  {l("上句", "Before")} · {turns[index - 1].text}
                </small>
              )}
              {turns[index + 1] && (
                <small>
                  {l("下句", "After")} · {turns[index + 1].text}
                </small>
              )}
              {(selected.assisted || selected.gap) && (
                <p>
                  {selected.gap
                    ? l(
                        "这场录音有缺口，不纳入学习。",
                        "Recording gap. Excluded from learning.",
                      )
                    : l(
                        "这句话可能受先前提示影响，不纳入学习。",
                        "A previous cue may have influenced this turn. Excluded from learning.",
                      )}
                </p>
              )}
              {selected.clear === false && (
                <small>
                  {l("归属尚不确定，请先核对。", "Verify who spoke first.")}
                </small>
              )}
            </div>
          )}
          <Picker
            label={l("发言人", "Speaker")}
            l={l}
            value={identity}
            options={options}
            onChange={setIdentity}
          />
          <textarea
            aria-label={l("原句", "Original wording")}
            rows={4}
            maxLength={4000}
            value={body}
            onChange={(e) => edit(e.target.value)}
          />
          <small>
            {l(
              "修改后关联候选会清除，依赖该会议的习惯将暂停。不会用这段声音训练声纹。",
              "Editing clears related drafts and pauses dependent preferences. This audio will not train your voice profile.",
            )}
          </small>
          {selected.text !== body.trim() && (
            <small>
              {l(
                "原句变更后，会议摘要将暂停引用，未确认草稿会清除。请在「更正与引用设置」核实后恢复。",
                "Changing the wording suspends the summary and clears draft tasks. Check it before restoring references.",
              )}
            </small>
          )}
          <button
            className="stagePrimary"
            disabled={
              busy ||
              !body.trim() ||
              (selected.identity === identity &&
                selected.text === body &&
                selected.origin === "manual")
            }
            onClick={() => void run(false)}
          >
            {l("确认原句与身份", "Confirm wording and speaker")}
          </button>
          {learningLab &&
            !paused &&
            !selected.assisted &&
            !selected.gap &&
            selected.identity === "SELF" &&
            identity === "SELF" &&
            selected.origin === "manual" &&
            selected.text === body && (
              <Suspense fallback={null}>
                <StudyExchange
                  key={selected.n}
                  meeting={meeting}
                  n={selected.n}
                  revision={selected.revision}
                  l={l}
                />
              </Suspense>
            )}
          {canLearn &&
            selected.identity === "SELF" &&
            identity === "SELF" &&
            selected.origin === "manual" &&
            selected.text === body &&
            (paused ? (
              <small>
                {l(
                  "个性化已暂停，暂不分析这句。",
                  "Personalization is paused. Analysis is unavailable.",
                )}
              </small>
            ) : (
              <>
                <small>
                  {l(
                    "仅将本人的明确表达习惯片段交给 Hermes 和 DeepSeek 分析，可能产生费用。决策习惯在本机对照不同会议，确认后才生效。",
                    "Only an explicit style statement is sent to Hermes and DeepSeek. Charges may apply. Decision preferences are compared locally across meetings and need approval.",
                  )}
                </small>
                <button
                  className="stageSecondary"
                  disabled={busy}
                  onClick={() => void run(true)}
                >
                  {l("分析这句习惯", "Analyze this statement")}
                </button>
                {deliveryLab && (
                  <Suspense fallback={null}>
                    <LearnPair
                      key={selected.n}
                      meeting={meeting}
                      n={selected.n}
                      revision={selected.revision}
                      l={l}
                    />
                  </Suspense>
                )}
              </>
            ))}
          {deliveryLab &&
            !paused &&
            selected.identity === "SELF" &&
            identity === "SELF" &&
            selected.origin === "manual" &&
            selected.text === body && (
              <Suspense fallback={null}>
                <LinkOutcome
                  key={selected.n}
                  meeting={meeting}
                  n={selected.n}
                  revision={selected.revision}
                  l={l}
                />
              </Suspense>
            )}
          {status && <p role="status">{status}</p>}
        </Sheet>
      )}
    </details>
  );
}
